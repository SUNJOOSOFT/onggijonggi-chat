/********************************************************
 파일명 : knowledge-node-screen.tsx (components/permissions)
 설 명 : [서류철]·[스킬] 탭과 [기억] 탭의 확정 목록이 쓰는 틀(이슈 #538·#540·#542). 왼쪽 조직 트리에서 고른 조직의 화면을 오른쪽에 둔다.
 *********************************************************/

import {
  type ReactNode,
  type Ref,
  useCallback,
  useEffect,
  useRef,
  useState,
} from 'react';

import { GradesContext } from '@/components/grade-chip';
import { Button } from '@/components/ui/button';
import type { AgentTenant } from '@/lib/api/agents';
import {
  type KnowledgeNode,
  type KnowledgeNodes,
  fetchKnowledgeNodes,
} from '@/lib/api/knowledge';
import { type KnowledgeNoun, NodeTree, nodePath } from './knowledge-node-tree';
import { messageOf } from './management-controls';

export function NodeScreen({
  tenant,
  noun,
  counts,
  intro,
  mayLeaveNode = () => true,
  needed,
  above,
  instead,
  onPick,
  children,
}: {
  tenant: AgentTenant;
  noun: KnowledgeNoun;
  /** 트리에 보일 수. 기억만 따로 넘긴다. */
  counts?: Readonly<Record<string, number>>;
  intro: string;
  mayLeaveNode?: () => boolean;
  /** 트리에 있어야 하는 켜진 조직. 없으면 그사이 새로 생긴 것이라 트리를 다시 읽는다. 배열이 바뀔 때마다 한 번만 본다. */
  needed?: readonly string[];
  /** 트리 위에 둘 것. select로 조직을 고를 수 있다. */
  above?: (tree: KnowledgeNodes, select: (id: string) => void) => ReactNode;
  /** 있으면 조직을 고르는 화면 대신 보인다. 고른 조직은 그대로 기억한다. */
  instead?: (
    tree: KnowledgeNodes,
    reloadTree: () => Promise<void>,
  ) => ReactNode;
  /** 트리에서 다른 조직을 골랐을 때 부른다. */
  onPick?: () => void;
  /** 고른 조직의 화면. 조직마다 key를 달리해야 앞 조직의 상태가 남지 않는다. */
  children: (
    node: KnowledgeNode,
    tree: KnowledgeNodes,
    reloadTree: () => Promise<void>,
  ) => ReactNode;
}) {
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

  const loaded = tree !== null;
  // biome-ignore lint/correctness/useExhaustiveDependencies: tree를 넣으면, 다시 읽어도 없는 조직(그사이 꺼졌다)이 있을 때 끝없이 읽는다.
  useEffect(() => {
    if (needed?.some((id) => tree && !tree.nodes.some((it) => it.id === id)))
      void reload();
  }, [needed, loaded, reload]);

  const alert = error && (
    <div role="alert" className="text-sm">
      {error}{' '}
      <Button size="sm" onClick={() => void reload()}>
        다시 조회
      </Button>
    </div>
  );
  if (tree === null) return alert || <p>조직을 불러오는 중…</p>;
  // 그사이 비활성이 된 조직이어도 고른 채로 둔다. 치우면 열린 창과 쓰던 글, 서버가 거절한 이유까지 함께 사라진다.
  const node = tree.nodes.find(({ id }) => id === selected?.id) ?? selected;
  const select = (id: string) =>
    setSelected(tree.nodes.find((item) => item.id === id) ?? null);
  if (instead)
    return (
      <GradesContext.Provider
        value={{ documents: [], gradeNames: tree.gradeNames }}
      >
        {alert}
        {instead(tree, reload)}
      </GradesContext.Provider>
    );
  return (
    <GradesContext.Provider
      value={{ documents: [], gradeNames: tree.gradeNames }}
    >
      <p className="rounded-lg bg-muted px-4 py-3 text-sm">{intro}</p>
      {alert}
      {above?.(tree, select)}
      <div className="grid gap-5 md:grid-cols-[16rem_1fr]">
        {tree.nodes.length === 0 ? (
          <p className="text-sm">활성 상태인 조직이 없습니다.</p>
        ) : (
          <nav className="max-h-80 self-start overflow-y-auto rounded-lg border p-2 md:max-h-none">
            <NodeTree
              noun={noun}
              label={`${noun}을 붙인 조직`}
              nodes={tree.nodes}
              counts={counts}
              selected={node?.id ?? null}
              onSelect={(id) => {
                if (id === node?.id || !mayLeaveNode()) return;
                select(id);
                onPick?.();
              }}
            />
          </nav>
        )}
        {node
          ? children(node, tree, reload)
          : tree.nodes.length > 0 && (
              <p className="text-sm text-muted-foreground">
                조직을 고르면 거기 붙은 {noun}이 보입니다. 숫자는 그 조직에 바로
                붙은 {noun} 수입니다.
              </p>
            )}
      </div>
    </GradesContext.Provider>
  );
}

/** 고른 조직의 목록을 감싸는 머리와 알림. */
export function NodeSection({
  noun,
  node,
  nodes,
  action,
  busy,
  onRefresh,
  listError,
  failure,
  notice,
  size,
  ref,
  children,
}: {
  noun: KnowledgeNoun;
  node: KnowledgeNode;
  nodes: readonly KnowledgeNode[];
  /** 새로고침 옆에 두는 버튼. */
  action: ReactNode;
  busy: boolean;
  onRefresh: () => void;
  listError: string;
  /** 바꾸지 못한 이유. 창이 열려 있으면 창이 보인다. */
  failure: string;
  notice: string;
  /** 목록에 있는 수. 아직 못 읽었으면 undefined다. */
  size: number | undefined;
  ref: Ref<HTMLElement>;
  children: ReactNode;
}) {
  return (
    <section
      ref={ref}
      tabIndex={-1}
      aria-label={`${node.name} ${noun}`}
      className="flex min-w-0 flex-col gap-3 focus:outline-none"
    >
      <div className="flex flex-wrap items-center gap-2">
        <h2 className="min-w-0 flex-1 break-words text-base font-semibold">
          {nodePath(nodes, node.id)}
        </h2>
        <Button size="sm" variant="outline" disabled={busy} onClick={onRefresh}>
          새로고침
        </Button>
        {action}
      </div>
      {listError && (
        <p role="alert" className="text-sm text-destructive">
          {listError}
        </p>
      )}
      {failure && (
        <p role="alert" className="text-sm text-destructive">
          {failure}
        </p>
      )}
      {notice && (
        <p role="status" className="text-sm">
          {notice}
        </p>
      )}
      {size === undefined && !listError && (
        <p className="text-sm">{noun}을 불러오는 중…</p>
      )}
      {size === 0 && (
        <p className="text-sm text-muted-foreground">
          이 조직에 붙은 {noun}이 없습니다.
        </p>
      )}
      {children}
    </section>
  );
}
