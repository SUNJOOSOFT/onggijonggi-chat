'use client';

/********************************************************
 파일명 : knowledge-memories.tsx (components/permissions)
 설 명 : 전문가 지식 관리 화면의 [기억] 탭(이슈 #542). 승인 대기(후보와 이의 요청)·정리 후보·끝난 기억은 회사 전체를 한 번에
 보이고, 확정된 기억은 조직 트리에서 골라 본다. 바꿀 수 있는지는 서버가 다시 판정한다.
 *********************************************************/

import {
  type ReactNode,
  type Ref,
  useCallback,
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
} from 'react';

import { GradeTag, GradesContext, NO_GRADES } from '@/components/grade-chip';
import { Button } from '@/components/ui/button';
import type { AgentTenant } from '@/lib/api/agents';
import { type KnowledgeNode, fetchKnowledgeNodes } from '@/lib/api/knowledge';
import {
  type KnowledgeMemory,
  type KnowledgeObjection,
  type MemoryCounts,
  approveMemory,
  cancelMemory,
  changeMemoryAgents,
  countMemories,
  listConfirmedMemories,
  listEndedMemories,
  listStaleMemories,
  listWaitingMemories,
  moveMemory,
  purgeMemory,
  rejectMemory,
  rejectObjection,
  replaceMemory,
} from '@/lib/api/knowledge-memories';
import { withoutDisguising } from '@/lib/chat/visible-text';
import { markLabels, timeOf } from '@/lib/knowledge/documents';
import { MarksDialog, MoveDialog } from './knowledge-document-dialogs';
import {
  MemoryDetails,
  statusLabel,
  statusOf,
} from './knowledge-memory-details';
import {
  ApproveDialog,
  CancelDialog,
  PurgeDialog,
  RejectDialog,
  ReplaceMemoryDialog,
  attachable,
  startsLater,
} from './knowledge-memory-dialogs';
import { NodeScreen, NodeSection } from './knowledge-node-screen';
import { nodePath } from './knowledge-node-tree';
import { messageOf } from './management-controls';
import { useKnowledgeList } from './use-knowledge-list';
import { useResend } from './use-resend';

const VIEWS = [
  { key: 'waiting', label: '승인 대기' },
  { key: 'confirmed', label: '확정' },
  { key: 'stale', label: '정리 후보' },
  { key: 'ended', label: '끝난 기억' },
] as const;
type View = (typeof VIEWS)[number]['key'];

/** 탭 이름과 트리에 보일 수. 못 읽었으면 null이라 보이지 않는다 — 0건으로 보이면 놓친다. */
export function useMemoryCounts(
  tenantKey: string,
): [MemoryCounts | null, () => Promise<void>] {
  const [counts, setCounts] = useState<{
    tenantKey: string;
    value: MemoryCounts | null;
  } | null>(null);
  const sequence = useRef(0);
  const reload = useCallback(async () => {
    const request = ++sequence.current;
    if (!tenantKey) return;
    const value = await countMemories(tenantKey).catch(() => null);
    if (request === sequence.current) setCounts({ tenantKey, value });
  }, [tenantKey]);
  useEffect(() => void reload(), [reload]);
  return [counts?.tenantKey === tenantKey ? counts.value : null, reload];
}

interface Shared {
  tenant: AgentTenant;
  /** 비었으면 아직 못 읽은 것이다. 읽었으면 맨 위 조직은 늘 있다. */
  nodes: readonly KnowledgeNode[];
  /** 탭 이름과 트리의 수를 다시 읽는다. */
  reloadCounts: () => Promise<void>;
  /** 조직 목록을 다시 읽는다. */
  reloadNodes: () => Promise<void>;
}

