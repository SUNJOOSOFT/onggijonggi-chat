/********************************************************
 파일명 : meeting-tasks.ts (components/collab)
 설 명 : 회의 기록(이슈 #620)의 줄과 기억 사이에서 물을 것을 정하는 순수 함수. 무엇을 할 수 있는지는 서버가 준 기억의 지금 상태로만 정한다.
 *********************************************************/

import type { KnowledgeMark } from '@/lib/api/knowledge';
import type {
  Meeting,
  MeetingLine,
  MeetingLineRef,
  MeetingLineText,
  MeetingMemory,
} from '@/lib/api/meetings';
import { withoutDisguising } from '@/lib/chat/visible-text';
import { MARKS } from '@/lib/knowledge/documents';
import {
  type MeetingForm,
  linesOf,
  picksOf,
  replacementOf,
} from './meeting-form';
import { oneLine } from './room-memories';

/** 줄이 있는 곳. */
export interface LineAt {
  meetingId: string;
  lineId: string;
}

/** 줄 하나와 그 기억을 두고 사람에게 물을 것. */
export interface MemoryTask extends LineAt {
  topic: string;
  text: string;
  /** 기억으로 보낼 수 있는 지금의 줄. 뺐거나 정한 것이 아니게 됐거나, 거두기만 하려는 것이면 null이다. */
  line: Pick<MeetingLineText, 'topic' | 'text' | 'since' | 'agents'> | null;
  /** 이 줄이 바꾼 지난 결정. */
  previous: LineAt | null;
  /** 바꾸거나 거둘 기억. ofPrevious면 지난 결정에서 보낸 것이다. */
  memory: MeetingMemory | null;
  ofPrevious: boolean;
  /** 처음 채울 문장. null이면 줄의 글로 채운다. */
  fact: string | null;
}

/** 새로 보내기, 바꾸기, 거두고 다시 보내기, 거두거나 취소하기, 여기서는 할 수 없어 알리기만 하기. */
export type Ask = 'SEND' | 'REPLACE' | 'WITHDRAW' | 'CANCEL' | 'TELL';

/** 쓰이거나 승인을 기다리는가. 그렇지 않은 것은 없는 것과 같이 다시 보낼 수 있다. */
export const inUse = (memory: MeetingMemory | null): memory is MeetingMemory =>
  memory !== null &&
  ['WAITING', 'CONFIRMED', 'CHANGED', 'ELSEWHERE'].includes(memory.state);

/** 지난 결정의 기억을 두고 물어야 하는가. */
export const isPastAsked = (
  memory: MeetingMemory | null,
): memory is MeetingMemory => inUse(memory) && memory.state !== 'ELSEWHERE';

/**
 * 이 줄에서 보낸 것이 쓰이고 있으면 그것을 다룬다 — 그대로 두고 또 보내면 거절된다. 아니면 지난 결정의 기억을 본다.
 */
export function targetOf(
  own: MeetingMemory | null,
  past: MeetingMemory | null,
): Pick<MemoryTask, 'memory' | 'ofPrevious'> {
  return !inUse(own) && isPastAsked(past)
    ? { memory: past, ofPrevious: true }
    : { memory: own, ofPrevious: false };
}

export function askOf({ line, memory, ofPrevious }: MemoryTask): Ask {
  if (line === null) return memory?.cancellable ? 'CANCEL' : 'TELL';
  if (!inUse(memory)) return 'SEND';
  if (memory.replaceable) return 'REPLACE';
  if (memory.state === 'WAITING' && memory.cancellable) return 'WITHDRAW';
  // 지난 결정의 기억은 바꾸지 못해도 이 줄은 보낼 수 있다.
  return ofPrevious ? 'SEND' : 'TELL';
}

/** 새로 보내거나 다시 보낼 수 있는 줄인가. */
export const isSendable = (
  { memorySavable }: Meeting,
  { kind, current, memory }: Pick<MeetingLine, 'kind' | 'current' | 'memory'>,
) =>
  memorySavable &&
  kind === 'DECIDED' &&
  current &&
  (memory === null || memory.resendable);

export const taskOf = (
  at: LineAt,
  line: MeetingLineText,
  own: MeetingMemory | null,
  past: { at: LineAt; memory: MeetingMemory | null } | null = null,
): MemoryTask => ({
  meetingId: at.meetingId,
  lineId: at.lineId,
  topic: line.topic,
  text: line.text,
  line,
  previous: past?.at ?? null,
  ...targetOf(own, past?.memory ?? null),
  fact: null,
});

