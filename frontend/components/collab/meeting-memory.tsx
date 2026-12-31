/********************************************************
 파일명 : meeting-memory.tsx (components/collab)
 설 명 : 회의 기록(이슈 #620)의 줄 하나를 기억으로 보내거나, 보낸 기억을 바꾸고 거두는 카드. 창과 목록이 함께 쓴다. 거절되면 지금 상태를 다시
 읽어 물을 것을 새로 정하고, 사람이 누르기 전에는 아무것도 보내지 않는다.
 *********************************************************/

import { useEffect, useRef, useState } from 'react';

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
  readMeeting,
  sendMeetingMemory,
} from '@/lib/api/meetings';
import { cancelThreadMemory } from '@/lib/api/thread-memories';
import { withoutDisguising } from '@/lib/chat/visible-text';
import { MARKS, markLabels } from '@/lib/knowledge/documents';
import { Note, SmallButton } from './meeting-lines';
import {
  type LineAt,
  type MemoryTask,
  askOf,
  cautionsOf,
  factOf,
  inUse,
  isUnchanged,
  memoryLabel,
  startOf,
  targetOf,
  together,
} from './meeting-tasks';
import { SimilarChoices, quoted, whoRewrites } from './memory-choice';
import { TextField, fits, oneLine } from './room-memories';

const LINE_GONE = '그사이 이 줄이 지워졌어요.';
const SEE_MEMORIES = '방 위쪽 [기억]에서 지금 상태를 확인해 주세요.';
/** 서버는 아래 까닭을 모두 이 코드 하나로 거절한다. */
const MEMORY_CONFLICT =
  '기억이 그사이 바뀌었거나 같은 문장의 기억이 이미 있어요. 지금 상태를 확인하고 다시 보내 주세요.';

const messageOf = (cause: unknown) =>
  cause instanceof Error ? cause.message : '잠시 후 다시 시도해 주세요.';

/** 줄과 그 기억을 다시 읽어 물을 것을 새로 정한다. 줄이 없어졌으면 null이다. */
async function reread(
  threadId: string,
  task: MemoryTask,
): Promise<MemoryTask | null> {
  const lineAt = async ({ meetingId, lineId }: LineAt) =>
    (await readMeeting(threadId, meetingId)).lines.find(
      ({ id }) => id === lineId,
    );
  const line = await lineAt(task);
  if (!line) return null;
  if (task.line === null || line.kind !== 'DECIDED')
    return { ...task, line: null, memory: line.memory, ofPrevious: false };
  const past =
    task.previous && !inUse(line.memory) ? await lineAt(task.previous) : null;
  return { ...task, line, ...targetOf(line.memory, past?.memory ?? null) };
}

const sameMemory = (a: MeetingMemory | null, b: MeetingMemory | null) =>
  a?.id === b?.id && a?.status === b?.status && a?.state === b?.state;

export function MemoryTaskCard({
  threadId,
  task: given,
  focus = false,
  onChanged,
  onDone,
}: {
  threadId: string;
  /** 처음 물을 것. 그 뒤에는 카드가 다시 읽은 것을 따른다. */
  task: MemoryTask;
  /** 열리면 첫 칸으로 초점을 옮긴다. */
  focus?: boolean;
  /** 기억이 바뀌었거나 바뀐 것을 알게 됐다. */
  onChanged: () => void;
  /** 더 물을 것이 없다. */
  onDone?: (message: string) => void;
}) {
  const [task, setTask] = useState(given);
  // 고치기 전에는 줄의 글과 전문가를 따른다.
  const [written, setWritten] = useState<string | null>(null);
  const [chosen, setChosen] = useState<KnowledgeMark[] | null>(null);
  const [similar, setSimilar] = useState<SimilarMemory[] | null>(null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState('');
  const [failure, setFailure] = useState('');
  const [done, setDone] = useState(false);
  const card = useRef<HTMLElement>(null);
  const acted = useRef(false);
  const send = useResend();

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
  // 누른 단추가 사라져 초점을 잃었으면 카드로 옮긴다. 그사이 다른 곳에서 쓰고 있으면 빼앗지 않는다.
  useEffect(() => {
    if (busy || !acted.current) return;
    acted.current = false;
    const active = document.activeElement;
    if (!active || active === document.body) card.current?.focus();
  }, [busy]);

  function finish(message: string) {
    setDone(true);
    setNotice(message);
    onChanged();
    onDone?.(message);
  }

  async function act(work: () => Promise<void>) {
    if (busy) return;
    acted.current = true;
    setBusy(true);
    setNotice('');
    setFailure('');
    try {
      await work();
    } finally {
      setBusy(false);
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

  async function refused(cause: MeetingError) {
    const next = await reread(threadId, task).catch(() => undefined);
    if (next === undefined) {
      setFailure(messageOf(cause));
      return;
    }
    onChanged();
    setSimilar(null);
    if (next === null) {
      setTask({
        ...task,
        line: null,
        memory: task.ofPrevious ? null : task.memory,
        ofPrevious: false,
      });
      setFailure(LINE_GONE);
      return;
    }
    setTask(next);
    if (next.line === null)
      setFailure('그사이 이 줄이 정한 것이 아니게 됐어요.');
    else if (
      inUse(next.memory) &&
      !next.ofPrevious &&
      !sameMemory(next.memory, task.memory)
    )
      setFailure(
        `그사이 이 줄의 기억이 바뀌었어요: ${memoryLabel(next.memory)}`,
      );
    else if (cause.code === 'MEMORY_STATE_CONFLICT')
      setFailure(MEMORY_CONFLICT);
    else if (cause.code === 'MEETING_STATE_CONFLICT')
      setFailure(
        '그사이 이 줄이나 기록이 바뀌었어요. 지금 글을 확인하고 다시 보내 주세요.',
      );
    else setFailure(messageOf(cause));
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
      const next = await reread(threadId, task).catch(() => undefined);
      if (refusal === null) {
        // 거둔 요청이 앞서 보낸 기억을 바꾸려던 것이었으면 그 기억이 다시 보인다.
        setTask(
          next ?? {
            ...task,
            line: next === null ? null : task.line,
            memory: null,
            ofPrevious: false,
          },
        );
        if (next === null) finish(`${said} ${LINE_GONE}`);
        else {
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
      setTask(next);
      onChanged();
      if (sameMemory(next.memory, target)) setFailure(messageOf(refusal));
      else if (!inUse(next.memory) && task.line === null)
        finish(
          next.memory
            ? `이미 끝난 기억이에요: ${memoryLabel(next.memory)}`
            : '이미 끝난 기억이에요.',
        );
      else
        setFailure(
          next.memory
            ? `그사이 상태가 바뀌었어요: ${memoryLabel(next.memory)}`
            : '그사이 상태가 바뀌었어요.',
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
      <p className="font-medium">{name}</p>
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
              <p>{stuckText(memory, false)}</p>
            </>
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
                value={fact}
                busy={busy}
                onChange={(text) => {
                  setWritten(text);
                  // 무엇과 비슷한지가 달라진다.
                  setSimilar(null);
                }}
              />
              {task.fact !== null &&
                fact === task.fact &&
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
                  busy={busy}
                  blocked={!fits(fact) || marks.length === 0}
                  onPress={() => void submit(line, {})}
                />
              )}
              {line && ask === 'REPLACE' && memory && (
                <Submit
                  label="기억 바꾸기"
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
  busy,
  blocked = false,
  onPress,
}: {
  label: string;
  busy: boolean;
  blocked?: boolean;
  onPress: () => void;
}) => (
  <SmallButton
    className="self-start"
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
