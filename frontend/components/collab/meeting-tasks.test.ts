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
  isUnchanged,
  memoryLabel,
  moreTasks,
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
    const task = taskOf(at, words(), own, {
      at: { meetingId: 'm0', lineId: 'past-1' },
      memory: past,
    });
    expect(askOf(task)).toBe(ask);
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
    );
    expect(tasks.map(({ lineId, text }) => [lineId, text])).toEqual([
      ['n2', '둘째'],
    ]);
  });

  it('미룬 것은 지금 줄의 글로 고치고, 없어진 줄과 다시 물을 줄은 뺀다', () => {
    const task = (lineId: string, change: Partial<MemoryTask> = {}) => ({
      ...taskOf({ meetingId: 'm1', lineId }, words({ text: '옛 글' }), null),
      ...change,
    });
    const elsewhereTask = task('p1', { meetingId: 'm0' });
    const added = task('l2', { text: '새로 물을 것' });
    const now = savedMeeting([
      savedLine('l1', { text: '지금 글' }),
      savedLine('l2'),
    ]);
    const left = moreTasks(
      [task('l1'), task('l2'), task('gone'), elsewhereTask],
      [added],
      now,
    );
    expect(left.map(({ lineId, text }) => [lineId, text])).toEqual([
      ['l1', '지금 글'],
      ['p1', '옛 글'],
      ['l2', '새로 물을 것'],
    ]);
    // 기억을 남길 수 없는 방에서는 줄이 그대로 있어도 거둘지를 묻는다.
    const asking = task('l1', { line: null, memory: waiting() });
    expect(moreTasks([asking], [], now)).toEqual([]);
    expect(moreTasks([asking], [], { ...now, memorySavable: false })).toEqual([
      asking,
    ]);
    // 뺀 줄의 기억은 줄이 없어도 묻는다.
    const removed = task('gone', { line: null, memory: waiting() });
    expect(moreTasks([removed], [], now)).toEqual([removed]);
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