export function KnowledgeMemories({
  tenant,
  counts,
  initialView,
  reloadCounts,
}: {
  tenant: AgentTenant;
  counts: MemoryCounts | null;
  /** 다른 화면의 링크가 고른 보기(이슈 #546). 처음 열 때만 쓴다. */
  initialView?: string | null;
  reloadCounts: () => Promise<void>;
}) {
  const [view, setView] = useState<View>(
    VIEWS.find(({ key }) => key === initialView)?.key ?? 'waiting',
  );
  const [nodes, setNodes] = useState<KnowledgeNode[]>([]);
  const [grades, setGrades] = useState(NO_GRADES);
  const [nodesError, setNodesError] = useState('');
  const nodesSequence = useRef(0);
  const readNodes = useCallback(async () => {
    const request = ++nodesSequence.current;
    try {
      const { nodes, gradeNames } = await fetchKnowledgeNodes(tenant.key);
      if (request !== nodesSequence.current) return;
      setNodes(nodes);
      setGrades({ documents: [], gradeNames });
      setNodesError('');
    } catch (reason) {
      if (request === nodesSequence.current)
        setNodesError(messageOf(reason, '조직 목록을 불러오지 못했어요.'));
    }
  }, [tenant.key]);
  // 탭이나 보기를 열면 목록은 새로 읽는다. 수와 조직도 함께 읽어야 서로 어긋나지 않는다.
  // biome-ignore lint/correctness/useExhaustiveDependencies: 보기를 바꿀 때도 읽는다.
  useEffect(() => {
    void readNodes();
    void reloadCounts();
  }, [view, readNodes, reloadCounts]);

  const shared = { tenant, nodes, reloadCounts, reloadNodes: readNodes };
  return (
    <GradesContext.Provider value={grades}>
      <fieldset className="flex flex-wrap gap-2">
        <legend className="sr-only">볼 기억</legend>
        {VIEWS.map(({ key, label }) => (
          <Button
            key={key}
            size="sm"
            variant={key === view ? 'default' : 'outline'}
            aria-pressed={key === view}
            onClick={() => setView(key)}
          >
            {label}
            {key === 'waiting' && counts ? ` ${counts.waiting}` : ''}
          </Button>
        ))}
      </fieldset>
      {nodesError && view !== 'confirmed' && (
        <div role="alert" className="text-sm">
          {nodesError}
          {nodes.length === 0 && ' 옮길 조직을 고를 수 없습니다.'}{' '}
          <Button size="sm" onClick={() => void readNodes()}>
            다시 조회
          </Button>
        </div>
      )}
      {view === 'waiting' && <WaitingList {...shared} />}
      {view === 'confirmed' && (
        <NodeScreen
          tenant={tenant}
          noun="기억"
          counts={counts?.nodes}
          intro="협업방에서 저장해 확정된 사실입니다. 붙은 조직과 그 하위 조직의 협업방에서 관련된 질문에 쓰입니다."
        >
          {(node, tree, reloadTree) => (
            <NodeMemories
              key={node.id}
              {...shared}
              nodes={tree.nodes}
              node={node}
              reloadNodes={reloadTree}
            />
          )}
        </NodeScreen>
      )}
      {view === 'stale' && <StaleList {...shared} />}
      {view === 'ended' && <EndedList {...shared} />}
    </GradesContext.Provider>
  );
}

const refusal = (reason: unknown) =>
  messageOf(
    reason,
    '반영됐는지 확인하지 못했어요. 연결을 확인하고 다시 시도해 주세요.',
  );

type Action =
  | 'approve'
  | 'reject'
  | 'replace'
  | 'agents'
  | 'cancel'
  | 'move'
  | 'purge';
interface OpenDialog {
  action: Action;
  memory: KnowledgeMemory;
  /** 이의 요청을 보고 처리하는 것이면 그 요청. */
  objection?: KnowledgeObjection;
}
type Open = (
  action: Action,
  memory: KnowledgeMemory,
  objection?: KnowledgeObjection,
) => void;

