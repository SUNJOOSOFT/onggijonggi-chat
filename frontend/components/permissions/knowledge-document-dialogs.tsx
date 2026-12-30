'use client';

/********************************************************
 파일명 : knowledge-document-dialogs.tsx (components/permissions)
 설 명 : 서류철을 바꾸는 창(이슈 #538) — 등록, 새 버전, 전문가 표시, 보안 등급(이슈 #545), 옮기기, 삭제. 뒤의 넷은 스킬(이슈 #540)도 쓴다.
 실패하면 창과 입력을 그대로 두어 다시 보낼 수 있다.
 잘못 고른 것을 알아차리게 회사·조직과 바꿀 것의 이름을 늘 보이고, 모든 협업방에서 쓰이는 조직에 두려 하면 한 번 더 묻는다.
 *********************************************************/

import { type ReactNode, useId, useState } from 'react';

import { gradeName as gradeLabel } from '@/components/grade-chip';
import {
  AlertDialog,
  AlertDialogCancel,
  AlertDialogContent,
  AlertDialogDescription,
  AlertDialogFooter,
  AlertDialogHeader,
  AlertDialogTitle,
} from '@/components/ui/alert-dialog';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Textarea } from '@/components/ui/textarea';
import { friendlyMessageForCode } from '@/lib/api/errors';
import type {
  KnowledgeDocument,
  KnowledgeGradeChange,
  KnowledgeGrading,
  KnowledgeMark,
  KnowledgeNode,
} from '@/lib/api/knowledge';
import type { Grade } from '@/lib/api/thread-documents';
import {
  ACCEPTED_FILES,
  GRADES,
  MARKS,
  fileProblem,
  isLowering,
  isUnchanged,
  markLabel,
  markLabels,
  titleOf,
  titleProblem,
} from '@/lib/knowledge/documents';
import { generateUUID } from '@/lib/utils';
import { type KnowledgeNoun, NodeTree, nodePath } from './knowledge-node-tree';

/** 고른 파일. id는 파일을 다시 고르면 새로 만들어, 다른 파일이 앞 요청의 재전송으로 나가지 않게 한다. */
export interface ChosenFile {
  id: string;
  file: File;
}

interface DialogProps {
  tenantName: string;
  busy: boolean;
  /** 서버가 거절했거나 답을 못 받은 이유. */
  failure: string;
  onClose: () => void;
  /** 창이 닫힌 뒤 초점이 갈 곳. 없으면 창을 연 버튼이다. */
  returnTo?: (opener: HTMLElement | null) => HTMLElement | null;
}

/** 표시·조직을 바꾸거나 삭제할 것. */
export interface AttachedItem {
  noun: KnowledgeNoun;
  /** 창에 보일 이름. */
  title: string;
  nodeId: string;
  /** 조직의 이름. 없으면 트리에서 찾는다. 초안은 트리에 없는 조직에 있을 수 있어 서버가 준 이름을 넘긴다. */
  place?: string;
  agents: KnowledgeMark[];
  /** 기밀이라 모든 협업방에서 쓰이는 조직에는 둘 수 없다. */
  secret?: boolean;
}
const titleRow = ({ noun, title }: AttachedItem): [string, string] => [
  noun === '서류철' ? '문서' : noun,
  title,
];

export function ActionDialog({
  title,
  target,
  submitLabel,
  destructive,
  disabled,
  busy,
  failure,
  onSubmit,
  onClose,
  returnTo,
  children,
}: Omit<DialogProps, 'tenantName'> & {
  title: string;
  /** 무엇을 바꾸는지. [이름, 값] 순서다. */
  target: [string, string][];
  submitLabel: string;
  destructive?: boolean;
  disabled?: boolean;
  onSubmit: () => void;
  children?: ReactNode;
}) {
  // 창을 여닫는 것을 상태로 하므로 Radix는 어느 버튼이 열었는지 모른다.
  const [opener] = useState(() => document.activeElement as HTMLElement | null);
  return (
    <AlertDialog
      open
      onOpenChange={(open) => {
        if (!open && !busy) onClose();
      }}
    >
      <AlertDialogContent
        className="max-h-[90dvh] overflow-y-auto"
        onCloseAutoFocus={(event) => {
          event.preventDefault();
          (returnTo ? returnTo(opener) : opener)?.focus();
        }}
      >
        <AlertDialogHeader>
          <AlertDialogTitle>{title}</AlertDialogTitle>
          <AlertDialogDescription asChild>
            <dl className="grid grid-cols-[auto_1fr] gap-x-3 gap-y-1 text-left">
              {target.map(([name, value]) => (
                <div key={name} className="contents">
                  <dt>{name}</dt>
                  <dd className="min-w-0 break-words text-foreground">
                    {value}
                  </dd>
                </div>
              ))}
            </dl>
          </AlertDialogDescription>
        </AlertDialogHeader>
        {children}
        {failure && (
          <p role="alert" className="text-sm text-destructive">
            {failure}
          </p>
        )}
        <AlertDialogFooter>
          <AlertDialogCancel disabled={busy}>취소</AlertDialogCancel>
          <Button
            variant={destructive ? 'destructive' : 'default'}
            disabled={busy || disabled}
            onClick={onSubmit}
          >
            {busy ? '보내는 중…' : submitLabel}
          </Button>
        </AlertDialogFooter>
      </AlertDialogContent>
    </AlertDialog>
  );
}

