'use client';

/********************************************************
 파일명 : knowledge-documents.tsx (components/permissions)
 설 명 : 전문가 지식 관리 화면의 [서류철] 탭(이슈 #538). 고른 회사의 조직 트리에서 조직을 고르면 거기 바로 붙은 서류철의 상태를 보고,
 등록·교체·이동·삭제하고 보안 등급(이슈 #545)을 고른다. 회사 전체에서 확인할 문서는 탭 위에 모은다. 처리나 등급 판정을 기다리는
 문서가 있는 동안만 방 문서 화면과 같은 간격으로 다시 읽는다.
 *********************************************************/

import { useCallback, useEffect, useRef, useState } from 'react';

import { GradeTag } from '@/components/grade-chip';
import { Button } from '@/components/ui/button';
import type { AgentTenant } from '@/lib/api/agents';
import {
  type KnowledgeAttention,
  type KnowledgeDocument,
  type KnowledgeGradeChange,
  type KnowledgeMark,
  type KnowledgeNode,
  type KnowledgeNodes,
  type KnowledgeVersion,
  changeKnowledgeAgents,
  changeKnowledgeGrade,
  deleteKnowledgeDocument,
  listKnowledgeDocuments,
  listKnowledgeHistory,
  listKnowledgeVersions,
  moveKnowledgeDocument,
  registerKnowledgeDocument,
  replaceKnowledgeDocument,
  reprocessKnowledgeVersion,
} from '@/lib/api/knowledge';
import { RbacApiError } from '@/lib/api/rbac-management';
import type { Grade } from '@/lib/api/thread-documents';
import {
  blockedReason,
  categoryLabel,
  changedAt,
  describeJudgment,
  describeStatus,
  failureReason,
  isProcessing,
  knownGrade,
  markLabel,
  markLabels,
  recommendedMark,
  timeOf,
  tooLargeMessage,
} from '@/lib/knowledge/documents';
import { cn } from '@/lib/utils';
import {
  DeleteDialog,
  GradeDialog,
  MarksDialog,
  MoveDialog,
  RegisterDialog,
  ReplaceDialog,
} from './knowledge-document-dialogs';
import { KnowledgeHistory, personOf } from './knowledge-history';
import { NodeScreen, NodeSection } from './knowledge-node-screen';
import { nodePath } from './knowledge-node-tree';
import { messageOf } from './management-controls';
import { useKnowledgeList } from './use-knowledge-list';
import { useResend } from './use-resend';

const POLL_MS = 10_000;
/**
 * 카테고리는 처리가 끝난 뒤에 붙는다. 처리 중인 것이 없어져도 이만큼 더 읽어 추천이 보이게 한다. 태깅을 끈 배포에서는 끝내 붙지
 * 않으므로 횟수로 멈춘다.
 */
const CATEGORY_READS = 6;

export function KnowledgeDocuments({ tenant }: { tenant: AgentTenant }) {
  /** 확인할 것에서 눌러 온 문서. visit은 누를 때마다 달라, 이미 보던 조직이어도 목록을 새로 읽는다. */
  const [target, setTarget] = useState({ visit: 0, documentId: '' });
  return (
    <NodeScreen
      tenant={tenant}
      noun="서류철"
      intro="사내 규정이나 기준처럼 AI가 답변의 근거로 쓸 문서를 조직에 붙입니다. 붙인 조직과 그 하위 조직의 협업방에서 쓰입니다."
      above={(tree, select) => (
        <AttentionList
          tree={tree}
          onOpen={({ documentId, nodeId }) => {
            select(nodeId);
            setTarget(({ visit }) => ({ visit: visit + 1, documentId }));
          }}
        />
      )}
      onPick={() => setTarget(({ visit }) => ({ visit, documentId: '' }))}
    >
      {(node, tree, reloadTree) => (
        <NodeDocuments
          key={`${node.id}:${target.visit}`}
          tenant={tenant}
          tree={tree}
          node={node}
          targetId={target.documentId}
          reloadTree={reloadTree}
        />
      )}
    </NodeScreen>
  );
}

const attentionReason = (
  kind: KnowledgeAttention['kind'],
  names: Record<Grade, string>,
) =>
  ({
    NOT_PICKED: '등급을 골라 주세요',
    SECRET_IN_COMMON: `${names.SECRET} 문서라 이 조직에서 검색되지 않습니다`,
    RAISED: 'AI가 고른 등급보다 높게 판정했습니다',
  })[kind];