/** 목록 하나를 읽고 바꾸는 흐름과 그 창. memoriesOf는 창이 열린 채 목록이 새로 읽히면 지금 상태를 보이려고 쓴다. */
function useMemoryList<T>({
  tenant,
  nodes,
  reloadCounts,
  reloadNodes,
  read,
  memoriesOf,
}: Shared & {
  read: () => Promise<T>;
  memoriesOf: (list: T) => KnowledgeMemory[];
}) {
  const [opened, setOpened] = useState<OpenDialog | null>(null);
  /** 새로고침하거나 무엇을 바꿀 때마다 올라간다. 펼친 상세가 이때 다시 읽는다. */
  const [revision, setRevision] = useState(0);
  const send = useResend();
  const state = useKnowledgeList<T>({
    read,
    unread: '기억을 불러오지 못했어요.',
    refusal,
    onChanged: () => setOpened(null),
    reloadTree: async () => {
      setRevision((count) => count + 1);
      await Promise.all([reloadCounts(), reloadNodes()]);
    },
  });
  const { list, busy, failure, clear, change, returnTo } = state;
  const key = tenant.key;

  const open: Open = (action, memory, objection) => {
    clear();
    setOpened({ action, memory, objection });
  };

  function dialog() {
    if (!opened) return null;
    const { action, objection } = opened;
    const found =
      list && memoriesOf(list).find((each) => each.id === opened.memory.id);
    const memory = found ?? opened.memory;
    const { id } = memory;
    const objectionId = objection?.id ?? null;
    const title = withoutDisguising(memory.fact);
    /** 보고 있던 상태까지 넣는다 — 바뀐 뒤에 앞 요청이 다시 나가지 않는다. */
    const submit = (
      done: string,
      values: unknown[],
      request: (requestId: string) => Promise<unknown>,
    ) =>
      void change(
        title,
        () =>
          send(
            JSON.stringify([
              action,
              id,
              memory.status,
              memory.nodeId,
              objectionId,
              ...values,
            ]),
            request,
          ),
        done,
        // 전문가만 바꾸면 연 단추가 목록에 남는다.
        action !== 'agents',
      );
    const common = {
      tenantName: tenant.name,
      memory,
      busy,
      // 조직을 골라 보는 목록에서는 옮겨진 기억이 사라져 지금 조직을 보일 수 없다.
      failure:
        failure && list && !found
          ? `${failure} 이 목록에는 이제 없는 기억이에요. 다른 조직으로 옮겨졌을 수 있습니다.`
          : failure,
      onClose: () => {
        setOpened(null);
        clear();
      },
      returnTo,
    };
    switch (action) {
      case 'approve':
        return (
          <ApproveDialog
            {...common}
            nodes={nodes}
            onApprove={(approval) =>
              submit(
                // 함께 쓰기는 이미 쓰이던 기억에 전문가만 더해 기다릴 것이 없다. 문장을 고치면 새 기억이 생긴다.
                memory.share &&
                  approval.fact === null &&
                  !approval.withoutReplacing
                  ? '승인했어요. 다음 답변부터 함께 씁니다.'
                  : '승인했어요. 30초쯤 뒤부터 답변에 쓰입니다.',
                [approval],
                (requestId) => approveMemory(key, id, requestId, approval),
              )
            }
          />
        );
      case 'reject':
        return (
          <RejectDialog
            {...common}
            title={objection ? '이의 요청 받아들이지 않기' : '기억 반려'}
            onReject={(reason) =>
              submit(
                objection
                  ? '이의 요청을 받아들이지 않았어요. 기억은 그대로 쓰입니다.'
                  : '반려했어요.',
                [reason],
                (requestId) =>
                  objection
                    ? rejectObjection(key, objection.id, requestId, reason)
                    : rejectMemory(key, id, requestId, reason),
              )
            }
          />
        );
      case 'replace':
        return (
          <ReplaceMemoryDialog
            {...common}
            proposed={objection?.proposed ?? null}
            onReplace={(fact) =>
              submit(
                '고쳤어요. 새 문장은 30초쯤 뒤부터 답변에 쓰입니다.',
                [fact],
                (requestId) =>
                  replaceMemory(
                    key,
                    id,
                    requestId,
                    memory.nodeId,
                    fact,
                    objectionId,
                  ),
              )
            }
          />
        );
      case 'cancel':
        return (
          <CancelDialog
            {...common}
            onCancel={() =>
              submit(
                '취소했어요. 다음 답변부터 쓰이지 않습니다.',
                [],
                (requestId) =>
                  cancelMemory(key, id, requestId, memory.nodeId, objectionId),
              )
            }
          />
        );
      case 'agents':
        return (
          <MarksDialog
            {...common}
            commonAlone
            share={memory.share && memory.status === 'CANDIDATE'}
            item={{
              noun: '기억',
              title,
              nodeId: memory.nodeId,
              agents: memory.agents,
            }}
            onChange={(agents) =>
              submit(
                memory.status === 'CONFIRMED'
                  ? '전문가를 바꿨어요. 다음 답변부터 쓰입니다.'
                  : '전문가를 바꿨어요. 승인하면 쓰입니다.',
                [memory.agents, agents],
                (requestId) =>
                  changeMemoryAgents(key, id, requestId, memory.agents, agents),
              )
            }
          />
        );
      case 'move':
        return (
          <MoveDialog
            {...common}
            nodes={attachable(nodes)}
            item={{
              noun: '기억',
              title,
              nodeId: memory.nodeId,
              place: nodes.length === 0 ? memory.nodeName : undefined,
              agents: memory.agents,
            }}
            onMove={(nodeId) =>
              submit(
                `${nodePath(nodes, nodeId)}(으)로 옮겼어요.`,
                [nodeId],
                (requestId) =>
                  moveMemory(key, id, requestId, nodeId, memory.nodeId),
              )
            }
          />
        );
      case 'purge':
        return (
          <PurgeDialog
            {...common}
            onPurge={() =>
              submit('문장을 완전히 지웠어요.', [], (requestId) =>
                purgeMemory(key, id, requestId, memory.status),
              )
            }
          />
        );
    }
  }
  return { ...state, revision, open, opened, dialog: dialog() };
}

