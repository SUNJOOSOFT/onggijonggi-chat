// @vitest-environment jsdom

/********************************************************
 파일명 : chat-reconnect.test.tsx (components)
 설 명 : 1:1 화면이 답변을 기다리는 동안 연결이 끊겼을 때 입력창이 풀리는지 검증한다(이슈 #563).
 방 상태가 프레임·이력으로 바뀌는 순서가 핵심이라 useRoom은 실제 것을 쓰고, 커넥션(ws-rooms)과
 이력 조회는 흉내 낸다. 입력창·메시지 목록은 "답변 중인지"와 보이는 메시지만 드러내는 단순한 것으로 바꿔 둔다.
 *********************************************************/

import type { ThreadMessageItem } from '@/lib/api/thread-history';
import type { RoomListener } from '@/lib/api/ws-rooms';
import type { ClientFrame, WsFrame } from '@/lib/transport/frames';
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { Chat } from './chat';

const THREAD = 'thread-1';

const mocks = vi.hoisted(() => ({
  listener: null as null | RoomListener,
  sent: [] as ClientFrame[],
  fetchThreadMessages: vi.fn(),
}));

vi.mock('@/app/(chat)/actions', () => ({ saveModelId: vi.fn() }));
vi.mock('sonner', () => ({ toast: { error: vi.fn(), info: vi.fn() } }));
vi.mock('@/lib/store/chat-sessions', async (importOriginal) => ({
  ...(await importOriginal<Record<string, unknown>>()),
  useChatSessionsHydrated: () => true,
}));
vi.mock('@/lib/api/ws-rooms', () => {
  const subscribe = (_threadId: string, listener: RoomListener) => {
    mocks.listener = listener;
    return {
      close: vi.fn(),
      promote: vi.fn(),
      send: (frame: ClientFrame) => {
        mocks.sent.push(frame);
        return true;
      },
    };
  };
  return { subscribeRoom: subscribe, listenRoom: subscribe };
});
vi.mock('@/lib/api/thread-history', async (importOriginal) => ({
  ...(await importOriginal<Record<string, unknown>>()),
  fetchThreadMessages: mocks.fetchThreadMessages,
}));
vi.mock('@/components/chat-header', () => ({ ChatHeader: () => null }));
vi.mock('@/components/thread-documents', () => ({
  ThreadDocumentsProvider: ({ children }: { children: React.ReactNode }) =>
    children,
  ThreadDocumentsPanel: () => null,
}));
vi.mock('./multimodal-input', () => ({
  MultimodalInput: ({
    onSend,
    isLoading,
  }: {
    onSend: (text: string, attachments: []) => void;
    isLoading: boolean;
  }) => (
    <button
      type="button"
      disabled={isLoading}
      onClick={() => onSend('새 질문', [])}
    >
      {isLoading ? '답변 중' : '전송'}
    </button>
  ),
}));
vi.mock('./messages', () => ({
  Messages: ({
    messages,
    onAppendTurn,
  }: {
    messages: Array<{ id: string }>;
    onAppendTurn: (text: string) => void;
  }) => (
    <>
      <output>{messages.map((message) => message.id).join(' ')}</output>
      <button type="button" onClick={() => onAppendTurn('고친 질문')}>
        고쳐 묻기
      </button>
    </>
  ),
}));

const row = (
  id: string,
  seq: number,
  rest: Partial<ThreadMessageItem> = {},
): ThreadMessageItem => ({
  id,
  seq,
  athKind: 'HUMAN',
  status: 'COMPLETE',
  content: id,
  authorSubject: 'me',
  authorDisplayName: '나',
  createdAt: '2026-09-10T01:00:00Z',
  completedAt: '2026-09-10T01:00:00Z',
  attachments: [],
  ...rest,
});
const answerRow = (
  id: string,
  seq: number,
  status: ThreadMessageItem['status'] = 'COMPLETE',
) =>
  row(id, seq, {
    athKind: 'AGENT',
    authorSubject: null,
    status,
    content: status === 'COMPLETE' ? id : '',
  });