/** 확인할 것. 받아들이거나 낮추거나 옮기면 서버의 목록에서 빠지므로 읽음 표시가 없다. */
function AttentionList({
  tree,
  onOpen,
}: {
  tree: KnowledgeNodes;
  onOpen: (item: KnowledgeAttention) => void;
}) {
  const [open, setOpen] = useState(false);
  if (tree.attention.length === 0) return null;
  return (
    <div className="rounded-lg border p-2 text-sm">
      <Button
        size="sm"
        variant="ghost"
        aria-expanded={open}
        onClick={() => setOpen((value) => !value)}
      >
        확인할 것 {tree.attention.length}건
      </Button>
      {open && (
        <ul aria-label="확인할 것" className="max-h-64 overflow-y-auto">
          {tree.attention.map((item) => (
            <li key={item.documentId}>
              <button
                type="button"
                onClick={() => onOpen(item)}
                className="w-full break-words rounded-md px-3 py-1.5 text-left hover:bg-muted focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
              >
                <span className="font-medium">{item.title}</span>{' '}
                <span className="text-xs text-muted-foreground">
                  {nodePath(tree.nodes, item.nodeId)} ·{' '}
                  {attentionReason(item.kind, tree.gradeNames)}
                </span>
              </button>
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}

type ItemDialog = 'replace' | 'agents' | 'grade' | 'move' | 'delete';
type OpenDialog =
  | { kind: 'register' }
  | {
      kind: ItemDialog;
      /** 창을 연 순간의 문서. 다시 읽기가 목록을 바꿔도 그대로 둔다. */
      document: KnowledgeDocument;
    };

/** 조직 하나의 목록. 조직마다 key가 달라, 늦게 온 응답이 다른 조직의 목록으로 보이지 않는다. */
function NodeDocuments({
  tenant,
  tree,
  node,
  targetId,
  reloadTree,
}: {
  tenant: AgentTenant;
  tree: KnowledgeNodes;
  node: KnowledgeNode;
  /** 처음 읽은 목록에서 초점을 둘 문서. 없으면 빈 글자다. */
  targetId: string;
  reloadTree: () => Promise<void>;
}) {
  // 처리가 막 끝난 뒤에 화면을 열어도 카테고리를 기다린다.
  const [categoryReads, setCategoryReads] = useState(CATEGORY_READS);
  const [dialog, setDialog] = useState<OpenDialog | null>(null);
  const send = useResend();
  /** 지난번에 읽은 등급. 달라졌으면 "확인할 것"도 다시 읽는다. 처음 읽은 목록은 언제나 다르다고 본다(트리는 그보다 먼저 읽었다). null이면 바꾼 뒤라 트리를 따로 읽는다. */
  const graded = useRef<string | null>('');
  const {
    list: documents,
    listError,
    busy,
    failure,
    notice,
    idle,
    refresh,
    refreshAll,
    clear,
    notify,
    change: apply,
    section,
    returnTo,
  } = useKnowledgeList({
    read: useCallback(
      () => listKnowledgeDocuments(tenant.key, node.id),
      [tenant.key, node.id],
    ),
    unread: '서류철 목록을 불러오지 못했어요.',
    refusal: (reason) => changeFailure(reason, tree.maxFileBytes),
    onRead: useCallback(
      (result: KnowledgeDocument[]) => {
        const grades = JSON.stringify(
          result.map(({ id, grading: { grade, picked, blocked } }) => [
            id,
            grade,
            picked,
            blocked,
          ]),
        );
        if (graded.current !== null && graded.current !== grades)
          void reloadTree();
        graded.current = grades;
        setCategoryReads((left) => {
          if (result.some(isProcessing)) return CATEGORY_READS;
          const waiting = result.some(
            ({ current, category }) => current !== null && category === null,
          );
          return waiting ? Math.max(0, left - 1) : 0;
        });
      },
      [reloadTree],
    ),
    onChanged: () => setDialog(null),
    reloadTree,
  });
  const change: typeof apply = (...args) => {
    // 바꾼 뒤에는 조직도 함께 읽으므로 목록이 또 읽지 않게 한다.
    graded.current = null;
    return apply(...args);
  };

  const loaded = documents !== null;
  // biome-ignore lint/correctness/useExhaustiveDependencies: 처음 읽었을 때 한 번만 옮긴다.
  useEffect(() => {
    if (!loaded || targetId === '') return;
    const title = document.getElementById(`knowledge-document-${targetId}`);
    if (title) {
      title.focus();
      return;
    }
    notify('그 문서는 그사이 옮겨졌거나 삭제됐어요.');
    void reloadTree();
  }, [loaded, targetId]);

  const polling =
    documents !== null &&
    (documents.some(isProcessing) ||
      documents.some(isJudging) ||
      categoryReads > 0);
  useEffect(() => {
    if (!polling) return;
    const poll = () => {
      if (document.visibilityState === 'hidden') return;
      if (idle()) void refresh();
    };
    const timer = setInterval(poll, POLL_MS);
    document.addEventListener('visibilitychange', poll);
    return () => {
      clearInterval(timer);
      document.removeEventListener('visibilitychange', poll);
    };
  }, [polling, idle, refresh]);

  function open(next: OpenDialog) {
    clear();
    setDialog(next);
  }
  // 전문가 표시와 조직은 바꿀 때마다 updatedAt이 달라진다. 넣어 두면 보고 고친 상태가 같을 때만 재전송이 된다(use-resend.ts).
  const changeAgents = (target: KnowledgeDocument, agents: KnowledgeMark[]) =>
    void change(
      target.title,
      async () => {
        const saved = await send(
          `agents:${target.id}:${target.updatedAt}:${agents.join()}`,
          (requestId) =>
            changeKnowledgeAgents(tenant.key, target.id, requestId, agents),
        );
        assertApplied(
          [...saved.agents].sort().join() === [...agents].sort().join(),
        );
      },
      `"${target.title}"의 전문가 표시를 바꿨어요.`,
    );

  const changeGrade = (
    target: KnowledgeDocument,
    { grade, ...seen }: KnowledgeGradeChange,
  ) =>
    void change(
      target.title,
      async () => {
        const saved = await send(
          JSON.stringify(['grade', target.id, target.updatedAt, grade, seen]),
          (requestId) =>
            changeKnowledgeGrade(tenant.key, target.id, requestId, {
              grade,
              ...seen,
            }),
        );
        assertApplied(saved.grading.picked === grade);
      },
      `"${target.title}"의 등급을 바꿨어요.`,
    );

  const common = {
    tenantName: tenant.name,
    busy,
    failure,
    onClose: () => {
      setDialog(null);
      clear();
    },
    returnTo,
  };
  return (
    <NodeSection
      noun="서류철"
      node={node}
      nodes={tree.nodes}
      action={
        <Button
          size="sm"
          disabled={busy}
          onClick={() => open({ kind: 'register' })}
        >
          서류철 등록
        </Button>
      }
      busy={busy}
      onRefresh={refreshAll}
      listError={listError}
      failure={dialog === null ? failure : ''}
      notice={notice}
      size={documents?.length}
      ref={section}
    >
      <ul className="flex flex-col gap-3">
        {documents?.map((item) => (
          <DocumentItem
            key={item.id}
            tenantKey={tenant.key}
            nodes={tree.nodes}
            gradeNames={tree.gradeNames}
            item={item}
            busy={busy}
            onOpen={(kind) => open({ kind, document: item })}
            onApply={(mark) => changeAgents(item, [mark])}
            onRetry={(version) =>
              void change(
                item.title,
                () =>
                  reprocessKnowledgeVersion(tenant.key, item.id, version.id),
                `"${item.title}"을(를) 다시 처리합니다.`,
              )
            }
          />
        ))}
      </ul>
      {dialog?.kind === 'register' && (
        <RegisterDialog
          {...common}
          nodes={tree.nodes}
          node={node}
          maxBytes={tree.maxFileBytes}
          gradeNames={tree.gradeNames}
          onRegister={(chosen, title, agents, grade) =>
            void change(
              title,
              () =>
                send(
                  JSON.stringify(['register', chosen.id, title, agents, grade]),
                  (requestId) =>
                    registerKnowledgeDocument(
                      tenant.key,
                      { requestId, nodeId: node.id, title, agents, grade },
                      chosen.file,
                    ),
                ),
              `"${title}"을(를) 등록했어요. 처리가 끝나고 등급이 정해지면 답변에 쓰입니다.`,
            )
          }
        />
      )}
      {dialog?.kind === 'replace' && (
        <ReplaceDialog
          {...common}
          document={dialog.document}
          maxBytes={tree.maxFileBytes}
          onReplace={(chosen) =>
            void change(
              dialog.document.title,
              () =>
                send(
                  `replace:${dialog.document.id}:${chosen.id}`,
                  (requestId) =>
                    replaceKnowledgeDocument(
                      tenant.key,
                      dialog.document.id,
                      requestId,
                      chosen.file,
                    ),
                ),
              `"${dialog.document.title}"의 새 버전을 올렸어요.`,
              true,
            )
          }
        />
      )}
      {dialog?.kind === 'agents' && (
        <MarksDialog
          {...common}
          item={{ noun: '서류철', ...dialog.document }}
          onChange={(agents) => changeAgents(dialog.document, agents)}
        />
      )}
      {dialog?.kind === 'grade' && (
        <GradeDialog
          {...common}
          nodes={tree.nodes}
          document={dialog.document}
          gradeNames={tree.gradeNames}
          onChange={(change) => changeGrade(dialog.document, change)}
        />
      )}
      {dialog?.kind === 'move' && (
        <MoveDialog
          {...common}
          nodes={tree.nodes}
          item={{
            noun: '서류철',
            secret: knownGrade(dialog.document.grading) === 'SECRET',
            ...dialog.document,
          }}
          onMove={(nodeId) =>
            void change(
              dialog.document.title,
              async () => {
                const saved = await send(
                  `move:${dialog.document.id}:${dialog.document.updatedAt}:${nodeId}`,
                  (requestId) =>
                    moveKnowledgeDocument(
                      tenant.key,
                      dialog.document.id,
                      requestId,
                      nodeId,
                    ),
                );
                assertApplied(saved.nodeId === nodeId);
              },
              `"${dialog.document.title}"을(를) ${nodePath(tree.nodes, nodeId)}(으)로 옮겼어요.`,
              true,
            )
          }
        />
      )}
      {dialog?.kind === 'delete' && (
        <DeleteDialog
          {...common}
          nodes={tree.nodes}
          item={{ noun: '서류철', ...dialog.document }}
          onDelete={() =>
            void change(
              dialog.document.title,
              () =>
                send(`delete:${dialog.document.id}`, (requestId) =>
                  deleteKnowledgeDocument(
                    tenant.key,
                    dialog.document.id,
                    requestId,
                  ),
                ),
              `"${dialog.document.title}"을(를) 삭제했어요.`,
              true,
            )
          }
        />
      )}
    </NodeSection>
  );
}

/**
 * 같은 요청을 다시 보내면 서버는 저장하지 않고 문서의 지금 상태로 답한다. 그사이 다른 관리자가 또 바꿨으면 보낸 값과 다르므로,
 * 저장했다고 알리지 않고 상태가 바뀌었다고 알린다.
 */
function assertApplied(applied: boolean) {
  if (!applied) throw new RbacApiError(409, '', 'DOCUMENT_STATE_CONFLICT');
}

/** 공용 문구 가운데 이 화면에 맞지 않는 둘을 바꾼다 — 방을 말하는 상태 충돌과, 상한이 숫자로 박힌 크기 초과. */
function changeFailure(reason: unknown, maxBytes: number): string {
  if (reason instanceof RbacApiError) {
    if (reason.code === 'DOCUMENT_STATE_CONFLICT')
      return '문서 상태가 방금 바뀌었어요. 창을 닫고 목록을 확인한 뒤 다시 시도해 주세요.';
    if (reason.code === 'FILE_TOO_LARGE') return tooLargeMessage(maxBytes);
  }
  return messageOf(
    reason,
    '저장됐는지 확인하지 못했어요. 연결을 확인하고 다시 시도해 주세요.',
  );
}

const TONES = {
  using:
    'bg-emerald-100 text-emerald-800 dark:bg-emerald-900/40 dark:text-emerald-300',
  working:
    'bg-amber-100 text-amber-800 dark:bg-amber-900/40 dark:text-amber-300',
  failed: 'bg-destructive/10 text-destructive',
};

function DocumentItem({
  tenantKey,
  nodes,
  gradeNames,
  item,
  busy,
  onOpen,
  onApply,
  onRetry,
}: {
  tenantKey: string;
  nodes: readonly KnowledgeNode[];
  gradeNames: Record<Grade, string>;
  item: KnowledgeDocument;
  busy: boolean;
  onOpen: (kind: ItemDialog) => void;
  onApply: (mark: KnowledgeMark) => void;
  onRetry: (version: KnowledgeVersion) => void;
}) {
  const [open, setOpen] = useState(false);
  const status = describeStatus(item);
  const processing = isProcessing(item);
  const recommended = recommendedMark(item);
  const { grade, picked } = item.grading;
  const judgment = describeJudgment(item, gradeNames);
  const blocked = blockedReason(item, gradeNames);
  const titleId = `knowledge-document-${item.id}`;
  const action = {
    size: 'sm',
    variant: 'outline',
    'aria-describedby': titleId,
  } as const;
  return (
    <li className="flex flex-col gap-2 rounded-lg border p-3 text-sm">
      <p
        id={titleId}
        tabIndex={-1}
        className="break-words font-medium focus:outline-none focus:ring-2 focus:ring-ring"
      >
        {item.title}
      </p>
      <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs">
        <span
          aria-live="polite"
          className={cn(
            'rounded-full px-2 py-0.5 font-medium',
            TONES[status.tone],
          )}
        >
          {status.label}
        </span>
        {picked && <GradeTag grade={grade} />}
        {picked && picked !== grade && (
          <span>고른 등급: {gradeNames[picked]}</span>
        )}
        <span>전문가: {markLabels(item.agents)}</span>
        {item.category !== null && (
          <span>카테고리: {categoryLabel(item.category)}</span>
        )}
        <span className="text-muted-foreground">{timeOf(changedAt(item))}</span>
      </div>
      {blocked && <p>{blocked}</p>}
      {judgment && (
        <p className="break-words text-xs text-muted-foreground">{judgment}</p>
      )}
      {recommended && (
        <div className="flex items-center gap-2">
          추천: {markLabel(recommended)}
          <Button
            {...action}
            className="h-7"
            disabled={busy}
            onClick={() => onApply(recommended)}
          >
            적용
          </Button>
        </div>
      )}
      {status.failures.map(({ version, reason, keeps }) => (
        <div key={version.id} className="flex flex-wrap items-center gap-2">
          <p className="min-w-0 flex-1 text-destructive">
            {reason}
            {keeps && ` ${keeps}`}
          </p>
          <Button
            {...action}
            disabled={busy || processing}
            onClick={() => onRetry(version)}
          >
            다시 시도
          </Button>
        </div>
      ))}
      <div className="flex flex-wrap gap-2">
        <Button
          {...action}
          disabled={busy || processing}
          title={
            processing ? '처리가 끝난 뒤 새 버전을 올릴 수 있어요.' : undefined
          }
          onClick={() => onOpen('replace')}
        >
          새 버전
        </Button>
        <Button {...action} disabled={busy} onClick={() => onOpen('agents')}>
          전문가 표시
        </Button>
        <Button {...action} disabled={busy} onClick={() => onOpen('grade')}>
          보안 등급
        </Button>
        <Button {...action} disabled={busy} onClick={() => onOpen('move')}>
          옮기기
        </Button>
        <Button {...action} disabled={busy} onClick={() => onOpen('delete')}>
          삭제
        </Button>
        <Button
          {...action}
          variant="ghost"
          aria-expanded={open}
          onClick={() => setOpen((value) => !value)}
        >
          {open ? '버전과 이력 닫기' : '버전과 이력'}
        </Button>
      </div>
      {open && (
        <KnowledgeHistory
          load={() =>
            Promise.all([
              listKnowledgeVersions(tenantKey, item.id),
              listKnowledgeHistory(tenantKey, item.id),
            ])
          }
          revision={[
            item.updatedAt,
            item.latest.id,
            item.latest.status,
            item.current?.status,
            item.grading.grade,
            item.grading.picked,
          ].join()}
          nodes={nodes}
        >
          {(versions) =>
            versions.map((version) => (
              <li key={version.id} className="break-words">
                v{version.seq} · {version.fileName} ·{' '}
                {personOf(version.userName)} · {timeOf(version.createdAt)} ·{' '}
                {versionStatus(version, item)}
              </li>
            ))
          }
        </KnowledgeHistory>
      )}
    </li>
  );
}

/** 지금 버전의 AI 판정을 기다리는가. 실패했어도 정해진 간격으로 다시 하므로 계속 기다린다. */
const isJudging = ({ current, grading }: KnowledgeDocument) =>
  current !== null && grading.judged === 'PENDING';

function versionStatus(
  { id, status, error }: KnowledgeVersion,
  item: KnowledgeDocument,
): string {
  const current = id === item.current?.id;
  if (status === 'PROCESSING') return current ? '다시 처리 중' : '처리 중';
  if (status === 'FAILED') return `처리 실패: ${failureReason(error)}`;
  if (status === 'CANCELLED') return '취소됨';
  if (!current) return '이전 버전';
  return item.grading.blocked === null ? '사용 중' : '지금 버전';
}
