// @vitest-environment jsdom

/********************************************************
 파일명 : meeting-dialog.test.tsx (components/collab)
 설 명 : 회의 기록 창(이슈 #620) — 초안을 기다리고, 고쳐 남기고, 저장에 실패하거나 그사이 남이 바꿔도 쓰던 글을 버리지 않는 것을 본다.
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
import { toast } from 'sonner';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { authFetch } from '@/lib/api/http';
import type { Meeting, MeetingMemory, MeetingSave } from '@/lib/api/meetings';
import { MeetingDialog } from './meeting-dialog';
import {
  confirmed,
  draftLine,
  meeting,
  savedLine,
  savedMeeting,
  savedRef,
  waiting,
} from './meeting-test-data';
import type { MeetingTarget } from './use-meetings';

vi.mock('@/lib/api/http', () => ({ authFetch: vi.fn() }));
vi.mock('sonner', () => ({ toast: { success: vi.fn() } }));

const fetched = vi.mocked(authFetch);
const onChanged = vi.fn();
const onClose = vi.fn();
const confirm = vi.fn();

type Reply = Meeting | Response | Error;
/** 방의 목록은 차례를 기다리지 않는다. 다른 회의의 기록과, 마지막으로 온 남긴 기록이다. */
let others: Meeting[] = [];
let latest: Meeting | null = null;
type Answer = () => Promise<Response>;
let queue: Answer[] = [];
/** 응답을 온 순서대로 준다. */
const replies = (...values: Reply[]) => {
  for (const value of values)
    queue.push(async () => {
      if (value instanceof Error) throw value;
      if (value instanceof Response) return value;
      if (value.status === 'SAVED') latest = value;
      return Response.json(value);
    });
};
const listing = () =>
  Response.json({ meetings: latest ? [latest, ...others] : others });
const refusal = (status: number, code: string) =>
  Response.json({ error: { code } }, { status });
const conflict = () => refusal(409, 'MEETING_STATE_CONFLICT');
const offline = () => new TypeError('Failed to fetch');

const calls = (method: string) =>
  fetched.mock.calls.filter(([, init]) => (init?.method ?? 'GET') === method);
const sent = (at = -1): MeetingSave =>
  JSON.parse(String(calls('PUT').at(at)?.[1]?.body));

const button = (name: string | RegExp) =>
  screen.getByRole<HTMLButtonElement>('button', { name });
const type = (name: string, value: string) =>
  fireEvent.change(screen.getByLabelText(name), { target: { value } });
const body = () => screen.getByRole('alertdialog').textContent ?? '';

async function open(first: Reply, target: MeetingTarget = { answerId: 'a1' }) {
  replies(first);
  const view = render(
    <MeetingDialog
      threadId="room-1"
      target={target}
      onChanged={onChanged}
      onClose={onClose}
    />,
  );
  await waitFor(() => expect(screen.queryByText('불러오는 중…')).toBeNull());
  return view;
}
/** 줄을 펴서 한 칸을 고친다. */
function rewrite(line: string, value: string, field = '내용') {
  const unfold = screen.queryByRole('button', { name: `고치기: ${line}` });
  if (unfold) fireEvent.click(unfold);
  type(field, value);
}
async function save(name = '남기기') {
  await act(async () => fireEvent.click(button(name)));
  await waitFor(() =>
    expect(screen.queryByRole('button', { name: '남기는 중…' })).toBeNull(),
  );
}

const twoLines = meeting({
  draft: [
    draftLine('d1', { text: '하나' }),
    draftLine('d2', { topic: '회식', text: '둘', agents: [] }),
  ],
});

