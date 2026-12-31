/********************************************************
 파일명 : meeting-tasks.test.ts (components/collab)
 설 명 : 회의 기록(이슈 #620)의 줄과 기억 사이에서 물을 것을 정하는 규칙을 본다.
 *********************************************************/

import { afterEach, describe, expect, it, vi } from 'vitest';

import type { Meeting, MeetingMemory } from '@/lib/api/meetings';
import { type MeetingForm, savedForm, writtenLine } from './meeting-form';
import {
  type MemoryTask,
  askOf,
  cautionsOf,
  factOf,
  leftOf,
  isUnchanged,
  linesIn,
  memoryFor,
  memoryLabel,
  moreTasks,
  renewed,
  startOf,
  taskOf,
  tasksOf,
} from './meeting-tasks';
import {
  confirmed,
  ended,
  savedLine,
  savedMeeting,
  waiting,
  words,
} from './meeting-test-data';

afterEach(() => {
  vi.useRealTimers();
});

const at = { meetingId: 'm1', lineId: 'l1' };
const elsewhere = (change: Partial<MeetingMemory> = {}) =>
  confirmed({
    state: 'ELSEWHERE',
    text: null,
    agents: [],
    replaceable: false,
    cancellable: false,
    ...change,
  });

/** 다른 기억으로 바뀐 것을 따라온 쪽. 보낸 것이 아니라 취소할 수 없다. */
const followed = (change: Partial<MeetingMemory> = {}) =>
  confirmed({ state: 'CHANGED', cancellable: false, ...change });

const link = (lineId: string) => ({
  lineId,
  date: '2026-12-22',
  topic: '승인 기준',
  kind: 'DECIDED' as const,
  relation: 'CHANGED' as const,
  overlap: false,
});
const reading = (...lines: ReturnType<typeof savedLine>[]) =>
  linesIn([savedMeeting(lines)]);

describe('줄이 다룰 기억을 찾는다', () => {
  const line = savedLine('l3', { previous: link('l2') });
  const oldest = savedLine('l1', { memory: confirmed(), current: false });
  const middle = savedLine('l2', { previous: link('l1'), current: false });

  it.each([
    ['다시 이야기한 줄', { ...middle, kind: 'OPEN' as const }],
    ['반려된 줄', { ...middle, memory: ended({ state: 'REJECTED' }) }],
  ])('%s을 지나 더 앞의 결정까지 본다', (_name, passed) => {
    const found = memoryFor(reading(line, passed, oldest), line);
    expect(found).toMatchObject({ memory: { id: 'mem-1' }, ofPrevious: true });
  });

  it('가운데 줄이 지워졌어도 앞의 줄이 이 줄을 가리키면 이어진 것으로 본다', () => {
    const next = savedLine('l3');
    const room = reading(next, { ...oldest, later: link('l3') });
    expect(memoryFor(room, next).ofPrevious).toBe(true);
  });

  it('서로 가리키는 줄이 있어도 끝난다', () => {
    const loop = { ...middle, previous: link('l3') };
    expect(memoryFor(reading(line, loop), line).memory).toBeNull();
  });

  it('함께 쓰기로만 이은 다른 줄이 있으면 그 줄의 것으로 보지 않는다', () => {
    const other = (share: boolean) =>
      savedLine('l9', { memory: confirmed({ share }) });
    const moved = { ...oldest, memory: followed() };
    expect(
      [true, false].map(
        (share) =>
          memoryFor(reading(line, middle, moved, other(share)), line).taken,
      ),
    ).toEqual([false, true]);
  });
});