/** 모든 협업방에서 쓰이는 조직이면 보내기 전에 한 번 더 묻는다. 창을 닫으면 아무것도 보내지 않는다. */
export function useCommonCheck(
  noun: KnowledgeNoun,
  target: [string, string][],
  submitLabel: string,
) {
  const [pending, setPending] = useState<(() => void) | null>(null);
  return {
    ask: (common: boolean, send: () => void) =>
      common ? setPending(() => send) : send(),
    dialog: pending && (
      <ActionDialog
        title={`이 ${noun === '서류철' ? '문서는' : '스킬은'} 모든 협업방에서 쓰입니다`}
        target={target}
        submitLabel={submitLabel}
        busy={false}
        failure=""
        onClose={() => setPending(null)}
        onSubmit={() => {
          setPending(null);
          pending();
        }}
      />
    ),
  };
}

function FileField({
  chosen,
  maxBytes,
  busy,
  onChoose,
}: {
  chosen: ChosenFile | null;
  maxBytes: number;
  busy: boolean;
  onChoose: (chosen: ChosenFile | null) => void;
}) {
  const id = useId();
  const problem = chosen && fileProblem(chosen.file, maxBytes);
  return (
    <div className="flex flex-col gap-1 text-sm">
      <label htmlFor={id}>파일</label>
      <Input
        id={id}
        type="file"
        accept={ACCEPTED_FILES}
        disabled={busy}
        onChange={(event) => {
          const file = event.target.files?.[0];
          onChoose(file ? { id: generateUUID(), file } : null);
        }}
      />
      {problem && (
        <p role="alert" className="text-destructive">
          {problem}
        </p>
      )}
    </div>
  );
}

export function MarksField({
  marks,
  busy,
  commonAlone = false,
  onChange,
}: {
  marks: readonly KnowledgeMark[];
  busy: boolean;
  /** 기억은 공통이면 공통만 남는다(서버의 ThreadMemoryService.marks). 함께 고르지 못하게 한다. */
  commonAlone?: boolean;
  onChange: (marks: KnowledgeMark[]) => void;
}) {
  return (
    <fieldset className="flex flex-col gap-1 text-sm" disabled={busy}>
      <legend>전문가 표시</legend>
      <div className="flex flex-wrap gap-4 py-1">
        {MARKS.map((mark) => (
          <label key={mark} className="flex items-center gap-1.5">
            <input
              type="checkbox"
              checked={marks.includes(mark)}
              onChange={(event) =>
                onChange(
                  MARKS.filter((value) =>
                    value === mark
                      ? event.target.checked
                      : marks.includes(value) &&
                        !(
                          commonAlone &&
                          event.target.checked &&
                          (value === 'common' || mark === 'common')
                        ),
                  ),
                )
              }
            />
            {markLabel(mark)}
          </label>
        ))}
      </div>
      <p className="text-xs text-muted-foreground">
        공통은 모든 답변에, SOL · FIN · LAW는 그 전문가를 부를 때만 쓰입니다.
      </p>
      {marks.length === 0 && (
        <p role="alert" className="text-destructive">
          하나 이상 골라 주세요.
        </p>
      )}
    </fieldset>
  );
}

