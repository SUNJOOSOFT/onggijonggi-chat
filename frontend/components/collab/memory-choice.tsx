/********************************************************
 파일명 : memory-choice.tsx (components/collab)
 설 명 : 비슷한 기억이 있어 저장하지 않은 것을 답변 아래에서 고르게 한다(이슈 #617) — 있던 기억을 함께 쓰거나, 새 글로 바꾸거나, 따로 남긴다.
 모델이 쓴 글이 아니라 서버가 준 값으로 그리고, 저장을 부탁한 사람만 고른다.
 *********************************************************/

import { useEffect, useRef, useState } from 'react';

import { ownerOf } from '@/components/memory-citations';
import { Button } from '@/components/ui/button';
import { type MemoryChoiceKind, chooseMemory } from '@/lib/api/thread-memories';
import { withoutDisguising } from '@/lib/chat/visible-text';
import type { MemoryChoice, SavedMemory } from '@/lib/transport/frames';
import { SavedMemories, shareLabel } from './saved-memories';

export function MemoryChoices({
  threadId,
  messageId,
  choices,
}: {
  threadId: string;
  /** 고르게 한 답변. */
  messageId: string;
  choices: readonly MemoryChoice[];
}) {
  return choices.map((choice) => (
    <ChoiceCard
      key={choice.ordinal}
      threadId={threadId}
      messageId={messageId}
      choice={choice}
    />
  ));
}

export const quoted = (fact: string) => `'${withoutDisguising(fact)}'`;

const sameMarks = (one: readonly string[], other: readonly string[]) =>
  one.length === other.length && one.every((mark) => other.includes(mark));

/** 새 글을 누가 쓰게 되는지. */
export function whoRewrites(marks: readonly string[]): string {
  if (marks.includes('common')) return '모든 전문가가 새 글을 써요';
  const who = `${ownerOf(marks)}${marks.at(-1) === 'law' ? '가' : '이'}`;
  return marks.length === 1
    ? `${who} 새 글을 써요`
    : `${who} 함께 새 글을 써요`;
}

/** 비슷한 기억과 고를 것(이슈 #617). 회의 기록에서 보낼 때도 쓴다(이슈 #620). */
export function SimilarChoices({
  fact,
  marks,
  startsOn,
  memories,
  choosable = true,
  dated = false,
  busy,
  failure,
  onChoose,
}: Pick<MemoryChoice, 'fact' | 'marks' | 'startsOn'> & {
  /** waiting이면 아직 승인을 기다리는 같은 문장이다. 회의 기록에서 보낼 때만 온다. */
  memories: (MemoryChoice['memories'][number] & { waiting?: boolean })[];
  /** 보는 사람이 고를 수 있는지. */
  choosable?: boolean;
  /** 글이 같아도 시작일이 다르면 바꿀 수 있다. 서버가 회의 기록의 줄에서만 받는다. */
  dated?: boolean;
  busy: boolean;
  failure: string;
  onChoose: (kind: MemoryChoiceKind, memoryId: string | null) => void;
}) {
  const common = marks.includes('common');
  // 같은 문장을 이미 쓰거나 부탁해 두었으면 하나 더 남길 수 없다. 서버도 거절한다.
  const there = memories.filter(
    (memory) =>
      memory.waiting ||
      (memory.fact === fact && sameMarks(memory.together, memory.agents)),
  );
  const isDateOnly = (memory: (typeof memories)[number]) =>
    dated &&
    !memory.waiting &&
    memory.fact === fact &&
    (memory.startsOn ?? null) !== (startsOn ?? null);
  const pickable =
    choosable && (there.length < memories.length || memories.some(isDateOnly));
  const option = (
    label: string,
    note: string,
    about: string,
    kind: MemoryChoiceKind,
    memoryId: string | null,
  ) => (
    <div className="flex flex-wrap items-center gap-x-2">
      <Button
        type="button"
        variant="outline"
        className="h-6 px-2 text-xs aria-disabled:opacity-50"
        aria-label={`${label}: ${withoutDisguising(about)}`}
        // disabled로 두면 보내는 동안 초점을 잃어, 거절됐을 때 처음부터 다시 찾아가야 한다.
        aria-disabled={busy}
        onClick={() => {
          if (!busy) onChoose(kind, memoryId);
        }}
      >
        {label}
      </Button>
      <span className="text-muted-foreground">{note}</span>
    </div>
  );

  return (
    <section
      aria-label="비슷한 기억"
      className="mt-2 flex max-w-md flex-col gap-2 rounded-lg border p-3 text-xs [overflow-wrap:anywhere]"
    >
      <p>
        {pickable
          ? '비슷한 기억이 있어 아직 저장하지 않았어요. 어떻게 할지 골라 주세요.'
          : '비슷한 기억이 있어 바로 저장하지 않았어요.'}
      </p>
      <p>
        남기려는 말: {quoted(fact)}
        {startsOn && ` · ${startsOn}부터 적용`}
      </p>
      <ul className="flex flex-col gap-2">
        {memories.map((memory) => (
          <li key={memory.id} className="flex flex-col gap-1">
            <p className="text-muted-foreground">
              {ownerOf(memory.agents)} 기억 · {memory.savedOn} 저장
              {memory.startsOn && ` · ${memory.startsOn}부터 적용`}
            </p>
            <p>{quoted(memory.fact)}</p>
            {there.includes(memory) && (
              <p>
                {memory.waiting
                  ? '같은 문장이 이미 승인을 기다리고 있어요.'
                  : isDateOnly(memory)
                    ? '같은 문장이 이미 기억에 있고 시작일만 달라요.'
                    : '같은 문장이 이미 기억에 있어요.'}
              </p>
            )}
            {choosable &&
              !memory.waiting &&
              !sameMarks(memory.together, memory.agents) &&
              option(
                common
                  ? '공통으로 함께 쓰기'
                  : `${ownerOf(marks.filter((mark) => !memory.agents.includes(mark)))}도 함께 쓰기`,
                common
                  ? '모든 전문가가 이 기억으로 판단해요'
                  : '있던 글을 그대로 써요',
                memory.fact,
                'SHARE',
                memory.id,
              )}
            {choosable &&
              !memory.waiting &&
              (memory.fact !== fact || isDateOnly(memory)) &&
              option(
                '바꾸기',
                isDateOnly(memory)
                  ? `시작일을 ${startsOn ? `${startsOn}부터로` : '바로 쓰이게'} 바꿔요. ${whoRewrites(memory.together)}`
                  : whoRewrites(memory.together),
                memory.fact,
                'REPLACE',
                memory.id,
              )}
          </li>
        ))}
      </ul>
      {choosable ? (
        there.length === 0 &&
        option(
          '따로 남기기',
          common
            ? '공통 기억으로 하나 더 남겨요'
            : `${ownerOf(marks)}의 기억으로 하나 더 남겨요`,
          fact,
          'KEEP',
          null,
        )
      ) : (
        <p className="text-muted-foreground">
          저장을 부탁한 사람이 골라요. 고른 결과는 새로고침하면 보여요.
        </p>
      )}
      {failure && (
        <p role="alert" className="text-destructive">
          {failure}
        </p>
      )}
    </section>
  );
}

