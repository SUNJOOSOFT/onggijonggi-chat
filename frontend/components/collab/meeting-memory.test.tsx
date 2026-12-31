// @vitest-environment jsdom

/********************************************************
 파일명 : meeting-memory.test.tsx (components/collab)
 설 명 : 회의 기록(이슈 #620)의 줄을 기억으로 보내는 카드. 고르지 않은 것은 보내지 않고, 거절되면 지금 상태로 다시 묻는 것을 본다.
 *********************************************************/

import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
} from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { authFetch } from '@/lib/api/http';
import type {
  MeetingLine,
  MeetingLineText,
  MeetingMemory,
  MeetingMemorySend,
  MeetingMemorySent,
  SimilarMemory,
} from '@/lib/api/meetings';
import { MemoryTaskCard } from './meeting-memory';
import { type MemoryTask, cancelOf, taskOf } from './meeting-tasks';
import {
  confirmed,
  ended,
  savedLine,
  savedMeeting,
  waiting,
  words,
} from './meeting-test-data';

vi.mock('@/lib/api/http', () => ({ authFetch: vi.fn() }));

const fetched = vi.mocked(authFetch);
const onChanged = vi.fn();
const onDone = vi.fn();

const replies = (...values: (Response | Error | object)[]) => {
  for (const value of values)
    fetched.mockImplementationOnce(async () => {
      if (value instanceof Error) throw value;
      return value instanceof Response ? value : Response.json(value);
    });
};
const refusal = (status: number, code: string) =>
  Response.json({ error: { code } }, { status });
const cancelled = () => new Response(null, { status: 204 });
/** 기억만 다른 그 줄이 든 기록. */
const now = (memory: MeetingMemory | null, change: Partial<MeetingLine> = {}) =>
  savedMeeting([savedLine('l1', { memory, ...change })]);
const answer = (
  memory: MeetingMemory,
  change: Partial<MeetingMemorySent> = {},
): MeetingMemorySent => ({
  line: savedLine('l1', { memory }),
  similar: [],
  similarityChecked: true,
  ...change,
});
const similar = (change: Partial<SimilarMemory> = {}): SimilarMemory => ({
  id: 'old-1',
  text: '2,000만 원부터 승인한다',
  savedOn: '2026-12-01',
  startsOn: null,
  agents: ['law'],
  together: ['fin', 'law'],
  waiting: false,
  ...change,
});
const asks = (...memories: SimilarMemory[]) =>
  answer(waiting(), { line: null, similar: memories });