/** 지난 대화 한 번(질문 1, 답변 2)이 있는 방의 이력. 새 질문은 3, 그 답변은 4다. */
const past = [row('지난질문', 1), answerRow('지난답변', 2)];
const question = row('질문', 3);

const receive = (frame: WsFrame) =>
  act(() => mocks.listener?.onFrame(frame) as undefined);
const setOpen = (open: boolean) =>
  act(async () => mocks.listener?.onOpenChange?.(open));
const waiting = () => screen.queryByText('답변 중') !== null;
const shown = () => screen.getByRole('status').textContent;

/** 방금 보낸 질문의 turnId. */
function lastTurnId(): string {
  const frame = mocks.sent.at(-1);
  if (frame?.type !== 'chat.message' || !frame.turnId)
    throw new Error('보낸 질문이 없다');
  return frame.turnId;
}

function echo() {
  const frame = mocks.sent.at(-1);
  if (frame?.type !== 'chat.message') throw new Error('보낸 질문이 없다');
  receive({
    type: 'chat.message',
    threadId: THREAD,
    msgId: '질문',
    clientMsgId: frame.clientMsgId ?? null,
    turnId: frame.turnId ?? null,
    seq: 3,
    from: 'me',
    fromDisplayName: '나',
    content: '질문',
    attachments: [],
  });
}

function answer(
  turnId: string,
  status: 'streaming' | 'done',
  delta: string,
): WsFrame {
  return {
    type: 'chat.answer',
    threadId: THREAD,
    msgId: '답변',
    turnId,
    model: 'm',
    seq: 4,
    delta,
    citations: [],
    restrictedResultsOmitted: false,
    status,
    groundingNotice: null,
    agent: null,
    content: status === 'done' ? '답' : null,
  };
}

function activity(turnId: string, kind: string, active: boolean): WsFrame {
  return {
    type: 'chat.activity',
    threadId: THREAD,
    msgId: '답변',
    turnId,
    kind,
    target: null,
    active,
    agent: null,
    seq: 4,
  };
}

function renderChat(isNewDraft = false) {
  render(
    <Chat
      id={THREAD}
      availableModels={['model']}
      selectedModelId="model"
      isNewDraft={isNewDraft}
    />,
  );
}

/** 이력을 다 받아 보낼 수 있는 화면. 새 대화는 서버에 아직 방이 없어 이력이 404다. */
async function enter(items = past, isNewDraft = false) {
  mocks.fetchThreadMessages.mockResolvedValue({
    status: isNewDraft ? 404 : 200,
    messages: items,
  });
  renderChat(isNewDraft);
  await setOpen(true);
  await waitFor(() =>
    expect(mocks.fetchThreadMessages).toHaveBeenCalledTimes(2),
  );
}

/** 다음 이력 조회부터 history가 답한다. */
function serverHas(history: ThreadMessageItem[]) {
  mocks.fetchThreadMessages.mockImplementation(
    async (_threadId: string, afterSeq = 0) => ({
      status: 200,
      messages: history.filter((item) => item.seq > afterSeq),
    }),
  );
}

/** 다음 이력 조회 하나를 붙잡아 둔다. 돌려준 함수를 부르면 items로 답한다. */
function holdHistory(items: ThreadMessageItem[]) {
  let answerNow = () => {};
  mocks.fetchThreadMessages.mockReturnValueOnce(
    new Promise((resolve) => {
      answerNow = () => resolve({ status: 200, messages: items });
    }),
  );
  return () => act(async () => answerNow());
}

/** 질문을 보낸 화면. 끊겼다 다시 연결되면 history를 받는다. */
async function ask(history: ThreadMessageItem[], items = past) {
  await enter(items);
  fireEvent.click(screen.getByText('전송'));
  expect(waiting()).toBe(true);
  serverHas(history);
}