export function GradeField({
  names,
  value,
  busy,
  unavailable,
  onChange,
  children,
}: {
  names: Record<Grade, string>;
  value: Grade | null;
  busy: boolean;
  unavailable: (grade: Grade) => boolean;
  onChange: (grade: Grade) => void;
  children?: ReactNode;
}) {
  const name = useId();
  return (
    <fieldset className="flex flex-col gap-1 text-sm" disabled={busy}>
      <legend>보안 등급</legend>
      <div className="flex flex-wrap gap-4 py-1">
        {GRADES.map((grade) => (
          <label key={grade} className="flex items-center gap-1.5">
            <input
              type="radio"
              name={name}
              checked={value === grade}
              disabled={unavailable(grade)}
              onChange={() => onChange(grade)}
            />
            {names[grade]}
          </label>
        ))}
      </div>
      {children}
    </fieldset>
  );
}

/** 등급 고르기 아래의 안내. */
export const Note = ({ children }: { children: ReactNode }) => (
  <p className="text-xs text-muted-foreground">{children}</p>
);

export function RegisterDialog({
  nodes,
  node,
  maxBytes,
  gradeNames,
  onRegister,
  ...dialog
}: DialogProps & {
  nodes: readonly KnowledgeNode[];
  node: KnowledgeNode;
  maxBytes: number;
  gradeNames: Record<Grade, string>;
  onRegister: (
    chosen: ChosenFile,
    title: string,
    agents: KnowledgeMark[],
    grade: Grade,
  ) => void;
}) {
  const [chosen, setChosen] = useState<ChosenFile | null>(null);
  const [title, setTitle] = useState('');
  const [marks, setMarks] = useState<KnowledgeMark[]>(['common']);
  // 기본값을 두면 확인하지 않고 넘어간다.
  const [grade, setGrade] = useState<Grade | null>(null);
  const place: [string, string][] = [
    ['회사', dialog.tenantName],
    ['조직', nodePath(nodes, node.id)],
  ];
  const common = useCommonCheck(
    '서류철',
    [...place, ['문서', title.trim()]],
    '등록',
  );
  const problem = titleProblem(title);
  const titleId = useId();

  function choose(next: ChosenFile | null) {
    // 직접 적은 제목은 파일을 바꾸거나 빼도 그대로 둔다.
    if (title === '' || (chosen && title === titleOf(chosen.file)))
      setTitle(next ? titleOf(next.file) : '');
    setChosen(next);
  }

  return (
    <ActionDialog
      {...dialog}
      title="서류철 등록"
      target={place}
      submitLabel="등록"
      disabled={
        chosen === null ||
        fileProblem(chosen.file, maxBytes) !== null ||
        problem !== null ||
        marks.length === 0 ||
        grade === null
      }
      onSubmit={() => {
        if (chosen && grade)
          common.ask(node.common, () =>
            onRegister(chosen, title.trim(), marks, grade),
          );
      }}
    >
      <FileField
        chosen={chosen}
        maxBytes={maxBytes}
        busy={dialog.busy}
        onChoose={choose}
      />
      <div className="flex flex-col gap-1 text-sm">
        <label htmlFor={titleId}>제목</label>
        <Input
          id={titleId}
          value={title}
          disabled={dialog.busy}
          onChange={(event) => setTitle(event.target.value)}
        />
        {chosen && problem && (
          <p role="alert" className="text-destructive">
            {problem}
          </p>
        )}
      </div>
      <MarksField marks={marks} busy={dialog.busy} onChange={setMarks} />
      <GradeField
        names={gradeNames}
        value={grade}
        busy={dialog.busy}
        unavailable={(each) => node.common && each === 'SECRET'}
        onChange={setGrade}
      >
        {grade === null && <Note>등급을 골라야 등록할 수 있습니다.</Note>}
        {node.common && (
          <Note>
            모든 협업방에서 쓰이는 조직에는 {gradeNames.SECRET} 문서를 둘 수
            없습니다.
          </Note>
        )}
      </GradeField>
      {common.dialog}
    </ActionDialog>
  );
}

export function ReplaceDialog({
  document,
  maxBytes,
  onReplace,
  ...dialog
}: DialogProps & {
  document: KnowledgeDocument;
  maxBytes: number;
  onReplace: (chosen: ChosenFile) => void;
}) {
  const [chosen, setChosen] = useState<ChosenFile | null>(null);
  return (
    <ActionDialog
      {...dialog}
      title="새 버전 올리기"
      target={[
        ['회사', dialog.tenantName],
        ['문서', document.title],
      ]}
      submitLabel="올리기"
      disabled={chosen === null || fileProblem(chosen.file, maxBytes) !== null}
      onSubmit={() => {
        if (chosen) onReplace(chosen);
      }}
    >
      <FileField
        chosen={chosen}
        maxBytes={maxBytes}
        busy={dialog.busy}
        onChoose={setChosen}
      />
      <p className="text-sm text-muted-foreground">
        새 버전의 처리가 끝날 때까지 지금 버전을 계속 씁니다. 제목과 전문가
        표시, 고른 등급은 그대로입니다.
      </p>
      {document.grading.judged !== null && (
        <p className="text-sm text-muted-foreground">
          처리가 끝나면 AI가 새 버전의 등급을 다시 판정합니다. 그동안 잠시
          검색되지 않고, 판정이 고른 등급보다 높으면 등급이 올라갑니다.
        </p>
      )}
    </ActionDialog>
  );
}