/** 회사 전체 목록의 머리와 알림. */
function CompanySection({
  title,
  intro,
  state,
  empty,
  children,
}: {
  title: string;
  intro: string;
  state: {
    list: unknown;
    listError: string;
    busy: boolean;
    failure: string;
    notice: string;
    refreshAll: () => void;
    section: Ref<HTMLElement>;
    opened: OpenDialog | null;
    dialog: ReactNode;
  };
  /** 목록이 비었을 때의 말. 비지 않았으면 null이다. */
  empty: string | null;
  children: ReactNode;
}) {
  return (
    <section
      ref={state.section}
      tabIndex={-1}
      aria-label={title}
      className="flex min-w-0 flex-col gap-3 focus:outline-none"
    >
      <div className="flex flex-wrap items-center gap-2">
        <p className="min-w-0 flex-1 text-sm text-muted-foreground">{intro}</p>
        <Button
          size="sm"
          variant="outline"
          disabled={state.busy}
          onClick={state.refreshAll}
        >
          새로고침
        </Button>
      </div>
      {state.listError && (
        <p role="alert" className="text-sm text-destructive">
          {state.listError}
        </p>
      )}
      {state.failure && state.opened === null && (
        <p role="alert" className="text-sm text-destructive">
          {state.failure}
        </p>
      )}
      {state.notice && <output className="text-sm">{state.notice}</output>}
      {state.list === null && !state.listError && (
        <p className="text-sm">기억을 불러오는 중…</p>
      )}
      {empty && <p className="text-sm text-muted-foreground">{empty}</p>}
      {children}
      {state.dialog}
    </section>
  );
}

