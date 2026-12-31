/********************************************************
 파일명 : knowledge-memory-details.tsx (components/permissions)
 설 명 : 기억 한 건을 펼쳤을 때 보이는 것(이슈 #542) — 처리할 때 견줄 원문·비슷한 기억·서류철과, 보안 등급의 근거(이슈 #545), 쓰인 답변·대체 이력·변경 기록.
 칸마다 따로 읽어, 하나를 못 읽어도 나머지를 보고 처리할 수 있다.
 *********************************************************/

import Link from 'next/link';
import { type ReactNode, useContext, useEffect, useState } from 'react';

import { GradesContext, gradeName } from '@/components/grade-chip';
import { Button } from '@/components/ui/button';
import type { KnowledgeNode } from '@/lib/api/knowledge';
import {
  type KnowledgeMemory,
  type MemoryEvent,
  type MemoryGrounds,
  type MemoryOriginal,
  type MemoryStatus,
  type MemoryUses,
  listMemoryGrounds,
  listMemoryHistory,
  listMemoryUses,
  listRelatedDocuments,
  listSimilarMemories,
  readMemorySource,
} from '@/lib/api/knowledge-memories';
import type { DocumentGrade, Grade } from '@/lib/api/thread-documents';
import { withoutDisguising } from '@/lib/chat/visible-text';
import { markLabels, timeOf } from '@/lib/knowledge/documents';
import { cn } from '@/lib/utils';
import { nodePath } from './knowledge-node-tree';
import { messageOf } from './management-controls';

const PURGED = '(완전히 삭제된 기억)';
const UNKNOWN = '이름을 알 수 없는 사람';

/** 처리를 기다리는 기억에만 견줄 것을 보인다. 처리가 끝나면 서버가 원문을 내주지 않는다. */
export function MemoryDetails({
  tenantKey,
  memory,
  nodes,
  waiting,
  revision,
}: {
  tenantKey: string;
  memory: KnowledgeMemory;
  nodes: readonly KnowledgeNode[];
  waiting: boolean;
  /** 바뀌면 모두 다시 읽는다. */
  revision: number;
}) {
  const { id } = memory;
  const { gradeNames } = useContext(GradesContext);
  return (
    <div className="flex flex-col gap-4 border-t pt-3">
      {waiting && (
        <>
          <Part
            title="원래 대화"
            revision={revision}
            load={() => readMemorySource(tenantKey, id)}
          >
            {(original) =>
              original.deleted ? (
                <p className="text-muted-foreground">원문이 삭제됐습니다.</p>
              ) : (
                <>
                  {original.meeting === 'WRITTEN' && (
                    <p>
                      회의 기록에서 직접 씀 · 아래 대화에는 이 글이 없습니다.
                    </p>
                  )}
                  <SourceMessages {...original} />
                </>
              )
            }
          </Part>
          <Part
            title="비슷한 확정 기억"
            revision={revision}
            load={() => listSimilarMemories(tenantKey, id)}
          >
            {({ checked, memories }) => (
              <Found
                checked={checked}
                none="이 조직과 상위 조직에 비슷한 기억이 없습니다."
              >
                {memories.map((each) => (
                  <li key={each.id}>
                    <p>{withoutDisguising(each.fact)}</p>
                    <Small>
                      {markLabels(each.agents)} · {each.nodeName} ·{' '}
                      {timeOf(each.createdAt)}
                    </Small>
                  </li>
                ))}
              </Found>
            )}
          </Part>
          <Part
            title="관련 서류철"
            revision={revision}
            load={() => listRelatedDocuments(tenantKey, id)}
          >
            {({ checked, documents }) => (
              <Found checked={checked} none="관련된 서류철이 없습니다.">
                {documents.map((each) => (
                  <li key={each.documentId}>
                    <p className="line-clamp-4 whitespace-pre-wrap">
                      {withoutDisguisingLines(each.content)}
                    </p>
                    <Small>
                      {each.title} v{each.version} · {each.nodeName}
                      {each.loc && ` · ${each.loc}`}
                    </Small>
                  </li>
                ))}
              </Found>
            )}
          </Part>
        </>
      )}
      <Part
        title="보안 등급의 근거"
        revision={revision}
        load={() => listMemoryGrounds(tenantKey, id)}
      >
        {(grounds) => (
          <Grounds grounds={grounds} grade={memory.grade} names={gradeNames} />
        )}
      </Part>
      <Part
        title="쓰인 답변"
        revision={revision}
        load={() => listMemoryUses(tenantKey, id)}
      >
        {(uses) => <Uses uses={uses} />}
      </Part>
      <Part
        title="이력"
        revision={revision}
        load={() => listMemoryHistory(tenantKey, id)}
      >
        {({ lineage, events }) => (
          <>
            {lineage.length > 1 && (
              <ol aria-label="대체 이력" className="flex flex-col gap-1">
                {lineage.map((each) => (
                  <li
                    key={each.id}
                    aria-current={each.id === id || undefined}
                    className={cn(each.id === id && 'font-medium')}
                  >
                    {each.fact === null ? PURGED : withoutDisguising(each.fact)}
                    <Small>
                      {STATUS_LABEL[statusOf(each)]} · {markLabels(each.agents)}
                      {(each.usable || each.expiresAt) &&
                        ` · ${timeOf(each.startsAt)}${each.endsAt ? ` ~ ${timeOf(each.endsAt)}` : '부터'}`}
                    </Small>
                  </li>
                ))}
              </ol>
            )}
            <ol aria-label="변경 기록" className="flex flex-col gap-1">
              {events.map((event) => (
                <li key={event.seq}>
                  {timeOf(event.createdAt)} ·{' '}
                  {event.source === null
                    ? withoutDisguising(event.actorName ?? UNKNOWN)
                    : '시스템'}{' '}
                  · {describeEvent(event, nodes)}
                  {event.after?.grade &&
                    ` · 등급 ${gradeName(event.after.grade, gradeNames)}`}
                  {event.after?.revertedSeq !== undefined &&
                    ` · 감사 기록 ${event.after.revertedSeq}번을 되돌림`}
                </li>
              ))}
            </ol>
          </>
        )}
      </Part>
    </div>
  );
}