beforeEach(() => {
  vi.resetAllMocks();
  others = [];
  latest = null;
  queue = [];
  fetched.mockImplementation(async (url, init) =>
    /\/meetings$/.test(String(url)) && (init?.method ?? 'GET') === 'GET'
      ? listing()
      : ((await queue.shift()?.()) as Response),
  );
  vi.stubGlobal('confirm', confirm);
});
afterEach(() => {
  cleanup();
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

describe('초안을 고쳐 남긴다', () => {
  it('고친 글과 전문가를 보내고 답변의 표시를 바꾼다', async () => {
    await open(twoLines);
    expect(body()).toContain('메시지 23개');
    rewrite('하나', '하나 고침');
    const topic = screen.getAllByRole('group', { name: '맡은 전문가' })[0];
    fireEvent.click(within(topic).getByLabelText('LAW'));
    fireEvent.click(button('빼기: 둘'));
    expect(body()).toContain('뺐어요: 둘');
    fireEvent.click(button('되돌리기: 둘'));

    replies(savedMeeting([savedLine('l1')]));
    await save();
    expect(sent()).toMatchObject({
      version: 1,
      basis: 4,
      lines: [
        { key: 'd1', text: '하나 고침', agents: ['fin', 'law'] },
        { key: 'd2', topic: '회식', text: '둘', agents: [] },
      ],
      replacements: [],
    });
    expect(onChanged).toHaveBeenLastCalledWith('a1', {
      id: 'm1',
      status: 'SAVED',
    });
    expect(toast.success).toHaveBeenCalledWith('회의 기록으로 남겼어요.');
    expect(onClose).toHaveBeenCalled();
    expect(confirm).not.toHaveBeenCalled();
  });

  it('줄과 안건을 더하면 첫 칸으로 가고, 안건 이름을 치는 동안 초점과 줄의 자리가 그대로다', async () => {
    await open(twoLines);
    fireEvent.click(button('안건 더하기'));
    const name = screen.getAllByLabelText<HTMLInputElement>('안건 이름')[2];
    expect(document.activeElement).toBe(name);
    // 앞 안건과 이름이 같아지는 순간에도 묶이지 않는다.
    fireEvent.change(name, { target: { value: '승인 기준' } });
    fireEvent.change(name, { target: { value: '승인 기준 둘' } });
    expect(document.activeElement).toBe(name);
    expect(screen.getAllByLabelText('안건 이름')[2]).toBe(name);

    fireEvent.click(button('접기: 새 줄'));
    fireEvent.click(button('줄 더하기: 회식'));
    expect(document.activeElement).toBe(screen.getByLabelText('내용'));
  });

  it('빼기와 잇지 않기를 눌러도 초점을 잃지 않는다', async () => {
    await open(
      meeting({
        draft: [
          draftLine('d1', {
            previous: { ...savedRef(), relation: 'CHANGED', overlap: false },
          }),
        ],
      }),
    );
    for (const [before, after] of [
      [/^잇지 않기/, /^다시 잇기/],
      [/^빼기/, /^되돌리기/],
    ]) {
      button(before).focus();
      fireEvent.click(button(before));
      expect(document.activeElement).toBe(button(after));
    }
  });

  it('날짜를 덜 채웠거나 연도가 두 자리면 보내지 않고 그 칸으로 간다', async () => {
    await open(twoLines);
    fireEvent.click(button('고치기: 하나'));
    type('언제부터', '0027-01-01');
    await save();
    expect(calls('PUT')).toHaveLength(0);
    expect(screen.getByRole('alert').textContent).toBe(
      '날짜를 끝까지 적어 주세요.',
    );
    expect(document.activeElement).toBe(screen.getByLabelText('언제부터'));
    type('언제부터', '2027-01-01');
    replies(savedMeeting([savedLine('l1')]));
    await save();
    expect(sent().lines[0].since).toBe('2027-01-01');
  });

  it('이유만 있는 안은 보내지 않고 그 칸을 알리고, 빈 안은 뺀다', async () => {
    await open(
      meeting({
        draft: [
          draftLine('d1', {
            text: '하나',
            rejected: [{ text: '다른 안', reason: '비쌈' }],
          }),
        ],
      }),
    );
    rewrite('하나', '', '안');
    await save();
    expect(screen.getByRole('alert').textContent).toBe(
      '고르지 않은 안을 적거나 그 안을 빼 주세요.',
    );
    expect(document.activeElement).toBe(screen.getByLabelText('안'));
    expect(calls('PUT')).toHaveLength(0);
    type('고르지 않은 이유', '');
    replies(savedMeeting([savedLine('l1')]));
    await save();
    expect(sent().lines[0].rejected).toEqual([]);
  });

  it('담지 못한 앞부분과 읽지 못한 부분, 등급을 알린다', async () => {
    const range = { ...twoLines.range, unread: '그림 두 장' };
    await open({ ...twoLines, skipped: 12, grade: 'SECRET', range });
    expect(body()).toContain('앞부분 메시지 12개는 초안에 담지 못했어요');
    expect(body()).toContain('읽지 못한 부분이 있어요: 그림 두 장');
    expect(body()).toContain('기밀 회의라 물어볼 때만 내용을 읽어요');
  });
});

describe('맡을 전문가', () => {
  it('고르지 않은 안건이 있으면 보내지 않고 그 자리로 간다', async () => {
    await open(
      meeting({
        draft: [
          draftLine('d1'),
          draftLine('d2', { topic: '회식', agents: null }),
        ],
      }),
    );
    expect(body()).toContain('고르지 않은 안건이 1개 있어요');
    const group = screen.getAllByRole('group', { name: '맡은 전문가' })[1];
    expect(group.textContent).toContain('맡을 전문가를 골라 주세요.');
    expect(group.className).toContain('bg-amber-100');
    await save();
    expect(calls('PUT')).toHaveLength(0);
    expect(screen.getByRole('alert').textContent).toContain('1개 남았어요');
    expect(group.contains(document.activeElement)).toBe(true);
  });

  it('맡을 전문가 없음은 고른 것이고 다른 전문가와 함께 고를 수 없다', async () => {
    await open(meeting({ draft: [draftLine('d1', { agents: null })] }));
    const box = (name: string) => screen.getByLabelText<HTMLInputElement>(name);
    fireEvent.click(box('맡을 전문가 없음'));
    expect(body()).not.toContain('골라 주세요');
    fireEvent.click(box('SOL'));
    expect(box('맡을 전문가 없음').checked).toBe(false);
    fireEvent.click(box('맡을 전문가 없음'));
    expect(box('SOL').checked).toBe(false);
    replies(savedMeeting([savedLine('l1')]));
    await save();
    expect(sent().lines[0].agents).toEqual([]);
  });

  it('여러 명을 고르고 한 줄만 따로 고를 수 있다', async () => {
    await open(
      meeting({
        draft: [
          draftLine('d1', { text: '하나' }),
          draftLine('d2', { text: '둘' }),
        ],
      }),
    );
    fireEvent.click(button('고치기: 둘'));
    fireEvent.click(button('이 줄만 따로 고르기'));
    const own = screen.getByRole('group', { name: '이 줄을 맡은 전문가' });
    fireEvent.click(within(own).getByLabelText('LAW'));
    fireEvent.click(within(own).getByLabelText('FIN'));
    const topic = screen.getByRole('group', { name: '맡은 전문가' });
    fireEvent.click(within(topic).getByLabelText('SOL'));
    replies(savedMeeting([savedLine('l1')]));
    await save();
    expect(sent().lines.map(({ agents }) => agents)).toEqual([
      ['sol', 'fin'],
      ['law'],
    ]);
  });
});

it('이 줄만 따로 고르거나 안건을 따르게 해도 초점을 잃지 않는다', async () => {
  await open(twoLines);
  fireEvent.click(button('고치기: 하나'));
  const own = button('이 줄만 따로 고르기');
  own.focus();
  fireEvent.click(own);
  expect(document.activeElement).toBe(button('안건의 전문가 따르기'));
  fireEvent.click(button('안건의 전문가 따르기'));
  expect(document.activeElement).toBe(button('이 줄만 따로 고르기'));
  expect(
    screen.queryByRole('group', { name: '이 줄을 맡은 전문가' }),
  ).toBeNull();
});

describe('지난 기록과의 이어짐', () => {
  const same = (change = {}) =>
    draftLine('d1', {
      match: 'SAME',
      changed: true,
      text: '새 글',
      agents: ['fin'],
      saved: savedRef({
        text: '남긴 글귀',
        reason: '남긴 이유',
        rejected: [{ text: '남긴 안', reason: null }],
        agents: ['law'],
      }),
      ...change,
    });

  it('이미 남긴 안건은 접어 두고 바꾸기를 고른 것만, 남긴 전문가로 보낸다', async () => {
    await open(
      meeting({
        draft: [
          same({
            reason: '새 이유',
            rejected: [{ text: '새 안', reason: null }],
          }),
          draftLine('d2', { match: 'SAME', saved: savedRef({ lineId: 'p2' }) }),
        ],
      }),
    );
    expect(body()).toContain('모두 이미 남긴 안건이에요');
    expect(body()).toContain('이미 남긴 안건 2개 · 달라진 것 1개');
    // 바꾸면 이유와 고르지 않은 안도 바뀐다고 보인다.
    for (const text of ['남긴 이유', '남긴 안', '새 이유', '새 안'])
      expect(body()).toContain(text);
    expect(body()).toContain('맡은 전문가: LAW (그대로 둬요)');
    await save();
    expect(screen.getByRole('alert').textContent).toContain('남길 것이 없어요');

    fireEvent.click(screen.getByLabelText(/^새로 정리한 글로 바꾸기/));
    replies(savedMeeting([]));
    await save();
    expect(sent()).toMatchObject({
      lines: [],
      replacements: [
        { key: 'd1', lineId: 'past-1', reason: '새 이유', agents: ['law'] },
      ],
    });
  });

  it('바꾸려던 줄을 남이 고치면 고른 것을 풀고 알린다', async () => {
    const now = meeting({ draft: [same()] });
    await open(now);
    const box = () =>
      screen.getByLabelText<HTMLInputElement>(/^새로 정리한 글로 바꾸기/);
    fireEvent.click(box());
    replies(
      conflict(),
      meeting({
        basis: 5,
        draft: [same({ saved: savedRef({ text: '남이 고친 글' }) })],
      }),
    );
    await save();
    expect(box().checked).toBe(false);
    expect(body()).toContain('남긴 글이 그사이 바뀌었어요. 다시 골라 주세요.');
  });

  it('잇지 않기를 고르면 linked를 false로 보내고, 종류를 바꾸면 이어짐의 말도 바뀐다', async () => {
    await open(
      meeting({
        draft: [
          draftLine('d1', {
            kind: 'OPEN',
            text: '하나',
            previous: {
              ...savedRef({ kind: 'OPEN', text: '지난번 글' }),
              relation: 'CONTINUED',
              overlap: false,
            },
          }),
          draftLine('d2', { near: savedRef() }),
        ],
      }),
    );
    expect(body()).toContain('12-22 회의에서 이어짐');
    expect(body()).toContain('지난 글: 지난번 글');
    expect(body()).toContain('12-22에 남긴 것과 같은 대화에서 나왔어요.');
    expect(body()).not.toContain('이번에 정해짐');
    fireEvent.click(button('고치기: 하나'));
    fireEvent.click(screen.getByLabelText('정한 것'));
    expect(body()).toContain('12-22 회의에서 이어짐 · 이번에 정해짐');
    fireEvent.click(button('잇지 않기: 하나'));
    expect(body()).toContain('이어지지 않는 새 이야기로 남겨요');
    replies(savedMeeting([savedLine('l1')]));
    await save();
    expect(sent().lines[0]).toMatchObject({ linked: false, kind: 'DECIDED' });
  });
});

describe('초안을 기다린다', () => {
  const waiting = meeting({
    status: 'DRAFTING',
    version: 0,
    progress: { done: 0, total: 0 },
  });
  const step = (ms: number) => act(() => vi.advanceTimersByTimeAsync(ms));
  async function openWaiting() {
    vi.useFakeTimers();
    replies(waiting);
    const view = render(
      <MeetingDialog
        threadId="room-1"
        target={{ answerId: 'a1' }}
        onChanged={onChanged}
        onClose={onClose}
      />,
    );
    await step(0);
    return view;
  }

  it('만드는 동안 3초마다 읽고 초안이 오면 멈춘다', async () => {
    await openWaiting();
    expect(body()).toContain('차례를 기다리는 중이에요');
    expect(screen.queryByRole('button', { name: '남기기' })).toBeNull();
    await step(2999);
    expect(calls('GET')).toHaveLength(0);
    replies(offline());
    await step(1);
    expect(body()).toContain('저절로 다시 확인해요');
    replies({ ...waiting, progress: { done: 1, total: 4 } });
    await step(3000);
    expect(body()).toContain('4개 중 1개를 읽었어요');
    expect(body()).not.toContain('저절로 다시 확인해요');
    replies(twoLines);
    await step(3000);
    expect(body()).toContain('초안이 나왔어요');
    expect(calls('GET')).toHaveLength(3);
    await step(9000);
    expect(calls('GET')).toHaveLength(3);
  });

  it('묻지 않고 닫히고, 닫으면 더 읽지 않는다', async () => {
    const { unmount } = await openWaiting();
    fireEvent.click(button('닫기'));
    expect(confirm).not.toHaveBeenCalled();
    expect(onClose).toHaveBeenCalled();
    unmount();
    await step(9000);
    expect(calls('GET')).toHaveLength(0);
  });

  it('늦게 온 상태 응답이 새 초안을 덮지 않는다', async () => {
    const { rerender } = await openWaiting();
    let late: (response: Response) => void = () => undefined;
    queue.push(
      () =>
        new Promise((resolve) => {
          late = resolve;
        }),
    );
    await step(3000);
    // 읽는 사이 창이 다른 답변의 것이 됐다.
    replies({ ...twoLines, id: 'm2', answerId: 'a2' });
    rerender(
      <MeetingDialog
        threadId="room-1"
        target={{ answerId: 'a2' }}
        onChanged={onChanged}
        onClose={onClose}
      />,
    );
    await step(0);
    expect(body()).toContain('하나');
    late(Response.json({ ...waiting, progress: { done: 1, total: 4 } }));
    await step(0);
    expect(body()).toContain('하나');
    expect(body()).not.toContain('회의를 정리하고 있어요');
  });

  it('초안을 만들지 못하면 직접 써서 남길 수 있다', async () => {
    await open(meeting({ status: 'FAILED' }));
    expect(body()).toContain('초안을 만들지 못했어요');
    fireEvent.click(button('안건 더하기'));
    type('안건 이름', '회식');
    type('내용', '금요일에 한다');
    fireEvent.click(screen.getByLabelText('맡을 전문가 없음'));
    replies(savedMeeting([savedLine('l1')]));
    await save();
    expect(sent().lines).toEqual([
      {
        topic: '회식',
        kind: 'DECIDED',
        text: '금요일에 한다',
        reason: null,
        rejected: [],
        since: null,
        owner: null,
        due: null,
        agents: [],
      },
    ]);
  });

  it('기다리던 초안이 실패하면 소리 내어 알린다', async () => {
    await openWaiting();
    replies(meeting({ status: 'FAILED' }));
    await step(3000);
    expect(screen.getByRole('alert').textContent).toContain(
      '초안을 만들지 못했어요',
    );
  });

  it('다시 만들기를 누르면 처음부터 기다리고, 직접 쓴 글이 있으면 남아 있다고 알린다', async () => {
    const mine = '직접 쓴 글은 그대로 있어요';
    await open(meeting({ status: 'FAILED' }));
    replies(waiting);
    await act(async () => fireEvent.click(button('다시 만들기')));
    expect(String(calls('POST')[1][0])).toMatch(/\/m1\/draft$/);
    expect(body()).toContain('회의를 정리하고 있어요');
    expect(body()).not.toContain(mine);
    cleanup();

    await open(meeting({ status: 'FAILED' }));
    fireEvent.click(button('안건 더하기'));
    type('내용', '내가 쓴 줄');
    vi.useFakeTimers();
    replies(waiting);
    await act(async () => fireEvent.click(button('다시 만들기')));
    expect(body()).toContain(mine);
    replies({ ...waiting, progress: { done: 1, total: 4 } });
    await step(3000);
    expect(body()).toContain(mine);
  });

  it('열지 못하면 까닭과 다시 조회를 보인다', async () => {
    await open(refusal(409, 'MEETING_NOT_MINUTES'));
    expect(screen.getByRole('alert').textContent).toContain(
      '이 답변으로는 회의 기록을 만들 수 없어요',
    );
    replies(twoLines);
    fireEvent.click(button('다시 조회'));
    await waitFor(() => expect(body()).toContain('하나'));
  });
});

describe('저장에 실패해도 글이 남는다', () => {
  it('연결이 끊겨 남기지 못하면 쓰던 글을 두고 까닭을 알린다', async () => {
    await open(twoLines);
    rewrite('하나', '하나 고침');
    replies(offline(), twoLines);
    await save();
    expect(screen.getByRole('alert').textContent).toContain(
      '서버에 연결하지 못했어요',
    );
    expect(screen.getByLabelText<HTMLTextAreaElement>('내용').value).toBe(
      '하나 고침',
    );
    expect(onClose).not.toHaveBeenCalled();
    // 확인도 못 하면 남았다고도 남지 않았다고도 하지 않는다.
    replies(offline(), offline());
    await save();
    expect(screen.getByRole('alert').textContent).toContain(
      '남았는지 확인하지 못했어요',
    );
  });

  it.each([
    ['MEETING_LINE_INVALID', 400, '빈 칸이나 너무 긴 글'],
    ['MEETING_ROOM_CLOSED', 409, '잠기거나 보관된 방'],
  ])('%s로 거절되면 다시 읽지 않고 글을 둔다', async (code, status, why) => {
    await open(twoLines);
    rewrite('하나', '하나 고침');
    replies(refusal(status, code));
    await save();
    expect(screen.getByRole('alert').textContent).toContain(why);
    // 남기기 전에 방의 목록만 읽는다.
    expect(
      calls('GET').map(([url]) => /\/meetings$/.test(String(url))),
    ).toEqual([true]);
    screen.getByDisplayValue('하나 고침');
  });

  it('남았는데 응답을 잃었으면 다시 보내지 않고 남은 것으로 본다', async () => {
    await open(twoLines);
    rewrite('하나', '하나 고침');
    replies(
      offline(),
      savedMeeting([
        savedLine('l1', { text: '하나 고침' }),
        savedLine('l2', { topic: '회식', text: '둘', agents: [] }),
      ]),
    );
    await save();
    expect(calls('PUT')).toHaveLength(1);
    expect(toast.success).toHaveBeenCalledWith('회의 기록으로 남겼어요.');
    expect(onClose).toHaveBeenCalled();
  });

  it('남기는 동안에는 고치거나 닫을 수 없다', async () => {
    await open(twoLines);
    let answer: (response: Response) => void = () => undefined;
    queue.push(
      () =>
        new Promise((resolve) => {
          answer = resolve;
        }),
    );
    await act(async () => fireEvent.click(button('남기기')));
    const fields = screen.getByRole<HTMLFieldSetElement>('group', {
      name: '회의 기록의 안건',
    });
    expect(fields.disabled).toBe(true);
    fireEvent.keyDown(document.body, { key: 'Escape' });
    expect(onClose).not.toHaveBeenCalled();
    await act(async () =>
      answer(Response.json(savedMeeting([savedLine('l1')]))),
    );
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it('고친 글이 있으면 닫기 전에 묻고, 아니라고 하면 그대로 둔다', async () => {
    await open(twoLines);
    const blocked = () =>
      !window.dispatchEvent(new Event('beforeunload', { cancelable: true }));
    // 펴 보기만 한 것은 고친 것이 아니다.
    fireEvent.click(button('고치기: 하나'));
    expect(blocked()).toBe(false);
    type('내용', '하나 고침');
    expect(blocked()).toBe(true);
    confirm.mockReturnValue(false);
    fireEvent.keyDown(document.body, { key: 'Escape' });
    expect(confirm).toHaveBeenCalledTimes(1);
    expect(onClose).not.toHaveBeenCalled();
    screen.getByDisplayValue('하나 고침');
    confirm.mockReturnValue(true);
    fireEvent.click(button('취소'));
    expect(onClose).toHaveBeenCalled();
  });
});

describe('그사이 남이 바꿨다', () => {
  it('남이 먼저 남겼으면 그 기록과 내가 쓰던 글을 함께 보인다', async () => {
    await open(twoLines);
    rewrite('하나', '내가 고친 하나');
    fireEvent.click(button('안건 더하기'));
    fireEvent.change(screen.getAllByLabelText('안건 이름')[2], {
      target: { value: '점검' },
    });
    const texts = screen.getAllByLabelText('내용');
    fireEvent.change(texts[1], { target: { value: '직접 쓴 글' } });
    fireEvent.click(screen.getAllByLabelText('맡을 전문가 없음')[2]);
    replies(
      conflict(),
      savedMeeting([
        savedLine('l1', { text: '하나' }),
        savedLine('l2', { topic: '회식', text: '남이 고친 둘', agents: [] }),
      ]),
    );
    await save();
    expect(body()).toContain('김서연 대리 님이 먼저 남겼어요');
    expect(body()).toContain(
      '뺀 줄, 바꾼 전문가, 잇지 않기, 기억으로 남기기는 다시 골라 주세요',
    );
    // 고르지 않은 것은 말하지 않는다.
    expect(body()).not.toContain('바꾸기로 고른 안건은');
    expect(body()).toContain('남이 고친 둘');
    expect(onChanged).toHaveBeenLastCalledWith('a1', {
      id: 'm1',
      status: 'SAVED',
    });
    const mine = screen.getByRole('list', { name: '내가 쓰던 글' });
    expect(within(mine).getAllByRole('listitem')).toHaveLength(2);

    // 초안의 그 줄에 바꿔 넣고, 직접 쓴 것은 줄로 더한다.
    fireEvent.click(button('이 글로 바꾸기: 내가 고친 하나'));
    expect(document.activeElement).toBe(
      screen.getByDisplayValue('내가 고친 하나'),
    );
    fireEvent.click(button('줄로 더하기: 직접 쓴 글'));
    expect(document.activeElement).toBe(screen.getByDisplayValue('직접 쓴 글'));
    expect(screen.queryByRole('list', { name: '내가 쓰던 글' })).toBeNull();
    replies(savedMeeting([savedLine('l1')], { version: 3 }));
    await save('고친 대로 남기기');
    expect(sent().version).toBe(2);
    expect(sent().lines).toMatchObject([
      { id: 'l1', text: '내가 고친 하나' },
      { id: 'l2', text: '남이 고친 둘' },
      { topic: '점검', text: '직접 쓴 글', agents: [] },
    ]);
    expect(sent().lines[2]).not.toHaveProperty('id');
  });

  it('겹치면 알림으로 초점이 간다', async () => {
    const saved = savedMeeting([savedLine('l1'), savedLine('l2')]);
    await open(saved, { meetingId: 'm1' });
    // 뺀 줄은 "내가 쓰던 글"에 남지 않아 알림이 아니면 알 길이 없다.
    fireEvent.click(screen.getAllByRole('button', { name: /^빼기/ })[0]);
    replies(conflict(), { ...saved, version: 3, updatedBy: '박지훈 과장' });
    button('고친 대로 남기기').focus();
    await save('고친 대로 남기기');
    expect(document.activeElement?.textContent).toContain(
      '그사이 박지훈 과장 님이 이 기록을 고쳤어요',
    );
  });

  it('잇지 않기만 고른 사이 남이 안건을 닫으면 남긴 것으로 보지 않는다', async () => {
    const saved = savedMeeting([
      savedLine('l1', {
        text: '하나',
        previous: {
          lineId: 'past-1',
          date: '2026-12-22',
          topic: '승인 기준',
          kind: 'DECIDED',
          relation: 'CHANGED',
          overlap: false,
        },
      }),
    ]);
    await open(saved, { meetingId: 'm1' });
    fireEvent.click(button('잇지 않기: 하나'));
    replies(conflict(), { ...saved, version: 3, updatedBy: '박지훈 과장' });
    await save('고친 대로 남기기');
    expect(onClose).not.toHaveBeenCalled();
    expect(toast.success).not.toHaveBeenCalled();
    expect(body()).toContain('박지훈 과장 님이 이 기록을 고쳤어요');
  });

  it('바꾸기를 골랐는데 남이 같은 초안을 남겼으면 성공으로 보지 않고 확인할 곳을 알린다', async () => {
    await open(
      meeting({
        draft: [
          draftLine('d1', { text: '하나' }),
          draftLine('d2', {
            match: 'SAME',
            changed: true,
            text: '새 글',
            saved: savedRef({ text: '남긴 글귀' }),
          }),
        ],
      }),
    );
    fireEvent.click(screen.getByLabelText(/^새로 정리한 글로 바꾸기/));
    replies(conflict(), savedMeeting([savedLine('l1', { text: '하나' })]));
    await save();
    expect(onClose).not.toHaveBeenCalled();
    expect(body()).toContain(
      '바꾸기로 고른 안건은 [회의 기록]에서 확인해 주세요.',
    );
  });

  it.each([
    [
      '초안이 새로 나왔으면 줄을 더했다고',
      { ...twoLines, version: 3 },
      '직접 쓴 글 아래에 초안의 줄을 더했어요',
    ],
    [
      '다시 만들다 실패했으면 실패했다고',
      meeting({ status: 'FAILED', version: 3 }),
      '다시 만들었지만 실패했어요',
    ],
    [
      '다른 기록만 바뀌었으면 그렇게',
      meeting({ status: 'FAILED', basis: 5 }),
      '이 방의 다른 회의 기록이 바뀌었어요',
    ],
  ])('실패한 초안에 직접 쓰는 사이 %s 알린다', async (_name, now, notice) => {
    await open(meeting({ status: 'FAILED' }));
    fireEvent.click(button('안건 더하기'));
    type('안건 이름', '점검');
    type('내용', '직접 쓴 글');
    fireEvent.click(screen.getByLabelText('맡을 전문가 없음'));
    replies(conflict(), now);
    await save();
    expect(document.activeElement?.textContent).toContain(notice);
    screen.getByDisplayValue('직접 쓴 글');
  });

  it('쓰던 글이 남아 있으면 남긴 뒤에도 말없이 버리지 않는다', async () => {
    await open(twoLines);
    rewrite('하나', '내가 고친 하나');
    const theirs = savedMeeting([savedLine('l1', { text: '하나' })]);
    replies(conflict(), theirs);
    await save();
    // 쓰던 글을 옮기지 않고 다른 것만 고쳐 남긴다.
    rewrite('하나', '까닭', '이유');
    replies(
      savedMeeting([savedLine('l1', { text: '하나', reason: '까닭' })], {
        version: 3,
      }),
    );
    button('고친 대로 남기기').focus();
    await save('고친 대로 남기기');
    expect(onClose).not.toHaveBeenCalled();
    expect(document.activeElement?.textContent).toContain(
      '아직 옮기지 않은 글이 아래에 있어요',
    );
    button('이 글로 바꾸기: 내가 고친 하나');
    confirm.mockReturnValue(false);
    fireEvent.click(button('취소'));
    expect(confirm).toHaveBeenCalled();
    expect(onClose).not.toHaveBeenCalled();
    // 고친 것이 없어도 쓰던 글이 있으면 묻는다.
    await save('고친 대로 남기기');
    expect(calls('PUT')).toHaveLength(2);
    expect(confirm).toHaveBeenCalledTimes(2);
  });

  it('남이 고친 기록에 내 줄을 덮어쓰지 않는다', async () => {
    await open(savedMeeting([savedLine('l1', { text: '하나' })]), {
      meetingId: 'm1',
    });
    rewrite('하나', '내가 고친 하나');
    replies(
      conflict(),
      savedMeeting(
        [
          savedLine('l1', { text: '하나' }),
          savedLine('l9', { text: '남이 더한 줄' }),
        ],
        { version: 3, updatedBy: '박지훈 과장' },
      ),
    );
    await save('고친 대로 남기기');
    expect(body()).toContain('그사이 박지훈 과장 님이 이 기록을 고쳤어요');
    fireEvent.click(button('이 글로 바꾸기: 내가 고친 하나'));
    replies(savedMeeting([], { version: 4 }));
    await save('고친 대로 남기기');
    expect(sent()).toMatchObject({
      version: 3,
      lines: [
        { id: 'l1', text: '내가 고친 하나' },
        { id: 'l9', text: '남이 더한 줄' },
      ],
    });
  });

  it('남긴 기록을 고치다 연결만 끊겼으면 방의 다른 기록이 바뀌었어도 폼을 그대로 둔다', async () => {
    const mine = savedMeeting([savedLine('l1', { text: '하나' })]);
    await open(mine, { meetingId: 'm1' });
    rewrite('하나', '내가 고친 하나');
    replies(offline(), { ...mine, basis: 99 });
    await save('고친 대로 남기기');
    expect(screen.getByRole('alert').textContent).toContain(
      '서버에 연결하지 못했어요',
    );
    screen.getByDisplayValue('내가 고친 하나');
    expect(screen.queryByRole('list', { name: '내가 쓰던 글' })).toBeNull();
  });

  it('줄이 완전 삭제됐으면 version이 같아도 지금 기록으로 바꾼다', async () => {
    await open(
      savedMeeting([
        savedLine('l1', { text: '하나' }),
        savedLine('l2', { text: '둘' }),
      ]),
      { meetingId: 'm1' },
    );
    rewrite('하나', '내가 고친 하나');
    replies(conflict(), savedMeeting([savedLine('l1', { text: '하나' })]));
    await save('고친 대로 남기기');
    expect(body()).toContain('그사이 이 기록의 줄이 지워졌어요');
    expect(screen.queryByRole('button', { name: '고치기: 둘' })).toBeNull();
  });

  it('다른 기록이 바뀌면 고친 글을 되살리고, 이미 남긴 것이 된 줄에 쓰던 글은 바꾸기로 보낸다', async () => {
    await open(twoLines);
    rewrite('하나', '내가 고친 하나');
    fireEvent.click(button('접기: 내가 고친 하나'));
    rewrite('둘', '내가 고친 둘');
    replies(
      conflict(),
      meeting({
        basis: 5,
        draft: [
          twoLines.draft[0],
          {
            ...twoLines.draft[1],
            match: 'SAME',
            saved: savedRef({ topic: '회식', text: '둘', agents: ['sol'] }),
          },
        ],
      }),
    );
    await save();
    expect(body()).toContain('이 방의 다른 회의 기록이 바뀌었어요');
    expect(body()).toContain('이어짐과 바꾸기도 다시 확인해 주세요');
    button('고치기: 내가 고친 하나');
    fireEvent.click(button('이 글로 바꾸기: 내가 고친 둘'));
    expect(document.activeElement).toBe(
      screen.getByLabelText(/^새로 정리한 글로 바꾸기/),
    );
    // 고른 것을 풀어도 쓰던 글은 목록으로 돌아온다.
    fireEvent.click(screen.getByLabelText(/^새로 정리한 글로 바꾸기/));
    fireEvent.click(button('이 글로 바꾸기: 내가 고친 둘'));
    replies(savedMeeting([savedLine('l1')]));
    await save();
    expect(sent()).toMatchObject({
      basis: 5,
      lines: [{ key: 'd1', text: '내가 고친 하나' }],
      replacements: [
        { key: 'd2', lineId: 'past-1', text: '내가 고친 둘', agents: ['sol'] },
      ],
    });
  });

  it('직접 쓰는 사이 남이 초안을 다시 만들면 기다렸다가 함께 보인다', async () => {
    await open(meeting({ status: 'FAILED' }));
    fireEvent.click(button('안건 더하기'));
    type('안건 이름', '점검');
    type('내용', '직접 쓴 글');
    fireEvent.click(screen.getByLabelText('맡을 전문가 없음'));
    vi.useFakeTimers();
    replies(
      conflict(),
      meeting({
        status: 'DRAFTING',
        version: 2,
        progress: { done: 0, total: 0 },
      }),
    );
    fireEvent.click(button('남기기'));
    await act(() => vi.advanceTimersByTimeAsync(0));
    expect(body()).toContain('다른 사람이 초안을 다시 만들고 있어요');
    replies({ ...twoLines, version: 3 });
    await act(() => vi.advanceTimersByTimeAsync(3000));
    screen.getByDisplayValue('직접 쓴 글');
    button('고치기: 하나');
  });

  it('남이 지운 기록은 알리고 쓰던 글을 둔다', async () => {
    await open(savedMeeting([savedLine('l1', { text: '하나' })]), {
      meetingId: 'm1',
    });
    rewrite('하나', '내가 고친 하나');
    replies(
      conflict(),
      meeting({ status: 'DELETED', version: 3, deletedBy: null }),
    );
    await save('고친 대로 남기기');
    expect(body()).toContain('다른 사람이 이 기록을 지웠어요');
    expect(
      screen.getByRole('list', { name: '내가 쓰던 글' }).textContent,
    ).toContain('내가 고친 하나');
    expect(screen.queryByRole('button', { name: /남기기$/ })).toBeNull();
    expect(onChanged).toHaveBeenLastCalledWith('a1', null);
  });
});

describe('남긴 기록을 고친다', () => {
  it('고친 것이 없으면 다시 저장하지 않고 닫는다', async () => {
    await open(savedMeeting([savedLine('l1', { text: '하나' })]), {
      meetingId: 'm1',
    });
    screen.getByRole('alertdialog', { name: '회의 기록 고치기' });
    rewrite('하나', '하나 고침');
    type('내용', '하나');
    await save('고친 대로 남기기');
    expect(calls('PUT')).toHaveLength(0);
    expect(confirm).not.toHaveBeenCalled();
    expect(onClose).toHaveBeenCalled();
  });

  it('답변에서 열었는데 이미 남긴 것이면 누가 남겼는지 알린다', async () => {
    await open(savedMeeting([savedLine('l1')]));
    expect(body()).toContain('김서연 대리 님이 이미 남긴 기록이에요');
  });

  it('닫은 줄과 뒤에 바뀐 줄을 고치는 창에 그렇다고 보인다', async () => {
    await open(
      savedMeeting([
        savedLine('l1', {
          kind: 'OPEN',
          text: '하나',
          current: false,
          closed: { by: null, at: '2026-12-30T02:00:00Z' },
        }),
        savedLine('l2', {
          current: false,
          later: {
            lineId: 'l9',
            date: '2026-12-30',
            relation: 'CHANGED',
            overlap: false,
          },
        }),
      ]),
      { meetingId: 'm1' },
    );
    const closed =
      '닫은 안건이에요. 답변에 쓰려면 [회의 기록]에서 다시 열어 주세요.';
    expect(screen.getAllByText(closed)).toHaveLength(1);
    screen.getByText('12-30에 바뀜');
    fireEvent.click(button('고치기: 하나'));
    screen.getByText(closed);
  });

  it('줄이 없는 기록이면 그렇게 알린다', async () => {
    await open(savedMeeting([]), { meetingId: 'm1' });
    expect(body()).toContain('이 회의 기록에는 따로 남은 줄이 없어요.');
  });
});

describe('기억으로 보낸다', () => {
  const REMEMBER = /^다른 방에서도 쓰는 기억으로 남기기/;
  const boxes = () => screen.getAllByLabelText(REMEMBER);
  const card = (name: string) =>
    within(screen.getByRole('region', { name: `기억: ${name}` }));
  const of = (label: string, name: string) =>
    card(name).getByRole('button', { name: `${label}: ${name}` });
  const press = async (name: string, label: string) => {
    await act(async () => fireEvent.click(of(label, name)));
  };
  const posts = () =>
    calls('POST')
      .map(([url, init]) => ({
        path: String(url).replace(/^.*\/threads\/room-1\//, ''),
        body: JSON.parse(String(init?.body)),
      }))
      .filter(({ path }) => path !== 'meetings');
  const answer = (id: string) =>
    Response.json({
      line: savedLine(id, { memory: waiting() }),
      similar: [],
      similarityChecked: true,
    });
  const both = () =>
    savedMeeting([
      savedLine('l1', { text: '하나' }),
      savedLine('l2', { topic: '회식', text: '둘', agents: [] }),
    ]);

  it('남긴 뒤 줄마다 보내고 상태를 보인다', async () => {
    await open(twoLines);
    fireEvent.click(boxes()[0]);
    replies(both());
    await save();
    // 고른 줄만 묻고, 누르기 전에는 보내지 않는다.
    expect(screen.getAllByRole('region')).toHaveLength(1);
    expect(posts()).toHaveLength(0);
    expect(onClose).not.toHaveBeenCalled();
    expect(document.activeElement?.textContent).toBe('회의 기록으로 남겼어요');
    replies(answer('l1'));
    await press('승인 기준 · 하나', '기억으로 남기기');
    expect(posts()[0]).toMatchObject({
      path: 'meetings/m1/lines/l1/memory',
      body: { fact: '승인 기준: 하나', agents: ['fin'] },
    });
    expect(body()).toContain('기억으로 보냈어요: 승인을 기다리는 중');
    fireEvent.click(button('닫기'));
    expect(onClose).toHaveBeenCalled();
    expect(confirm).not.toHaveBeenCalled();
  });

  it('하나가 실패해도 나머지는 보내지고 실패한 것만 같은 요청으로 다시 보낸다', async () => {
    await open(twoLines);
    for (const box of boxes()) fireEvent.click(box);
    replies(both());
    await save();
    fireEvent.click(card('회식 · 둘').getByLabelText('SOL'));
    replies(offline(), answer('l2'), answer('l1'));
    await press('승인 기준 · 하나', '기억으로 남기기');
    await press('회식 · 둘', '기억으로 남기기');
    card('승인 기준 · 하나').getByRole('alert');
    await press('승인 기준 · 하나', '기억으로 남기기');
    const [first, second, again] = posts();
    expect(second.path).toBe('meetings/m1/lines/l2/memory');
    expect(again).toEqual(first);
    expect(calls('PUT')).toHaveLength(1);
  });

  it('고친 것 없이 기억만 고르면 다시 저장하지 않고 보낼 화면으로 간다', async () => {
    await open(both(), { meetingId: 'm1' });
    fireEvent.click(boxes()[0]);
    await save('고친 대로 남기기');
    expect(calls('PUT')).toHaveLength(0);
    expect(onClose).not.toHaveBeenCalled();
    of('기억으로 남기기', '승인 기준 · 하나');
  });

  it('이미 보낸 줄에는 기억 체크박스가 없다', async () => {
    await open(
      savedMeeting([
        savedLine('l1', { text: '하나', memory: waiting() }),
        savedLine('l2', { text: '둘', memory: confirmed() }),
        savedLine('l3', { text: '셋' }),
        savedLine('l4', { text: '넷', kind: 'TODO' }),
      ]),
      { meetingId: 'm1' },
    );
    expect(boxes().map((box) => box.getAttribute('aria-label'))).toEqual([
      '다른 방에서도 쓰는 기억으로 남기기: 셋',
    ]);
  });

  it('남긴 기록을 고치는 창에도 보낸 기억의 상태가 보인다', async () => {
    await open(
      savedMeeting([
        savedLine('l1', { memory: waiting() }),
        savedLine('l2', { memory: confirmed() }),
      ]),
      { meetingId: 'm1' },
    );
    expect(body()).toContain('승인을 기다리는 중');
    expect(body()).toContain('기억으로 저장됨');
  });

  it('기억을 남길 수 없는 방에서는 고르게 하지 않는다', async () => {
    await open({ ...twoLines, memorySavable: false });
    expect(screen.queryByLabelText(REMEMBER)).toBeNull();
    expect(body()).toContain('이 방에서는 기억으로 남길 수 없어요.');
  });

  it('뺀 줄의 기억은 남긴 뒤에도 취소할 수 있다', async () => {
    await open(
      savedMeeting([
        savedLine('l1', { text: '하나', memory: confirmed() }),
        savedLine('l2', { text: '둘' }),
      ]),
      { meetingId: 'm1' },
    );
    fireEvent.click(button('빼기: 하나'));
    replies(savedMeeting([savedLine('l2', { text: '둘' })], { version: 3 }));
    await save('고친 대로 남기기');
    expect(posts()).toHaveLength(0);
    replies(new Response(null, { status: 204 }));
    await press('승인 기준 · 하나', '기억 취소');
    expect(posts()[0]).toMatchObject({
      path: 'memories/mem-1/cancel',
      body: { expectedStatus: 'CONFIRMED' },
    });
    expect(body()).toContain('기억을 취소했어요.');
    // 뺀 줄은 회의 기록에서 다시 찾을 수 없다.
    expect(body()).toContain('방 위쪽 [기억]에서 볼 수 있어요.');
    expect(body()).not.toContain('나중에 보낼 수 있어요.');
  });

  it('지난 결정을 바꾸면 고르지 않아도 그 기억을 바꿀지 묻는다', async () => {
    const previous = {
      ...savedRef({ memory: confirmed({ agents: ['law'] }) }),
      relation: 'CHANGED' as const,
      overlap: false,
    };
    await open(
      meeting({ draft: [draftLine('d1', { text: '새 글', previous })] }),
    );
    expect(screen.queryByLabelText(REMEMBER)).toBeNull();
    expect(body()).toContain('남긴 뒤에 그 기억도 바꿀지 물어봐요.');
    others = [past(confirmed({ agents: ['law'] }))];
    replies(
      savedMeeting([
        savedLine('l1', {
          text: '새 글',
          previous: { ...previous, lineId: 'past-1' },
        }),
      ]),
    );
    await save();
    expect(posts()).toHaveLength(0);
    replies(answer('l1'));
    await press('승인 기준 · 새 글', '기억 바꾸기');
    expect(posts()[0]).toMatchObject({
      path: 'meetings/m1/lines/l1/memory',
      body: { fact: '승인 기준: 새 글', replaces: 'mem-1' },
    });
  });

  const past = (memory: MeetingMemory, change = {}) =>
    savedMeeting([savedLine('past-1', { memory, ...change })], { id: 'm0' });
  const replacing = (memory = confirmed()) =>
    meeting({
      draft: [
        draftLine('d1', {
          match: 'SAME',
          changed: true,
          text: '새 글',
          saved: savedRef({ memory }),
        }),
      ],
    });
  const pick = () =>
    screen.getByLabelText<HTMLInputElement>(/^새로 정리한 글로 바꾸기/);

  it('이미 남긴 안건을 바꾸면 그 안건이 든 기록으로 보낸다', async () => {
    await open(replacing());
    fireEvent.click(pick());
    others = [past(confirmed(), { text: '새 글' })];
    replies(savedMeeting([]));
    await save();
    replies(answer('past-1'));
    await press('승인 기준 · 새 글', '기억 바꾸기');
    expect(posts()[0].path).toBe('meetings/m0/lines/past-1/memory');
  });

  it('기억의 상태만 바뀌었으면 바꾸기로 고른 것을 풀지 않는다', async () => {
    await open(replacing(waiting()));
    fireEvent.click(pick());
    replies(conflict(), { ...replacing(), basis: 5 });
    await save();
    expect(pick().checked).toBe(true);
    others = [past(confirmed())];
    replies(savedMeeting([]));
    await save();
    // 다시 읽은 상태로 묻는다.
    of('기억 바꾸기', '승인 기준 · 새 글');
  });

  it('옮기지 않은 글이 남아 있으면 그 글을 두고, 닫을 때 기억을 묻는다', async () => {
    await open(twoLines);
    rewrite('하나', '내가 고친 하나');
    replies(conflict(), both());
    await save();
    fireEvent.click(boxes()[0]);
    rewrite('하나', '까닭', '이유');
    replies({ ...both(), version: 3 });
    await save('고친 대로 남기기');
    expect(screen.queryByRole('region')).toBeNull();
    button('이 글로 바꾸기: 내가 고친 하나');
    expect(body()).toContain('기억은 이 글을 옮기거나 창을 닫을 때 물어봐요.');
    confirm.mockReturnValue(true);
    fireEvent.click(button('취소'));
    expect(onClose).not.toHaveBeenCalled();
    of('기억으로 남기기', '승인 기준 · 하나');
  });
});