function WaitingList(shared: Shared) {
  const { tenant, nodes } = shared;
  const state = useMemoryList({
    ...shared,
    read: useCallback(() => listWaitingMemories(tenant.key), [tenant.key]),
    memoriesOf: ({ candidates, objections }) => [
      ...candidates,
      ...objections.map(({ memory }) => memory),
    ],
  });
  const { list, busy, revision, open } = state;
  const item = {
    tenantKey: tenant.key,
    nodes,
    busy,
    revision,
    open,
    waiting: true,
  };
  return (
    <CompanySection
      title="승인 대기"
      intro="조직의 관리자가 아닌 사람이 저장했거나 기밀 근거가 쓰인 대화에서 저장한 기억과, 틀렸다고 알린 기억입니다. 저장 요청은 30일이 지나면 만료됩니다."
      state={state}
      empty={
        list?.candidates.length === 0 && list.objections.length === 0
          ? '처리할 것이 없습니다.'
          : null
      }
    >
      {list && list.objections.length > 0 && (
        <>
          <h3 className="text-sm font-semibold">이의 요청</h3>
          <ul aria-label="이의 요청" className="flex flex-col gap-3">
            {list.objections.map((objection) => (
              <MemoryItem
                key={objection.id}
                {...item}
                memory={objection.memory}
                objection={objection}
              />
            ))}
          </ul>
        </>
      )}
      {list && list.candidates.length > 0 && (
        <>
          <h3 className="text-sm font-semibold">저장 요청</h3>
          <ul aria-label="저장 요청" className="flex flex-col gap-3">
            {list.candidates.map((memory) => (
              <MemoryItem key={memory.id} {...item} memory={memory} />
            ))}
          </ul>
        </>
      )}
    </CompanySection>
  );
}

function StaleList(shared: Shared) {
  const { tenant, nodes } = shared;
  const state = useMemoryList({
    ...shared,
    read: useCallback(() => listStaleMemories(tenant.key), [tenant.key]),
    memoriesOf: (list) => list,
  });
  return (
    <CompanySection
      title="정리 후보"
      intro="확정한 지 180일이 넘었고 180일 동안 답변에 쓰이지 않은 기억입니다. 저절로 지워지지 않습니다."
      state={state}
      empty={state.list?.length === 0 ? '정리할 기억이 없습니다.' : null}
    >
      <Memories tenantKey={tenant.key} nodes={nodes} state={state} />
    </CompanySection>
  );
}

/** 서버의 KnowledgeMemoryService.PAGE와 같다. */
const ENDED_PAGE = 50;

function EndedList(shared: Shared) {
  const { tenant, nodes } = shared;
  const [pages, setPages] = useState(1);
  /** 읽고 있는 수. 새로고침이 겹칠 수 있다. */
  const [reads, setReads] = useState(0);
  const state = useMemoryList({
    ...shared,
    read: useCallback(async () => {
      setReads((count) => count + 1);
      try {
        const items: KnowledgeMemory[] = [];
        let more = true;
        for (let page = 0; more && page < pages; page++) {
          const next = await listEndedMemories(tenant.key, items.at(-1)?.id);
          items.push(...next);
          more = next.length === ENDED_PAGE;
        }
        return { items, more, pages };
      } finally {
        setReads((count) => count - 1);
      }
    }, [tenant.key, pages]),
    memoriesOf: ({ items }) => items,
  });
  const { list, section } = state;
  const items = list?.items ?? null;
  const reading = reads > 0;
  const rows = useRef<HTMLUListElement>(null);
  /** [더 보기]를 누를 때의 줄 수. 누르지 않았으면 null이다. */
  const seen = useRef<number | null>(null);
  // 마지막 쪽이면 누른 단추가 사라진다. 초점을 잃었으면 새로 온 첫 줄로, 새 줄이 없으면 목록으로 옮긴다.
  useLayoutEffect(() => {
    if (seen.current === null) return;
    const row = rows.current?.children[seen.current];
    seen.current = null;
    if (list?.more || document.activeElement !== document.body) return;
    ((row as HTMLElement | undefined) ?? section.current)?.focus();
  }, [list, section]);

  function readMore() {
    if (reading || !list) return;
    seen.current = list.items.length;
    // 앞서 못 읽은 쪽이 있으면 그것부터 다시 읽는다.
    if (list.pages < pages) void state.refresh();
    else setPages((count) => count + 1);
  }
  return (
    <CompanySection
      title="끝난 기억"
      intro="취소·반려·대체됐거나 만료된 기억입니다. 끝나는 날이 적힌 것은 그날까지 답변에 쓰이고, 나머지는 쓰이지 않습니다. 남겨 두면 안 되는 문장은 완전 삭제하세요."
      state={state}
      empty={items?.length === 0 ? '끝난 기억이 없습니다.' : null}
    >
      <Memories
        tenantKey={tenant.key}
        nodes={nodes}
        state={{ ...state, list: items }}
        ref={rows}
      />
      {list && reading && <p className="text-sm">불러오는 중…</p>}
      {/* 읽는 동안과 실패한 뒤에도 남긴다. 사라지면 초점이 문서 맨 앞으로 간다. */}
      {list?.more && (
        <Button
          size="sm"
          variant="outline"
          className="self-start aria-disabled:opacity-50"
          aria-disabled={reading}
          onClick={readMore}
        >
          더 보기
        </Button>
      )}
    </CompanySection>
  );
}

