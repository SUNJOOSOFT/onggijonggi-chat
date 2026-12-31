/********************************************************
 파일명 : meeting-memory.tsx (components/collab)
 설 명 : 회의 기록(이슈 #620)의 줄 하나를 기억으로 보내거나, 보낸 기억을 바꾸고 거두는 카드. 창과 목록이 함께 쓴다. 보내기 전에 줄이
 그대로인지 보고, 달라졌거나 거절되면 물을 것을 새로 정한다. 사람이 누르기 전에는 아무것도 보내지 않는다.
 *********************************************************/

import { useEffect, useId, useLayoutEffect, useRef, useState } from 'react';

import {
  CommonNote,
  MarksField,
} from '@/components/permissions/knowledge-document-dialogs';
import { useResend } from '@/components/permissions/use-resend';
import type { KnowledgeMark } from '@/lib/api/knowledge';
import {
  MeetingError,
  type MeetingMemory,
  type SimilarMemory,
  listMeetings,
  sendMeetingMemory,
} from '@/lib/api/meetings';
import { cancelThreadMemory } from '@/lib/api/thread-memories';
import { withoutDisguising } from '@/lib/chat/visible-text';
import { MARKS, markLabels } from '@/lib/knowledge/documents';
import { Note, SmallButton } from './meeting-lines';
import {
  type MemoryTask,
  askOf,
  cautionsOf,
  factOf,
  inUse,
  isUnchanged,
  linesIn,
  memoryLabel,
  renewed,
  startOf,
  together,
} from './meeting-tasks';
import { SimilarChoices, quoted, whoRewrites } from './memory-choice';
import { TextField, fits, oneLine } from './room-memories';

const LINE_GONE = '그사이 이 줄이 지워졌어요.';
const LINE_CHANGED = '그사이 이 줄이 바뀌었어요. 확인하고 다시 보내 주세요.';
const NOT_DECIDED = '그사이 이 줄이 정한 것이 아니게 됐어요.';
const SUPERSEDED =
  '그사이 이 줄이 더는 쓰이지 않게 됐어요. 뒤에 정한 줄에서 보내 주세요.';
/** 앞서 응답을 잃은 요청이 있으면 그것은 저장됐을 수 있다. */
const NOT_SENT = '이번에는 보내지 않았어요.';
const SEE_MEMORIES = '방 위쪽 [기억]에서 지금 상태를 확인해 주세요.';
/** 서버는 아래 까닭을 모두 이 코드 하나로 거절한다. */
const MEMORY_CONFLICT =
  '기억이 그사이 바뀌었거나 같은 문장의 기억이 이미 있어요. 지금 상태를 확인하고 다시 보내 주세요.';

/** 이 줄에서 보낸 기억을 다른 줄의 글로 바꿨다. */
export const MOVED = '이 기억은 이제 다른 줄의 글이에요.';

const messageOf = (cause: unknown) =>
  cause instanceof Error ? cause.message : '잠시 후 다시 시도해 주세요.';

/** 줄과 그 기억을 다시 읽어 물을 것을 새로 정한다. 줄이 없어졌으면 null이다. */
async function reread(threadId: string, task: MemoryTask) {
  const room = linesIn(await listMeetings(threadId));
  const line = room.find((each) => each.line.id === task.lineId)?.line;
  return line
    ? { task: renewed(room, task, line), current: line.current }
    : null;
}
type Fresh = Awaited<ReturnType<typeof reread>>;

/** 보이던 줄 그대로인가. 기억은 보지 않는다 — 응답을 잃은 뒤에는 이미 바뀌어 있고, 그때 같은 요청이 다시 가야 한다. */
const isSameLine = (
  now: NonNullable<MemoryTask['line']>,
  seen: NonNullable<MemoryTask['line']>,
) =>
  oneLine(now.topic) === oneLine(seen.topic) &&
  oneLine(now.text) === oneLine(seen.text) &&
  now.since === seen.since;

