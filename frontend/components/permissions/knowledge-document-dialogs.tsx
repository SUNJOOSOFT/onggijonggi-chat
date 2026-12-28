'use client';

/********************************************************
 파일명 : knowledge-document-dialogs.tsx (components/permissions)
 설 명 : 서류철을 바꾸는 창(이슈 #538) — 등록, 새 버전, 전문가 표시, 옮기기, 삭제. 뒤의 셋은 스킬(이슈 #540)도 쓴다. 실패하면 창과 입력을 그대로 두어 다시 보낼 수 있다.
 잘못 고른 것을 알아차리게 회사·조직과 바꿀 것의 이름을 늘 보이고, 모든 협업방에서 쓰이는 조직에 두려 하면 한 번 더 묻는다.
 *********************************************************/

import { type ReactNode, useId, useState } from 'react';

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
import type {
  KnowledgeDocument,
  KnowledgeMark,
  KnowledgeNode,
} from '@/lib/api/knowledge';
import {
  ACCEPTED_FILES,
  MARKS,
  fileProblem,
  markLabel,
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
  agents: KnowledgeMark[];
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
  onChange,
}: {
  marks: readonly KnowledgeMark[];
  busy: boolean;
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
                      : marks.includes(value),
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

export function RegisterDialog({
  nodes,
  node,
  maxBytes,
  onRegister,
  ...dialog
}: DialogProps & {
  nodes: readonly KnowledgeNode[];
  node: KnowledgeNode;
  maxBytes: number;
  onRegister: (
    chosen: ChosenFile,
    title: string,
    agents: KnowledgeMark[],
  ) => void;
}) {
  const [chosen, setChosen] = useState<ChosenFile | null>(null);
  const [title, setTitle] = useState('');
  const [marks, setMarks] = useState<KnowledgeMark[]>(['common']);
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
        marks.length === 0
      }
      onSubmit={() => {
        if (chosen)
          common.ask(node.common, () =>
            onRegister(chosen, title.trim(), marks),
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
        표시는 그대로입니다.
      </p>
    </ActionDialog>
  );
}

export function MarksDialog({
  item,
  onChange,
  ...dialog
}: DialogProps & {
  item: AttachedItem;
  onChange: (agents: KnowledgeMark[]) => void;
}) {
  const [marks, setMarks] = useState<KnowledgeMark[]>(item.agents);
  const same =
    marks.length === item.agents.length &&
    marks.every((mark) => item.agents.includes(mark));
  return (
    <ActionDialog
      {...dialog}
      title="전문가 표시 바꾸기"
      target={[['회사', dialog.tenantName], titleRow(item)]}
      submitLabel="바꾸기"
      disabled={marks.length === 0 || same}
      onSubmit={() => onChange(marks)}
    >
      <MarksField marks={marks} busy={dialog.busy} onChange={setMarks} />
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
    ['지금 조직', nodePath(nodes, item.nodeId)],
    ...(node
      ? [['옮길 조직', nodePath(nodes, node.id)] as [string, string]]
      : []),
  ];
  const common = useCommonCheck(item.noun, target, '옮기기');
  return (
    <ActionDialog
      {...dialog}
      title="다른 조직으로 옮기기"
      target={target}
      submitLabel="옮기기"
      disabled={!node}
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
