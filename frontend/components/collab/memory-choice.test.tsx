// @vitest-environment jsdom

/********************************************************
 파일명 : memory-choice.test.tsx (components/collab)
 설 명 : 답변 아래에서 비슷한 기억을 어떻게 할지 고르는 카드(이슈 #617) — 단추 셋과 감추는 규칙, 부탁하지 않은 사람, 고른 뒤의 모습,
 답변이 저장되는 중일 때만 다시 보내는 것을 본다.
 *********************************************************/

import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
} from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';

import { friendlyMessageForCode } from '@/lib/api/errors';
import { authFetch } from '@/lib/api/http';
import type { MemoryChoice, SavedMemory } from '@/lib/transport/frames';
import { MemoryChoices } from './memory-choice';

vi.mock('@/lib/api/http', () => ({ authFetch: vi.fn() }));
const fetcher = vi.mocked(authFetch);

const similar = (
  change: Partial<MemoryChoice['memories'][number]> = {},
): MemoryChoice['memories'][number] => ({
  id: 'mem-1',
  fact: '교육비 한도는 50만 원이다',
  agents: ['fin'],
  savedOn: '2026-07-02',
  startsOn: null,
  together: ['fin', 'law'],
  ...change,
});
const show = (change: Partial<MemoryChoice> = {}) =>
  render(
    <MemoryChoices
      threadId="room-1"
      messageId="answer-1"
      choices={[
        {
          ordinal: 2,
          fact: '교육비 한도는 60만 원이다',
          marks: ['law'],
          startsOn: null,
          memories: [similar()],
          shared: false,
          choosable: true,
          ...change,
        },
      ]}
    />,
  );
const labels = () =>
  screen.queryAllByRole('button').map((button) => button.textContent);
const click = (name: RegExp) =>
  fireEvent.click(screen.getByRole('button', { name }));
const answers = (memory: Partial<SavedMemory> | null) =>
  Response.json({
    memory: memory && {
      id: 'new-1',
      agent: 'law',
      agents: ['law'],
      nodeName: '재무팀',
      fact: '교육비 한도는 60만 원이다',
      status: 'CONFIRMED',
      cancellable: false,
      ...memory,
    },
  });
const refuses = (code: string) =>
  Response.json(
    { error: { code, message: '', traceId: 't' } },
    { status: 409 },
  );

beforeEach(() => {
  fetcher.mockReset();
});
afterEach(() => {
  cleanup();
  vi.useRealTimers();
});

it('있던 기억의 문장과 전문가를 보이고 셋 가운데 고르게 한다', () => {
  show();
  screen.getByText(
    '비슷한 기억이 있어 아직 저장하지 않았어요. 어떻게 할지 골라 주세요.',
  );
  screen.getByText("남기려는 말: '교육비 한도는 60만 원이다'");
  screen.getByText('FIN 기억 · 2026-07-02 저장');
  screen.getByText("'교육비 한도는 50만 원이다'");
  expect(labels()).toEqual(['LAW도 함께 쓰기', '바꾸기', '따로 남기기']);
  screen.getByText('있던 글을 그대로 써요');
  screen.getByText('FIN · LAW가 함께 새 글을 써요');
  screen.getByText('LAW의 기억으로 하나 더 남겨요');
});

it('공통으로 남기려던 말이면 모든 전문가가 쓴다고 알린다', () => {
  show({ marks: ['common'], memories: [similar({ together: ['common'] })] });
  expect(labels()).toEqual(['공통으로 함께 쓰기', '바꾸기', '따로 남기기']);
  screen.getByText('모든 전문가가 이 기억으로 판단해요');
  screen.getByText('모든 전문가가 새 글을 써요');
  screen.getByText('공통 기억으로 하나 더 남겨요');
});

it('이미 쓰는 기억에는 함께 쓰기를, 문장이 같은 기억에는 바꾸기를 보이지 않는다', () => {
  show({
    memories: [
      similar({ agents: ['law', 'fin'] }),
      similar({ id: 'mem-2', fact: '교육비 한도는 60만 원이다' }),
    ],
  });
  expect(labels()).toEqual(['바꾸기', 'LAW도 함께 쓰기', '따로 남기기']);
});

