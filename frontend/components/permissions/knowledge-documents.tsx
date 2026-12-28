'use client';

/********************************************************
 파일명 : knowledge-documents.tsx (components/permissions)
 설 명 : 전문가 지식 관리 화면의 [서류철] 탭(이슈 #538). 고른 회사의 조직 트리에서 조직을 고르면 거기 바로 붙은 서류철의 상태를 보고,
 등록·교체·이동·삭제한다. 처리 중인 문서가 있는 동안만 방 문서 화면과 같은 간격으로 다시 읽는다.
 *********************************************************/

import { useCallback, useEffect, useRef, useState } from 'react';
import { toast } from 'sonner';

import { Button } from '@/components/ui/button';
import type { AgentTenant } from '@/lib/api/agents';
import {
  type KnowledgeDocument,
  type KnowledgeEvent,
  type KnowledgeMark,
  type KnowledgeNode,
  type KnowledgeNodes,
  type KnowledgeVersion,
  changeKnowledgeAgents,
  deleteKnowledgeDocument,
  fetchKnowledgeNodes,
  listKnowledgeDocuments,
  listKnowledgeHistory,
  listKnowledgeVersions,
  moveKnowledgeDocument,
  registerKnowledgeDocument,
  replaceKnowledgeDocument,
  reprocessKnowledgeVersion,
} from '@/lib/api/knowledge';
import { RbacApiError } from '@/lib/api/rbac-management';
import {
  categoryLabel,
  changedAt,
  describeStatus,
  failureReason,
  isProcessing,
  markLabel,
  markLabels,
  recommendedMark,
  tooLargeMessage,
} from '@/lib/knowledge/documents';
import { cn } from '@/lib/utils';
import {
  DeleteDialog,
  MarksDialog,
  MoveDialog,
  RegisterDialog,
  ReplaceDialog,
} from './knowledge-document-dialogs';
import { NodeTree, nodePath } from './knowledge-node-tree';
import { messageOf } from './management-controls';
import { useResend } from './use-resend';

const POLL_MS = 10_000;
/**
 * 카테고리는 처리가 끝난 뒤에 붙는다. 처리 중인 것이 없어져도 이만큼 더 읽어 추천이 보이게 한다. 태깅을 끈 배포에서는 끝내 붙지
 * 않으므로 횟수로 멈춘다.
 */
const CATEGORY_READS = 6;

export function KnowledgeDocuments({ tenant }: { tenant: AgentTenant }) {
  const [tree, setTree] = useState<KnowledgeNodes | null>(null);
  const [error, setError] = useState('');
  const [selected, setSelected] = useState<KnowledgeNode | null>(null);
  const sequence = useRef(0);

  const reload = useCallback(async () => {
    const request = ++sequence.current;
    try {
      const result = await fetchKnowledgeNodes(tenant.key);
      if (request !== sequence.current) return;
      setTree(result);
      setError('');
    } catch (reason) {
      if (request === sequence.current)
        setError(messageOf(reason, '조직 목록을 불러오지 못했어요.'));
    }
  }, [tenant.key]);
  useEffect(() => {
    void reload();
    return () => {
      ++sequence.current;
    };
  }, [reload]);

  const alert = error && (
    <div role="alert" className="text-sm">
      {error}{' '}
      <Button size="sm" onClick={() => void reload()}>
        다시 조회
      </Button>
    </div>
  );
  if (tree === null) return alert || <p>조직을 불러오는 중…</p>;
  // 그사이 비활성이 된 조직이어도 고른 채로 둔다. 치우면 열린 창과 입력, 서버가 거절한 이유까지 함께 사라진다.
  const node =
    tree.nodes.find(({ id }) => id === selected?.id) ?? selected ?? undefined;
  return (
    <>
      <p className="rounded-lg bg-muted px-4 py-3 text-sm">
        사내 규정이나 기준처럼 AI가 답변의 근거로 쓸 문서를 조직에 붙입니다.
        붙인 조직과 그 하위 조직의 협업방에서 쓰입니다.
      </p>
      {alert}
      <div className="grid gap-5 md:grid-cols-[16rem_1fr]">
        {tree.nodes.length === 0 ? (
          <p className="text-sm">활성 상태인 조직이 없습니다.</p>
        ) : (
          <nav className="max-h-80 self-start overflow-y-auto rounded-lg border p-2 md:max-h-none">
            <NodeTree
              label="서류철을 붙인 조직"
              nodes={tree.nodes}
              selected={selected?.id ?? null}
              onSelect={(id) =>
                setSelected(tree.nodes.find((each) => each.id === id) ?? null)
              }
            />
          </nav>
        )}
        {node ? (
          <NodeDocuments
            key={node.id}
            tenant={tenant}
            tree={tree}
            node={node}
            reloadTree={reload}
          />
        ) : (
          tree.nodes.length > 0 && (
            <p className="text-sm text-muted-foreground">
              조직을 고르면 거기 붙은 서류철이 보입니다. 숫자는 그 조직에 바로
              붙은 서류철 수입니다.
            </p>
          )
        )}
      </div>
    </>
  );
}