const posts = () =>
  fetched.mock.calls
    .filter(([, init]) => init?.method === 'POST')
    .map(([url, init]) => ({
      path: String(url).replace(/^.*\/threads\/room-1\//, ''),
      body: JSON.parse(String(init?.body)) as MeetingMemorySend & {
        requestId: string;
        expectedStatus?: string;
      },
    }));

const at = { meetingId: 'm1', lineId: 'l1' };
const show = (task: MemoryTask) =>
  render(
    <MemoryTaskCard
      threadId="room-1"
      task={task}
      onChanged={onChanged}
      onDone={onDone}
    />,
  );
const lineTask = (
  own: MeetingMemory | null = null,
  change: Partial<MeetingLineText> = {},
) => taskOf(at, words(change), own);
const pastTask = (past: MeetingMemory) =>
  taskOf(at, words({ text: '4,000만 원부터 승인한다' }), null, {
    at: { meetingId: 'm0', lineId: 'past-1' },
    memory: past,
  });
const card = () => screen.getByRole('region', { name: /^기억: / });
const button = (name: string | RegExp) => screen.getByRole('button', { name });
const none = (name: string | RegExp) =>
  expect(screen.queryByRole('button', { name })).toBeNull();
const press = async (name: string | RegExp) => {
  const target = button(name);
  target.focus();
  await act(async () => fireEvent.click(target));
};
const fact = () => screen.getByLabelText<HTMLTextAreaElement>('기억할 문장');
const write = (value: string) =>
  fireEvent.change(fact(), { target: { value } });

beforeEach(() => {
  vi.resetAllMocks();
});
afterEach(cleanup);

describe('보내기', () => {
  it('안건 이름을 앞에 둔 문장과 전문가를 보내고 상태를 보인다', async () => {
    show(lineTask());
    expect(fetched).not.toHaveBeenCalled();
    replies(answer(waiting(), { similarityChecked: false }));
    await press('기억으로 남기기');
    expect(posts()).toEqual([
      {
        path: 'meetings/m1/lines/l1/memory',
        body: {
          requestId: expect.any(String),
          fact: '승인 기준: 3,000만 원부터 승인한다',
          agents: ['fin'],
          replaces: null,
          share: null,
          keepBoth: false,
        },
      },
    ]);
    expect(onDone).toHaveBeenCalledWith(
      '기억으로 보냈어요: 승인을 기다리는 중 · 비슷한 기억이 있는지는 확인하지 못했어요.',
    );
    expect(onChanged).toHaveBeenCalledTimes(1);
    none(/./);
    // 누른 단추가 없어져도 초점은 카드에 남는다.
    expect(document.activeElement).toBe(card());
  });

  it('비슷한 기억이 있으면 저장하지 않고 고르게 한다', async () => {
    show(lineTask());
    replies(asks(similar()));
    await press('기억으로 남기기');
    expect(onChanged).not.toHaveBeenCalled();
    expect(card().textContent).toContain('아직 저장하지 않았어요');
    none('기억으로 남기기');
    button(/^FIN도 함께 쓰기/);
    button(/^따로 남기기/);
    replies(answer(waiting()));
    await press(/^바꾸기/);
    expect(posts()[1].body).toMatchObject({
      replaces: 'old-1',
      share: null,
      keepBoth: false,
    });
    expect(onDone).toHaveBeenCalled();
  });

  it.each([
    [/^FIN도 함께 쓰기/, { replaces: null, share: 'old-1', keepBoth: false }],
    [/^따로 남기기/, { replaces: null, share: null, keepBoth: true }],
  ])('고른 것 하나만 넣어 보낸다: %s', async (name, picked) => {
    show(lineTask());
    replies(asks(similar()), answer(waiting()));
    await press('기억으로 남기기');
    await press(name);
    expect(posts()[1].body).toMatchObject(picked);
  });

  it('같은 문장이 이미 승인을 기다리면 단추 없이 알리고, 다른 것은 고를 수 있다', async () => {
    show(lineTask());
    const same = similar({
      id: 'w1',
      text: '승인 기준: 3,000만 원부터 승인한다',
      waiting: true,
    });
    replies(asks(same), asks(same, similar()));
    await press('기억으로 남기기');
    expect(card().textContent).toContain(
      '같은 문장이 이미 승인을 기다리고 있어요.',
    );
    none(/^(FIN도 함께 쓰기|바꾸기|따로 남기기)/);
    write('승인 기준은 3,000만 원이다');
    await press('기억으로 남기기');
    expect(
      screen.getAllByRole('button', { name: /^FIN도 함께 쓰기/ }),
    ).toHaveLength(1);
    none(/^따로 남기기/);
  });

  it('문장을 고치면 고르던 것을 치운다', async () => {
    show(lineTask());
    replies(asks(similar()));
    await press('기억으로 남기기');
    write('다른 문장');
    none(/^바꾸기/);
    replies(answer(waiting()));
    await press('기억으로 남기기');
    expect(posts()[1].body).toMatchObject({
      fact: '다른 문장',
      replaces: null,
    });
  });

  it('맡을 전문가 없음인 줄은 전문가를 골라야 보낸다', async () => {
    show(lineTask(null, { agents: [] }));
    await press('기억으로 남기기');
    expect(fetched).not.toHaveBeenCalled();
    fireEvent.click(screen.getByLabelText('LAW'));
    replies(answer(waiting()));
    await press('기억으로 남기기');
    expect(posts()[0].body.agents).toEqual(['law']);
  });

  it('전화번호나 말투에 대한 부탁이면 알리되 막지 않는다', async () => {
    show(lineTask());
    write('담당자 010-1234-5678에게 존댓말로 말해줘');
    const said = card().textContent;
    expect(said).toContain('개인정보가 들어 있는 것 같아요');
    expect(said).toContain('답변 말투나 방식에 대한 부탁 같아요');
    replies(answer(waiting()));
    await press('기억으로 남기기');
    expect(posts()).toHaveLength(1);
  });

  it('보통 결정에는 알리지 않는다', () => {
    show(
      lineTask(null, {
        text: '2027-01-01부터 3,000만 원은 재무실장이 승인한다',
      }),
    );
    expect(card().textContent).not.toContain('것 같아요');
    expect(card().textContent).not.toContain('부탁 같아요');
  });

  it.each([
    ['연결이 끊기면', () => new TypeError('Failed to fetch')],
    ['서버 오류면', () => refusal(502, 'BAD_GATEWAY')],
  ])('%s 그대로 두고, 다시 누르면 같은 요청을 보낸다', async (_name, lost) => {
    show(lineTask());
    replies(lost());
    await press('기억으로 남기기');
    screen.getByRole('alert');
    expect(onChanged).not.toHaveBeenCalled();
    replies(answer(waiting()));
    await press('기억으로 남기기');
    const [first, second] = posts();
    expect(second).toEqual(first);
  });

  it('다른 사람이 먼저 기억으로 보냈으면 그 상태를 보인다', async () => {
    show(lineTask());
    replies(
      refusal(409, 'MEETING_STATE_CONFLICT'),
      now(waiting({ cancellable: false })),
    );
    await press('기억으로 남기기');
    expect(screen.getByRole('alert').textContent).toBe(
      '그사이 이 줄의 기억이 바뀌었어요: 승인을 기다리는 중',
    );
    expect(card().textContent).toContain('보낸 사람이나 관리자가 거둘 수');
    none('기억으로 남기기');
    expect(onChanged).toHaveBeenCalled();
  });

  it('보내려는 사이 줄이 지워졌으면 더 보내지 않는다', async () => {
    show(lineTask());
    replies(refusal(404, 'NOT_FOUND'), savedMeeting([]));
    await press('기억으로 남기기');
    expect(screen.getByRole('alert').textContent).toBe(
      '그사이 이 줄이 지워졌어요.',
    );
    none(/./);
  });
});

describe('바꾸기', () => {
  it('기억을 바꾸기 전에 쓰던 전문가도 새 글을 쓴다고 알린다', async () => {
    show(pastTask(confirmed({ agents: ['law'] })));
    const said = card().textContent;
    expect(said).toContain('지난 결정에서 보낸 기억이 있어요');
    expect(said).toContain(
      '지금 이 기억을 쓰는 전문가는 새 글도 함께 써요. FIN · LAW가 함께 새 글을 써요.',
    );
    replies(answer(waiting()));
    await press('기억 바꾸기');
    expect(posts()[0]).toMatchObject({
      path: 'meetings/m1/lines/l1/memory',
      body: { replaces: 'mem-1', agents: ['fin'] },
    });
  });

  it('언제부터만 고치면 같은 글로 보내지 않는다', async () => {
    // 이미 시작한 날로 고친 것은 바뀌는 것이 없어 늘 거절된다. 앞날이면 글이 같아도 바뀐다.
    const view = show(lineTask(confirmed(), { since: '2020-01-01' }));
    expect(card().textContent).toContain('글도 시작일도 같아요');
    await press('기억 바꾸기');
    expect(fetched).not.toHaveBeenCalled();
    view.unmount();
    show(lineTask(confirmed(), { since: '2099-01-01' }));
    expect(card().textContent).toContain('2099-01-01부터 적용');
    replies(answer(waiting()));
    await press('기억 바꾸기');
    expect(posts()).toHaveLength(1);
  });

  it('회의 기록의 글이 아니라 지금 기억의 글로 채웠으면 그렇게 알린다', () => {
    const said = '지금 기억의 글로 채웠어요';
    const filled = (fact: string) => ({
      ...lineTask(confirmed(), { since: '2099-01-01' }),
      fact,
    });
    const view = show(filled('승인 기준: 2,000만 원부터 승인한다'));
    expect(card().textContent).toContain(said);
    write('승인 기준: 3,000만 원부터 승인한다');
    expect(card().textContent).not.toContain(said);
    view.unmount();
    show(filled('승인 기준: 3,000만 원부터 승인한다'));
    expect(card().textContent).not.toContain(said);
  });

  it('바꾸려던 기억이 바뀌었으면 지금 상태를 다시 읽어 고르게 한다', async () => {
    show(lineTask(confirmed(), { text: '새 글' }));
    replies(
      refusal(409, 'MEMORY_STATE_CONFLICT'),
      now(confirmed({ id: 'mem-2', state: 'CHANGED', text: '남이 바꾼 글' }), {
        text: '새 글',
      }),
    );
    await press('기억 바꾸기');
    expect(screen.getByRole('alert').textContent).toContain('남이 바꾼 글');
    expect(posts()).toHaveLength(1);
    replies(answer(waiting()));
    await press('기억 바꾸기');
    expect(posts()[1].body.replaces).toBe('mem-2');
  });
});

describe('거두기와 취소', () => {
  it('지난 결정의 기억이 승인을 기다리면 거두고 다시 보낼지 묻는다', async () => {
    show(pastTask(waiting()));
    expect(card().textContent).toContain('옛 글로 승인을 기다리고 있어요');
    none('기억으로 남기기');
    // 거둔 뒤에는 이 줄과 지난 줄을 다시 읽는다.
    replies(
      cancelled(),
      now(null, { text: '4,000만 원부터 승인한다' }),
      savedMeeting([savedLine('past-1', { memory: ended() })], { id: 'm0' }),
    );
    await press('요청 거두기');
    expect(posts()).toEqual([
      {
        path: 'memories/mem-1/cancel',
        body: { requestId: expect.any(String), expectedStatus: 'CANDIDATE' },
      },
    ]);
    expect(card().textContent).toContain('요청을 거뒀어요.');
    expect(fact().value).toBe('승인 기준: 4,000만 원부터 승인한다');
    replies(answer(waiting()));
    await press('기억으로 남기기');
    expect(posts()[1].body.replaces).toBeNull();
  });

  it('거둔 뒤 앞서 쓰이던 기억이 다시 보이면 그 기억을 바꿀지 묻는다', async () => {
    show(lineTask(waiting({ id: 'mem-2' }), { text: '새 글' }));
    replies(cancelled(), now(confirmed(), { text: '새 글' }));
    await press('요청 거두기');
    none('기억으로 남기기');
    replies(answer(waiting()));
    await press('기억 바꾸기');
    expect(posts()[1].body.replaces).toBe('mem-1');
  });

  it('거두려는 사이 승인됐으면 기억 바꾸기로 바뀐다', async () => {
    show(lineTask(waiting(), { text: '새 글' }));
    replies(
      refusal(409, 'MEMORY_STATE_CONFLICT'),
      now(confirmed(), { text: '새 글' }),
    );
    await press('요청 거두기');
    expect(screen.getByRole('alert').textContent).toBe(
      '그사이 상태가 바뀌었어요: 기억으로 저장됨',
    );
    none('요청 거두기');
    button('기억 바꾸기');
  });

  it('거두기만 물은 사이 승인됐으면 저절로 취소하지 않고 다시 묻는다', async () => {
    show(cancelOf(at, words(), waiting()));
    expect(card().textContent).not.toContain('이전 기억이 있으면');
    replies(refusal(409, 'MEMORY_STATE_CONFLICT'), now(confirmed()));
    await press('요청 거두기');
    expect(posts()).toHaveLength(1);
    // 확정된 것을 취소하면 앞의 기억이 되살아난다.
    expect(card().textContent).toContain(
      '이 기억이 대신한 이전 기억이 있으면 그 기억이 다시 쓰여요.',
    );
    replies(cancelled());
    await press('기억 취소');
    expect(posts()[1].body.expectedStatus).toBe('CONFIRMED');
    expect(onDone).toHaveBeenCalledWith('기억을 취소했어요.');
  });

  it('뺀 줄의 기억을 거두지 못하면 확인할 곳을 알리고 다시 누를 수 있다', async () => {
    show(cancelOf(at, words(), waiting()));
    replies(refusal(409, 'MEMORY_STATE_CONFLICT'), savedMeeting([]));
    await press('요청 거두기');
    expect(screen.getByRole('alert').textContent).toContain(
      '방 위쪽 [기억]에서 지금 상태를 확인해 주세요.',
    );
    button('요청 거두기');
    expect(onDone).not.toHaveBeenCalled();
  });
});