it('둘이 함께 쓸 말이면 빠진 전문가만 더한다고 알린다', () => {
  show({
    marks: ['fin', 'law'],
    memories: [
      similar(),
      similar({
        id: 'mem-2',
        agents: ['sol'],
        together: ['sol', 'fin', 'law'],
      }),
    ],
  });
  expect(labels()).toEqual([
    'LAW도 함께 쓰기',
    '바꾸기',
    'FIN · LAW도 함께 쓰기',
    '바꾸기',
    '따로 남기기',
  ]);
  screen.getByText('FIN · LAW의 기억으로 하나 더 남겨요');
});

it('말한 시작일과 아직 시작하지 않은 기억의 시작일을 보인다', () => {
  show({
    startsOn: '2027-01-01',
    memories: [similar({ startsOn: '2027-03-01' })],
  });
  screen.getByText(
    "남기려는 말: '교육비 한도는 60만 원이다' · 2027-01-01부터 적용",
  );
  screen.getByText('FIN 기억 · 2026-07-02 저장 · 2027-03-01부터 적용');
});

it('고르면 늘 있던 알림 자리에 결과를 넣고 초점을 옮긴다', async () => {
  let answer: (response: Response) => void = () => {};
  fetcher.mockReturnValue(
    new Promise((resolve) => {
      answer = resolve;
    }),
  );
  show();
  const status = screen.getByRole('status');
  expect(status.textContent).toBe('');
  const keep = screen.getByRole<HTMLButtonElement>('button', {
    name: /^따로 남기기/,
  });
  keep.focus();
  fireEvent.click(keep);
  // 보내는 동안에는 초점을 둔 채 다시 누른 것만 무시한다.
  expect(keep.getAttribute('aria-disabled')).toBe('true');
  expect(keep.disabled).toBe(false);
  fireEvent.click(keep);
  expect(fetcher).toHaveBeenCalledTimes(1);
  await act(async () => answer(answers({})));
  expect(status.isConnected).toBe(true);
  expect(status.textContent).toMatch(/^📝 LAW 기억/);
  expect(document.activeElement).toBe(status);
  cleanup();

  show({ shared: true, memories: [], choosable: false });
  expect(document.activeElement).toBe(document.body);
});

it('결과를 기다리는 동안 입력창으로 옮겨 갔으면 초점을 빼앗지 않는다', async () => {
  let answer: (response: Response) => void = () => {};
  fetcher.mockReturnValue(
    new Promise((resolve) => {
      answer = resolve;
    }),
  );
  show();
  const input = document.body.appendChild(document.createElement('textarea'));
  try {
    click(/^따로 남기기/);
    input.focus();
    await act(async () => answer(answers({})));
    expect(screen.getByRole('status').textContent).toMatch(/^📝 LAW 기억/);
    expect(document.activeElement).toBe(input);
  } finally {
    input.remove();
  }
});

it('이미 다른 것을 골랐으면 고른 것이 있다고 알린다', async () => {
  fetcher.mockResolvedValue(refuses('IDEMPOTENCY_KEY_CONFLICT'));
  show();
  click(/^따로 남기기/);
  expect((await screen.findByRole('alert')).textContent).toBe(
    '이미 고른 것이 있어요. 새로고침하면 고른 결과가 보여요.',
  );
});

it('같은 요청이 이미 승인을 기다리면 그렇게 알린다', async () => {
  fetcher.mockResolvedValue(refuses('MEMORY_SHARE_WAITING'));
  show();
  click(/^LAW도 함께 쓰기/);
  expect((await screen.findByRole('alert')).textContent).toMatch(
    /^이미 함께 쓰기를 요청해 관리자 확인을 기다려요/,
  );
});