type OpenDialog =
  | { kind: 'register' }
  | {
      kind: 'replace' | 'agents' | 'move' | 'delete';
      /** 창을 연 순간의 문서. 다시 읽기가 목록을 바꿔도 그대로 둔다. */
      document: KnowledgeDocument;
    };

/** 조직 하나의 목록. 조직마다 key가 달라, 늦게 온 응답이 다른 조직의 목록으로 보이지 않는다. */
function NodeDocuments({
  tenant,
  tree,
  node,
  reloadTree,
}: {
  tenant: AgentTenant;
  tree: KnowledgeNodes;
  node: KnowledgeNode;
  reloadTree: () => Promise<void>;
}) {
  const [documents, setDocuments] = useState<KnowledgeDocument[] | null>(null);
  const [listError, setListError] = useState('');
  // 처리가 막 끝난 뒤에 화면을 열어도 카테고리를 기다린다.
  const [categoryReads, setCategoryReads] = useState(CATEGORY_READS);
  const [dialog, setDialog] = useState<OpenDialog | null>(null);
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState('');
  const [notice, setNotice] = useState('');
  const send = useResend();
  const sequence = useRef(0);
  const reading = useRef(false);
  const writing = useRef(false);
  const section = useRef<HTMLElement>(null);
  /** 창을 연 버튼이 곧 사라지거나(옮기기·삭제) 처리하는 동안 꺼지는가(새 버전). 그 버튼으로 초점을 돌려도 곧 잃는다. */
  const leaving = useRef(false);
  const mounted = useRef(false);
  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);

  const refresh = useCallback(async () => {
    const request = ++sequence.current;
    reading.current = true;
    try {
      const result = await listKnowledgeDocuments(tenant.key, node.id);
      if (request !== sequence.current) return;
      setDocuments(result);
      setListError('');
      setCategoryReads((left) => {
        if (result.some(isProcessing)) return CATEGORY_READS;
        const waiting = result.some(
          ({ current, category }) => current !== null && category === null,
        );
        return waiting ? Math.max(0, left - 1) : 0;
      });
    } catch (reason) {
      if (request !== sequence.current) return;
      // 볼 수 없게 됐다는 답이면 보이던 목록도 치운다. 그 밖의 실패는 일시적이라 마지막 목록을 둔다.
      if (
        reason instanceof RbacApiError &&
        [401, 403, 404].includes(reason.status)
      )
        setDocuments(null);
      setListError(messageOf(reason, '서류철 목록을 불러오지 못했어요.'));
    } finally {
      if (request === sequence.current) reading.current = false;
    }
  }, [tenant.key, node.id]);
  useEffect(() => {
    void refresh();
    return () => {
      ++sequence.current;
    };
  }, [refresh]);

  const polling =
    documents !== null && (documents.some(isProcessing) || categoryReads > 0);
  useEffect(() => {
    if (!polling) return;
    const poll = () => {
      if (document.visibilityState === 'hidden') return;
      if (!writing.current && !reading.current) void refresh();
    };
    const timer = setInterval(poll, POLL_MS);
    document.addEventListener('visibilitychange', poll);
    return () => {
      clearInterval(timer);
      document.removeEventListener('visibilitychange', poll);
    };
  }, [polling, refresh]);

  async function change(
    title: string,
    action: () => Promise<unknown>,
    done: string,
    leaves = false,
  ) {
    if (writing.current) return;
    writing.current = true;
    // 바꾸기 전에 읽기 시작한 목록이 바꾼 뒤의 목록을 덮지 않게 한다.
    ++sequence.current;
    reading.current = false;
    setBusy(true);
    setFailure('');
    setNotice('');
    try {
      await action();
      leaving.current = leaves;
      setDialog(null);
      setNotice(done);
    } catch (reason) {
      const text = changeFailure(reason, tree.maxFileBytes);
      setFailure(text);
      // 답이 오기 전에 다른 조직이나 화면으로 갔으면 여기 적어도 보이지 않는다.
      if (!mounted.current) toast.error(`"${title}": ${text}`);
    } finally {
      writing.current = false;
      setBusy(false);
    }
    // 거절됐거나 답을 못 받았을 때도 지금 상태를 보여, 무엇이 달라졌는지 알 수 있게 한다.
    if (mounted.current) void refresh();
    void reloadTree();
  }

  function open(next: OpenDialog) {
    leaving.current = false;
    setFailure('');
    setNotice('');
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

  const common = {
    tenantName: tenant.name,
    busy,
    failure,
    onClose: () => {
      setDialog(null);
      setFailure('');
    },
    returnTo: (opener: HTMLElement | null) =>
      leaving.current || !opener?.isConnected ? section.current : opener,
  };
  return (
    <section
      ref={section}
      tabIndex={-1}
      aria-label={`${node.name} 서류철`}
      className="flex min-w-0 flex-col gap-3 focus:outline-none"
    >
      <div className="flex flex-wrap items-center gap-2">
        <h2 className="min-w-0 flex-1 break-words text-base font-semibold">
          {nodePath(tree.nodes, node.id)}
        </h2>
        <Button
          size="sm"
          variant="outline"
          disabled={busy}
          onClick={() => {
            void refresh();
            void reloadTree();
          }}
        >
          새로고침
        </Button>
        <Button
          size="sm"
          disabled={busy}
          onClick={() => open({ kind: 'register' })}
        >
          서류철 등록
        </Button>
      </div>
      {listError && (
        <p role="alert" className="text-sm text-destructive">
          {listError}
        </p>
      )}
      {failure && dialog === null && (
        <p role="alert" className="text-sm text-destructive">
          {failure}
        </p>
      )}
      {notice && (
        <p role="status" className="text-sm">
          {notice}
        </p>
      )}
      {documents === null && !listError && (
        <p className="text-sm">서류철을 불러오는 중…</p>
      )}
      {documents?.length === 0 && (
        <p className="text-sm text-muted-foreground">
          이 조직에 붙은 서류철이 없습니다.
        </p>
      )}
      <ul className="flex flex-col gap-3">
        {documents?.map((item) => (
          <DocumentItem
            key={item.id}
            tenantKey={tenant.key}
            nodes={tree.nodes}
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
          onRegister={(chosen, title, agents) =>
            void change(
              title,
              () =>
                send(
                  JSON.stringify(['register', chosen.id, title, agents]),
                  (requestId) =>
                    registerKnowledgeDocument(
                      tenant.key,
                      { requestId, nodeId: node.id, title, agents },
                      chosen.file,
                    ),
                ),
              `"${title}"을(를) 등록했어요. 처리가 끝나면 답변에 쓰입니다.`,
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
          document={dialog.document}
          onChange={(agents) => changeAgents(dialog.document, agents)}
        />
      )}
      {dialog?.kind === 'move' && (
        <MoveDialog
          {...common}
          nodes={tree.nodes}
          document={dialog.document}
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
          document={dialog.document}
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
    </section>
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
  item,
  busy,
  onOpen,
  onApply,
  onRetry,
}: {
  tenantKey: string;
  nodes: readonly KnowledgeNode[];
  item: KnowledgeDocument;
  busy: boolean;
  onOpen: (kind: 'replace' | 'agents' | 'move' | 'delete') => void;
  onApply: (mark: KnowledgeMark) => void;
  onRetry: (version: KnowledgeVersion) => void;
}) {
  const [open, setOpen] = useState(false);
  const status = describeStatus(item);
  const processing = isProcessing(item);
  const recommended = recommendedMark(item);
  const titleId = `knowledge-document-${item.id}`;
  const action = {
    size: 'sm',
    variant: 'outline',
    'aria-describedby': titleId,
  } as const;
  return (
    <li className="flex flex-col gap-2 rounded-lg border p-3 text-sm">
      <p id={titleId} className="break-words font-medium">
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
        <span>전문가: {markLabels(item.agents)}</span>
        {item.category !== null && (
          <span>카테고리: {categoryLabel(item.category)}</span>
        )}
        <span className="text-muted-foreground">{timeOf(changedAt(item))}</span>
      </div>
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
      {open && <Details tenantKey={tenantKey} nodes={nodes} item={item} />}
    </li>
  );
}

function Details({
  tenantKey,
  nodes,
  item,
}: {
  tenantKey: string;
  nodes: readonly KnowledgeNode[];
  item: KnowledgeDocument;
}) {
  const [details, setDetails] = useState<{
    versions: KnowledgeVersion[];
    events: KnowledgeEvent[];
  } | null>(null);
  const [error, setError] = useState('');
  // 몇 초마다 새로 읽은 목록이 같은 내용이면 다시 읽지 않는다.
  const state = [
    item.updatedAt,
    item.latest.id,
    item.latest.status,
    item.current?.status,
  ].join();
  // biome-ignore lint/correctness/useExhaustiveDependencies: 문서가 바뀌면 다시 읽는다.
  useEffect(() => {
    let alive = true;
    setError('');
    Promise.all([
      listKnowledgeVersions(tenantKey, item.id),
      listKnowledgeHistory(tenantKey, item.id),
    ])
      .then(([versions, events]) => {
        if (alive) setDetails({ versions, events });
      })
      .catch((reason) => {
        if (alive)
          setError(messageOf(reason, '버전과 이력을 불러오지 못했어요.'));
      });
    return () => {
      alive = false;
    };
  }, [tenantKey, item.id, state]);

  if (error)
    return (
      <p role="alert" className="text-destructive">
        {error}
      </p>
    );
  if (details === null) return <p>버전과 이력을 불러오는 중…</p>;
  return (
    <div className="flex flex-col gap-3 border-t pt-3">
      <h3 className="font-medium">버전</h3>
      <ol aria-label="버전" className="flex flex-col gap-1">
        {details.versions.map((version) => (
          <li key={version.id} className="break-words">
            v{version.seq} · {version.fileName} · {personOf(version.userName)} ·{' '}
            {timeOf(version.createdAt)} ·{' '}
            {versionStatus(version, version.id === item.current?.id)}
          </li>
        ))}
      </ol>
      <h3 className="font-medium">변경 이력</h3>
      <ol aria-label="변경 이력" className="flex flex-col gap-1">
        {details.events.map((event) => (
          <li key={event.seq} className="break-words">
            {timeOf(event.createdAt)} · {personOf(event.actorName)} ·{' '}
            {describeEvent(event, nodes)}
          </li>
        ))}
      </ol>
    </div>
  );
}

const timeOf = (value: string) => new Date(value).toLocaleString('ko-KR');
const personOf = (name: string | null) => name ?? '이름을 알 수 없는 관리자';

function versionStatus(
  { status, error }: KnowledgeVersion,
  current: boolean,
): string {
  if (status === 'PROCESSING') return current ? '다시 처리 중' : '처리 중';
  if (status === 'FAILED') return `처리 실패: ${failureReason(error)}`;
  if (status === 'CANCELLED') return '취소됨';
  return current ? '사용 중' : '이전 버전';
}

function describeEvent(
  { action, before, after }: KnowledgeEvent,
  nodes: readonly KnowledgeNode[],
): string {
  const place = (id?: string) => (id ? nodePath(nodes, id) : '');
  switch (action) {
    case 'REGISTERED':
      return `등록(${place(after?.nodeId)} · ${markLabels(after?.agents ?? [])})`;
    case 'VERSION_REPLACED':
      return `새 버전 올림(v${before?.version} → v${after?.version})`;
    case 'AGENTS_CHANGED':
      return `전문가 표시 변경(${markLabels(before?.agents ?? [])} → ${markLabels(after?.agents ?? [])})`;
    case 'NODE_MOVED':
      return `옮김(${place(before?.nodeId)} → ${place(after?.nodeId)})`;
    case 'DELETED':
      return '삭제';
    default:
      return action;
  }
}