/** 펼칠 때와 revision이 바뀔 때 읽고, 못 읽으면 이 칸만 다시 읽게 한다. */
function Part<T>({
  title,
  revision,
  load,
  children,
}: {
  title: string;
  revision: number;
  load: () => Promise<T>;
  children: (value: T) => ReactNode;
}) {
  const [value, setValue] = useState<T | null>(null);
  const [error, setError] = useState('');
  const [attempt, setAttempt] = useState(0);
  // biome-ignore lint/correctness/useExhaustiveDependencies: load는 그릴 때마다 새로 만들어진다.
  useEffect(() => {
    let alive = true;
    setError('');
    load()
      .then((found) => {
        if (alive) setValue(found);
      })
      .catch((reason) => {
        if (alive) setError(messageOf(reason, '불러오지 못했어요.'));
      });
    return () => {
      alive = false;
    };
  }, [attempt, revision]);
  return (
    <section
      aria-label={title}
      className="flex flex-col gap-1 [overflow-wrap:anywhere]"
    >
      <h4 className="font-medium">{title}</h4>
      {error ? (
        <div role="alert" className="text-destructive">
          {error}{' '}
          <Button
            size="sm"
            variant="outline"
            aria-label={`${title} 다시 읽기`}
            onClick={() => setAttempt((count) => count + 1)}
          >
            다시 읽기
          </Button>
        </div>
      ) : value === null ? (
        <p className="text-muted-foreground">불러오는 중…</p>
      ) : (
        children(value)
      )}
    </section>
  );
}

const Small = ({ children }: { children: ReactNode }) => (
  <span className="block text-xs text-muted-foreground">{children}</span>
);

const withoutDisguisingLines = (text: string) =>
  text.split('\n').map(withoutDisguising).join('\n');

/** 확인하지 못했으면 찾은 것이 없어도 없다고 하지 않는다. */
function Found({
  checked,
  none,
  children,
}: {
  checked: boolean;
  none: string;
  children: ReactNode[];
}) {
  return (
    <>
      {children.length > 0 && (
        <ul className="flex flex-col gap-2">{children}</ul>
      )}
      {!checked && (
        <p className="text-muted-foreground">
          지금은 끝까지 확인하지 못했어요. 더 있을 수 있습니다.
        </p>
      )}
      {checked && children.length === 0 && (
        <p className="text-muted-foreground">{none}</p>
      )}
    </>
  );
}