it('저장을 부탁하지 않은 사람에게는 단추가 없다', () => {
  show({ choosable: false });
  screen.getByText(
    '저장을 부탁한 사람이 골라요. 고른 결과는 새로고침하면 보여요.',
  );
  // 부탁한 사람이 이미 골랐을 수도 있다.
  screen.getByText('비슷한 기억이 있어 바로 저장하지 않았어요.');
  expect(screen.queryByText(/아직 저장하지 않았어요/)).toBeNull();
  expect(labels()).toEqual([]);
});

it('바로 함께 쓰게 됐거나 이미 그렇게 고른 것이면 한 줄만 보인다', async () => {
  fetcher.mockResolvedValue(answers(null));
  show();
  click(/^LAW도 함께 쓰기/);
  await screen.findByText('LAW도 함께 쓰기로 했어요');
  expect(labels()).toEqual([]);
  const [url, init] = fetcher.mock.calls[0];
  expect(url).toBe('/api/threads/room-1/messages/answer-1/memory-choice');
  expect(JSON.parse(String(init?.body))).toEqual({
    ordinal: 2,
    choice: 'SHARE',
    memoryId: 'mem-1',
  });
  cleanup();

  show({ shared: true, memories: [], choosable: false });
  screen.getByText('LAW도 함께 쓰기로 했어요');
  expect(screen.queryByText(/아직 저장하지 않았어요/)).toBeNull();
});

it('새로 생긴 기억이나 요청이 있으면 저장한 기억처럼 보인다', async () => {
  fetcher.mockResolvedValueOnce(answers({ status: 'CANDIDATE', share: true }));
  show();
  click(/^LAW도 함께 쓰기/);
  await screen.findByText(/^LAW도 함께 쓰게 해 달라고 요청했어요/);
  cleanup();

  fetcher.mockResolvedValueOnce(answers({}));
  show();
  click(/^따로 남기기/);
  await screen.findByText(/^📝 LAW 기억 · 재무팀 범위로 저장했어요/);
  expect(JSON.parse(String(fetcher.mock.calls[1][1]?.body))).toEqual({
    ordinal: 2,
    choice: 'KEEP',
    memoryId: null,
  });
});

it('답변이 저장되는 중이면 두 번까지 다시 보내고, 그래도 안 되면 알린다', async () => {
  vi.useFakeTimers();
  fetcher.mockImplementation(async () => refuses('MEMORY_ANSWER_PENDING'));
  show();
  click(/^바꾸기/);
  await act(() => vi.advanceTimersByTimeAsync(900));
  expect(fetcher).toHaveBeenCalledTimes(1);
  expect(screen.queryByRole('alert')).toBeNull();
  await act(() => vi.advanceTimersByTimeAsync(5000));
  expect(fetcher).toHaveBeenCalledTimes(3);
  expect(screen.getByRole('alert').textContent).toBe(
    friendlyMessageForCode('MEMORY_ANSWER_PENDING'),
  );

  fetcher.mockResolvedValueOnce(refuses('MEMORY_ANSWER_PENDING'));
  fetcher.mockResolvedValueOnce(answers({ agents: ['fin', 'law'] }));
  click(/^바꾸기/);
  await act(() => vi.advanceTimersByTimeAsync(1000));
  screen.getByText(/^📝 FIN · LAW 기억/);
});

it('다른 거절은 다시 보내지 않고 이유를 보이며 다시 고를 수 있다', async () => {
  vi.useFakeTimers();
  fetcher.mockResolvedValue(refuses('MEMORY_STATE_CONFLICT'));
  show();
  click(/^바꾸기/);
  await act(() => vi.advanceTimersByTimeAsync(5000));
  expect(fetcher).toHaveBeenCalledTimes(1);
  expect(screen.getByRole('alert').textContent).toBe(
    friendlyMessageForCode('MEMORY_STATE_CONFLICT'),
  );
  expect(
    screen
      .getByRole('button', { name: /^바꾸기/ })
      .getAttribute('aria-disabled'),
  ).toBe('false');
});