/** 거두거나 취소하려던 것이 끝나고 다른 기억이 보인다. 승인된 것이면 id가 같으므로, 승인됐다고 읽히지 않게 말한다. */
function endedText(target: MeetingMemory, now: MeetingMemory | null): string {
  // 함께 쓰기 요청이 승인되면 요청이 아니라 함께 쓰게 된 기억이 온다.
  const shared =
    target.share && now?.share && inUse(now) && now.state !== 'WAITING';
  if (target.state === 'WAITING' && !shared)
    return inUse(now) && now.state !== 'WAITING'
      ? '이 요청은 이미 끝났어요. 앞서 저장된 기억은 그대로 쓰여요.'
      : `이 요청은 이미 끝났어요.${now ? ` 지금 상태: ${memoryLabel(now)}` : ''}`;
  return now
    ? `그사이 상태가 바뀌었어요: ${memoryLabel(now)}`
    : '이미 끝난 기억이에요.';
}

const sameMemory = (a: MeetingMemory | null, b: MeetingMemory | null) =>
  a?.id === b?.id && a?.status === b?.status && a?.state === b?.state;

/** 목록에서는 안건 이름이 바뀌면 카드가 새로 만들어진다. 고치던 것과 알림을 함께 넘긴다. */
export interface OpenTask extends MemoryTask {
  draft?: {
    written: string | null;
    chosen: KnowledgeMark[] | null;
    failure: string;
  };
}