describe('이어지지 않은 두 줄 가운데 L이 X의 기억을 바꾼 뒤', () => {
  const x = savedLine('x', { text: '엑스', memory: followed() });
  const l = savedLine('l', { text: '엘', memory: confirmed() });
  const ids = (...gone: (typeof x)[]) =>
    leftOf(reading(x, l), gone).map(({ id }) => id);

  it('L을 빼면 취소를 묻고, X만 빼면 묻지 않는다', () => {
    expect(ids(l)).toEqual(['l']);
    expect(ids(x)).toEqual([]);
  });

  it('둘을 함께 빼면 보낸 줄에서 한 번만 묻는다', () => {
    expect(ids(x, l)).toEqual(['l']);
    expect(ids(l, x)).toEqual(['l']);
  });

  it('바뀐 기억을 따라온 줄만 함께 빼면 한 번은 알린다', () => {
    const y = savedLine('y', { memory: followed() });
    expect(leftOf(reading(x, y), [x, y]).map(({ id }) => id)).toEqual(['x']);
  });

  it('L을 잇는 결정은 그 기억을 바꾸고, X를 잇는 결정은 따로 보낸다', () => {
    const next = (id: string) => savedLine('n', { previous: link(id) });
    const past = (line: typeof x) => ({ ...line, current: false });
    expect(
      taskOf(reading(next('l'), x, past(l)), 'm1', next('l')),
    ).toMatchObject({ memory: { id: 'mem-1' }, ofPrevious: true });
    expect(
      taskOf(reading(next('x'), past(x), l), 'm1', next('x')),
    ).toMatchObject({ memory: null, taken: true });
  });

  it('X에서는 바꾸기를 묻지 않고 알리기만 한다', () => {
    const task = taskOf(reading(x, l), 'm1', x);
    expect([task.taken, askOf(task)]).toEqual([true, 'TELL']);
    // 직접 보낸 줄이 없으면 전처럼 바꿀 수 있다.
    expect(askOf(taskOf(reading(x), 'm1', x))).toBe('REPLACE');
    const y = savedLine('y', { memory: followed() });
    expect(askOf(taskOf(reading(x, y), 'm1', x))).toBe('REPLACE');
  });

  it('X의 글을 고쳐 남겨도 바꾸기를 묻지 않는다', () => {
    const before = savedMeeting([x]);
    const form = savedForm(before);
    form.topics[0].lines[0].text = '고친 엑스';
    const now = savedMeeting([{ ...x, text: '고친 엑스' }]);
    const other = savedMeeting([l], { id: 'm0' });
    expect(tasksOf(before, form, now, [before, other]).map(askOf)).toEqual([
      'TELL',
    ]);
  });
});

describe('기억의 글로 채운 칸', () => {
  const since = '2099-01-01';
  const line = (memory: MeetingMemory | null) =>
    savedLine('l1', { since, memory, previous: link('p1') });
  const past = savedLine('p1', {
    current: false,
    memory: confirmed({ id: 'M0', text: '지난 글' }),
  });
  const filled = (memory: MeetingMemory): MemoryTask => ({
    ...taskOf([], 'm1', line(memory)),
    fact: memory.text,
  });
  const seen = waiting({ id: 'M2', text: '다듬은 글' });
  const revived = confirmed({ id: 'M1', text: '옛 글' });
  const factAfter = (from: MemoryTask, memory: MeetingMemory | null) =>
    renewed(reading(line(memory), past), from, line(memory));

  it('거둔 뒤 이 줄의 앞선 기억이 되살아나도 다듬은 글을 둔다', () => {
    const next = factAfter(filled(seen), revived);
    expect(next).toMatchObject({ memory: { id: 'M1' }, fact: '다듬은 글' });
    // 되살아난 것을 두고 또 읽어도 옛 글이 들어오지 않는다.
    expect(factAfter(next, revived).fact).toBe('다듬은 글');
    expect(factAfter(filled(seen), { ...revived, state: 'CHANGED' }).fact).toBe(
      '다듬은 글',
    );
  });

  it('지난 결정의 기억이 되살아나도 다듬은 글을 둔다', () => {
    const next = factAfter(filled(seen), ended({ id: 'M2' }));
    expect(next).toMatchObject({
      memory: { id: 'M0' },
      ofPrevious: true,
      fact: '다듬은 글',
    });
    expect(factAfter(next, ended({ id: 'M2' })).fact).toBe('다듬은 글');
  });

  it('보던 기억이 이어진 것이면 새 글로 바꾼다', () => {
    // 고쳐 승인됐거나, 쓰이던 것이 다른 기억으로 바뀌었다.
    expect(
      factAfter(filled(seen), confirmed({ id: 'M2', text: '고쳐 승인' })).fact,
    ).toBe('고쳐 승인');
    expect(
      factAfter(
        filled(confirmed({ text: '보던 글' })),
        followed({ id: 'M9', text: '남이 바꾼 글' }),
      ).fact,
    ).toBe('남이 바꾼 글');
  });
});