const agentLabel = (agent: string) => agent.toUpperCase();

function SourceMessages({ meeting, messages }: MemoryOriginal) {
  const origin =
    meeting === 'WRITTEN'
      ? '회의록을 부탁한 글'
      : meeting === 'DISCUSSED'
        ? '회의에서 정한 글'
        : '기억해 달라고 한 글';
  return (
    <ol className="flex max-h-80 flex-col gap-2 overflow-y-auto rounded-lg border p-3">
      {messages.map((message, index) => (
        <li
          // biome-ignore lint/suspicious/noArrayIndexKey: 서버가 메시지 id를 주지 않고, 한 번 읽으면 바뀌지 않는다.
          key={index}
          className={cn(
            message.origin && 'border-l-2 border-l-primary bg-muted pl-2',
          )}
        >
          <Small>
            {message.agent
              ? agentLabel(message.agent)
              : withoutDisguising(message.userName ?? UNKNOWN)}
            {' · '}
            {timeOf(message.createdAt)}
            {message.origin && ` · ${origin}`}
          </Small>
          <p className="whitespace-pre-wrap">
            {withoutDisguisingLines(message.content)}
          </p>
        </li>
      ))}
    </ol>
  );
}

const OTHER_GROUNDS: Record<MemoryGrounds['others'][number]['kind'], string> = {
  HIDDEN_DOCUMENT: '볼 수 없는 방 문서',
  MEMORY: '저장된 기억',
  SKILL: '스킬',
};

/** 판정 전이라 기밀이 된 기억도 있어, 문서는 저장할 때와 지금의 등급을 함께 보인다. */
function Grounds({
  grounds: { documents, others, raised },
  grade: memoryGrade,
  names,
}: {
  grounds: MemoryGrounds;
  grade: Grade | null;
  names: Record<Grade, string>;
}) {
  if (memoryGrade === null)
    return (
      <p className="text-muted-foreground">
        등급이 생기기 전에 저장해 근거를 알 수 없습니다. 답변의 등급을 정할 때는{' '}
        {names.SECRET}(으)로 봅니다.
      </p>
    );
  const higher = raised && (
    <p className="text-muted-foreground">
      저장할 때는 {names[memoryGrade]}(으)로 본 내용이 있었어요. 그 뒤 판정이
      바뀌어도 기억의 등급은 그대로예요.
    </p>
  );
  if (documents.length + others.length === 0)
    return (
      higher || (
        <p className="text-muted-foreground">
          저장하기 전에 본 문서나 기억이 없습니다.
        </p>
      )
    );
  const nameOf = (grade: DocumentGrade) => gradeName(grade, names);
  return (
    <>
      {higher}
      <ul className="flex max-h-60 flex-col gap-1 overflow-y-auto">
        {documents.map((each, index) => (
          // biome-ignore lint/suspicious/noArrayIndexKey: 서버가 문서 id를 주지 않고, 한 번 읽으면 바뀌지 않는다.
          <li key={index}>
            {each.title === null
              ? '삭제된 문서'
              : withoutDisguising(each.title)}
            <Small>
              {each.kind === 'THREAD_DOCUMENT' ? '방 문서' : '서류철'} · 저장할
              때 {nameOf(each.saved)}
              {each.now && ` · 지금 ${nameOf(each.now)}`}
            </Small>
          </li>
        ))}
        {others.map(({ kind, count, grade, now }) => (
          <li key={kind}>
            {OTHER_GROUNDS[kind]} {count.toLocaleString()}건
            <Small>
              가장 높은 등급{' '}
              {now
                ? `저장할 때 ${nameOf(grade)} · 지금 ${nameOf(now)}`
                : nameOf(grade)}
            </Small>
          </li>
        ))}
      </ul>
    </>
  );
}