/** 거두거나 취소하기만 묻는다. */
export const cancelOf = (
  at: LineAt,
  line: MeetingLineText,
  memory: MeetingMemory | null,
): MemoryTask => ({ ...taskOf(at, line, memory), line: null });

// ------------------------------------------------------------------ 남긴 뒤에 물을 것

/** 글이 바뀐 줄의 기억. 저절로 바뀌지 않으므로 묻는다. */
function followUp(
  at: LineAt,
  before: MeetingLineText,
  after: MeetingLineText,
  memory: MeetingMemory | null,
  savable: boolean,
): MemoryTask | null {
  if (!inUse(memory)) return null;
  if (after.kind !== 'DECIDED')
    return before.kind === 'DECIDED' ? cancelOf(at, after, memory) : null;
  const sameText =
    oneLine(before.topic) === oneLine(after.topic) &&
    oneLine(before.text) === oneLine(after.text);
  if (sameText && (before.since || null) === after.since) return null;
  // 거둔 뒤 다시 보낼 수 없는 방이면 거둘지만 묻는다.
  if (!savable) return cancelOf(at, after, memory);
  // 시작일만 바뀌었으면 사람이 다듬어 둔 문장을 그대로 쓴다.
  return { ...taskOf(at, after, memory), fact: sameText ? memory.text : null };
}

/**
 * 남긴 뒤에 물을 것. 고른 줄, 글이 바뀌었거나 뺀 줄의 기억, 지난 결정의 기억이다. before와 form은 남기기 전의 것이고, 고친 것이 없어
 * 저장하지 않았으면 now도 before다.
 */
export function tasksOf(
  before: Meeting,
  form: MeetingForm,
  now: Meeting,
): MemoryTask[] {
  const tasks: (MemoryTask | null)[] = linesOf(form).map(({ line }, index) => {
    // 새 줄에는 보낼 때 id가 없다. 서버는 보낸 순서대로 돌려준다.
    const saved =
      line.from === 'SAVED'
        ? now.lines.find(({ id }) => id === line.id)
        : now.lines[index];
    if (!saved) return null;
    const at = { meetingId: now.id, lineId: saved.id };
    if (line.from === 'SAVED') {
      // 뒤의 결정이 대신한 줄이면 그 기억은 이제 뒤의 결정의 것이다.
      const asked =
        saved.current && line.base
          ? followUp(at, line.base, saved, saved.memory, now.memorySavable)
          : null;
      if (asked) return asked;
    }
    if (!now.memorySavable || saved.kind !== 'DECIDED') return null;
    const past = pastOf(line);
    if (past && isPastAsked(past.memory))
      return taskOf(at, saved, saved.memory, {
        at: { meetingId: past.meetingId, lineId: past.lineId },
        memory: past.memory,
      });
    // 그사이 남이 먼저 보냈어도 고른 것을 말없이 빼지 않고, 카드가 지금 상태를 보인다.
    return line.remember && saved.current
      ? taskOf(at, saved, saved.memory)
      : null;
  });
  const removed = form.topics
    .flatMap(({ lines }) => lines)
    .filter(({ from, removed }) => from === 'SAVED' && removed)
    .map(({ base }) => base as MeetingLine)
    .filter(
      ({ memory, current }) =>
        memory?.cancellable || (current && inUse(memory)),
    )
    .map((line) =>
      cancelOf({ meetingId: before.id, lineId: line.id }, line, line.memory),
    );
  const replaced = picksOf(before, form).map((line) => {
    const saved = line.saved as MeetingLineRef;
    return followUp(
      { meetingId: saved.meetingId, lineId: saved.lineId },
      saved,
      replacementOf(line, form.replaced[line.key].mine),
      saved.memory,
      now.memorySavable,
    );
  });
  return [...tasks, ...removed, ...replaced].filter((task) => task !== null);
}

/** 이은 지난 줄. 초안에만 있다. */
export const pastOf = ({
  linked,
  base,
}: Pick<
  MeetingForm['topics'][number]['lines'][number],
  'linked' | 'base'
>): MeetingLineRef | null =>
  linked && base && 'match' in base ? base.previous : null;