describe('무엇을 물을지', () => {
  it.each<[string, MeetingMemory | null, MeetingMemory | null, string]>([
    ['보낸 적이 없으면 보낸다', null, null, 'SEND'],
    ['거뒀으면 다시 보낸다', ended(), null, 'SEND'],
    ['쓰이고 있으면 바꾼다', confirmed(), null, 'REPLACE'],
    ['내가 보낸 것이 기다리면 거둔다', waiting(), null, 'WITHDRAW'],
    [
      '남이 보낸 것이 기다리면 알리기만 한다',
      waiting({ cancellable: false }),
      null,
      'TELL',
    ],
    ['다른 조직의 것이면 알리기만 한다', elsewhere(), null, 'TELL'],
    ['지난 결정의 것이 쓰이면 바꾼다', null, confirmed(), 'REPLACE'],
    ['지난 결정의 것이 기다리면 거둔다', ended(), waiting(), 'WITHDRAW'],
    [
      '지난 결정의 것을 거둘 수 없어도 이 줄은 보낸다',
      null,
      waiting({ cancellable: false }),
      'SEND',
    ],
    ['지난 결정의 것이 다른 조직에 있으면 보낸다', null, elsewhere(), 'SEND'],
    // 이 줄의 것을 두고 지난 결정의 것을 바꾸려 하면 거절된다.
    ['이 줄의 것이 먼저다', waiting(), confirmed({ id: 'p' }), 'WITHDRAW'],
  ])('%s', (_name, own, past, ask) => {
    const line = savedLine('l1', { memory: own, previous: link('past-1') });
    const room = linesIn([
      savedMeeting([line]),
      savedMeeting([savedLine('past-1', { memory: past, current: false })], {
        id: 'm0',
      }),
    ]);
    expect(askOf(taskOf(room, 'm1', line))).toBe(ask);
  });
});