function Uses({ uses: { total, answers } }: { uses: MemoryUses }) {
  if (total === 0)
    return <p className="text-muted-foreground">아직 쓰인 답변이 없습니다.</p>;
  return (
    <>
      <p>
        답변 {total.toLocaleString()}개에 쓰였습니다.
        {total > answers.length && ` 최근 ${answers.length}개만 보입니다.`}
      </p>
      <ul className="flex max-h-60 flex-col gap-1 overflow-y-auto">
        {answers.map((answer, index) => (
          // biome-ignore lint/suspicious/noArrayIndexKey: 서버가 답변 id를 주지 않고, 한 번 읽으면 바뀌지 않는다.
          <li key={index}>
            {answer.threadId ? (
              <Link
                href={`/collab/${encodeURIComponent(answer.threadId)}`}
                className="underline underline-offset-2"
              >
                {withoutDisguising(answer.title ?? '') || '제목 없는 방'}
              </Link>
            ) : answer.roomState === 'DELETED' ? (
              '지워진 답변'
            ) : (
              '다른 방의 답변'
            )}
            {' · '}
            {timeOf(answer.usedAt)}
            {answer.agent && ` · ${agentLabel(answer.agent)}`}
          </li>
        ))}
      </ul>
    </>
  );
}

const STATUS_LABEL: Record<MemoryStatus, string> = {
  CANDIDATE: '승인 대기',
  CONFIRMED: '확정',
  REPLACED: '다른 기억으로 대체됨',
  REJECTED: '반려됨',
  CANCELLED: '취소됨',
  EXPIRED: '승인 기간이 지남',
};

/** 기한이 지난 후보는 서버의 배경 작업이 상태를 바꾸기 전까지 후보로 온다. 완전 삭제에는 온 상태를 그대로 보낸다. */
export const statusOf = ({
  status,
  expiresAt,
}: Pick<KnowledgeMemory, 'status' | 'expiresAt'>): MemoryStatus =>
  status === 'CANDIDATE' && expiresAt === null ? 'EXPIRED' : status;

export const statusLabel = (
  memory: Pick<KnowledgeMemory, 'status' | 'expiresAt' | 'share'>,
): string =>
  memory.share && memory.status === 'REPLACED'
    ? '함께 쓰기로 함'
    : STATUS_LABEL[statusOf(memory)];

function describeEvent(
  { action, before, after }: MemoryEvent,
  nodes: readonly KnowledgeNode[],
): string {
  // 조직 목록을 못 읽었으면 어디서 어디로인지 모른다. 비활성인 조직이라고 하지 않는다.
  const moved =
    nodes.length > 0 && before?.nodeId && after?.nodeId
      ? `${nodePath(nodes, before.nodeId)} → ${nodePath(nodes, after.nodeId)}`
      : '';
  const agents =
    before?.agents && after?.agents
      ? `(${markLabels(before.agents)} → ${markLabels(after.agents)})`
      : '';
  switch (action) {
    case 'CREATED':
      return `${after?.meeting ? '회의 기록에서 ' : ''}${
        after?.status === 'CANDIDATE'
          ? '저장을 요청함'
          : after?.replaces
            ? '이전 기억을 대체해 저장함'
            : '저장함'
      }`;
    case 'CONFIRMED':
      return [
        after?.sharedWith ? '함께 쓰기를 승인함' : '승인함',
        after?.nodeId && (moved ? `조직을 바꿈(${moved})` : '조직을 바꿈'),
        agents && `전문가를 합침${agents}`,
        after?.withoutReplacing && '이전 기억을 대체하지 않음',
      ]
        .filter(Boolean)
        .join(' · ');
    case 'REJECTED':
      return '반려함';
    case 'CANCELLED':
      return '취소함';
    case 'EXPIRED':
      return '승인 기간이 지나 만료됨';
    case 'REPLACED':
      return '다른 기억으로 대체됨';
    case 'RESTORED':
      return after?.revertedSeq === undefined
        ? '대체한 기억이 끝나 다시 쓰임'
        : '다시 확정함';
    case 'NODE_MOVED':
      return moved ? `옮김(${moved})` : '옮김';
    case 'AGENTS_CHANGED':
      return `전문가를 바꿈${agents}`;
    case 'DELETED':
      return '문장을 완전히 삭제함';
    case 'OBJECTED':
      return '틀렸다는 이의 요청이 들어옴';
    case 'OBJECTION_ACCEPTED':
      return '이의 요청을 받아들임';
    case 'OBJECTION_REJECTED':
      return '이의 요청을 받아들이지 않음';
    case 'REVIEWED':
      return '확인함(지식 감사)';
    default:
      return action;
  }
}
