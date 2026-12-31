// @vitest-environment jsdom

/********************************************************
 파일명 : meeting-records.test.tsx (components/collab)
 설 명 : 방 위쪽의 회의 기록 목록(이슈 #620) — 기록을 보이고, 안건을 닫고 다시 열고, 기록을 지우고, 목록에서 고치기 창을 여는 것을 본다.
 *********************************************************/

import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';

import { authFetch } from '@/lib/api/http';
import type { Meeting } from '@/lib/api/meetings';
import { MeetingDialog } from './meeting-dialog';
import { MeetingRecordsButton } from './meeting-records';
import {
  confirmed,
  ended,
  savedLine,
  savedMeeting,
  waiting,
} from './meeting-test-data';
import { useMeetings } from './use-meetings';

vi.mock('@/lib/api/http', () => ({ authFetch: vi.fn() }));
vi.mock('sonner', () => ({ toast: { success: vi.fn() } }));

const fetched = vi.mocked(authFetch);
let listed: Response | null = null;
let queue: (Response | (() => Promise<Response>))[] = [];
const lists = new Set<Response>();
const list = (...meetings: Meeting[]) => {
  const response = Response.json({ meetings });
  lists.add(response);
  return response;
};
const conflict = () =>
  Response.json({ error: { code: 'MEETING_STATE_CONFLICT' } }, { status: 409 });
/** 응답을 온 순서대로 준다. 목록의 차례가 아닌데 목록을 읽으면 앞의 목록을 다시 준다. */
const replies = (...values: typeof queue) => {
  queue.push(...values);
};
const calls = (method: string) =>
  fetched.mock.calls.filter(([, init]) => (init?.method ?? 'GET') === method);

/** 방 화면처럼 헤더의 버튼과 답변의 버튼, 창을 함께 둔다. */
function Room({ writable }: { writable: boolean }) {
  const meetings = useMeetings();
  const ref = meetings.refOf({
    id: 'a1',
    meeting: { id: 'm1', status: 'SAVED' },
  });
  return (
    <>
      <MeetingRecordsButton
        threadId="room-1"
        writable={writable}
        meetings={meetings}
      />
      <button type="button" onClick={() => meetings.showRecords('m1')}>
        {ref ? '답변: 남김' : '답변: 없음'}
      </button>
      {meetings.target && (
        <MeetingDialog
          threadId="room-1"
          target={meetings.target}
          onChanged={meetings.changed}
          onClose={meetings.close}
        />
      )}
    </>
  );
}

const button = (name: string | RegExp) => screen.getByRole('button', { name });
const press = async (element: HTMLElement) => {
  element.focus();
  await act(async () => fireEvent.click(element));
};
async function open(
  meetings: Meeting[],
  { from = '이 방의 회의 기록', writable = true } = {},
) {
  replies(list(...meetings));
  render(<Room writable={writable} />);
  const opener = button(from);
  await press(opener);
  await waitFor(() => expect(screen.queryByText('불러오는 중…')).toBeNull());
  return opener;
}
const cards = () => screen.getAllByRole('region');
const focused = () => document.activeElement;

const openLine = savedLine('l2', {
  topic: '송년회',
  kind: 'OPEN',
  text: '날짜를 정한다',
  agents: [],
});
const mine = savedMeeting(
  [savedLine('l1', { reason: '작년과 같게' }), openLine],
  { deletable: true },
);
const closedMine: Meeting = {
  ...mine,
  version: 3,
  updatedBy: '박지훈 과장',
  updatedAt: '2026-12-30T02:00:00Z',
  lines: [
    mine.lines[0],
    {
      ...openLine,
      current: false,
      closed: { by: '박지훈 과장', at: '2026-12-30T02:00:00Z' },
    },
  ],
};
const deleted = savedMeeting([], {
  status: 'DELETED',
  version: 3,
  deletedBy: '박지훈 과장',
  deletedAt: '2026-12-30T02:00:00Z',
});

