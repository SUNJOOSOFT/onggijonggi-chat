// @vitest-environment jsdom

/********************************************************
 파일명 : meeting-memory-race.test.tsx (components/collab)
 설 명 : 회의 기록(이슈 #620)을 기억으로 보내는 사이 다른 사람이 줄이나 기억을 바꾼 때를 창과 목록에서 본다. 응답은 순서가 아니라 주소로 준다.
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
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { authFetch } from '@/lib/api/http';
import type {
  Meeting,
  MeetingLine,
  MeetingMemory,
  MeetingMemorySend,
} from '@/lib/api/meetings';
import { MeetingDialog } from './meeting-dialog';
import { MeetingRecordsButton } from './meeting-records';
import {
  confirmed,
  draftLine,
  ended,
  meeting,
  savedLine,
  savedMeeting,
  savedRef,
  waiting,
} from './meeting-test-data';
import { useMeetings } from './use-meetings';

vi.mock('@/lib/api/http', () => ({ authFetch: vi.fn() }));
vi.mock('sonner', () => ({ toast: { success: vi.fn() } }));

type Sent = { path: string; body: MeetingMemorySend & Record<string, unknown> };
const fetched = vi.mocked(authFetch);
/** 방의 지금 기록. 다른 사람이 바꾼 것은 여기를 고친다. */
let room: Meeting[] = [];
/** 남기면 될 기록. */
let saved: Meeting;
let posts: Sent[] = [];
/** 보내거나 거두면 서버가 할 일. */
let onPost: (sent: Sent) => Response | Promise<Response>;
let listDown = false;

const refusal = (status: number, code: string) =>
  Response.json({ error: { code } }, { status });
const gone = () => new Response(null, { status: 204 });
const lineIn = (id: string) =>
  room.flatMap(({ lines }) => lines).find((line) => line.id === id);
/** 한 줄을 다른 사람이 바꾼다. */
const alter = (id: string, change: Partial<MeetingLine>) => {
  room = room.map((each) => ({
    ...each,
    lines: each.lines.map((line) =>
      line.id === id ? { ...line, ...change } : line,
    ),
  }));
};
const answer = (id: string) =>
  Response.json({
    line: lineIn(id) ?? savedLine(id),
    similar: [],
    similarityChecked: true,
  });
/** 보낸 줄에 기억을 단다. */
const accept =
  (memory: MeetingMemory = waiting()) =>
  ({ path }: Sent) => {
    const id = path.split('/')[3];
    alter(id, { memory });
    return answer(id);
  };