function ChoiceCard({
  threadId,
  messageId,
  choice,
}: {
  threadId: string;
  messageId: string;
  choice: MemoryChoice;
}) {
  const { ordinal, marks } = choice;
  /** 고른 결과. null이면 바로 함께 쓰게 됐다. */
  const [chosen, setChosen] = useState<SavedMemory | null | undefined>(
    choice.shared ? null : undefined,
  );
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState('');
  const result = useRef<HTMLDivElement>(null);
  const picked = useRef(false);

  // 누른 단추가 카드째 사라져 초점을 잃었으면 결과로 옮긴다. 결과가 늦게 와 그사이 다른 곳에서 쓰고 있으면 빼앗지 않는다.
  useEffect(() => {
    if (chosen === undefined || !picked.current) return;
    const active = document.activeElement;
    if (!active || active === document.body) result.current?.focus();
  }, [chosen]);

  const choose = async (kind: MemoryChoiceKind, memoryId: string | null) => {
    setBusy(true);
    setFailure('');
    try {
      const memory = await chooseMemory(threadId, messageId, {
        ordinal,
        choice: kind,
        memoryId,
      });
      picked.current = true;
      setChosen(memory);
    } catch (error) {
      setFailure(
        error instanceof Error ? error.message : '고른 것을 보내지 못했어요.',
      );
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      {/* 문구가 처음부터 든 채로 생기면 읽히지 않을 수 있어, 고르기 전에도 빈 채로 둔다. */}
      <div
        ref={result}
        role="status"
        tabIndex={-1}
        className="text-xs text-muted-foreground"
      >
        {chosen === null && (
          <p className="mt-1">{shareLabel(marks, 'CONFIRMED')}</p>
        )}
        {chosen && <SavedMemories threadId={threadId} memories={[chosen]} />}
      </div>
      {chosen === undefined && (
        <SimilarChoices
          fact={choice.fact}
          marks={marks}
          startsOn={choice.startsOn}
          memories={choice.memories}
          choosable={choice.choosable}
          busy={busy}
          failure={failure}
          onChoose={(kind, memoryId) => void choose(kind, memoryId)}
        />
      )}
    </>
  );
}