beforeEach(() => {
  vi.resetAllMocks();
  queue = [];
  listed = null;
  fetched.mockImplementation(async (url, init) => {
    const isList =
      /\/meetings$/.test(String(url)) && (init?.method ?? 'GET') === 'GET';
    const next = queue[0];
    if (isList && next instanceof Response && !lists.has(next) && listed)
      return listed.clone();
    if (isList && !next && listed) return listed.clone();
    queue.shift();
    if (typeof next === 'function') return next();
    if (isList) listed = (next as Response).clone();
    return next as Response;
  });
});
afterEach(cleanup);

it('기록이 없으면 남기는 법을 알린다', async () => {
  await open([]);
  screen.getByText(
    '아직 남긴 회의 기록이 없어요. 회의록을 부탁하면 남길 수 있어요.',
  );
});

it('회의마다 안건과 남긴 사람, 줄의 상태를 보인다', async () => {
  await open([
    savedMeeting(
      [
        savedLine('l1', {
          reason: '작년과 같게',
          later: {
            lineId: 'l9',
            date: '2026-12-30',
            relation: 'CHANGED',
            overlap: false,
          },
        }),
        savedLine('l2', { topic: '송년회', written: true, agents: [] }),
      ],
      { updatedBy: '박지훈 과장', updatedAt: '2026-12-30T02:00:00Z' },
    ),
    savedMeeting([], { id: 'm2', savedBy: null }),
  ]);
  const [first, second] = cards().map((card) => card.textContent);
  for (const text of [
    '2026년 12월 29일 화요일',
    '김서연 대리 님이 12-29에 남김 · 박지훈 과장 님이 12-30에 고침',
    '승인 기준',
    '이유: 작년과 같게',
    '맡은 전문가: FIN · 12-30에 바뀜',
    '송년회',
    '맡을 전문가 없음 · 직접 씀',
  ])
    expect(first).toContain(text);
  expect(first).not.toContain('맡은 전문가: 맡을');
  // 이름을 모르면 날만 보인다.
  expect(second).toContain('12-29에 남김');
  expect(second).not.toContain('님이');
  expect(second).toContain('이 회의 기록에는 따로 남은 줄이 없어요.');
});

it('지운 기록은 누가 남기고 지웠는지만 보인다', async () => {
  await open([deleted]);
  const card = cards()[0];
  expect(card.textContent).toContain('박지훈 과장 님이 12-30에 지웠어요.');
  expect(within(card).queryAllByRole('button')).toHaveLength(0);
  expect(card.textContent).not.toContain('따로 남은 줄');
});

it('안건을 닫으면 줄을 모두 보내고 닫음만 바꾸며, 닫은 안건은 다시 열 수 있다', async () => {
  await open([mine]);
  // 아직 안 정한 것에만 둔다.
  const closing = screen.getAllByRole('button', { name: /^안건 닫기/ });
  expect(closing).toHaveLength(1);
  replies(Response.json(closedMine), list(closedMine));
  await press(closing[0]);
  await screen.findByText('안건을 닫았어요. 더 이야기하지 않는 것으로 봐요.');
  const sent = () => JSON.parse(String(calls('PUT').at(-1)?.[1]?.body));
  expect(sent()).toEqual({
    version: 2,
    lines: [
      {
        id: 'l1',
        topic: '승인 기준',
        kind: 'DECIDED',
        text: '3,000만 원부터 승인한다',
        reason: '작년과 같게',
        rejected: [],
        since: null,
        owner: null,
        due: null,
        agents: ['fin'],
      },
      {
        id: 'l2',
        topic: '송년회',
        kind: 'OPEN',
        text: '날짜를 정한다',
        reason: null,
        rejected: [],
        since: null,
        owner: null,
        due: null,
        agents: [],
        closed: true,
      },
    ],
    replacements: [],
  });
  expect(cards()[0].textContent).toContain('박지훈 과장 님이 12-30에 닫음');
  const reopening = button('다시 열기: 날짜를 정한다');
  expect(focused()).toBe(reopening);
  replies(Response.json(mine), list({ ...mine, version: 4 }));
  await press(reopening);
  await screen.findByText('안건을 다시 열었어요.');
  expect(sent()).toMatchObject({ version: 3, lines: [{}, { closed: false }] });
});

