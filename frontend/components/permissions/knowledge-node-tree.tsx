/********************************************************
 파일명 : knowledge-node-tree.tsx (components/permissions)
 설 명 : 서류철·스킬·기억을 붙일 조직의 트리(이슈 #538·#540·#542). 탭들의 왼쪽 목록과 "옮기기" 창이 함께 쓴다. 조직마다 바로 붙은 것의
 수를 보여, 하위 조직에 붙은 것이 어디 있는지 알 수 있다.
 *********************************************************/

import type { KnowledgeNode } from '@/lib/api/knowledge';
import { cn } from '@/lib/utils';

/** 조직에 붙이는 것. 트리의 숫자는 이것을 센다. */
export type KnowledgeNoun = '서류철' | '스킬' | '기억';

export function NodeTree({
  noun,
  nodes,
  counts,
  parentId = null,
  selected,
  disabled,
  label,
  onSelect,
}: {
  noun: KnowledgeNoun;
  nodes: readonly KnowledgeNode[];
  /** 조직마다 바로 붙은 수. 기억만 따로 읽어 넘긴다. 못 읽었으면 보이지 않는다. */
  counts?: Readonly<Record<string, number>>;
  parentId?: string | null;
  selected: string | null;
  /** 고를 수 없는 조직(이미 붙어 있는 곳). */
  disabled?: string;
  label?: string;
  onSelect: (id: string) => void;
}) {
  const children = nodes.filter((node) => node.parentId === parentId);
  if (children.length === 0) return null;
  return (
    <ul aria-label={label} className={cn(parentId !== null && 'ml-3 border-l')}>
      {children.map((node) => (
        <li key={node.id}>
          <button
            type="button"
            aria-pressed={node.id === selected}
            disabled={node.id === disabled}
            onClick={() => onSelect(node.id)}
            className={cn(
              'flex w-full items-center gap-2 rounded-md px-2 py-1.5 text-left text-sm transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:opacity-50',
              node.id === selected
                ? 'bg-accent font-medium text-accent-foreground'
                : 'hover:bg-muted',
            )}
          >
            <span className="min-w-0 flex-1 break-words">
              {node.name}
              {node.common && (
                <span className="ml-1 text-xs text-muted-foreground">
                  모든 협업방
                </span>
              )}
            </span>
            {(noun !== '기억' || counts) && (
              <span className="tabular-nums text-xs text-muted-foreground">
                <span className="sr-only">{noun} </span>
                {noun === '서류철'
                  ? node.documentCount
                  : noun === '스킬'
                    ? node.skillCount
                    : (counts?.[node.id] ?? 0)}
              </span>
            )}
          </button>
          <NodeTree
            noun={noun}
            nodes={nodes}
            counts={counts}
            parentId={node.id}
            selected={selected}
            disabled={disabled}
            onSelect={onSelect}
          />
        </li>
      ))}
    </ul>
  );
}

/** 맨 위 조직부터 이어 쓴 이름. 이름이 같은 조직을 가릴 수 있다. */
export function nodePath(nodes: readonly KnowledgeNode[], id: string): string {
  const node = nodes.find((candidate) => candidate.id === id);
  if (!node) return '지금은 비활성인 조직';
  return node.parentId === null
    ? node.name
    : `${nodePath(nodes, node.parentId)} › ${node.name}`;
}
