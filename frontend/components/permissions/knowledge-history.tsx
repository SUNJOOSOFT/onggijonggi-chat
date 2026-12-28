/********************************************************
 파일명 : knowledge-history.tsx (components/permissions)
 설 명 : 서류철과 스킬의 버전 목록과 변경 이력(이슈 #538·#540). 버전 한 줄의 모양은 탭마다 다르다.
 *********************************************************/

import { type ReactNode, useContext, useEffect, useState } from 'react';

import { GradesContext } from '@/components/grade-chip';
import type { KnowledgeEvent, KnowledgeNode } from '@/lib/api/knowledge';
import type { Grade } from '@/lib/api/thread-documents';
import { markLabels, recordedGrade, timeOf } from '@/lib/knowledge/documents';
import { nodePath } from './knowledge-node-tree';
import { messageOf } from './management-controls';

export function KnowledgeHistory<V>({
  load,
  revision,
  nodes,
  children,
}: {
  load: () => Promise<[V[], KnowledgeEvent[]]>;
  /** 무엇의 어느 상태인지. 달라지면 다시 읽는다. */
  revision: string;
  nodes: readonly KnowledgeNode[];
  /** 버전마다 li 하나. */
  children: (versions: V[]) => ReactNode;
}) {
  const [details, setDetails] = useState<[V[], KnowledgeEvent[]] | null>(null);
  const [error, setError] = useState('');
  const { gradeNames } = useContext(GradesContext);
  // biome-ignore lint/correctness/useExhaustiveDependencies: 새로 읽은 목록이 같은 내용이면 다시 읽지 않는다.
  useEffect(() => {
    let alive = true;
    setError('');
    load()
      .then((values) => {
        if (alive) setDetails(values);
      })
      .catch((reason) => {
        if (alive)
          setError(messageOf(reason, '버전과 이력을 불러오지 못했어요.'));
      });
    return () => {
      alive = false;
    };
  }, [revision]);

  if (error)
    return (
      <p role="alert" className="text-destructive">
        {error}
      </p>
    );
  if (details === null) return <p>버전과 이력을 불러오는 중…</p>;
  const [versions, events] = details;
  return (
    <div className="flex flex-col gap-3 border-t pt-3">
      <h3 className="font-medium">버전</h3>
      <ol aria-label="버전" className="flex flex-col gap-1">
        {children(versions)}
      </ol>
      <h3 className="font-medium">변경 이력</h3>
      <ol aria-label="변경 이력" className="flex flex-col gap-1">
        {events.map((event) => (
          <li key={event.seq} className="break-words">
            {timeOf(event.createdAt)} · {whoOf(event)} ·{' '}
            {describeEvent(event, nodes, gradeNames)}
            {event.after?.revertedSeq !== undefined &&
              ` · 감사 기록 ${event.after.revertedSeq}번을 되돌림`}
            {event.reason && ` · 이유: ${event.reason}`}
          </li>
        ))}
      </ol>
    </div>
  );
}

export const personOf = (name: string | null) =>
  name ?? '이름을 알 수 없는 관리자';

const whoOf = ({ source, actorName }: KnowledgeEvent) =>
  source === null
    ? personOf(actorName)
    : source === 'ETL'
      ? 'AI 판정'
      : '시스템';

function describeEvent(
  { action, before, after }: KnowledgeEvent,
  nodes: readonly KnowledgeNode[],
  gradeNames: Record<Grade, string>,
): string {
  const place = (id?: string) => (id ? nodePath(nodes, id) : '');
  const attached = [
    place(after?.nodeId),
    markLabels(after?.agents ?? []),
    after?.grade && recordedGrade(after, gradeNames),
  ]
    .filter(Boolean)
    .join(' · ');
  const grades = () =>
    `(${recordedGrade(before, gradeNames)} → ${recordedGrade(after, gradeNames)})`;
  const versions = `v${before?.version} → v${after?.version}`;
  switch (action) {
    case 'REGISTERED':
      return `등록(${attached})`;
    case 'VERSION_REPLACED':
      return `새 버전 올림(${versions})`;
    case 'CREATED':
      return `만듦(${attached})`;
    case 'DRAFTED':
      return `협업방에서 초안을 만듦(${attached})`;
    case 'APPROVED':
      return `초안을 승인함(${[attached, before?.version !== after?.version && `글을 고침 ${versions}`].filter(Boolean).join(' · ')})`;
    case 'REJECTED':
      return '초안을 반려함';
    case 'SAVED':
      return `고침(${versions})`;
    case 'RESTORED':
      // 서류철은 새 버전을 만들지 않고 앞 버전을 다시 쓴다.
      return after?.restoredFrom === undefined
        ? `이전 버전으로 되돌림(${versions})`
        : `v${after.restoredFrom}의 글로 되돌림(${versions})`;
    case 'ENABLED':
      return '다시 사용';
    case 'DISABLED':
      return '사용 안 함으로 바꿈';
    case 'AGENTS_CHANGED':
      return `전문가 표시 변경(${markLabels(before?.agents ?? [])} → ${markLabels(after?.agents ?? [])})`;
    case 'NODE_MOVED':
      return `옮김(${place(before?.nodeId)} → ${place(after?.nodeId)})`;
    case 'DELETED':
      return '삭제';
    case 'PICKED':
      return `등급 고름${grades()}`;
    case 'RAISED':
      return `등급 올림${grades()}`;
    case 'LOWERED':
      return `등급 낮춤${grades()}`;
    case 'ACCEPTED':
      return `AI 판정을 받아들임(${recordedGrade(after, gradeNames)})`;
    case 'REVIEWED':
      return '확인함(지식 감사)';
    default:
      return action;
  }
}