it('바꾸는 동안에는 다른 단추가 눌리지 않고, 누른 단추는 초점을 지킨다', async () => {
  await open([
    { ...mine, lines: [openLine, { ...openLine, id: 'l3', text: '장소' }] },
  ]);
  let answer: (response: Response) => void = () => undefined;
  replies(
    () =>
      new Promise((resolve) => {
        answer = resolve;
      }),
  );
  const first = button('안건 닫기: 날짜를 정한다');
  await press(first);
  screen.getByText('바꾸는 중…');
  expect(focused()).toBe(first);
  for (const name of [/^안건 닫기/, /^고치기/, /^지우기/])
    for (const each of screen.getAllByRole('button', { name })) {
      expect(each.getAttribute('aria-disabled')).toBe('true');
      fireEvent.click(each);
    }
  expect(screen.queryByRole('alertdialog')).toBeNull();
  replies(list(closedMine));
  await act(async () => answer(Response.json(closedMine)));
  await screen.findByText(/^안건을 닫았어요/);
  expect(calls('PUT')).toHaveLength(1);
  expect(button(/^고치기/).getAttribute('aria-disabled')).toBe('false');
});

it.each([
  ['연결이 끊기면', () => Promise.reject(new TypeError('Failed to fetch'))],
  ['서버 오류면', () => Promise.resolve(Response.json({}, { status: 502 }))],
])('%s 다시 하라고 하지 않고 지금 기록을 보게 한다', async (_name, lost) => {
  await open([mine]);
  replies(lost);
  replies(list(closedMine));
  await press(button('안건 닫기: 날짜를 정한다'));
  expect(screen.getByRole('alert').textContent).toBe(
    '응답을 받지 못했어요. 지금 기록을 확인해 주세요.',
  );
  button('다시 열기: 날짜를 정한다');
});

it('그사이 바뀌어 닫지 못하면 알리고 지금 기록을 다시 읽어 보인다', async () => {
  await open([mine]);
  replies(
    conflict(),
    list(savedMeeting([savedLine('l1', { text: '남이 고친 글' })])),
  );
  await press(button('안건 닫기: 날짜를 정한다'));
  expect(screen.getByRole('alert').textContent).toContain('그사이 바뀌었어요');
  screen.getByText('남이 고친 글');
});

it('다시 읽지 못해도 보이던 목록을 둔다', async () => {
  await open([mine]);
  replies(Response.json(closedMine));
  replies(() => Promise.reject(new TypeError('Failed to fetch')));
  await press(button('안건 닫기: 날짜를 정한다'));
  expect(screen.getByRole('alert').textContent).toContain(
    '서버에 연결하지 못했어요',
  );
  screen.getByText('날짜를 정한다');
  replies(list(closedMine));
  await press(button('다시 조회'));
  button('다시 열기: 날짜를 정한다');
  expect(screen.queryByRole('alert')).toBeNull();
});

it('지울 수 있는 기록에만 지우기를 두고, 지우면 그 기록으로 초점이 가고 답변의 표시가 풀린다', async () => {
  await open([
    mine,
    savedMeeting([savedLine('l8')], { id: 'm2', answerId: 'a2' }),
  ]);
  const removes = screen.getAllByRole('button', { name: /^지우기/ });
  expect(removes).toHaveLength(1);
  await press(removes[0]);
  const dialog = screen.getByRole('alertdialog');
  expect(dialog.textContent).toContain('김서연 대리');
  expect(dialog.textContent).toContain('되돌릴 수 없어요');

  // 그사이 고쳤으면 거절되고, 다시 읽은 version으로 지운다.
  replies(conflict(), list({ ...mine, version: 5 }));
  const confirm = () =>
    within(screen.getByRole('alertdialog')).getByRole('button', {
      name: '지우기',
    });
  await press(confirm());
  expect(within(dialog).getByRole('alert').textContent).toContain(
    '그사이 바뀌었어요',
  );
  replies(new Response(null, { status: 204 }), list(deleted));
  await press(confirm());
  await screen.findByText('회의 기록을 지웠어요.');
  expect(calls('DELETE').map(([url]) => String(url).split('?')[1])).toEqual([
    'version=2',
    'version=5',
  ]);
  expect(screen.queryByRole('alertdialog')).toBeNull();
  await waitFor(() => expect(focused()).toBe(cards()[0]));
  expect(screen.getByText('답변: 없음')).toBeTruthy();
});