export const sameMarks = (
  one: readonly KnowledgeMark[],
  other: readonly KnowledgeMark[],
) => one.length === other.length && one.every((mark) => other.includes(mark));

/** 기억을 공통으로 넓힐 때의 안내. */
export const CommonNote = ({ marks }: { marks: readonly KnowledgeMark[] }) =>
  marks.includes('common') && (
    <p className="text-sm">
      공통으로 하면 모든 전문가가 이 기억으로 판단하고 계산해요.
    </p>
  );

/** 함께 쓰기 요청의 전문가를 바꿀 때의 안내(이슈 #617). */
export const ShareNote = () => (
  <p className="text-sm text-muted-foreground">
    지금 이 기억을 쓰는 전문가는 그대로 함께 씁니다.
  </p>
);

/** 기억이면 commonAlone이고 지금 전문가를 함께 보인다. share면 item.agents는 더할 전문가다. */
export function MarksDialog({
  item,
  commonAlone,
  share,
  onChange,
  ...dialog
}: DialogProps & {
  item: AttachedItem;
  commonAlone?: boolean;
  share?: boolean;
  onChange: (agents: KnowledgeMark[]) => void;
}) {
  const [marks, setMarks] = useState<KnowledgeMark[]>(item.agents);
  const same = sameMarks(marks, item.agents);
  const target: [string, string][] = [
    ['회사', dialog.tenantName],
    titleRow(item),
  ];
  // 거절된 뒤 다시 누르면 다른 사람이 바꾼 것을 덮으므로, 새로 읽은 값을 창 안에서 보인다.
  if (commonAlone)
    target.push([
      share ? '더할 전문가' : '지금 전문가',
      markLabels(item.agents),
    ]);
  return (
    <ActionDialog
      {...dialog}
      title="전문가 표시 바꾸기"
      target={target}
      submitLabel="바꾸기"
      disabled={marks.length === 0 || same}
      onSubmit={() => onChange(marks)}
    >
      <MarksField
        marks={marks}
        busy={dialog.busy}
        commonAlone={commonAlone}
        onChange={setMarks}
      />
      {commonAlone && !same && <CommonNote marks={marks} />}
      {share && <ShareNote />}
    </ActionDialog>
  );
}