/** 쓰던 글이 남아 아직 묻지 못한 것에, 그 뒤 다시 남긴 것을 더한다. 묻지 못한 사이 줄이 없어졌으면 뺀다. */
export function moreTasks(
  tasks: MemoryTask[],
  added: MemoryTask[],
  now: Meeting,
): MemoryTask[] {
  const known = new Set(added.map(({ lineId }) => lineId));
  const left = tasks.flatMap((task) => {
    if (known.has(task.lineId)) return [];
    if (task.meetingId !== now.id) return [task];
    const line = now.lines.find(({ id }) => id === task.lineId);
    const decided = line?.kind === 'DECIDED';
    // 정한 줄로 돌아왔으면 거둘 까닭이 없다. 기억을 남길 수 없는 방에서는 정한 줄도 거둘지를 묻는다.
    if (task.line === null) return decided && now.memorySavable ? [] : [task];
    return decided
      ? [{ ...task, topic: line.topic, text: line.text, line }]
      : [];
  });
  return [...left, ...added];
}

// ------------------------------------------------------------------ 보낼 문장

/** 줄의 글만으로는 다른 방에서 무슨 말인지 모를 수 있어 안건 이름을 앞에 둔다. */
export const factOf = ({
  topic,
  text,
}: Pick<MeetingLineText, 'topic' | 'text'>) =>
  text.includes(topic) ? text : `${topic}: ${text}`;

/** 앞으로 시작할 날이면 그날, 이미 시작했으면 null. 서버가 날을 세는 시간대로 본다. */
export function startOf(since: string | null): string | null {
  const today = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Seoul',
  }).format(new Date());
  return since !== null && since > today ? since : null;
}

/** 이 문장으로 바꿔도 달라지는 것이 없는가. 서버는 그런 바꾸기를 늘 거절한다. */
export const isUnchanged = (
  fact: string,
  since: string | null,
  memory: MeetingMemory,
) => oneLine(fact) === memory.text && startOf(since) === memory.startsOn;

/** 옛 기억을 쓰던 전문가까지 더한, 바꾼 기억을 쓸 전문가. */
export function together(
  old: readonly KnowledgeMark[],
  more: readonly KnowledgeMark[],
): KnowledgeMark[] {
  const all = MARKS.filter((mark) => old.includes(mark) || more.includes(mark));
  return all.includes('common') ? ['common'] : all;
}

const CONTACT =
  /\d{6}[- ]?[1-8]\d{6}|(?:\+82[- ]?|0)\d{1,2}[-. )]?\d{3,4}[-. ]?\d{4}|[\w.+-]+@[\w-]+\.[\w.]+/;
const STYLE =
  /말투|존댓말|반말|(답|답변|대답)할 때|(답|답변|대답|말|설명|정리)해\s*(줘|주세요|달라)|(짧게|길게|표로|영어로|쉽게)\s*(보여|알려|써)\s*(줘|주세요|달라)/;

/** 기억에 남기지 않는 것이 좋아 보이는 글. 글의 모양만 보므로 막지 않고 알린다. */
export const cautionsOf = (fact: string): string[] => [
  ...(CONTACT.test(fact)
    ? [
        '전화번호, 주민등록번호, 이메일 같은 개인정보가 들어 있는 것 같아요. 그대로 보낼지 확인해 주세요.',
      ]
    : []),
  ...(STYLE.test(fact)
    ? [
        '답변 말투나 방식에 대한 부탁 같아요. 기억에는 일의 기준이나 사실을 남겨 주세요.',
      ]
    : []),
];

// ------------------------------------------------------------------ 상태의 말

export function memoryLabel(memory: MeetingMemory): string {
  const { state, share, startsOn } = memory;
  const starts = startsOn ? ` · ${startsOn}부터 쓰임` : '';
  switch (state) {
    case 'WAITING':
      return share
        ? '있던 기억을 함께 쓰게 해 달라고 요청함 · 승인을 기다리는 중'
        : '승인을 기다리는 중';
    case 'CONFIRMED':
      return `${share ? '있던 기억을 함께 씀' : '기억으로 저장됨'}${starts}`;
    case 'CHANGED':
      return `그 뒤 바뀜: '${withoutDisguising(memory.text ?? '')}'${starts}`;
    case 'ELSEWHERE':
      return '다른 조직의 기억으로 승인됨';
    case 'WITHDRAWN':
      return '요청을 거둠';
    case 'EXPIRED':
      return '승인 기한이 지남';
    case 'REJECTED':
      return '승인되지 않음';
    default:
      return '확정된 뒤 취소됨';
  }
}