it.each([
  ['CHANGED', true],
  ['REOPENED', false],
] as const)(
  '지난 안건과의 관계가 %s인 줄이 있으면 지난 안건이 다시 쓰일 수 있다고 알린다: %s',
  async (relation, warned) => {
    const previous = {
      lineId: 'past-1',
      date: '2026-12-22',
      topic: '승인 기준',
      kind: 'DECIDED' as const,
      relation,
      overlap: false,
    };
    await open([{ ...mine, lines: [savedLine('l1', { previous })] }]);
    await press(button(/^지우기/));
    expect(
      screen
        .getByRole('alertdialog')
        .textContent?.includes(
          '이 기록이 바꾼 지난 안건은 다시 쓰일 수 있어요.',
        ),
    ).toBe(warned);
  },
);

it('지우려는 사이 남이 먼저 지웠으면 창을 닫고 알린다', async () => {
  await open([mine]);
  await press(button(/^지우기/));
  replies(conflict(), list(deleted));
  await press(
    within(screen.getByRole('alertdialog')).getByRole('button', {
      name: '지우기',
    }),
  );
  expect(screen.queryByRole('alertdialog')).toBeNull();
  expect(screen.getByRole('alert').textContent).toContain('그사이 바뀌었어요');
  await waitFor(() => expect(focused()).toBe(cards()[0]));
});

it('잠긴 방에서는 보기만 한다', async () => {
  await open([mine], { writable: false });
  screen.getByText('잠기거나 보관된 방이라 회의 기록은 보기만 할 수 있어요.');
  screen.getByText('날짜를 정한다');
  expect(
    screen.queryByRole('button', { name: /^(고치기|지우기|안건 닫기)/ }),
  ).toBeNull();
});

it('답변에서 열면 그 기록으로 가고, 닫으면 그 버튼으로 돌아온다', async () => {
  const other = savedMeeting([savedLine('l8')], { id: 'm2', answerId: 'a2' });
  const opener = await open([other, mine], { from: '답변: 남김' });
  expect(focused()).toBe(cards()[1]);
  fireEvent.keyDown(focused() as Element, { key: 'Escape' });
  await waitFor(() => expect(focused()).toBe(opener));
  expect(screen.queryByRole('dialog')).toBeNull();
});

it('찾는 기록이 목록에 없으면 알리고, 창을 열어 줄을 더할 수 있다', async () => {
  await open([], { from: '답변: 남김' });
  screen.getByText('이 회의 기록에는 따로 남은 줄이 없어요.');
  screen.getByText('답변: 남김');
  replies(Response.json(savedMeeting([])), list());
  await press(button('이 회의 기록 고치기'));
  fireEvent.click(await screen.findByRole('button', { name: '안건 더하기' }));
  fireEvent.change(screen.getByLabelText('안건 이름'), {
    target: { value: '송년회' },
  });
  fireEvent.change(screen.getByLabelText('내용'), {
    target: { value: '금요일에 한다' },
  });
  fireEvent.click(screen.getByLabelText('맡을 전문가 없음'));
  const now = savedMeeting([savedLine('l1', { text: '금요일에 한다' })]);
  replies(Response.json(now), list(now));
  await press(button('고친 대로 남기기'));
  await screen.findByText('금요일에 한다');
  await waitFor(() => expect(focused()).toBe(cards()[0]));
  expect(screen.queryByText(/따로 남은 줄이 없어요/)).toBeNull();
});