function NodeMemories({ node, ...shared }: Shared & { node: KnowledgeNode }) {
  const { tenant, nodes } = shared;
  const state = useMemoryList({
    ...shared,
    read: useCallback(
      () => listConfirmedMemories(tenant.key, node.id),
      [tenant.key, node.id],
    ),
    memoriesOf: (list) => list,
  });
  return (
    <NodeSection
      noun="기억"
      node={node}
      nodes={nodes}
      action={null}
      busy={state.busy}
      onRefresh={state.refreshAll}
      listError={state.listError}
      failure={state.opened === null ? state.failure : ''}
      notice={state.notice}
      size={state.list?.length}
      ref={state.section}
    >
      <Memories tenantKey={tenant.key} nodes={nodes} state={state} />
      {state.dialog}
    </NodeSection>
  );
}

function Memories({
  tenantKey,
  nodes,
  state: { list, busy, revision, open },
  ref,
}: {
  tenantKey: string;
  nodes: readonly KnowledgeNode[];
  state: {
    list: KnowledgeMemory[] | null;
    busy: boolean;
    revision: number;
    open: Open;
  };
  ref?: Ref<HTMLUListElement>;
}) {
  return (
    <ul ref={ref} className="flex flex-col gap-3">
      {list?.map((memory) => (
        <MemoryItem
          key={memory.id}
          tenantKey={tenantKey}
          nodes={nodes}
          memory={memory}
          busy={busy}
          revision={revision}
          open={open}
          waiting={false}
        />
      ))}
    </ul>
  );
}

/** 이 상태에서 할 수 있는 일. 끝난 기억은 문장을 지우는 것만 남는다. */
function actionsOf(
  memory: KnowledgeMemory,
  objection?: KnowledgeObjection,
): [Action, string][] {
  if (objection)
    return [
      ['replace', '고치기'],
      ['cancel', '기억 취소'],
      ['reject', '받아들이지 않기'],
    ];
  switch (statusOf(memory)) {
    case 'CANDIDATE':
      return [
        ['approve', '승인'],
        ['reject', '반려'],
        ['agents', '전문가 바꾸기'],
        ['purge', '완전 삭제'],
      ];
    case 'CONFIRMED':
      return [
        ['replace', '고치기'],
        ['agents', '전문가 바꾸기'],
        ['move', '옮기기'],
        ['cancel', '취소'],
        ['purge', '완전 삭제'],
      ];
    default:
      return [['purge', '완전 삭제']];
  }
}

