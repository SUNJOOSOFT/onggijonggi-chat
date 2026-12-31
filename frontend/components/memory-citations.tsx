/********************************************************
 파일명 : memory-citations.tsx
 설 명 : 답변에 쓰인 저장된 기억의 근거 표시(이슈 #541). 전문가 표시 · 노드 · 저장일을 보이고, 누르면 문장과 남긴 사람, 나온 방을
 편다. 문장·노드·저장일·보안 등급(이슈 #545)은 답할 때의 값이고, 남긴 사람과 나온 방은 누를 때 서버에 묻는다 — 볼 수 없는 방의 제목은 서버가 보내지 않는다.
 그 뒤 쓰이지 않게 됐다는 표시(이슈 #625)만 이력을 읽을 때의 값이다.
 *********************************************************/

import Link from 'next/link';
import { useEffect, useId, useState } from 'react';

import { CitationGrade } from '@/components/grade-chip';
import type { Citation } from '@/lib/api/chat';
import {
  type MemorySource,
  fetchMemorySource,
} from '@/lib/api/thread-memories';
import { withoutDisguising } from '@/lib/chat/visible-text';

/** 이 기억을 쓰는 전문가의 이름. 모르는 표시는 대문자로 보인다. */
export function ownerOf(marks: readonly string[]): string {
  if (marks.length === 0) return '공통';
  return marks
    .map((mark) => (mark === 'common' ? '공통' : mark.toUpperCase()))
    .join(' · ');
}

/** 여럿을 싣기 전의 값에는 agent 하나만 있다. */
export const marksOf = (memory: {
  agent?: string | null;
  agents?: readonly string[] | null;
}): readonly string[] => memory.agents ?? (memory.agent ? [memory.agent] : []);

export function MemoryCitations({
  threadId,
  citations,
}: {
  /** 지금 보는 방. 없으면 남긴 사람과 나온 방을 묻지 않는다. */
  threadId?: string;
  citations: readonly Citation[];
}) {
  return (
    <ul aria-label="답변에 쓴 기억" className="flex max-w-md flex-col">
      {citations.map((citation) => (
        <MemoryItem
          key={citation.chunkId}
          threadId={threadId}
          citation={citation}
        />
      ))}
    </ul>
  );
}

function MemoryItem({
  threadId,
  citation,
}: {
  threadId?: string;
  citation: Citation;
}) {
  const [expanded, setExpanded] = useState(false);
  const detailId = useId();
  const node = withoutDisguising(citation.node ?? '');
  return (
    <li className="min-w-0 text-muted-foreground [overflow-wrap:anywhere]">
      <button
        type="button"
        onClick={() => setExpanded((prev) => !prev)}
        aria-expanded={expanded}
        aria-controls={expanded ? detailId : undefined}
        className="min-h-8 rounded-md px-2 py-1 text-left hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
      >
        {`📝 ${ownerOf(marksOf(citation))} 기억 · ${node} · ${citation.savedOn ?? ''}${citation.changed ? ' · 그 뒤 바뀜' : ''}`}
      </button>
      <CitationGrade citation={citation} />
      {expanded && (
        <div
          id={detailId}
          className="mx-2 mb-2 rounded-md border border-l-2 border-l-rose-500/70 bg-muted/40 p-2"
        >
          <div className="text-foreground">
            {withoutDisguising(citation.snippet)}
          </div>
          <div className="mt-1 text-[11px]">{`저장일 ${citation.savedOn ?? ''} · 노드 ${node}`}</div>
          {threadId && citation.chunkId && (
            <Source threadId={threadId} memoryId={citation.chunkId} />
          )}
        </div>
      )}
    </li>
  );
}

/** 펼칠 때마다 새로 묻는다 — 그사이 방이 지워지거나 볼 수 없게 됐을 수 있다. */
export function Source({
  threadId,
  memoryId,
}: {
  threadId: string;
  memoryId: string;
}) {
  const [source, setSource] = useState<MemorySource | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let stale = false;
    fetchMemorySource(threadId, memoryId).then(
      (found) => {
        if (!stale) setSource(found);
      },
      (cause: unknown) => {
        if (!stale)
          setError(
            cause instanceof Error
              ? cause.message
              : '누가 남겼는지 불러오지 못했어요.',
          );
      },
    );
    return () => {
      stale = true;
    };
  }, [threadId, memoryId]);

  if (error !== null)
    return (
      <div role="alert" className="text-[11px]">
        {error}
      </div>
    );
  if (source === null)
    return <output className="block text-[11px]">불러오는 중…</output>;
  return (
    <div className="text-[11px]">
      <div>
        {`요청자 ${source.requester ? withoutDisguising(source.requester) : '알 수 없음'}`}
      </div>
      <div>
        {'나온 방 '}
        <Room source={source} here={source.threadId === threadId} />
      </div>
    </div>
  );
}

function Room({ source, here }: { source: MemorySource; here: boolean }) {
  if (source.roomState === 'DELETED') return '삭제된 방';
  if (source.roomState !== 'VISIBLE' || !source.threadId)
    return '볼 수 없는 방';
  if (here) return '이 방';
  return (
    <Link
      href={`/collab/${encodeURIComponent(source.threadId)}`}
      className="underline underline-offset-2 hover:text-foreground"
    >
      {withoutDisguising(source.title ?? '') || '제목 없는 방'}
    </Link>
  );
}