beforeEach(() => {
  vi.resetAllMocks();
  room = [];
  posts = [];
  listDown = false;
  onPost = accept();
  fetched.mockImplementation(async (input, init) => {
    const path = String(input).replace(/^.*\/threads\/room-1\//, '');
    const method = init?.method ?? 'GET';
    if (method === 'GET' && path === 'meetings') {
      if (listDown) throw new TypeError('Failed to fetch');
      return Response.json({ meetings: room });
    }
    const id = path.split(/[/?]/)[1];
    const found = room.find((each) => each.id === id);
    if (method === 'GET')
      return found ? Response.json(found) : refusal(404, 'NOT_FOUND');
    if (method === 'PUT') {
      room = [...room.filter((each) => each.id !== saved.id), saved];
      return Response.json(saved);
    }
    if (method === 'DELETE') {
      room = room.map((each) =>
        each.id === id
          ? { ...each, status: 'DELETED', lines: [], deletedAt: each.savedAt }
          : each,
      );
      return gone();
    }
    const sent = { path, body: JSON.parse(String(init?.body)) } as Sent;
    posts.push(sent);
    return onPost(sent);
  });
});
afterEach(cleanup);

function Records({ writable = true }: { writable?: boolean }) {
  const meetings = useMeetings();
  return (
    <>
      <MeetingRecordsButton
        threadId="room-1"
        writable={writable}
        meetings={meetings}
      />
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
const button = (name: string | RegExp) =>
  screen.getAllByRole('button', { name })[0];
const press = async (target: string | RegExp | HTMLElement) => {
  const element =
    target instanceof HTMLElement ? target : button(target as string);
  element.focus();
  await act(async () => fireEvent.click(element));
};
const cards = () => screen.getAllByRole('region', { name: /^기억: / });
/** 카드 안의 단추. */
const inCard = (name: RegExp, at = 0) =>
  within(cards()[at]).getByRole('button', { name });
const fact = (at = 0) =>
  within(cards()[at]).getByLabelText<HTMLTextAreaElement>('기억할 문장');
const text = () => document.body.textContent ?? '';

async function openRecords(...meetings: Meeting[]) {
  room = meetings;
  render(<Records />);
  await press('이 방의 회의 기록');
  await waitFor(() => expect(screen.queryByText('불러오는 중…')).toBeNull());
}
async function openDialog(first: Meeting) {
  const others = room;
  room = [...others, first];
  render(
    <MeetingDialog
      threadId="room-1"
      target={{ meetingId: first.id }}
      onChanged={vi.fn()}
      onClose={onClose}
    />,
  );
  await waitFor(() => expect(screen.queryByText('불러오는 중…')).toBeNull());
  // 초안은 목록에 오지 않는다.
  if (first.status !== 'SAVED') room = others;
}
const onClose = vi.fn();
const save = async (name: string | RegExp = '남기기') => {
  await press(name);
  await waitFor(() =>
    expect(screen.queryByRole('button', { name: '남기는 중…' })).toBeNull(),
  );
};
const link = (lineId: string, change = {}) => ({
  lineId,
  date: '2026-12-22',
  topic: '승인 기준',
  kind: 'DECIDED' as const,
  relation: 'CHANGED' as const,
  overlap: false,
  ...change,
});
const past = (memory: MeetingMemory | null, change = {}) =>
  savedMeeting(
    [
      savedLine('past-1', {
        text: '옛 기준',
        memory,
        current: false,
        ...change,
      }),
    ],
    { id: 'm0', answerId: 'a0' },
  );
const linked = (key: string, change = {}) =>
  draftLine(key, {
    previous: {
      ...savedRef({ memory: confirmed({ id: 'M0' }) }),
      relation: 'CHANGED',
      overlap: false,
    },
    ...change,
  });

describe('보내기 전에 줄을 확인한다', () => {
  it('카드를 편 사이 시작일이 바뀌었으면 보내지 않고, 새 줄을 보인 뒤 다시 누르면 보낸다', async () => {
    await openRecords(savedMeeting([savedLine('l1', { since: '2099-01-10' })]));
    await press(/^기억으로 남기기/);
    alter('l1', { since: '2099-02-01' });
    await press(inCard(/^기억으로 남기기/));
    expect(posts).toHaveLength(0);
    expect(cards()[0].textContent).toContain('그사이 이 줄이 바뀌었어요');
    expect(cards()[0].textContent).toContain('2099-02-01부터 적용');
    await press(inCard(/^기억으로 남기기/));
    expect(posts).toHaveLength(1);
  });

  it('안건 이름이 바뀌어도 두 번째 누름은 보내지고, 고치던 문장과 알림이 남는다', async () => {
    await openRecords(savedMeeting([savedLine('l1')]));
    await press(/^기억으로 남기기/);
    fireEvent.change(fact(), { target: { value: '내가 고친 문장' } });
    alter('l1', { topic: '결재 기준' });
    await press(inCard(/^기억으로 남기기/));
    await screen.findByRole('heading', { name: '결재 기준' });
    expect(posts).toHaveLength(0);
    expect(cards()[0].textContent).toContain('그사이 이 줄이 바뀌었어요');
    expect(fact().value).toBe('내가 고친 문장');
    await press(inCard(/^기억으로 남기기/));
    expect(posts.map(({ body }) => body.fact)).toEqual(['내가 고친 문장']);
  });

  it('비슷한 기억에서 고를 때도 먼저 확인한다', async () => {
    await openRecords(savedMeeting([savedLine('l1')]));
    await press(/^기억으로 남기기/);
    onPost = () =>
      Response.json({
        line: null,
        similar: [
          {
            id: 'old',
            text: '2,000만 원부터',
            savedOn: '2026-12-01',
            startsOn: null,
            agents: ['fin'],
            together: ['fin'],
            waiting: false,
          },
        ],
        similarityChecked: true,
      });
    await press(inCard(/^기억으로 남기기/));
    alter('l1', { text: '남이 고친 글' });
    await press(inCard(/^따로 남기기/));
    expect(posts).toHaveLength(1);
    expect(fact().value).toBe('승인 기준: 남이 고친 글');
  });

  it('응답을 잃은 뒤 기억만 바뀌어 있으면 같은 요청을 다시 보낸다', async () => {
    await openRecords(savedMeeting([savedLine('l1')]));
    await press(/^기억으로 남기기/);
    onPost = (sent) => {
      accept()(sent);
      throw new TypeError('Failed to fetch');
    };
    await press(inCard(/^기억으로 남기기/));
    onPost = () => answer('l1');
    await press(inCard(/^기억으로 남기기/));
    expect(posts[1]).toEqual(posts[0]);
    expect(text()).toContain('기억으로 보냈어요: 승인을 기다리는 중');
  });

  it('다시 읽지 못하면 보내지 않고 알린다', async () => {
    await openRecords(savedMeeting([savedLine('l1')]));
    await press(/^기억으로 남기기/);
    listDown = true;
    await press(inCard(/^기억으로 남기기/));
    expect(posts).toHaveLength(0);
    expect(within(cards()[0]).getByRole('alert').textContent).toContain(
      '이번에는 보내지 않았어요',
    );
  });

  it('뒤의 결정이 대신했으면 보내지 않고 알린다', async () => {
    await openRecords(savedMeeting([savedLine('l1')]));
    await press(/^기억으로 남기기/);
    alter('l1', { current: false });
    await press(inCard(/^기억으로 남기기/));
    expect(posts).toHaveLength(0);
    expect(text()).toContain('더는 쓰이지 않게 됐어요');
  });

  it('줄이 지워졌으면 카드가 사라져도 시트에 까닭이 남는다', async () => {
    await openRecords(savedMeeting([savedLine('l1'), savedLine('l2')]));
    await press(/^기억으로 남기기/);
    room = [savedMeeting([savedLine('l2')])];
    await press(inCard(/^기억으로 남기기/));
    await waitFor(() =>
      expect(screen.getAllByRole('button', { name: /^기억으로/ })).toHaveLength(
        1,
      ),
    );
    expect(text()).toContain('그사이 이 줄이 지워졌어요.');
    expect(posts).toHaveLength(0);
  });

  it('기억의 글로 채운 칸은 그 기억이 바뀌면 새 글로 바뀐다', async () => {
    const line = savedLine('l1', { memory: confirmed({ text: '60만 원' }) });
    saved = savedMeeting([{ ...line, since: '2099-01-01' }]);
    await openDialog(savedMeeting([line]));
    await press(/^고치기: /);
    fireEvent.change(screen.getByLabelText('언제부터'), {
      target: { value: '2099-01-01' },
    });
    await save('고친 대로 남기기');
    expect(fact().value).toBe('60만 원');
    alter('l1', {
      memory: confirmed({ id: 'M9', state: 'CHANGED', text: '50만 원' }),
    });
    onPost = () => refusal(409, 'MEMORY_STATE_CONFLICT');
    await press(inCard(/^기억 바꾸기/));
    expect(fact().value).toBe('50만 원');
  });
});

describe('목록에서는 한 번에 하나만 편다', () => {
  it('보내는 동안에는 다른 카드를 펴거나 기록을 바꿀 수 없다', async () => {
    await openRecords(
      savedMeeting(
        [
          savedLine('l1', { text: '하나' }),
          savedLine('l2', { text: '둘' }),
          savedLine('l3', { text: '셋', kind: 'OPEN' }),
        ],
        { deletable: true },
      ),
    );
    await press('기억으로 남기기: 하나');
    let reply: (response: Response) => void = () => undefined;
    onPost = () =>
      new Promise((resolve) => {
        reply = resolve;
      });
    await press(inCard(/^기억으로 남기기/));
    for (const name of [
      '기억으로 남기기: 둘',
      /^고치기: /,
      /^지우기: /,
      '안건 닫기: 셋',
    ]) {
      expect(button(name).getAttribute('aria-disabled')).toBe('true');
      await press(name);
    }
    expect(cards()).toHaveLength(1);
    expect(screen.queryByRole('alertdialog')).toBeNull();
    // 실패해도 그 카드에 남아 알 수 있다.
    await act(async () => reply(refusal(502, 'BAD_GATEWAY')));
    within(cards()[0]).getByRole('alert');
    await press('기억으로 남기기: 둘');
    expect(cards()[0].textContent).toContain('승인 기준 · 둘');
  });

  it('고치기를 누르면 편 카드를 닫는다', async () => {
    await openRecords(savedMeeting([savedLine('l1')]));
    await press(/^기억으로 남기기/);
    await press(/^고치기: /);
    // 창이 떠 있는 동안에는 뒤의 목록이 가려져 있어, 닫고 본다.
    await press(await screen.findByRole('button', { name: '취소' }));
    await waitFor(() => button('기억으로 남기기: 3,000만 원부터 승인한다'));
    expect(screen.queryByRole('region', { name: /^기억: / })).toBeNull();
  });
});

describe('거두기가 다른 기억의 취소로 바뀌지 않는다', () => {
  it.each([
    ['응답을 잃으면', () => Promise.reject(new TypeError('Failed to fetch'))],
    ['이미 반려됐으면', () => refusal(409, 'MEMORY_STATE_CONFLICT')],
  ])('%s 앞서 저장된 기억을 취소하겠냐고 묻지 않는다', async (_name, reply) => {
    await openRecords(
      savedMeeting([savedLine('l1', { memory: waiting({ id: 'M2' }) })]),
    );
    await press(/^요청 거두기/);
    onPost = () => {
      alter('l1', { memory: confirmed({ id: 'M1' }) });
      return reply();
    };
    await press(inCard(/^요청 거두기/));
    expect(text()).toContain(
      '이 요청은 이미 끝났어요. 앞서 저장된 기억은 그대로 쓰여요.',
    );
    expect(screen.queryByRole('region', { name: /^기억: / })).toBeNull();
    expect(posts).toHaveLength(1);
  });

  it('함께 쓰기 요청이 승인됐으면 끝났다고 하지 않고 함께 쓴다고 말한다', async () => {
    await openRecords(
      savedMeeting([
        savedLine('l1', { memory: waiting({ id: 'ask', share: true }) }),
      ]),
    );
    await press(/^요청 거두기/);
    onPost = () => {
      alter('l1', {
        memory: confirmed({ id: 'M7', share: true, cancellable: false }),
      });
      return refusal(409, 'MEMORY_STATE_CONFLICT');
    };
    await press(inCard(/^요청 거두기/));
    expect(text()).toContain('그사이 상태가 바뀌었어요: 있던 기억을 함께 씀');
    expect(text()).not.toContain('이미 끝났어요');
  });

  it('취소하려던 기억이 다른 기억으로 바뀌었으면 지금 상태를 말하고 끝낸다', async () => {
    await openRecords(savedMeeting([savedLine('l1', { memory: confirmed() })]));
    await press(/^기억 취소/);
    onPost = () => {
      alter('l1', {
        memory: confirmed({ id: 'M9', state: 'CHANGED', text: '남이 바꾼 글' }),
      });
      return refusal(409, 'MEMORY_STATE_CONFLICT');
    };
    await press(inCard(/^기억 취소/));
    expect(text()).toContain("그 뒤 바뀜: '남이 바꾼 글'");
    expect(text()).not.toContain('앞서 저장된 기억은');
    expect(screen.queryByRole('region', { name: /^기억: / })).toBeNull();
  });
});

describe('어느 기억을 다룰지', () => {
  it('뒤의 결정이 대신한 줄을 초안으로 바꿔도 뒤 결정의 기억을 묻지 않는다', async () => {
    const memory = confirmed({ id: 'M2', state: 'CHANGED' });
    room = [
      past(memory),
      savedMeeting([savedLine('l2', { memory, previous: link('past-1') })], {
        id: 'm2',
        answerId: 'a2',
      }),
    ];
    saved = savedMeeting([]);
    await openDialog(
      meeting({
        draft: [
          draftLine('d1', {
            match: 'SAME',
            changed: true,
            text: '다듬은 글',
            saved: savedRef({ text: '옛 기준', memory }),
          }),
        ],
      }),
    );
    await press(screen.getByLabelText(/^새로 정리한 글로 바꾸기/));
    await save();
    expect(screen.queryByRole('region', { name: /^기억: / })).toBeNull();
    expect(onClose).toHaveBeenCalled();
  });

  it('한 지난 결정에 두 줄이 이어지면, 앞 줄이 바꾼 기억을 뒤 줄로 덮지 않는다', async () => {
    room = [past(confirmed({ id: 'M0' }), { current: true })];
    saved = savedMeeting([
      savedLine('l1', { text: '하나', previous: link('past-1') }),
      savedLine('l2', { text: '둘', previous: link('past-1') }),
    ]);
    await openDialog(
      meeting({
        draft: [linked('d1', { text: '하나' }), linked('d2', { text: '둘' })],
      }),
    );
    await save();
    onPost = ({ body, path }) => {
      if (body.replaces === 'M0' && lineIn('l1')?.memory)
        return refusal(409, 'MEMORY_STATE_CONFLICT');
      const id = path.split('/')[3];
      const memory = confirmed({ id: `new-${id}` });
      alter(id, { memory });
      if (body.replaces)
        alter('past-1', {
          current: false,
          memory: { ...memory, state: 'CHANGED' },
        });
      return answer(id);
    };
    await press(inCard(/^기억 바꾸기/, 0));
    await press(inCard(/^기억 바꾸기/, 1));
    expect(cards()[1].textContent).toContain('이미 다른 줄의 글로 바뀌었어요');
    await press(inCard(/^기억으로 남기기/, 1));
    expect(posts.at(-1)).toMatchObject({
      path: 'meetings/m1/lines/l2/memory',
      body: { replaces: null },
    });
  });

  it('목록에서도 다른 줄의 것이 된 지난 결정의 기억은 바꾸라고 하지 않는다', async () => {
    const memory = confirmed({ id: 'M1' });
    await openRecords(
      past({ ...memory, state: 'CHANGED' }),
      savedMeeting([
        savedLine('l1', { text: '하나', memory, previous: link('past-1') }),
        savedLine('l2', { text: '둘', previous: link('past-1') }),
      ]),
    );
    await press('기억으로 남기기: 둘');
    expect(cards()[0].textContent).toContain('이미 다른 줄의 글로 바뀌었어요');
    inCard(/^기억으로 남기기/);
  });

  it('창을 연 사이 동료가 뺀 줄을 보냈으면 그 기억을 취소할지 묻는다', async () => {
    const before = savedMeeting([
      savedLine('l1', { text: '하나' }),
      savedLine('l2', { text: '둘' }),
    ]);
    saved = savedMeeting([savedLine('l2', { text: '둘' })], { version: 3 });
    await openDialog(before);
    await press('빼기: 하나');
    alter('l1', { memory: waiting() });
    await save('고친 대로 남기기');
    inCard(/^요청 거두기/);
  });

  it('기록을 지우기 직전에 동료가 보낸 기억도 취소할지 묻는다', async () => {
    await openRecords(savedMeeting([savedLine('l1')], { deletable: true }));
    await press(/^지우기: /);
    alter('l1', { memory: confirmed() });
    await press(
      within(screen.getByRole('alertdialog')).getByRole('button', {
        name: '지우기',
      }),
    );
    await waitFor(() => inCard(/^기억 취소/));
  });

  it('초안을 연 뒤 동료가 지난 결정을 보냈으면 바꿀지 묻는다', async () => {
    room = [past(confirmed({ id: 'M0' }))];
    saved = savedMeeting([savedLine('l1', { previous: link('past-1') })]);
    await openDialog(
      meeting({
        draft: [
          draftLine('d1', {
            previous: {
              ...savedRef({ memory: null }),
              relation: 'CHANGED',
              overlap: false,
            },
          }),
        ],
      }),
    );
    await save();
    inCard(/^기억 바꾸기/);
  });

  it.each([
    ['다시 이야기하기만 한 줄', { kind: 'OPEN' as const, memory: null }],
    ['반려된 줄', { memory: ended({ state: 'REJECTED' }) }],
  ])('가운데가 %s이면 그 앞 결정의 기억을 묻는다', async (_name, middle) => {
    room = [
      past(confirmed({ id: 'M0' })),
      savedMeeting(
        [savedLine('mid', { ...middle, previous: link('past-1') })],
        { id: 'm5', answerId: 'a5' },
      ),
    ];
    saved = savedMeeting([
      savedLine('l1', { text: '새 기준', previous: link('mid') }),
    ]);
    await openDialog(
      meeting({
        draft: [
          draftLine('d1', {
            text: '새 기준',
            previous: {
              ...savedRef({ lineId: 'mid', meetingId: 'm5' }),
              relation: 'SETTLED',
              overlap: false,
            },
          }),
        ],
      }),
    );
    await save();
    await press(inCard(/^기억 바꾸기/));
    expect(posts[0].body.replaces).toBe('M0');
  });

  it('남긴 기록에서 이미 있던 줄을 고르면 지난 결정의 기억을 바꿀지 묻는다', async () => {
    room = [past(confirmed({ id: 'M0' }))];
    await openDialog(
      savedMeeting([savedLine('l1', { previous: link('past-1') })]),
    );
    await press(screen.getByLabelText(/^다른 방에서도 쓰는 기억/));
    await save('고친 대로 남기기');
    inCard(/^기억 바꾸기/);
  });

  it('바꾸려던 요청을 고치는 창에서 거두면 지난 결정의 기억을 바꿀지 묻는다', async () => {
    room = [past(confirmed({ id: 'M0' }))];
    const line = savedLine('l1', {
      text: '하나',
      previous: link('past-1'),
      memory: waiting(),
    });
    saved = savedMeeting([{ ...line, text: '새 글' }], { version: 3 });
    await openDialog(savedMeeting([line]));
    await press('고치기: 하나');
    fireEvent.change(screen.getByLabelText('내용'), {
      target: { value: '새 글' },
    });
    await save('고친 대로 남기기');
    onPost = () => {
      alter('l1', { memory: ended() });
      return gone();
    };
    await press(inCard(/^요청 거두기/));
    onPost = accept();
    await press(inCard(/^기억 바꾸기/));
    expect(posts[1].body.replaces).toBe('M0');
  });

  it.each([
    ['거두면', gone],
    ['거두기 전에 반려됐으면', () => refusal(409, 'MEMORY_STATE_CONFLICT')],
  ])(
    '시작일만 고친 뒤 %s 되살아난 옛 기억의 글이 아니라 다듬은 글을 보낸다',
    async (_name, reply) => {
      const line = savedLine('l1', {
        text: '하나',
        memory: waiting({ id: 'M2', text: '다듬은 글' }),
      });
      saved = savedMeeting([{ ...line, since: '2099-01-01' }], { version: 3 });
      await openDialog(savedMeeting([line]));
      await press('고치기: 하나');
      fireEvent.change(screen.getByLabelText(/^언제부터/), {
        target: { value: '2099-01-01' },
      });
      await save('고친 대로 남기기');
      onPost = () => {
        alter('l1', { memory: confirmed({ id: 'M1', text: '옛 글' }) });
        return reply();
      };
      await press(inCard(/^요청 거두기/));
      expect(fact().value).toBe('다듬은 글');
      onPost = accept();
      await press(inCard(/^기억 바꾸기/));
      expect(posts.at(-1)?.body).toMatchObject({
        fact: '다듬은 글',
        replaces: 'M1',
      });
    },
  );

  it('다른 줄의 글로 바뀐 기억은 목록에서 바꾸게 하지 않고, 직접 보낸 줄을 지우면 취소할지 묻는다', async () => {
    const memory = confirmed({ id: 'M2' });
    const moved = { ...memory, state: 'CHANGED' as const, cancellable: false };
    await openRecords(
      savedMeeting([savedLine('x', { text: '엑스', memory: moved })], {
        id: 'm0',
        answerId: 'a0',
      }),
      savedMeeting([savedLine('l', { text: '엘', memory })], {
        deletable: true,
      }),
    );
    expect(screen.queryByRole('button', { name: '기억 바꾸기: 엑스' })).toBe(
      null,
    );
    expect(text()).toContain('이 기억은 이제 다른 줄의 글이에요.');
    button('기억 바꾸기: 엘');
    await press(/^지우기: /);
    await press(
      within(screen.getByRole('alertdialog')).getByRole('button', {
        name: '지우기',
      }),
    );
    // 직접 보낸 줄을 지웠으므로 묻는다.
    await waitFor(() => inCard(/^기억 취소/));
  });

  it('목록을 읽지 못해도 남기기를 막지 않고 창이 아는 기억으로 묻는다', async () => {
    saved = savedMeeting([savedLine('l1', { previous: link('past-1') })]);
    await openDialog(meeting({ draft: [linked('d1')] }));
    listDown = true;
    await save();
    inCard(/^기억 바꾸기/);
  });
});