it('잠긴 방에서 찾는 기록이 목록에 없으면 알리기만 한다', async () => {
  await open([], { from: '답변: 남김', writable: false });
  screen.getByText('이 회의 기록에는 따로 남은 줄이 없어요.');
  expect(
    screen.queryByRole('button', { name: '이 회의 기록 고치기' }),
  ).toBeNull();
});

it('목록에서 고치기를 열고 Esc를 누르면 창만 닫히고 목록은 남는다', async () => {
  await open([mine]);
  const edit = button(/^고치기/);
  replies(Response.json(mine), list(mine));
  await press(edit);
  await waitFor(() =>
    screen.getByRole('alertdialog', { name: '회의 기록 고치기' }),
  );
  await screen.findByRole('button', { name: '고친 대로 남기기' });
  expect(screen.getByRole('alertdialog').contains(focused())).toBe(true);
  fireEvent.keyDown(focused() as Element, { key: 'Escape' });
  await waitFor(() => expect(screen.queryByRole('alertdialog')).toBeNull());
  screen.getByRole('dialog', { name: '이 방의 회의 기록' });
  await waitFor(() => expect(focused()).toBe(edit));
});

it('목록에서 연 창에서 남기면 목록을 다시 읽는다', async () => {
  await open([mine]);
  // 창을 열며 기록을 읽은 것도 알려져 목록이 한 번 더 읽힌다.
  replies(Response.json(mine), list(mine));
  await press(button(/^고치기/));
  fireEvent.click(
    await screen.findByRole('button', { name: '고치기: 날짜를 정한다' }),
  );
  fireEvent.change(screen.getByLabelText('내용'), {
    target: { value: '1월에 정한다' },
  });
  const now = {
    ...mine,
    version: 3,
    lines: [mine.lines[0], { ...openLine, text: '1월에 정한다' }],
  };
  replies(Response.json(now), list(now));
  await press(button('고친 대로 남기기'));
  await waitFor(() => expect(screen.queryByRole('alertdialog')).toBeNull());
  await screen.findByText('1월에 정한다');
});

const gone = () => new Response(null, { status: 204 });
const SENDING = /^(기억으로 남기기|다시 보내기|기억 바꾸기)/;
const names = (name: RegExp) =>
  screen
    .queryAllByRole('button', { name })
    .map((each) => each.getAttribute('aria-label'));