function MemoryItem({
  tenantKey,
  nodes,
  memory,
  objection,
  busy,
  revision,
  waiting,
  open,
}: {
  tenantKey: string;
  nodes: readonly KnowledgeNode[];
  memory: KnowledgeMemory;
  objection?: KnowledgeObjection;
  busy: boolean;
  revision: number;
  waiting: boolean;
  open: Open;
}) {
  const [expanded, setExpanded] = useState(false);
  const fact = withoutDisguising(memory.fact);
  const details = waiting ? '원문과 비교' : '쓰인 답변과 이력';
  const nameOf = (name: string | null) =>
    name === null ? '이름을 알 수 없는 사람' : withoutDisguising(name);
  return (
    <li
      tabIndex={-1}
      className="flex flex-col gap-2 rounded-lg border p-3 text-sm [overflow-wrap:anywhere]"
    >
      <div className="flex flex-wrap items-center gap-2">
        <p className="min-w-0 font-medium">{fact}</p>
        <span className="text-xs text-muted-foreground">
          {memory.grade ? <GradeTag grade={memory.grade} /> : '등급 없음'}
        </span>
      </div>
      <p className="text-xs text-muted-foreground">
        {[
          markLabels(memory.agents),
          memory.nodeActive
            ? memory.nodeName
            : `${memory.nodeName}(비활성 조직)`,
          memory.status !== 'CONFIRMED' && statusLabel(memory),
          `${nameOf(memory.userName)} · ${timeOf(memory.createdAt)}`,
          memory.approvedAt !== null &&
            (memory.uses > 0 && memory.lastUsedAt
              ? `답변 ${memory.uses}개에 쓰임(마지막 ${timeOf(memory.lastUsedAt)})`
              : '아직 쓰이지 않음'),
        ]
          .filter(Boolean)
          .join(' · ')}
      </p>
      {memory.expiresAt && (
        <p
          className={
            memory.expiring
              ? 'text-xs font-medium text-destructive'
              : 'text-xs text-muted-foreground'
          }
        >
          {memory.expiring && '만료 임박 · '}
          {timeOf(memory.expiresAt)}까지 승인할 수 있습니다.
        </p>
      )}
      {(memory.usable || memory.expiresAt) && startsLater(memory) && (
        <p className="text-xs">{timeOf(memory.startsAt)}부터 적용됩니다.</p>
      )}
      {memory.usable && memory.endsAt && (
        <p className="text-xs">
          새 기억으로 대체돼 {timeOf(memory.endsAt)}부터 쓰이지 않습니다.
        </p>
      )}
      {memory.status === 'CANDIDATE' && memory.replaces && (
        <p className="text-xs">
          {memory.share ? '함께 쓰려는 기억: ' : '대체하려는 기억: '}
          {memory.previousFact === null
            ? '(완전히 삭제된 기억)'
            : withoutDisguising(memory.previousFact)}
          {memory.previousNodeId !== memory.nodeId &&
            ' — 이미 끝났거나 다른 조직에 있습니다.'}
        </p>
      )}
      {memory.reason && (
        <p className="text-xs">반려 이유: {withoutDisguising(memory.reason)}</p>
      )}
      {objection && (
        <div className="rounded-md bg-muted p-2">
          <p>
            {nameOf(objection.userName)}:{' '}
            {objection.reason === null
              ? '(완전히 삭제된 글)'
              : withoutDisguising(objection.reason)}
          </p>
          {objection.proposed && (
            <p>제안한 문장: {withoutDisguising(objection.proposed)}</p>
          )}
          <p className="text-xs text-muted-foreground">
            {timeOf(objection.createdAt)}
          </p>
        </div>
      )}
      <div className="flex flex-wrap gap-2">
        {actionsOf(memory, objection).map(([action, label]) => (
          <Button
            key={action}
            size="sm"
            variant={action === 'approve' ? 'default' : 'outline'}
            disabled={busy}
            aria-label={`${label}: ${fact}`}
            onClick={() => open(action, memory, objection)}
          >
            {label}
          </Button>
        ))}
        <Button
          size="sm"
          variant="ghost"
          aria-expanded={expanded}
          aria-label={`${details}: ${fact}`}
          onClick={() => setExpanded((value) => !value)}
        >
          {details}
        </Button>
      </div>
      {expanded && (
        <MemoryDetails
          tenantKey={tenantKey}
          memory={memory}
          nodes={nodes}
          waiting={waiting}
          revision={revision}
        />
      )}
    </li>
  );
}