describe('남긴 뒤에 물을 것', () => {
  const edited = (
    before: Meeting,
    change: Partial<MeetingForm['topics'][number]['lines'][number]>,
  ): MeetingForm => {
    const form = savedForm(before);
    const [topic] = form.topics;
    return {
      ...form,
      topics: [{ ...topic, lines: [{ ...topic.lines[0], ...change }] }],
    };
  };
  const asked = (
    memory: MeetingMemory | null,
    form: Parameters<typeof edited>[1],
    now: Parameters<typeof savedLine>[1],
    change: Partial<Meeting> = {},
  ) => {
    const before = savedMeeting([savedLine('l1', { memory })], change);
    return tasksOf(
      before,
      edited(before, form),
      savedMeeting([savedLine('l1', { memory, ...now })], change),
      null,
    );
  };

  it('글이 바뀐 줄의 기억만 묻고, 이유나 전문가만 바뀐 줄은 묻지 않는다', () => {
    const [task] = asked(confirmed(), { text: '새 글' }, { text: '새 글' });
    expect(task).toMatchObject({ ...at, text: '새 글', fact: null });
    expect(askOf(task)).toBe('REPLACE');
    expect(
      asked(
        confirmed(),
        { reason: '까닭' },
        { reason: '까닭', agents: ['law'] },
      ),
    ).toEqual([]);
    expect(asked(ended(), { text: '새 글' }, { text: '새 글' })).toEqual([]);
  });

  it('시작일만 바뀌었으면 사람이 다듬어 둔 문장을 그대로 채운다', () => {
    const since = '2099-01-01';
    const memory = confirmed({ text: '다듬은 문장' });
    expect(asked(memory, { since }, { since })[0].fact).toBe('다듬은 문장');
  });

  it('정한 것이 아니게 됐거나 기억을 남길 수 없는 방이면 거둘지만 묻는다', () => {
    const [task] = asked(waiting(), { kind: 'TODO' }, { kind: 'TODO' });
    expect(askOf(task)).toBe('CANCEL');
    const [closed] = asked(
      confirmed(),
      { text: '새 글' },
      { text: '새 글' },
      { memorySavable: false },
    );
    expect(askOf(closed)).toBe('CANCEL');
  });

  it('뒤의 결정이 대신한 줄은 글을 고쳐도 기억을 묻지 않는다', () => {
    expect(
      asked(confirmed(), { text: '새 글' }, { text: '새 글', current: false }),
    ).toEqual([]);
  });

  it('고른 줄을 그사이 남이 먼저 보냈으면 빼지 않고 지금 상태를 보인다', () => {
    const before = savedMeeting([savedLine('l1')]);
    const tasks = tasksOf(
      before,
      edited(before, { remember: true }),
      savedMeeting([
        savedLine('l1', { memory: waiting({ cancellable: false }) }),
      ]),
      null,
    );
    expect(tasks.map(askOf)).toEqual(['TELL']);
  });

  it('새 줄은 보낸 순서로 짝짓는다', () => {
    const before = savedMeeting([]);
    const line = (text: string, remember: boolean) => ({
      ...writtenLine(),
      text,
      remember,
    });
    const form: MeetingForm = {
      ...savedForm(before),
      topics: [
        {
          id: 't',
          topic: '승인 기준',
          agents: ['fin'],
          lines: [
            { ...line('뺀 줄', true), removed: true },
            line('첫째', false),
            line('둘째', true),
          ],
        },
      ],
    };
    const tasks = tasksOf(
      before,
      form,
      savedMeeting([
        savedLine('n1', { text: '첫째' }),
        savedLine('n2', { text: '둘째' }),
      ]),
      null,
    );
    expect(tasks.map(({ lineId, text }) => [lineId, text])).toEqual([
      ['n2', '둘째'],
    ]);
  });

  it('미룬 것은 지금 줄의 글로 고치고, 없어진 줄과 다시 물을 줄은 뺀다', () => {
    const task = (lineId: string, change: Partial<MemoryTask> = {}) => ({
      ...taskOf([], 'm1', savedLine(lineId, { text: '옛 글' })),
      ...change,
    });
    const elsewhereTask = task('p1', { meetingId: 'm0' });
    const added = task('l2', { text: '새로 물을 것' });
    const now = savedMeeting([
      savedLine('l1', { text: '지금 글' }),
      savedLine('l2'),
    ]);
    const more = (tasks: MemoryTask[], at = now, more: MemoryTask[] = []) =>
      moreTasks(tasks, more, at, [at]);
    const left = more(
      [task('l1'), task('l2'), task('gone'), elsewhereTask],
      now,
      [added],
    );
    expect(left.map(({ lineId, text }) => [lineId, text])).toEqual([
      ['l1', '지금 글'],
      ['p1', '옛 글'],
      ['l2', '새로 물을 것'],
    ]);
    // 기억을 남길 수 없는 방에서는 줄이 그대로 있어도 거둘지를 묻는다.
    const asking = task('l1', { line: null, memory: waiting() });
    const held = savedMeeting([savedLine('l1', { memory: confirmed() })]);
    expect(more([asking], held)).toEqual([]);
    expect(more([asking], { ...held, memorySavable: false })).toMatchObject([
      { line: null, memory: { state: 'CONFIRMED' } },
    ]);
    // 뺀 줄의 기억은 줄이 없어도 묻는다.
    const removed = task('gone', { line: null, memory: waiting() });
    expect(more([removed])).toEqual([removed]);
    // 그사이 잇기를 끊었으면 지난 결정의 기억을 묻지 않는다. 읽지 못했으면 물으려던 대로 둔다.
    const past = task('l1', { memory: confirmed(), ofPrevious: true });
    expect(more([past])).toEqual([]);
    const still = savedMeeting([savedLine('l1', { previous: link('p1') })]);
    expect(moreTasks([past], [], still, null)).toHaveLength(1);
  });

  it('미룬 것이 다른 기록의 줄이면 글은 그대로 두고 기억만 새로 정한다', () => {
    // 목록은 바꾸기 전에 읽은 것이라 옛 글과 옛 종류가 들어 있다.
    const listed = (kind: 'DECIDED' | 'OPEN', memory: MeetingMemory | null) =>
      savedMeeting([savedLine('p1', { text: '옛 글', kind, memory })], {
        id: 'm0',
      });
    const task = {
      ...taskOf([], 'm0', savedLine('p1', { text: '새 글' })),
      memory: waiting(),
    };
    const more = (task: MemoryTask, before: Meeting) =>
      moreTasks([task], [], savedMeeting([]), [before]);
    expect(more(task, listed('OPEN', confirmed()))).toMatchObject([
      {
        text: '새 글',
        line: { text: '새 글' },
        memory: { state: 'CONFIRMED' },
      },
    ]);
    // 정한 것이 아니게 바꿔 거둘지 묻던 것이다.
    const cancelling = { ...task, line: null };
    expect(more(cancelling, listed('DECIDED', confirmed()))).toMatchObject([
      { text: '새 글', line: null, memory: { state: 'CONFIRMED' } },
    ]);
    expect(more(cancelling, listed('DECIDED', ended()))).toEqual([]);
  });

  it('가운데 줄이 지워진 이어짐은 남긴 뒤에도 잇고, 잇기를 끊었을 때만 끊는다', () => {
    const past = savedMeeting(
      [
        savedLine('p1', {
          current: false,
          memory: confirmed({ id: 'M0' }),
          later: link('l1'),
        }),
      ],
      { id: 'm0' },
    );
    const asks = (previous: ReturnType<typeof link> | null) => {
      const before = savedMeeting([savedLine('l1', { previous })]);
      return tasksOf(
        before,
        edited(before, { remember: true }),
        savedMeeting([savedLine('l1')]),
        [before, past],
      ).map(askOf);
    };
    expect(asks(null)).toEqual(['REPLACE']);
    expect(asks(link('p1'))).toEqual(['SEND']);
  });
});