const sentTo = () =>
  calls('POST').map(([url]) =>
    String(url).replace(/^.*\/threads\/room-1\//, ''),
  );

it('보낸 기억의 상태를 보이고 거둘 수 있는 것에만 단추를 둔다', async () => {
  await open([
    savedMeeting([
      savedLine('l1', { text: '하나', memory: waiting() }),
      savedLine('l2', { text: '둘', memory: waiting({ cancellable: false }) }),
      savedLine('l3', { text: '셋', memory: confirmed() }),
      savedLine('l4', { text: '넷', memory: ended({ state: 'REJECTED' }) }),
      savedLine('l5', { text: '다섯' }),
    ]),
  ]);
  const text = cards()[0].textContent;
  for (const state of [
    '승인을 기다리는 중',
    '기억으로 저장됨',
    '승인되지 않음',
  ])
    expect(text).toContain(state);
  expect(names(/^(요청 거두기|기억 취소)/)).toEqual([
    '요청 거두기: 하나',
    '기억 취소: 셋',
  ]);
  expect(names(SENDING)).toEqual([
    '기억 바꾸기: 셋',
    '다시 보내기: 넷',
    '기억으로 남기기: 다섯',
  ]);
});

it('기억을 남길 수 없는 방의 목록에는 보내기 단추가 없다', async () => {
  await open([
    savedMeeting([savedLine('l1'), savedLine('l2', { memory: ended() })], {
      memorySavable: false,
    }),
  ]);
  expect(names(SENDING)).toEqual([]);
});

it('할 일로 바꾼 줄에는 다시 보내기가 없다', async () => {
  await open([
    savedMeeting([
      savedLine('l1', { kind: 'TODO', memory: ended() }),
      savedLine('l2', { kind: 'TODO', memory: confirmed() }),
      savedLine('l3', { current: false, memory: ended() }),
    ]),
  ]);
  expect(names(SENDING)).toEqual([]);
  expect(names(/^기억 취소/)).toHaveLength(1);
});

it.each([true, false])(
  '한 번 더 확인해 거두면 다시 읽어 보인다(고칠 수 있는 방: %s)',
  async (writable) => {
    const line = savedLine('l1', { memory: waiting() });
    await open([savedMeeting([line])], { writable });
    const name = /^요청 거두기: 3,000/;
    await press(button(name));
    expect(calls('POST')).toHaveLength(0);
    const card = screen.getByRole('region', { name: /^기억: / });
    expect(focused()).toBe(card);
    replies(gone(), list(savedMeeting([{ ...line, memory: ended() }])));
    await press(within(card).getByRole('button', { name: /^요청 거두기/ }));
    expect(sentTo()).toEqual(['memories/mem-1/cancel']);
    await screen.findByText('요청을 거둠');
    screen.getByText('요청을 거뒀어요.');
    expect(screen.queryByRole('region', { name: /^기억: / })).toBeNull();
    expect(focused()?.id).toBe('meeting-line-l1');
    expect(names(SENDING)).toHaveLength(writable ? 1 : 0);
  },
);

it('기억으로 남기기를 누르면 그 줄 아래에서 보내고 상태로 바뀐다', async () => {
  const line = savedLine('l1');
  await open([savedMeeting([line])]);
  await press(button(/^기억으로 남기기/));
  expect(focused()).toBe(screen.getByLabelText('기억할 문장'));
  const now = { ...line, memory: waiting() };
  replies(
    Response.json({ line: now, similar: [], similarityChecked: true }),
    list(savedMeeting([now])),
  );
  await press(button('기억으로 남기기: 승인 기준 · 3,000만 원부터 승인한다'));
  expect(sentTo()).toEqual(['meetings/m1/lines/l1/memory']);
  await screen.findByText('승인을 기다리는 중');
  expect(screen.queryByLabelText('기억할 문장')).toBeNull();
  expect(focused()?.id).toBe('meeting-line-l1');
});

it('지난 결정의 기억이 쓰이고 있으면 목록에서도 그 기억을 바꿀지 묻는다', async () => {
  await open([
    savedMeeting([
      savedLine('l1', {
        text: '새 글',
        previous: {
          lineId: 'past-1',
          date: '2026-12-22',
          topic: '승인 기준',
          kind: 'DECIDED',
          relation: 'CHANGED',
          overlap: false,
        },
      }),
    ]),
    savedMeeting(
      [savedLine('past-1', { current: false, memory: confirmed() })],
      { id: 'm0', answerId: 'a0' },
    ),
  ]);
  await press(button('기억으로 남기기: 새 글'));
  screen.getByText(/지난 결정에서 보낸 기억이 있어요/);
  button(/^기억 바꾸기: 승인 기준/);
});

it('기록을 지워도 보낸 기억을 취소할 수 있고 초점이 그 기록으로 간다', async () => {
  const kept = savedLine('l1', { memory: confirmed() });
  await open([{ ...mine, lines: [kept, openLine] }]);
  await press(button(/^지우기/));
  const dialog = screen.getByRole('alertdialog');
  expect(dialog.textContent).toContain('기억으로 보낸 것은 그대로 있어요.');
  replies(gone(), list(deleted));
  await press(within(dialog).getByRole('button', { name: '지우기' }));
  await screen.findByText('회의 기록을 지웠어요.');
  await waitFor(() => expect(focused()).toBe(cards()[0]));
  expect(calls('POST')).toHaveLength(0);
  replies(gone(), list(deleted));
  await press(button(/^기억 취소/));
  expect(sentTo()).toEqual(['memories/mem-1/cancel']);
  await screen.findByText('기억을 취소했어요.');
});

it('보낸 기억이 없는 기록을 지울 때는 기억을 말하지 않는다', async () => {
  await open([mine]);
  await press(button(/^지우기/));
  expect(screen.getByRole('alertdialog').textContent).not.toContain('기억으로');
});