beforeEach(() => {
  mocks.listener = null;
  mocks.sent = [];
  mocks.fetchThreadMessages.mockReset();
});
afterEach(cleanup);

describe('답변을 기다리는 동안 연결이 끊긴 1:1 화면(이슈 #563)', () => {
  it.each(['COMPLETE', 'FAILED', 'CANCELLED', 'DENIED'] as const)(
    '끊긴 사이 답변이 %s로 끝났으면, 다시 연결된 뒤 이어서 보낼 수 있다',
    async (status) => {
      await ask([...past, question, answerRow('답변', 4, status)]);
      echo();
      await setOpen(false);
      expect(waiting()).toBe(true);

      await setOpen(true);
      expect(shown()).toBe('지난질문 지난답변 질문 답변');
      expect(waiting()).toBe(false);

      fireEvent.click(screen.getByText('전송'));
      expect(mocks.sent).toHaveLength(2);
      // 새로 보낸 질문은 끊긴 적이 없다 — 앞 답변이 끝나 있다고 풀리지 않는다.
      expect(waiting()).toBe(true);
    },
  );

  it('다시 연결됐을 때 아직 만들고 있으면 끝날 때까지 답변 중이다', async () => {
    await ask([...past, question, answerRow('답변', 4, 'PENDING')]);
    echo();
    const turnId = lastTurnId();
    await setOpen(false);
    await setOpen(true);
    expect(waiting()).toBe(true);
    receive(activity(turnId, 'WEB_SEARCH', true));
    expect(waiting()).toBe(true);
    // 1:1은 도구가 끝난 뒤 첫 글자까지 서버가 아무것도 알리지 않는다.
    receive(activity(turnId, 'WEB_SEARCH', false));
    expect(waiting()).toBe(true);
    receive(answer(turnId, 'streaming', '답'));
    expect(waiting()).toBe(true);
    receive(answer(turnId, 'done', ''));
    expect(waiting()).toBe(false);
  });

  it('보낸 질문이 방에 보이기 전에 끊겨도, 이력으로 질문과 답변을 받으면 풀린다', async () => {
    await ask([...past, question, answerRow('답변', 4)]);
    await setOpen(false);
    expect(waiting()).toBe(true);
    await setOpen(true);
    expect(shown()).toBe('지난질문 지난답변 질문 답변');
    expect(waiting()).toBe(false);
  });

  it('새 대화의 첫 질문도 방에 보이기 전에 끊긴 뒤 이력으로 답변을 받으면 풀린다', async () => {
    await enter([], true);
    fireEvent.click(screen.getByText('전송'));
    serverHas([question, answerRow('답변', 4)]);
    await setOpen(false);
    expect(waiting()).toBe(true);
    await setOpen(true);
    expect(shown()).toBe('질문 답변');
    expect(waiting()).toBe(false);
  });

  it('보낸 질문이 방에 보이기 전에 끊겼어도 서버가 받아 아직 만들고 있으면 끝날 때까지 답변 중이다', async () => {
    await ask([...past, question, answerRow('답변', 4, 'PENDING')]);
    const turnId = lastTurnId();
    await setOpen(false);
    expect(waiting()).toBe(true);
    await setOpen(true);
    expect(shown()).toBe('지난질문 지난답변 질문');
    expect(waiting()).toBe(true);
    receive(activity(turnId, 'WEB_SEARCH', true));
    receive(activity(turnId, 'WEB_SEARCH', false));
    expect(waiting()).toBe(true);
    receive(answer(turnId, 'streaming', '답'));
    receive(answer(turnId, 'done', ''));
    expect(waiting()).toBe(false);
  });

  it.each([
    ['지난 대화가 있는 방', past],
    ['빈 방', []],
  ])(
    '보낸 질문이 서버에 닿지 못했으면 기다리지 않는다 — %s',
    async (_name, items) => {
      await ask(items, items);
      const receiveHistory = holdHistory([]);
      await setOpen(false);
      await setOpen(true);
      // 서버가 받았는지는 이력을 받아야 안다.
      expect(waiting()).toBe(true);
      await receiveHistory();
      expect(waiting()).toBe(false);
    },
  );

  it('다시 연결된 뒤 보낸 질문은, 또 끊긴 뒤 늦게 온 앞 연결의 이력으로 풀리지 않는다', async () => {
    await enter();
    const receiveOldHistory = holdHistory([]);
    await setOpen(false);
    await setOpen(true);
    fireEvent.click(screen.getByText('전송'));
    await setOpen(false);
    await receiveOldHistory();
    expect(waiting()).toBe(true);

    serverHas(past);
    await setOpen(true);
    expect(waiting()).toBe(false);
  });

  it('끊긴 채 요청한 이력으로는 풀리지 않는다 — 첫 이력이 느려 끊긴 뒤에 온 방', async () => {
    const receiveFirstHistory = holdHistory(past);
    const receiveOfflineHistory = holdHistory([]);
    renderChat();
    await setOpen(true);
    fireEvent.click(screen.getByText('전송'));
    const turnId = lastTurnId();
    await setOpen(false);
    // 첫 이력이 오면 곧바로 그 뒤의 것을 한 번 더 요청한다. 아직 끊겨 있다.
    await receiveFirstHistory();
    expect(mocks.fetchThreadMessages).toHaveBeenCalledTimes(2);

    const receiveHistory = holdHistory([
      question,
      answerRow('답변', 4, 'PENDING'),
    ]);
    await setOpen(true);
    await receiveOfflineHistory();
    expect(waiting()).toBe(true);
    await receiveHistory();
    expect(shown()).toBe('지난질문 지난답변 질문');
    receive(activity(turnId, 'WEB_SEARCH', true));
    receive(activity(turnId, 'WEB_SEARCH', false));
    expect(waiting()).toBe(true);
  });

  it('다시 연결된 뒤 이력을 받지 못하면 풀지 않고, 다음에 다시 연결돼 받으면 푼다', async () => {
    await ask([...past, question, answerRow('답변', 4)]);
    mocks.fetchThreadMessages.mockResolvedValueOnce({
      status: 503,
      messages: [],
    });
    await setOpen(false);
    await setOpen(true);
    expect(waiting()).toBe(true);
    await setOpen(false);
    await setOpen(true);
    expect(shown()).toBe('지난질문 지난답변 질문 답변');
    expect(waiting()).toBe(false);
  });

  it('답변이 끝나자마자 끊겨도, 이어서 물은 질문의 답변을 이력으로 받으면 풀린다', async () => {
    await ask([
      ...past,
      question,
      answerRow('답변', 4),
      row('고친질문', 5),
      answerRow('고친답변', 6),
    ]);
    echo();
    const turnId = lastTurnId();
    receive(answer(turnId, 'streaming', '답'));
    fireEvent.click(screen.getByText('고쳐 묻기'));
    // 끝 프레임과 끊김을 화면이 한 번에 받는다.
    await act(async () => {
      mocks.listener?.onFrame(answer(turnId, 'done', ''));
      mocks.listener?.onOpenChange?.(false);
    });
    await setOpen(true);
    expect(shown()).toBe('지난질문 지난답변 질문 답변 고친질문 고친답변');
    expect(waiting()).toBe(false);
  });

  it('끊긴 적이 없으면 보낸 질문이 방에 보이기 전에도 답변 중이다', async () => {
    await ask(past);
    expect(shown()).toBe('지난질문 지난답변');
    expect(waiting()).toBe(true);
    echo();
    expect(waiting()).toBe(true);
    receive(answer(lastTurnId(), 'streaming', '답'));
    receive(answer(lastTurnId(), 'done', ''));
    expect(waiting()).toBe(false);
  });
});
