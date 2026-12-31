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

/** 이 방의 남긴 줄과 그 줄이 든 기록. */
export interface RoomLine {
  meetingId: string;
  line: MeetingLine;
}

/** 줄이 다룰 기억. */
interface Held {
  /** 바꾸거나 거둘 기억. ofPrevious면 지난 결정에서 보낸 것이다. */
  memory: MeetingMemory | null;
  ofPrevious: boolean;
  /** 이 줄이나 지난 결정의 기억이 이미 다른 줄의 것이 됐다. 바꾸지 않는다. */
  taken: boolean;
}

/** 줄 하나와 그 기억을 두고 사람에게 물을 것. */
export interface MemoryTask extends LineAt, Held {
  topic: string;
  text: string;
  /** 기억으로 보낼 수 있는 지금의 줄. 뺐거나 정한 것이 아니게 됐거나, 거두기만 하려는 것이면 null이다. */
  line: Pick<MeetingLineText, 'topic' | 'text' | 'since' | 'agents'> | null;
  /** 처음 채울 기억의 글. null이면 줄의 글로 채운다. */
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

export const linesIn = (meetings: Meeting[]): RoomLine[] =>
  meetings.flatMap(({ id, lines }) =>
    lines.map((line) => ({ meetingId: id, line })),
  );

/** 그 줄에서 보낸 그대로인가. 함께 쓰거나 바뀐 뒤를 따라온 것은 다른 곳에서 온 것일 수 있다. */
const isSentHere = ({ share, state }: MeetingMemory) =>
  !share && state !== 'CHANGED';

/** 같은 기억을 쓰는, mine이 아닌 지금 줄들의 기억. */
const elsewhereIn = (
  room: RoomLine[],
  memory: MeetingMemory,
  mine: ReadonlySet<string>,
) =>
  room.flatMap(({ line }) =>
    line.current &&
    !mine.has(line.id) &&
    inUse(line.memory) &&
    line.memory.id === memory.id
      ? [line.memory]
      : [],
  );

/** 줄에서 본 이 기억이 다른 줄의 것인가. 그 줄이 직접 보낸 것이면 따라온 줄이 있어도 그 줄의 것이다. */
const isOthers = (
  room: RoomLine[],
  memory: MeetingMemory,
  mine: ReadonlySet<string>,
) =>
  !isSentHere(memory) &&
  elsewhereIn(room, memory, mine).some(({ share }) => !share);

/** 이 줄의 기억이 다른 줄의 글로 바뀌었는가. 여기서 또 바꾸면 그 줄의 것을 덮는다. */
const isMoved = (room: RoomLine[], id: string, memory: MeetingMemory | null) =>
  memory?.state === 'CHANGED' &&
  elsewhereIn(room, memory, new Set([id])).some(isSentHere);

/**
 * 이 줄이 다룰 기억을 찾는 한 곳. 이 줄에서 보낸 것이 쓰이고 있으면 그것이다 — 그대로 두고 또 보내면 거절된다. 아니면 이어진 지난 줄을
 * 거슬러 올라가 처음 만나는, 쓰이거나 기다리는 기억이다. 서버도 안 정한 줄을 지나 앞의 결정까지 대신한 것으로 본다(MeetingLines.after).
 */
export function memoryFor(room: RoomLine[], line: MeetingLine): Held {
  const own = { memory: line.memory, ofPrevious: false, taken: false };
  if (inUse(line.memory))
    return { ...own, taken: isMoved(room, line.id, line.memory) };
  // 가운데 줄이 지워졌으면 previous가 비고, 앞의 줄이 later로 이 줄을 가리킨다.
  const before = ({ id, previous }: MeetingLine) =>
    room.find((each) =>
      previous
        ? each.line.id === previous.lineId
        : each.line.later?.lineId === id,
    )?.line;
  const seen = new Set([line.id]);
  let past = before(line);
  while (past && !seen.has(past.id)) {
    seen.add(past.id);
    if (isPastAsked(past.memory))
      return isOthers(room, past.memory, seen)
        ? { ...own, taken: true }
        : { memory: past.memory, ofPrevious: true, taken: false };
    past = before(past);
  }
  return own;
}

export function askOf({ line, memory, ofPrevious, taken }: MemoryTask): Ask {
  if (line === null) return memory?.cancellable ? 'CANCEL' : 'TELL';
  if (!inUse(memory)) return 'SEND';
  if (taken) return 'TELL';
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

const ownTask = (
  at: LineAt,
  line: MeetingLineText,
  memory: MeetingMemory | null,
): MemoryTask => ({
  meetingId: at.meetingId,
  lineId: at.lineId,
  topic: line.topic,
  text: line.text,
  line,
  memory,
  ofPrevious: false,
  taken: false,
  fact: null,
});

/** 줄을 보내거나, 그 줄이 다룰 기억을 바꾼다. */
export const taskOf = (
  room: RoomLine[],
  meetingId: string,
  line: MeetingLine,
): MemoryTask => ({
  ...ownTask({ meetingId, lineId: line.id }, line, line.memory),
  ...memoryFor(room, line),
});

/** 거두거나 취소하기만 묻는다. */
export const cancelOf = (
  at: LineAt,
  line: MeetingLineText,
  memory: MeetingMemory | null,
): MemoryTask => ({ ...ownTask(at, line, memory), line: null });

/**
 * 기억의 글로 채웠던 칸에 둘 글. 보던 기억이 고쳐 승인됐거나 다른 기억으로 바뀌었으면 그 글로 바꾼다. 거둬서 되살아난 옛 기억이면 두던 글을
 * 둔다 — 사람이 이번 결정에 맞게 다듬은 것이고, 옛 글을 넣으면 옛 결정이 새 시작일로 저장된다.
 */
function factAfter({ fact, memory }: MemoryTask, next: Held): string | null {
  if (fact === null || fact !== memory?.text) return fact;
  const follows =
    !next.ofPrevious &&
    (next.memory?.id === memory.id ||
      (memory.state !== 'WAITING' && next.memory?.state === 'CHANGED'));
  return follows ? (next.memory?.text ?? fact) : fact;
}

/** 지금의 줄과 기억으로 새로 정한다. */
export function renewed(
  room: RoomLine[],
  task: MemoryTask,
  line: MeetingLine,
): MemoryTask {
  if (task.line === null || line.kind !== 'DECIDED')
    return cancelOf(task, line, line.memory);
  const next = taskOf(room, task.meetingId, line);
  return { ...next, fact: factAfter(task, next) };
}

// ------------------------------------------------------------------ 남긴 뒤에 물을 것

/** 글이 바뀐 줄의 기억. 저절로 바뀌지 않으므로 묻는다. */
function followUp(
  room: RoomLine[],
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
  return {
    ...ownTask(at, after, memory),
    taken: isMoved(room, at.lineId, memory),
    fact: sameText ? memory.text : null,
  };
}

/** 목록을 읽지 못했을 때 창이 아는 지난 줄. */
const knownLines = ({ id, lines, draft }: Meeting): RoomLine[] => [
  ...lines.map((line) => ({ meetingId: id, line })),
  ...draft
    .flatMap(({ saved, previous }) => [saved, previous])
    .filter((ref) => ref !== null)
    .map((ref) => ({
      meetingId: ref.meetingId,
      line: {
        ...ref,
        id: ref.lineId,
        written: false,
        current: true,
        previous: null,
        later: null,
        closed: null,
      },
    })),
];

/** 남기기 전에 읽은 줄에 방금 남긴 기록을 얹는다. */
const withSaved = (room: RoomLine[], now: Meeting): RoomLine[] => {
  const linked = new Set(
    room
      .filter(({ line }) => line.previous !== null)
      .map(({ line }) => line.id),
  );
  // 이어져 있던 것을 남기며 끊은 줄. 가운데 줄이 지워져 처음부터 previous가 없던 줄은 앞 줄의 later로 이어져 있다.
  const cut = new Set(
    now.lines
      .filter(({ id, previous }) => previous === null && linked.has(id))
      .map(({ id }) => id),
  );
  return [
    ...room
      .filter(({ meetingId }) => meetingId !== now.id)
      .map((each) =>
        cut.has(each.line.later?.lineId ?? '')
          ? { ...each, line: { ...each.line, later: null } }
          : each,
      ),
    ...linesIn([now]),
  ];
};

/**
 * 남긴 뒤에 물을 것. 고른 줄, 글이 바뀌었거나 뺀 줄의 기억, 지난 결정의 기억이다. before와 form은 남기기 전의 것이고, 고친 것이 없어
 * 저장하지 않았으면 now도 before다. listed는 남기기 직전에 읽은 방의 기록이고, 읽지 못했으면 null이다.
 */
export function tasksOf(
  before: Meeting,
  form: MeetingForm,
  now: Meeting,
  listed: Meeting[] | null,
): MemoryTask[] {
  const held = listed ? linesIn(listed) : knownLines(before);
  const heldLine = (id: string) =>
    held.find(({ line }) => line.id === id)?.line;
  const room = withSaved(held, now);
  const tasks: (MemoryTask | null)[] = linesOf(form).map(({ line }, index) => {
    // 새 줄에는 보낼 때 id가 없다. 서버는 보낸 순서대로 돌려준다.
    const saved =
      line.from === 'SAVED'
        ? now.lines.find(({ id }) => id === line.id)
        : now.lines[index];
    // 뒤의 결정이 대신한 줄이면 그 기억은 이제 뒤의 결정의 것이다.
    if (!saved?.current) return null;
    const at = { meetingId: now.id, lineId: saved.id };
    if (line.from === 'SAVED' && line.base) {
      const asked = followUp(
        room,
        at,
        line.base,
        saved,
        saved.memory,
        now.memorySavable,
      );
      if (asked) return asked;
    }
    if (!now.memorySavable || saved.kind !== 'DECIDED') return null;
    const task = taskOf(room, now.id, saved);
    // 물어보겠다고 한 기억이 그사이 다른 줄의 것이 됐으면 말없이 빼지 않는다.
    const promised = task.taken && isPastAsked(pastOf(line)?.memory ?? null);
    const linked = line.from !== 'SAVED' && task.ofPrevious;
    // 고른 줄을 그사이 남이 먼저 보냈어도 카드가 지금 상태를 보인다.
    return line.remember || linked || promised ? task : null;
  });
  const gone = form.topics
    .flatMap(({ lines }) => lines)
    .filter(({ from, removed }) => from === 'SAVED' && removed)
    .map(({ base }) => base as MeetingLine)
    .map((base) => heldLine(base.id) ?? base);
  const removed = leftOf(held, gone).map((line) =>
    cancelOf({ meetingId: before.id, lineId: line.id }, line, line.memory),
  );
  const replaced = picksOf(before, form).map((line) => {
    const saved = line.saved as MeetingLineRef;
    const past = heldLine(saved.lineId);
    if (past && !past.current) return null;
    return followUp(
      room,
      { meetingId: saved.meetingId, lineId: saved.lineId },
      saved,
      replacementOf(line, form.replaced[line.key].mine),
      past ? past.memory : saved.memory,
      now.memorySavable,
    );
  });
  return [...tasks, ...removed, ...replaced].filter((task) => task !== null);
}

/**
 * 함께 없어질 줄 가운데 남을 기억을 취소할지 물을 줄. 남는 줄이 보낸 기억은 그 줄의 것이라 묻지 않는다. 같은 기억이면 직접 보낸 줄에서 한 번만
 * 묻는다.
 */
export function leftOf(room: RoomLine[], gone: MeetingLine[]): MeetingLine[] {
  const mine = new Set(gone.map(({ id }) => id));
  const found = new Map<string, MeetingLine>();
  for (const line of gone) {
    const { memory, current } = line;
    if (!inUse(memory) || !(memory.cancellable || current)) continue;
    if (isOthers(room, memory, mine)) continue;
    if (!found.has(memory.id) || isSentHere(memory)) found.set(memory.id, line);
  }
  return [...found.values()];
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

/**
 * 쓰던 글이 남아 아직 묻지 못한 것에, 그 뒤 다시 남긴 것을 더한다. 묻지 못한 것은 지금의 줄로 새로 정하고, 줄이 없어졌거나 그사이 잇기를
 * 끊어 물을 까닭이 없어졌으면 뺀다.
 */
export function moreTasks(
  tasks: MemoryTask[],
  added: MemoryTask[],
  now: Meeting,
  listed: Meeting[] | null,
): MemoryTask[] {
  const known = new Set(added.map(({ lineId }) => lineId));
  const room = withSaved(linesIn(listed ?? []), now);
  const left = tasks.flatMap((task) => {
    if (known.has(task.lineId)) return [];
    const line = room.find((each) => each.line.id === task.lineId)?.line;
    if (!line)
      return task.line === null || task.meetingId !== now.id ? [task] : [];
    // 다른 기록의 줄은 목록을 읽은 뒤에 바꿔 남겼다. 글과 종류는 물으려던 것이 맞고 기억만 새로 본다.
    const other = task.meetingId !== now.id;
    const decided = other ? task.line !== null : line.kind === 'DECIDED';
    const next = other
      ? {
          ...renewed(room, task, decided ? { ...line, kind: 'DECIDED' } : line),
          topic: task.topic,
          text: task.text,
          line: task.line,
        }
      : renewed(room, task, line);
    if (task.line === null)
      // 정한 줄로 돌아왔으면 거둘 까닭이 없다. 기억을 남길 수 없는 방에서는 정한 줄도 거둘지를 묻는다.
      return (decided && now.memorySavable) || !inUse(next.memory)
        ? []
        : [next];
    if (!decided || !line.current) return [];
    // 지난 줄을 읽지 못했으면 물으려던 것을 그대로 둔다.
    if (listed === null && task.ofPrevious && line.previous)
      return [{ ...task, topic: line.topic, text: line.text, line }];
    const asked = task.ofPrevious || task.taken;
    return asked && !next.ofPrevious && !next.taken && !inUse(next.memory)
      ? []
      : [next];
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

// 앞뒤에 숫자가 이어지면 큰 금액이나 번호의 일부다.
const CONTACT = new RegExp(
  [
    /(^|\D)\d{6}[- ]?[1-8]\d{6}(?!\d)/,
    /(^|\D)(\+82[- ]?|0)\d{1,2}(\)\s?|[-. ])?\d{3,4}[-. ]?\d{4}(?!\d)/,
    // 1588 같은 대표번호. "1600-2000만 원"은 금액이다.
    /(^|\D)1(5(22|33|44|66|77|88|99)|6(00|44|61|66|70|88)|8(00|11|33|55|77|99))-\d{4}(?!\d|\s?[만억천원명개])/,
    /[\w.+-]+@[\w-]+\.[\w.]+/,
  ]
    .map(({ source }) => source)
    .join('|'),
);
// "답할 때는", "해 달라고"는 부탁이 아니라 일하는 규칙이나 남의 말을 옮긴 것이다.
const STYLE = new RegExp(
  [
    /(^|[^가-힣])(말투|존댓말|반말)/,
    /(답|답변|대답)할 때(?!에?는)/,
    /(답|답변|대답|말|설명|정리|요약)해\s*(줘|주세요|달라(?!고))/,
    /(짧게|길게|간단히|간단하게|쉽게|자세히|자세하게|표로|영어로|한국어로|요약해서?)\s*(답변?|대답|설명|정리)?\s*(해|보여|알려|써|만들어|말해|적어)\s*(줘|주세요|달라(?!고))/,
  ]
    .map(({ source }) => source)
    .join('|'),
);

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