export function GradeDialog({
  nodes,
  item,
  grading,
  judgment,
  gradeNames,
  onChange,
  ...dialog
}: DialogProps & {
  nodes: readonly KnowledgeNode[];
  item: AttachedItem;
  /** 창을 연 순간의 등급. */
  grading: KnowledgeGrading;
  /** 지금 버전의 AI 판정 한 줄. 없으면 null이다. */
  judgment: string | null;
  gradeNames: Record<Grade, string>;
  /** 어느 버전을 보고 골랐는지는 부르는 쪽이 더한다. */
  onChange: (change: Omit<KnowledgeGradeChange, 'versionId'>) => void;
}) {
  const [grade, setGrade] = useState<Grade | null>(null);
  const [reason, setReason] = useState('');
  const reasonId = useId();
  const lowering = grade !== null && isLowering(grading, grade);
  const common = nodes.find(({ id }) => id === item.nodeId)?.common;
  const target: [string, string][] = [
    ['회사', dialog.tenantName],
    titleRow(item),
  ];
  // 고르기 전에는 AI가 판정했어도 지금 등급이 없다.
  if (grading.picked)
    target.push(
      ['지금 등급', gradeLabel(grading.grade, gradeNames)],
      ['고른 등급', gradeNames[grading.picked]],
    );
  else target.push(['고른 등급', '아직 고르지 않음']);
  return (
    <ActionDialog
      {...dialog}
      title="보안 등급 바꾸기"
      target={target}
      submitLabel="바꾸기"
      disabled={grade === null || (lowering && reason.trim() === '')}
      onSubmit={() => {
        if (grade)
          onChange({
            grade,
            expected: grading.grade,
            expectedPicked: grading.picked,
            expectedJudged: grading.judged,
            reason: reason.trim() || null,
          });
      }}
    >
      {judgment && <p className="break-words text-sm">{judgment}</p>}
      <GradeField
        names={gradeNames}
        value={grade}
        busy={dialog.busy}
        unavailable={(each) => isUnchanged(grading, each)}
        onChange={setGrade}
      >
        {grade !== null && grade === grading.grade && (
          <Note>AI 판정을 받아들입니다. 지금 등급은 그대로입니다.</Note>
        )}
        {lowering && grading.judged !== null && (
          <Note>
            {grading.judged === 'PENDING'
              ? 'AI가 아직 판정하지 않았습니다. 고른 등급보다 높게 판정하면 등급이 다시 올라갑니다.'
              : 'AI가 새 버전을 더 높게 판정하면 등급이 다시 올라갑니다.'}
          </Note>
        )}
        {common && grade === 'SECRET' && (
          <Note>
            {item.noun === '서류철'
              ? '검색에서 빠집니다.'
              : '답변에 쓰이지 않습니다.'}{' '}
            다른 조직으로 옮기면 다시 쓰입니다.
          </Note>
        )}
      </GradeField>
      <div className="flex flex-col gap-1 text-sm">
        <label htmlFor={reasonId}>이유{lowering ? '(필수)' : '(선택)'}</label>
        <Textarea
          id={reasonId}
          value={reason}
          maxLength={500}
          required={lowering}
          disabled={dialog.busy}
          onChange={(event) => setReason(event.target.value)}
        />
        <Note>이유는 변경 기록에 남고 지울 수 없습니다.</Note>
      </div>
    </ActionDialog>
  );
}

export function MoveDialog({
  nodes,
  item,
  onMove,
  ...dialog
}: DialogProps & {
  nodes: readonly KnowledgeNode[];
  item: AttachedItem;
  onMove: (nodeId: string) => void;
}) {
  const [picked, setPicked] = useState<string | null>(null);
  const node = nodes.find(({ id }) => id === picked);
  const target: [string, string][] = [
    ['회사', dialog.tenantName],
    titleRow(item),
    ['지금 조직', item.place ?? nodePath(nodes, item.nodeId)],
    ...(node
      ? [['옮길 조직', nodePath(nodes, node.id)] as [string, string]]
      : []),
  ];
  const common = useCommonCheck(item.noun, target, '옮기기');
  const refused = node?.common && item.secret;
  return (
    <ActionDialog
      {...dialog}
      title="다른 조직으로 옮기기"
      target={target}
      submitLabel="옮기기"
      disabled={!node || refused}
      onSubmit={() => {
        if (node) common.ask(node.common, () => onMove(node.id));
      }}
    >
      <div className="max-h-64 overflow-y-auto rounded-lg border p-2">
        <NodeTree
          noun={item.noun}
          label="옮길 조직"
          nodes={nodes}
          selected={picked}
          disabled={item.nodeId}
          onSelect={(id) => {
            if (!dialog.busy) setPicked(id);
          }}
        />
      </div>
      {refused && (
        <p role="alert" className="text-sm text-destructive">
          {friendlyMessageForCode(
            item.noun === '서류철'
              ? 'KNOWLEDGE_SECRET_IN_COMMON'
              : 'SKILL_SECRET_IN_COMMON',
          )}
        </p>
      )}
      {common.dialog}
    </ActionDialog>
  );
}

export function DeleteDialog({
  nodes,
  item,
  onDelete,
  ...dialog
}: DialogProps & {
  nodes: readonly KnowledgeNode[];
  item: AttachedItem;
  onDelete: () => void;
}) {
  return (
    <ActionDialog
      {...dialog}
      title={`${item.noun}을 삭제할까요?`}
      target={[
        ['회사', dialog.tenantName],
        ['조직', nodePath(nodes, item.nodeId)],
        titleRow(item),
      ]}
      submitLabel="삭제"
      destructive
      onSubmit={onDelete}
    >
      <p className="text-sm">
        {item.noun === '서류철'
          ? '모든 버전의 원본 파일도 지워지며 되돌릴 수 없습니다.'
          : '다음 답변부터 쓰이지 않으며 되돌릴 수 없습니다. 잠시 멈추려면 사용 안 함으로 바꾸세요.'}
      </p>
    </ActionDialog>
  );
}