export function MemoryTaskCard({
  threadId,
  task: given,
  focus = false,
  onChanged,
  onTask,
  onBusy,
  onDone,
}: {
  threadId: string;
  /** 처음 물을 것. 그 뒤에는 카드가 다시 읽은 것을 따른다. */
  task: OpenTask;
  /** 열리면 첫 칸으로 초점을 옮긴다. */
  focus?: boolean;
  /** 기억이 바뀌었거나 바뀐 것을 알게 됐다. */
  onChanged: () => void;
  /** 다시 읽어 물을 것이 달라졌다. */
  onTask?: (task: OpenTask) => void;
  /** 보내는 중인가. */
  onBusy?: (busy: boolean) => void;
  /** 더 물을 것이 없다. */
  onDone?: (message: string) => void;
}) {
  const [task, setTask] = useState<MemoryTask>(given);
  // 고치기 전에는 줄의 글과 전문가를 따른다.
  const [written, setWritten] = useState(given.draft?.written ?? null);
  const [chosen, setChosen] = useState(given.draft?.chosen ?? null);
  const [similar, setSimilar] = useState<SimilarMemory[] | null>(null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState('');
  const [failure, setFailure] = useState(given.draft?.failure ?? '');
  const [done, setDone] = useState(false);
  const card = useRef<HTMLElement>(null);
  const acted = useRef(false);
  const send = useResend();
  const titleId = useId();

  const ask = askOf(task);
  const { line, memory } = task;
  const fact = written ?? task.fact ?? (line ? factOf(line) : '');
  const own = MARKS.filter((mark) => line?.agents?.includes(mark));
  // 맡을 전문가가 없는 줄이 이미 있는 기억을 바꾸면 그 기억을 쓰던 전문가가 그대로 쓴다.
  const marks =
    chosen ??
    (own.length === 0 && ask === 'REPLACE' && memory ? memory.agents : own);
  const starts = startOf(line?.since ?? null);

  // biome-ignore lint/correctness/useExhaustiveDependencies: 열릴 때 한 번만 옮긴다
  useEffect(() => {
    if (focus)
      (card.current?.querySelector('textarea') ?? card.current)?.focus();
  }, []);
  // 누른 단추가 사라져 초점을 잃었으면 카드로 옮긴다. 그사이 다른 곳에서 쓰고 있으면 빼앗지 않는다. 늦게 옮기면 창이 먼저 초점을 창
  // 전체로 가져간다.
  useLayoutEffect(() => {
    if (!acted.current) return;
    if (!busy) acted.current = false;
    const active = document.activeElement;
    if (!active || active === document.body) card.current?.focus();
  });

  function finish(message: string) {
    setDone(true);
    setNotice(message);
    onChanged();
    onDone?.(message);
  }

  /** 물을 것을 바꾼다. */
  function show(next: MemoryTask, said: string) {
    setTask(next);
    setSimilar(null);
    setFailure(said);
    onTask?.({ ...next, draft: { written, chosen, failure: said } });
  }

  async function act(work: () => Promise<void>) {
    if (busy) return;
    acted.current = true;
    setBusy(true);
    onBusy?.(true);
    setNotice('');
    setFailure('');
    try {
      await work();
    } finally {
      setBusy(false);
      onBusy?.(false);
    }
  }

  const submit = (
    at: NonNullable<MemoryTask['line']>,
    pick: { replaces?: string; share?: string; keepBoth?: boolean },
  ) =>
    act(async () => {
      const body = {
        fact: oneLine(fact),
        agents: [...marks],
        replaces: pick.replaces ?? null,
        share: pick.share ?? null,
        keepBoth: pick.keepBoth ?? false,
      };
      // 서버는 시작일을 지금의 줄에서 읽고, 글이 바뀐 것도 거절하지 않는다. 보이던 줄과 다르면 보내지 않는다.
      const now = await reread(threadId, task).catch((cause) => {
        setFailure(
          `지금 기록을 확인하지 못했어요. ${NOT_SENT} ${messageOf(cause)}`,
        );
        return undefined;
      });
      if (now === undefined) return;
      if (!now?.current || !now.task.line || !isSameLine(now.task.line, at)) {
        settle(now, LINE_CHANGED);
        return;
      }
      try {
        const sent = await send(JSON.stringify([body, at.since]), (requestId) =>
          sendMeetingMemory(
            threadId,
            task.meetingId,
            task.lineId,
            requestId,
            body,
          ),
        );
        if (sent.line === null) {
          setSimilar(sent.similar);
          return;
        }
        setSimilar(null);
        // 응답을 잃고 다시 보낸 것이면 그사이 상태가 또 바뀌었을 수 있다. 온 상태를 그대로 말한다.
        finish(
          [
            sent.line.memory
              ? `기억으로 보냈어요: ${memoryLabel(sent.line.memory)}`
              : '기억으로 보냈어요.',
            !sent.similarityChecked &&
              '비슷한 기억이 있는지는 확인하지 못했어요.',
          ]
            .filter(Boolean)
            .join(' · '),
        );
      } catch (cause) {
        // 남았는지 모르면 그대로 둔다. 같은 내용으로 다시 누르면 같은 요청이 간다.
        if (!(cause instanceof MeetingError) || cause.status >= 500) {
          setFailure(messageOf(cause));
          return;
        }
        await refused(cause);
      }
    });

  /** 다시 읽은 것으로 물을 것을 바꾼다. 더 물을 것이 없으면 끝낸다. */
  function settle(now: Fresh, said: string) {
    if (now === null) {
      const left = !task.ofPrevious && inUse(task.memory) ? task.memory : null;
      // 목록에서는 카드가 줄과 함께 사라져 여기서 더 물을 수 없다.
      if (left && !onDone) {
        onChanged();
        show(
          {
            ...task,
            line: null,
            memory: left,
            ofPrevious: false,
            taken: false,
          },
          LINE_GONE,
        );
      } else
        finish(
          `${LINE_GONE} ${NOT_SENT}${left ? ` 보낸 기억은 그대로 있어요. ${SEE_MEMORIES}` : ''}`,
        );
      return;
    }
    const { task: next, current } = now;
    if (next.line && !current) finish(`${SUPERSEDED} ${NOT_SENT}`);
    else if (!next.line && !inUse(next.memory))
      finish(`${NOT_DECIDED} ${NOT_SENT}`);
    else {
      onChanged();
      show(next, next.line ? said : NOT_DECIDED);
    }
  }

  async function refused(cause: MeetingError) {
    const now = await reread(threadId, task).catch(() => undefined);
    if (now === undefined) {
      setFailure(messageOf(cause));
      return;
    }
    const memory = now?.task.ofPrevious ? null : (now?.task.memory ?? null);
    settle(
      now,
      inUse(memory) && !sameMemory(memory, task.memory)
        ? `그사이 이 줄의 기억이 바뀌었어요: ${memoryLabel(memory)}`
        : cause.code === 'MEMORY_STATE_CONFLICT'
          ? MEMORY_CONFLICT
          : cause.code === 'MEETING_STATE_CONFLICT'
            ? '그사이 이 줄이나 기록이 바뀌었어요. 지금 글을 확인하고 다시 보내 주세요.'
            : messageOf(cause),
    );
  }

  const cancel = (target: MeetingMemory) =>
    act(async () => {
      const waiting = target.state === 'WAITING';
      const said = waiting ? '요청을 거뒀어요.' : '기억을 취소했어요.';
      let refusal: unknown = null;
      try {
        await send(`cancel:${target.id}:${target.status}`, (requestId) =>
          cancelThreadMemory(threadId, target.id, requestId, target.status),
        );
        if (task.line === null) {
          finish(said);
          return;
        }
      } catch (cause) {
        refusal = cause;
      }
      const now = await reread(threadId, task).catch(() => undefined);
      const next = now?.task;
      if (refusal === null) {
        // 거둔 요청이 앞서 보낸 기억을 바꾸려던 것이었으면 그 기억이 다시 보인다.
        if (now === null) finish(`${said} ${LINE_GONE}`);
        else if (next?.line && !now?.current) finish(`${said} ${SUPERSEDED}`);
        else {
          show(
            next ?? { ...task, memory: null, ofPrevious: false, fact: null },
            '',
          );
          setNotice(said);
          onChanged();
        }
        return;
      }
      if (!next) {
        // 뺀 줄의 기억은 다시 읽을 곳이 없다. 다시 눌러도 보고 있던 상태일 때만 거둬진다.
        setFailure(`${messageOf(refusal)} ${SEE_MEMORIES}`);
        return;
      }
      const same = next.memory?.id === target.id;
      // 거두기만 물었는데 다른 기억이 보이면 끝낸다. 이어서 물으면 거두려던 것이 아닌 기억을 취소하게 된다.
      if (task.line === null && (!same || !inUse(next.memory))) {
        finish(
          same
            ? `이미 끝난 기억이에요: ${memoryLabel(next.memory as MeetingMemory)}`
            : endedText(target, next.memory),
        );
        return;
      }
      onChanged();
      show(
        next,
        sameMemory(next.memory, target)
          ? messageOf(refusal)
          : same && next.memory
            ? `그사이 상태가 바뀌었어요: ${memoryLabel(next.memory)}`
            : endedText(target, next.memory),
      );
    });

  const name = withoutDisguising(`${task.topic} · ${task.text}`);
  const past = task.ofPrevious;
  return (
    <section
      ref={card}
      aria-label={`기억: ${name}`}
      tabIndex={-1}
      className="flex w-full min-w-0 flex-col gap-2 rounded-lg border p-3 text-sm [overflow-wrap:anywhere] focus:outline-none focus:ring-2 focus:ring-inset focus:ring-ring"
    >
      <p id={titleId} className="font-medium">
        {name}
      </p>
      <output className="empty:hidden">{notice}</output>
      {!done && (
        <>
          {ask === 'REPLACE' && memory && (
            <>
              <p>
                {past
                  ? '지난 결정에서 보낸 기억이 있어요. 이 글로 바꿀까요?'
                  : '기억도 바꿀까요?'}{' '}
                바꾸지 않으면 그대로 쓰여요.
              </p>
              <NowText memory={memory} />
            </>
          )}
          {ask === 'WITHDRAW' && memory && (
            <>
              <p>
                {past
                  ? '지난 결정에서 보낸 기억이 아직 옛 글로 승인을 기다리고 있어요.'
                  : '이 줄에서 보낸 기억이 승인을 기다리고 있어요.'}{' '}
                바꾸려면 요청을 거두고 다시 보내 주세요.
              </p>
              <NowText memory={memory} />
            </>
          )}
          {ask === 'CANCEL' && memory && (
            <>
              <p>
                {memory.state === 'WAITING'
                  ? '승인 요청을 거둘까요? 거두지 않으면 그대로 승인을 기다려요.'
                  : '기억을 취소할까요? 취소하지 않으면 그대로 쓰여요.'}
              </p>
              <NowText memory={memory} />
              {memory.state === 'WAITING' ? (
                <Note>앞서 저장된 기억이 있으면 그 기억은 그대로 쓰여요.</Note>
              ) : (
                <Note>
                  이 기억이 대신한 이전 기억이 있으면 그 기억이 다시 쓰여요.
                </Note>
              )}
            </>
          )}
          {ask === 'TELL' && memory && inUse(memory) && (
            <>
              <NowText memory={memory} />
              <p>{task.taken ? MOVED : stuckText(memory, false)}</p>
            </>
          )}
          {ask === 'SEND' && task.taken && (
            <p>
              지난 결정의 기억은 이미 다른 줄의 글로 바뀌었어요. 이 글은 따로
              남겨요.
            </p>
          )}
          {ask === 'SEND' && past && memory && (
            <>
              <NowText memory={memory} />
              <p>{stuckText(memory, true)}</p>
            </>
          )}
          {line && (ask === 'SEND' || ask === 'REPLACE') && (
            <>
              <TextField
                label="기억할 문장"
                describedBy={titleId}
                value={fact}
                busy={busy}
                onChange={(text) => {
                  setWritten(text);
                  // 무엇과 비슷한지가 달라진다.
                  setSimilar(null);
                }}
              />
              {task.fact !== null &&
                inUse(memory) &&
                fact === memory.text &&
                fact !== factOf(line) && (
                  <Note>
                    지금 기억의 글로 채웠어요. 회의 기록의 글과 다르면 고쳐
                    주세요.
                  </Note>
                )}
              <Cautions fact={fact} />
              {starts && <Note>{starts}부터 적용</Note>}
              <MarksField
                marks={marks}
                busy={busy}
                commonAlone
                onChange={(next) => {
                  setChosen(next);
                  setSimilar(null);
                }}
              />
              {ask === 'REPLACE' && memory && (
                <Note>
                  지금 이 기억을 쓰는 전문가는 새 글도 함께 써요.{' '}
                  {whoRewrites(together(memory.agents, marks))}.
                </Note>
              )}
              <CommonNote
                marks={
                  ask === 'REPLACE' && memory
                    ? together(memory.agents, marks)
                    : marks
                }
              />
              {ask === 'REPLACE' &&
                memory &&
                isUnchanged(fact, line.since, memory) && (
                  <Note>
                    지금 기억과 글도 시작일도 같아요. 글을 고치면 바꿀 수
                    있어요.
                  </Note>
                )}
            </>
          )}
          {line && similar ? (
            <SimilarChoices
              fact={oneLine(fact)}
              marks={marks}
              startsOn={starts}
              memories={similar.map(({ text, ...each }) => ({
                ...each,
                fact: text,
              }))}
              dated
              busy={busy}
              failure={failure}
              onChoose={(kind, id) =>
                void submit(
                  line,
                  kind === 'KEEP'
                    ? { keepBoth: true }
                    : { [kind === 'SHARE' ? 'share' : 'replaces']: id },
                )
              }
            />
          ) : (
            <>
              {failure && (
                <p role="alert" className="text-destructive">
                  {failure}
                </p>
              )}
              {line && ask === 'SEND' && (
                <Submit
                  label="기억으로 남기기"
                  name={name}
                  busy={busy}
                  blocked={!fits(fact) || marks.length === 0}
                  onPress={() => void submit(line, {})}
                />
              )}
              {line && ask === 'REPLACE' && memory && (
                <Submit
                  label="기억 바꾸기"
                  name={name}
                  busy={busy}
                  blocked={
                    !fits(fact) ||
                    marks.length === 0 ||
                    isUnchanged(fact, line.since, memory)
                  }
                  onPress={() => void submit(line, { replaces: memory.id })}
                />
              )}
              {(ask === 'WITHDRAW' || ask === 'CANCEL') && memory && (
                <Submit
                  label={
                    memory.state === 'WAITING' ? '요청 거두기' : '기억 취소'
                  }
                  name={name}
                  busy={busy}
                  onPress={() => void cancel(memory)}
                />
              )}
            </>
          )}
        </>
      )}
    </section>
  );
}

/** 보내는 동안에도 초점을 잃지 않게 disabled 대신 aria-disabled를 쓴다. */
const Submit = ({
  label,
  name,
  busy,
  blocked = false,
  onPress,
}: {
  label: string;
  /** 카드가 여럿일 때 어느 줄의 단추인지. */
  name: string;
  busy: boolean;
  blocked?: boolean;
  onPress: () => void;
}) => (
  <SmallButton
    className="self-start"
    aria-label={`${busy ? '보내는 중' : label}: ${name}`}
    aria-disabled={busy || blocked}
    onClick={() => {
      if (!busy && !blocked) onPress();
    }}
  >
    {busy ? '보내는 중…' : label}
  </SmallButton>
);

/** 지금 기억의 글과 상태, 쓰는 전문가. */
function NowText({ memory }: { memory: MeetingMemory }) {
  const { state, text, agents, startsOn } = memory;
  return (
    <div>
      {text !== null && (
        <p>
          {state === 'WAITING' ? '보낸 글' : '지금 기억'}: {quoted(text)}
          {startsOn && ` · ${startsOn}부터 적용`}
        </p>
      )}
      <Note>
        {[
          state === 'CHANGED'
            ? '그 뒤 바뀜'
            : memoryLabel({ ...memory, startsOn: null }),
          agents.length > 0 && markLabels(agents),
        ]
          .filter(Boolean)
          .join(' · ')}
      </Note>
    </div>
  );
}

/** 이 카드에서 바꾸거나 거둘 수 없는 기억. */
function stuckText({ state }: MeetingMemory, past: boolean): string {
  switch (state) {
    case 'WAITING':
      return `${past ? '지난 결정에서' : '이 줄에서'} 보낸 기억이 아직 옛 글로 승인을 기다려요. 보낸 사람이나 관리자가 거둘 수 있어요.`;
    case 'ELSEWHERE':
      return '이 방에서는 바꾸거나 취소할 수 없어요.';
    default:
      return `${past ? '지난 결정에서' : '이 줄에서'} 보낸 기억은 그대로 쓰여요. 틀렸으면 방 위쪽 [기억]에서 알려 주세요.`;
  }
}

function Cautions({ fact }: { fact: string }) {
  return (
    <>
      <Note>
        다른 방에서도 알아볼 수 있게 적어 주세요. 개인정보와 답변 말투에 대한
        부탁은 남기지 않는 것이 좋아요.
      </Note>
      <div role="status" className="empty:hidden">
        {cautionsOf(fact).map((caution) => (
          <p
            key={caution}
            className="rounded-md bg-amber-100 p-2 text-xs font-medium text-amber-900 dark:bg-amber-500/20 dark:text-amber-200"
          >
            {caution}
          </p>
        ))}
      </div>
    </>
  );
}