describe('보낼 문장', () => {
  it('글에 안건 이름이 없으면 앞에 둔다', () => {
    expect(factOf(words())).toBe('승인 기준: 3,000만 원부터 승인한다');
    expect(factOf(words({ text: '승인 기준을 올린다' }))).toBe(
      '승인 기준을 올린다',
    );
  });

  it('오늘은 서버가 날을 세는 시간대로 보고, 시작한 날은 시작일로 보지 않는다', () => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date('2026-12-31T15:30:00Z'));
    expect(startOf('2027-01-01')).toBeNull();
    expect(startOf('2027-01-02')).toBe('2027-01-02');
    expect(startOf(null)).toBeNull();
    const memory = confirmed({ text: '글' });
    expect(isUnchanged(' 글 ', '2027-01-01', memory)).toBe(true);
    expect(isUnchanged('글', '2027-01-02', memory)).toBe(false);
  });

  it.each([
    ['담당자 번호는 010-1234-5678이다', '개인정보'],
    ['+82-10-1234-5678로 연락한다', '개인정보'],
    ['등록번호는 850612-1234567이다', '개인정보'],
    ['등록번호는 850612-5234567이다', '개인정보'],
    ['hong@example.com으로 보낸다', '개인정보'],
    ['존댓말로 말해줘', '답변 말투'],
    ['답변할 때 표를 써줘', '답변 말투'],
    ['짧게 답해줘', '답변 말투'],
    ['표로 보여줘', '답변 말투'],
    ['영어로 답변해줘', '답변 말투'],
    ['결론부터 말해줘', '답변 말투'],
    ['부드러운 말투로 써야 한다', '답변 말투'],
    ['답변은 영어로 해줘', '답변 말투'],
    ['답변을 짧게 해주세요', '답변 말투'],
    ['간단히 알려줘', '답변 말투'],
    ['요약해서 보여줘', '답변 말투'],
    ['표로 만들어줘', '답변 말투'],
    ['대표 번호는 02) 123-4567이다', '개인정보'],
    ['대표 번호는 (02) 123-4567이다', '개인정보'],
    ['담당자는 (010) 1234-5678이다', '개인정보'],
    ['고객센터는 1588-1234이다', '개인정보'],
    ['번호는 01012345678', '개인정보'],
  ])('알린다: %s', (fact, said) => {
    expect(cautionsOf(fact)).toHaveLength(1);
    expect(cautionsOf(fact)[0]).toContain(said);
  });

  it.each([
    '3,000만 원부터 재무실장이 승인한다',
    '2027-01-01부터 적용한다',
    '문의 답변은 2일 안에 보낸다',
    '계약서는 영어로 써야 한다',
    '표로 정리해 월말에 제출한다',
    '점검 결과는 표로 보여 준다',
    '연말투자 심의는 재무실장이 한다',
    '주말투입 인력은 3명으로 한다',
    '고객 문의에 답할 때는 담당자를 함께 적는다',
    '고객이 설명해 달라고 하면 담당자가 답한다',
    '거래처가 정리해 달라고 한 자료는 이틀 안에 보낸다',
    '예산은 1000000000원이다',
    '용역비 30000000000원',
    '500-1000-2000명',
    '한도는 1600-2000만 원이다',
  ])('알리지 않는다: %s', (fact) => {
    expect(cautionsOf(fact)).toEqual([]);
  });
});

it('기억의 상태를 말로 보인다', () => {
  expect(
    [
      waiting(),
      waiting({ share: true }),
      confirmed({ startsOn: '2099-01-01' }),
      confirmed({ share: true }),
      confirmed({ state: 'CHANGED', text: '바뀐 글' }),
      elsewhere(),
      ended(),
      ended({ state: 'EXPIRED' }),
      ended({ state: 'REJECTED' }),
      ended({ state: 'CANCELLED' }),
    ].map(memoryLabel),
  ).toEqual([
    '승인을 기다리는 중',
    '있던 기억을 함께 쓰게 해 달라고 요청함 · 승인을 기다리는 중',
    '기억으로 저장됨 · 2099-01-01부터 쓰임',
    '있던 기억을 함께 씀',
    "그 뒤 바뀜: '바뀐 글'",
    '다른 조직의 기억으로 승인됨',
    '요청을 거둠',
    '승인 기한이 지남',
    '승인되지 않음',
    '확정된 뒤 취소됨',
  ]);
});
