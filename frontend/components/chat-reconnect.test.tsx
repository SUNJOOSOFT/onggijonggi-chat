// @vitest-environment jsdom

/********************************************************
 파일명 : chat-reconnect.test.tsx (components)
 설 명 : 1:1 화면이 답변을 기다리는 동안 연결이 끊겼을 때 입력창이 풀리는지 검증한다(이슈 #563).
 방 상태가 프레임·이력으로 바뀌는 순서가 핵심이라 useRoom은 실제 것을 쓰고, 커넥션(ws-rooms)과
 이력 조회는 흉내 낸다. 입력창·메시지 목록은 "답변 중인지"와 보이는 메시지만 드러내는 단순한 것으로 바꿔 둔다.
 서버가 받아들이지 않은 질문을 오류 알림의 "다시 시도"로 다시 보내는 것(이슈 #561)과, 보낸 직후 끊겨 서버에 닿지 못한
 질문을 "미전송"으로 보이는 것(이슈 #564), 첫 에코를 놓친 새 대화가 답변을 이어 받는 것(이슈 #573), 답을 받지 못한 질문을
 다시 묻는 것(이슈 #572)도 여기서 본다.
 *********************************************************/

import type { ThreadMessageItem } from '@/lib/api/thread-history';
import type { RoomListener } from '@/lib/api/ws-rooms';
import type { RenderedMessage } from '@/lib/chat/rendered-message';
import type {
  ClientFrame,
  MessageAttachment,
  WsFrame,
} from '@/lib/transport/frames';
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import { toast } from 'sonner';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useChatSessionsStore } from '@/lib/store/chat-sessions';
import { Chat } from './chat';

const THREAD = 'thread-1';

const mocks = vi.hoisted(() => ({
  listener: null as null | RoomListener,
  sent: [] as ClientFrame[],
  online: true,
  /** 메시지 목록이 그려질 때마다 받은 값. */
  drawn: [] as Array<{ isLoading: boolean; lastStreaming?: boolean }>,
  subscribe: vi.fn(),
  fetchThreadMessages: vi.fn(),
}));

vi.mock('@/app/(chat)/actions', () => ({
  saveModelId: vi.fn(async () => undefined),
}));
vi.mock('sonner', () => ({ toast: { error: vi.fn(), info: vi.fn() } }));
vi.mock('@/lib/store/chat-sessions', async (importOriginal) => ({
  ...(await importOriginal<Record<string, unknown>>()),
  useChatSessionsHydrated: () => true,
}));
vi.mock('@/lib/api/ws-rooms', () => {
  const subscribe = (_threadId: string, listener: RoomListener) => {
    mocks.listener = listener;
    let closed = false;
    return {
      close: () => {
        closed = true;
      },
      promote: vi.fn(),
      subscribe: mocks.subscribe,
      send: (frame: ClientFrame) => {
        if (!mocks.online || closed) return false;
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
vi.mock('@/components/chat-header', () => ({
  ChatHeader: ({ onModelChange }: { onModelChange: (id: string) => void }) => (
    <button type="button" onClick={() => onModelChange('다른 모델')}>
      모델 바꾸기
    </button>
  ),
}));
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
    onSend: (text: string, attachments: MessageAttachment[]) => void;
    isLoading: boolean;
  }) => (
    <>
      <button
        type="button"
        disabled={isLoading}
        onClick={() => onSend('새 질문', [])}
      >
        {isLoading ? '답변 중' : '전송'}
      </button>
      <button
        type="button"
        onClick={() =>
          onSend('파일 질문', [{ id: 'f1', fileName: '규정.pdf' }])
        }
      >
        첨부해 보내기
      </button>
      <button
        type="button"
        onClick={() => onSend('', [{ id: 'f1', fileName: '규정.pdf' }])}
      >
        파일만 보내기
      </button>
    </>
  ),
}));
vi.mock('./messages', () => ({
  Messages: ({
    isLoading,
    messages,
    failedMessageIds,
    onResendFailedMessage,
    onDiscardFailedMessage,
    onAppendTurn,
    onRegenerate,
  }: {
    isLoading: boolean;
    messages: RenderedMessage[];
    failedMessageIds: string[];
    onResendFailedMessage: (id: string) => void;
    onDiscardFailedMessage: (id: string) => void;
    onAppendTurn: (text: string) => void;
    onRegenerate: (id: string) => void;
  }) => {
    mocks.drawn.push({
      isLoading,
      lastStreaming: messages.at(-1)?.streaming,
    });
    return (
      <>
        <output>{messages.map((message) => message.id).join(' ')}</output>
        <ul>
          {messages.map(({ id, content, attachments }) => (
            <li key={id}>
              {[content, ...attachments.map((file) => file.fileName)].join('+')}
              {failedMessageIds.includes(id) && (
                <>
                  (미전송)
                  <button
                    type="button"
                    onClick={() => onResendFailedMessage(id)}
                  >
                    재전송
                  </button>
                  <button
                    type="button"
                    onClick={() => onDiscardFailedMessage(id)}
                  >
                    삭제
                  </button>
                </>
              )}
            </li>
          ))}
        </ul>
        <button type="button" onClick={() => onAppendTurn('고친 질문')}>
          고쳐 묻기
        </button>
        {messages
          .filter(({ role }) => role === 'assistant')
          .map(({ id }) => (
            <button key={id} type="button" onClick={() => onRegenerate(id)}>
              {`${id} 다시 생성`}
            </button>
          ))}
      </>
    );
  },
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
/** 화면의 말풍선 — 글과 파일 이름, 보내지 못했으면 "(미전송)". */
const bubbles = () =>
  screen
    .getAllByRole('listitem')
    .map((item) => item.textContent?.replace('재전송삭제', ''));

/** 방금 보낸 질문의 turnId. */
function lastTurnId(): string {
  const frame = mocks.sent.at(-1);
  if (frame?.type !== 'chat.message' || !frame.turnId)
    throw new Error('보낸 질문이 없다');
  return frame.turnId;
}

function echo(
  content = '질문',
  attachments: MessageAttachment[] = [],
  { msgId = '질문', seq = 3 } = {},
) {
  const frame = mocks.sent.at(-1);
  if (frame?.type !== 'chat.message') throw new Error('보낸 질문이 없다');
  receive({
    type: 'chat.message',
    threadId: THREAD,
    msgId,
    clientMsgId: frame.clientMsgId ?? null,
    turnId: frame.turnId ?? null,
    seq,
    from: 'me',
    fromDisplayName: '나',
    content,
    attachments,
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
function holdHistory(items: ThreadMessageItem[], status = 200) {
  let answerNow = () => {};
  mocks.fetchThreadMessages.mockReturnValueOnce(
    new Promise((resolve) => {
      answerNow = () => resolve({ status, messages: items });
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
  mocks.online = true;
  mocks.drawn = [];
  mocks.subscribe.mockReset();
  mocks.fetchThreadMessages.mockReset();
  vi.mocked(toast.error).mockClear();
  useChatSessionsStore.setState({ sessions: [] });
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

  describe('첫 에코를 놓친 새 대화(이슈 #573)', () => {
    /** 새 대화의 첫 질문을 보내고, 방에 보이기 전에 끊긴 화면. 서버는 질문을 받아 답변을 만들고 있다. */
    async function loseFirstEcho() {
      await enter([], true);
      fireEvent.click(screen.getByText('전송'));
      const { clientMsgId } = lastSent();
      const saved = [
        { ...question, clientMsgId },
        { ...answerRow('답변', 4, 'PENDING'), clientMsgId: null },
      ];
      serverHas(saved);
      await setOpen(false);
      return saved;
    }

    it.each([
      ['다시 연결된 화면', false],
      ['나갔다 뒤로 가기로 돌아온 화면', true],
    ])(
      '이어서 오는 답변이 보이고 입력창이 풀린다 — %s',
      async (_name, returned) => {
        await loseFirstEcho();
        const turnId = lastTurnId();
        // 서버는 구독한 연결에만 흐르는 답변을 보낸다.
        mocks.subscribe.mockImplementation(() =>
          queueMicrotask(() => {
            mocks.listener?.onFrame(answer(turnId, 'streaming', '답'));
          }),
        );
        if (returned) {
          cleanup();
          renderChat(true);
        }
        await setOpen(true);
        expect(bubbles()).toEqual(['질문', '답']);
        expect(waiting()).toBe(true);
        receive(answer(turnId, 'done', ''));
        expect(bubbles()).toEqual(['질문', '답']);
        expect(waiting()).toBe(false);
      },
    );

    it('구독이 걸리기 전에 끝난 답변도 이력으로 받아 입력창이 풀린다', async () => {
      const [asked] = await loseFirstEcho();
      mocks.subscribe.mockImplementation(() =>
        serverHas([asked, { ...answerRow('답변', 4), clientMsgId: null }]),
      );
      await setOpen(true);
      expect(bubbles()).toEqual(['질문', '답변']);
      expect(waiting()).toBe(false);
    });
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

  it('다시 연결된 뒤 이력을 받지 못했어도, 잠시 뒤 다시 조회해 받으면 답변을 보이고 푼다(이슈 #568)', async () => {
    await ask([...past, question, answerRow('답변', 4)]);
    mocks.fetchThreadMessages.mockResolvedValueOnce({
      status: 503,
      messages: [],
    });
    await setOpen(false);
    vi.useFakeTimers();
    try {
      await setOpen(true);
      expect(waiting()).toBe(true);
      await act(async () => {
        await vi.advanceTimersByTimeAsync(2_000);
      });
      expect(shown()).toBe('지난질문 지난답변 질문 답변');
      expect(waiting()).toBe(false);
    } finally {
      vi.useRealTimers();
    }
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

  it('흐르는 답변을 목록에 알리고, 답변이 끝난 순간부터 기다리는 중으로 그리지 않는다 — 끝난 답변 아래에 "생각 중"이 번쩍인다(이슈 #572)', async () => {
    await ask(past);
    echo();
    receive(answer(lastTurnId(), 'streaming', '답'));
    expect(mocks.drawn.at(-1)).toEqual({
      isLoading: true,
      lastStreaming: true,
    });
    mocks.drawn = [];
    receive(answer(lastTurnId(), 'done', ''));
    expect(mocks.drawn.length).toBeGreaterThan(0);
    for (const drawn of mocks.drawn) {
      expect(drawn).toEqual({ isLoading: false, lastStreaming: false });
    }
  });
});

/** 방금 보낸 질문. */
function lastSent() {
  const frame = mocks.sent.at(-1);
  if (frame?.type !== 'chat.message') throw new Error('보낸 질문이 없다');
  return frame;
}

/** 방금 보낸 질문을 방에 보이지 않고 거절한다. 보낸 프레임을 돌려준다. */
function refuse(code = 'INTERNAL_ERROR') {
  const frame = lastSent();
  receive({
    type: 'error',
    threadId: THREAD,
    code,
    message: '',
    traceId: frame.turnId ?? 't',
    clientMsgId: frame.clientMsgId,
  });
  return frame;
}

/** 마지막 오류 알림의 버튼. press는 누른 뒤에도 알림이 남아 있는지를 돌려준다. */
function noticeButton() {
  const options = vi.mocked(toast.error).mock.lastCall?.[1] as unknown as {
    action?: {
      label: string;
      onClick: (event: { preventDefault: () => void }) => void;
    };
  };
  return {
    label: options.action?.label,
    press: () => {
      const preventDefault = vi.fn();
      act(() => options.action?.onClick({ preventDefault }));
      return preventDefault.mock.calls.length > 0;
    },
  };
}

/** 이 대화에 "미전송"으로 남은 글. */
const failedTexts = () =>
  useChatSessionsStore
    .getState()
    .sessions.find((session) => session.id === THREAD)
    ?.failedMessages?.map((entry) => entry.content);

/** 마지막 오류 알림의 "다시 시도"를 누른다. */
function retry() {
  const button = noticeButton();
  expect(button.label).toBe('다시 시도');
  button.press();
}

describe('서버가 받아들이지 않은 질문을 다시 보내는 1:1 화면(이슈 #561)', () => {
  it.each([
    ['지난 대화가 있는 방', past, false],
    ['새 대화의 첫 질문', [], true],
  ])(
    '"다시 시도"는 거절된 질문을 같은 id와 첨부로 다시 보낸다 — %s',
    async (_name, items, isNewDraft) => {
      await enter(items, isNewDraft);
      fireEvent.click(screen.getByText('첨부해 보내기'));
      expect(waiting()).toBe(true);

      // 다시 보낸 것이 또 거절돼도 같다.
      for (let resent = 1; resent <= 2; resent += 1) {
        const { clientMsgId } = refuse();
        expect(waiting()).toBe(false);
        retry();
        expect(mocks.sent).toHaveLength(1 + resent);
        expect(mocks.sent.at(-1)).toMatchObject({
          type: 'chat.message',
          content: '파일 질문',
          clientMsgId,
          attachmentIds: ['f1'],
        });
        expect(waiting()).toBe(true);
      }
    },
  );

  it('끊긴 채 "다시 시도"를 누르면 알림과 질문을 남겨, 다시 연결된 뒤 첨부까지 그대로 보낸다', async () => {
    await enter();
    fireEvent.click(screen.getByText('첨부해 보내기'));
    const { clientMsgId } = refuse();
    const button = noticeButton();

    mocks.online = false;
    await setOpen(false);
    expect(button.press()).toBe(true);
    expect(waiting()).toBe(false);
    mocks.online = true;
    await setOpen(true);
    expect(button.press()).toBe(false);

    expect(mocks.sent).toHaveLength(2);
    expect(mocks.sent.at(-1)).toMatchObject({
      content: '파일 질문',
      clientMsgId,
      attachmentIds: ['f1'],
    });
    expect(waiting()).toBe(true);
  });

  it('새 대화의 첫 질문은 권한이 없어 거절돼도 구독이 살아 있어, 끊긴 채 눌러도 알림과 첨부가 남는다', async () => {
    await enter([], true);
    fireEvent.click(screen.getByText('첨부해 보내기'));
    refuse('FORBIDDEN');
    const button = noticeButton();

    mocks.online = false;
    await setOpen(false);
    expect(button.press()).toBe(true);
    mocks.online = true;
    await setOpen(true);
    expect(button.press()).toBe(false);
    expect(mocks.sent.at(-1)).toMatchObject({
      content: '파일 질문',
      attachmentIds: ['f1'],
    });
  });

  it.each([
    [
      '보낸 뒤 나갔다 와서 이 화면이 모르는 질문',
      'INTERNAL_ERROR',
      '모르는 id',
    ],
    [
      '이 화면이 모르는 질문 — 마지막 답변이 실패한 방',
      'INTERNAL_ERROR',
      '모르는 id',
      [...past, question, answerRow('답변', 4, 'FAILED')],
    ],
    ['서버가 읽을 수 없는 요청', 'MALFORMED_REQUEST', null],
    ['답을 다 받은 방의 구독이 실패한 오류', 'INTERNAL_ERROR', null],
    ['답을 다 받은 방의 구독이 풀린 오류', 'NOT_SUBSCRIBED', null],
    ['방에 들어갈 권한이 없다는 오류', 'FORBIDDEN', null],
  ])(
    '다시 보낼 질문을 모르면 버튼이 없다 — %s',
    async (_name, code, clientMsgId, items = past) => {
      await enter(items);
      receive({
        type: 'error',
        threadId: THREAD,
        code,
        message: '',
        traceId: 't',
        clientMsgId,
      });
      expect(toast.error).toHaveBeenCalledTimes(1);
      expect(noticeButton().label).toBeUndefined();
    },
  );

  it('권한을 잃어 구독이 닫혔으면 "다시 시도"는 알림을 닫고 글을 "미전송"으로 남긴다 — 기다려도 보낼 수 없다', async () => {
    useChatSessionsStore.getState().createSession({ id: THREAD, modelId: 'm' });
    await enter();
    fireEvent.click(screen.getByText('첨부해 보내기'));
    refuse('FORBIDDEN');

    expect(noticeButton().press()).toBe(false);
    expect(vi.mocked(toast.error).mock.lastCall?.[0]).toBe(
      '메시지를 보내지 못했습니다.',
    );
    expect(mocks.sent).toHaveLength(1);
    expect(shown()).toMatch(/local-/);
    // 화면이 들고 있던 것을 옮긴다 — 두 번 보이지 않는다.
    expect(bubbles()).toEqual(['지난질문', '지난답변', '파일 질문(미전송)']);
    expect(failedTexts()).toEqual(['파일 질문']);
  });

  it('그 대화를 떠난 뒤 누른 "다시 시도"도 알림을 닫고, 글은 돌아왔을 때 "미전송"으로 보인다', async () => {
    useChatSessionsStore.getState().createSession({ id: THREAD, modelId: 'm' });
    await enter();
    fireEvent.click(screen.getByText('첨부해 보내기'));
    refuse();
    const button = noticeButton();
    cleanup();

    expect(button.press()).toBe(false);
    expect(mocks.sent).toHaveLength(1);
    renderChat();
    expect(shown()).toMatch(/local-/);
    expect(failedTexts()).toEqual(['파일 질문']);
  });

  it('"다시 시도"를 연달아 눌러도 한 번만 보낸다', async () => {
    await enter();
    fireEvent.click(screen.getByText('첨부해 보내기'));
    refuse();
    const button = noticeButton();
    button.press();
    button.press();
    expect(mocks.sent).toHaveLength(2);
  });

  it('첨부를 쓸 수 없어 거절됐으면 파일을 빼고 보내게 한다 — 그대로 보내면 또 거절된다', async () => {
    await enter();
    fireEvent.click(screen.getByText('첨부해 보내기'));
    const { clientMsgId } = refuse('INVALID_ATTACHMENT');
    const button = noticeButton();
    expect(button.label).toBe('파일 없이 보내기');
    button.press();
    expect(mocks.sent.at(-1)).toMatchObject({
      content: '파일 질문',
      clientMsgId,
    });
    expect(mocks.sent.at(-1)).not.toHaveProperty('attachmentIds');
  });

  it('파일만 보냈는데 그 첨부를 쓸 수 없으면 다시 보내는 버튼이 없다', async () => {
    await enter();
    fireEvent.click(screen.getByText('파일만 보내기'));
    refuse('INVALID_ATTACHMENT');
    expect(noticeButton().label).toBeUndefined();
  });

  it('새 대화의 제목은 거절된 질문이 아니라 방에 처음 보인 질문으로 정한다', async () => {
    await enter([], true);
    fireEvent.click(screen.getByText('첨부해 보내기'));
    refuse();
    fireEvent.click(screen.getByText('전송'));
    refuse();
    const button = noticeButton();
    fireEvent.click(screen.getByText('파일만 보내기'));
    echo('', [{ id: 'f1', fileName: '규정.pdf' }]);
    button.press();
    expect(useChatSessionsStore.getState().sessions).toMatchObject([
      { id: THREAD, title: '규정.pdf' },
    ]);
  });

  it.each([
    ['답변이 실패한 오류', [...past, question, answerRow('답변', 4, 'FAILED')]],
    ['질문에 아직 답변이 없는 방의 오류', [...past, question]],
  ])(
    '답을 받지 못한 마지막 질문은 다시 물을 수 있다 — %s',
    async (_name, items) => {
      await enter(items);
      receive({
        type: 'error',
        threadId: THREAD,
        code: 'INTERNAL_ERROR',
        message: '',
        traceId: 't',
        clientMsgId: null,
      });
      retry();
      expect(mocks.sent.at(-1)).toMatchObject({ content: '질문' });
    },
  );

  it('앞서 거절된 질문이 있어도, 답변이 실패한 오류의 "다시 시도"는 방에 보인 마지막 질문을 다시 묻는다', async () => {
    await enter();
    fireEvent.click(screen.getByText('첨부해 보내기'));
    refuse();
    fireEvent.click(screen.getByText('전송'));
    echo();
    receive({
      type: 'error',
      threadId: THREAD,
      code: 'MODEL_UNAVAILABLE',
      message: '',
      traceId: 't',
      clientMsgId: null,
    });

    retry();
    expect(mocks.sent).toHaveLength(3);
    expect(mocks.sent.at(-1)).toMatchObject({ content: '질문' });
  });
});

describe('보내지 못한 질문을 "미전송"으로 보이는 1:1 화면(이슈 #564)', () => {
  const pastRows = past.map((item) => ({ ...item, clientMsgId: null }));
  const click = (name: string) => fireEvent.click(screen.getByText(name));

  /** 이력을 다 받은 방에서 파일을 붙여 묻고, 서버에 닿기 전에 끊겼다 다시 연결된 화면. */
  async function loseQuestion() {
    await enter(pastRows);
    serverHas(pastRows);
    click('첨부해 보내기');
    const lost = lastSent();
    await setOpen(false);
    await setOpen(true);
    return lost;
  }

  it('보낸 직후 끊겨 닿지 못한 질문은 파일과 함께 미전송으로 보이고, 그대로 다시 보내 한 번만 남는다', async () => {
    const { clientMsgId } = await loseQuestion();
    expect(bubbles()).toEqual([
      '지난질문',
      '지난답변',
      '파일 질문+규정.pdf(미전송)',
    ]);
    expect(waiting()).toBe(false);

    click('재전송');
    expect(mocks.sent).toHaveLength(2);
    expect(lastSent()).toMatchObject({
      content: '파일 질문',
      clientMsgId,
      attachmentIds: ['f1'],
    });
    expect(waiting()).toBe(true);
    // 다시 보내는 동안에는 질문만 보인다.
    expect(bubbles().at(-1)).toBe('파일 질문+규정.pdf');

    echo('파일 질문', [{ id: 'f1', fileName: '규정.pdf' }]);
    expect(bubbles()).toEqual(['지난질문', '지난답변', '파일 질문+규정.pdf']);
    receive(answer(lastTurnId(), 'done', '답'));
    expect(waiting()).toBe(false);
  });

  it('끊겼다는 알림 없이 연결이 바뀌어도, 옛 연결로 보내 잃은 질문은 미전송으로 돌아오고 입력창이 풀린다', async () => {
    await enter(pastRows);
    serverHas(pastRows);
    vi.useFakeTimers();
    try {
      click('전송');
      await setOpen(true);
      expect(waiting()).toBe(true);
      await act(async () => {
        await vi.advanceTimersByTimeAsync(2_000);
      });
      expect(bubbles()).toEqual(['지난질문', '지난답변', '새 질문(미전송)']);
      expect(waiting()).toBe(false);
    } finally {
      vi.useRealTimers();
    }
  });

  it('모델을 바꾼 뒤 재전송하면 바꾼 모델로 묻는다', async () => {
    await loseQuestion();
    click('모델 바꾸기');
    click('재전송');
    expect(lastSent()).toMatchObject({ model: '다른 모델' });
  });

  it('에코만 놓치고 닿은 질문은 한 번만, 미전송이 아닌 채로 보인다', async () => {
    await enter(pastRows);
    click('전송');
    serverHas([
      ...pastRows,
      { ...question, clientMsgId: lastSent().clientMsgId },
      { ...answerRow('답변', 4), clientMsgId: null },
    ]);
    await setOpen(false);
    await setOpen(true);
    expect(bubbles()).toEqual(['지난질문', '지난답변', '질문', '답변']);
    expect(waiting()).toBe(false);
  });

  it('새 대화의 첫 질문도 다시 보낼 수 있고, 대화 목록에는 방에 보인 뒤에 생긴다', async () => {
    await enter([], true);
    click('전송');
    await setOpen(false);
    await setOpen(true);
    expect(bubbles()).toEqual(['새 질문(미전송)']);

    click('재전송');
    expect(useChatSessionsStore.getState().sessions).toEqual([]);
    echo('새 질문');
    expect(bubbles()).toEqual(['새 질문']);
    expect(useChatSessionsStore.getState().sessions).toMatchObject([
      { id: THREAD, title: '새 질문' },
    ]);
  });

  it('미전송 질문은 뒤에 다른 질문을 보내도 보낸 자리에 남고, 지우면 사라진다', async () => {
    await loseQuestion();
    click('전송');
    echo();
    expect(bubbles()).toEqual([
      '지난질문',
      '지난답변',
      '파일 질문+규정.pdf(미전송)',
      '질문',
    ]);
    click('삭제');
    expect(bubbles()).toEqual(['지난질문', '지난답변', '질문']);
  });

  it('앞 질문이 답을 못 받은 채여도, 잃은 질문이 미전송으로 돌아오면 입력창이 풀린다', async () => {
    const unanswered = [...pastRows, { ...question, clientMsgId: null }];
    await enter(unanswered);
    serverHas(unanswered);
    click('전송');
    await setOpen(false);
    await setOpen(true);
    expect(bubbles().at(-1)).toBe('새 질문(미전송)');
    expect(waiting()).toBe(false);
  });

  it('거절됐지만 실은 저장돼 답까지 받은 질문은, 오류 알림으로 다시 보내도 입력창이 잠기지 않는다', async () => {
    await enter(pastRows);
    click('전송');
    const { clientMsgId } = refuse();
    const notice = noticeButton();
    serverHas([
      ...pastRows,
      { ...question, clientMsgId },
      { ...answerRow('답변', 4), clientMsgId: null },
    ]);
    await setOpen(false);
    await setOpen(true);
    expect(bubbles()).toEqual(['지난질문', '지난답변', '질문', '답변']);

    notice.press();
    expect(mocks.sent).toHaveLength(2);
    expect(lastSent()).toMatchObject({ clientMsgId });
    // 서버는 저장된 답을 돌려준다. 이미 화면에 있어 새 말풍선이 생기지 않는다.
    receive(answer(lastTurnId(), 'done', ''));
    expect(waiting()).toBe(false);
  });

  it.each([
    ['답변을 기다리는', '답변이 오면', undefined],
    ['실패한 답변을 다시 부른', '다시 부른 답변이 오면', 'FAILED' as const],
  ])('%s 질문은 %s 입력창이 풀린다', async (_name, _then, failed) => {
    await enter(pastRows);
    click('전송');
    const { clientMsgId } = refuse();
    const notice = noticeButton();
    serverHas([
      ...pastRows,
      { ...question, clientMsgId },
      ...(failed
        ? [{ ...answerRow('실패한 답변', 4, failed), clientMsgId: null }]
        : []),
    ]);
    await setOpen(false);
    await setOpen(true);
    notice.press();
    expect(waiting()).toBe(true);
    receive(answer(lastTurnId(), 'done', '답'));
    expect(waiting()).toBe(false);
  });

  it('미전송 질문이 여럿이면 보낸 순서대로 보인다 — 끊겨 있어 아예 못 보낸 것도', async () => {
    await enter(pastRows);
    serverHas(pastRows);
    click('전송');
    mocks.online = false;
    await setOpen(false);
    click('첨부해 보내기');
    mocks.online = true;
    await setOpen(true);
    expect(bubbles()).toEqual([
      '지난질문',
      '지난답변',
      '새 질문(미전송)',
      '파일 질문(미전송)',
    ]);
  });

  it.each([
    ['기다리는', 200],
    ['받지 못한', 500],
  ])(
    '이력을 %s 중에 보낸 질문은 지난 대화 아래에 둔다',
    async (_name, status) => {
      const answerEntry = holdHistory(pastRows, status);
      renderChat();
      await setOpen(true);
      if (status !== 200) {
        mocks.fetchThreadMessages.mockResolvedValue({ status, messages: [] });
        await answerEntry();
      }
      click('전송');
      mocks.online = false;
      click('첨부해 보내기');
      mocks.online = true;
      serverHas(pastRows);
      await setOpen(false);
      await setOpen(true);
      await answerEntry();
      expect(bubbles()).toEqual([
        '지난질문',
        '지난답변',
        '새 질문(미전송)',
        '파일 질문(미전송)',
      ]);

      // 그 뒤에 묻고 답한 것은 아래로 이어진다.
      click('고쳐 묻기');
      echo('고친 질문');
      receive(answer(lastTurnId(), 'done', ''));
      expect(bubbles()).toEqual([
        '지난질문',
        '지난답변',
        '새 질문(미전송)',
        '파일 질문(미전송)',
        '고친 질문',
        '답',
      ]);
    },
  );

  it('새 대화에서는 이력을 기다리는 중에 보냈어도 뒤에 보낸 질문이 그 아래에 놓인다', async () => {
    const answerEntry = holdHistory([]);
    renderChat(true);
    await setOpen(true);
    click('전송');
    serverHas([]);
    await answerEntry();
    await setOpen(false);
    await setOpen(true);
    click('첨부해 보내기');
    echo('파일 질문');
    expect(bubbles()).toEqual(['새 질문(미전송)', '파일 질문']);
  });

  it('권한을 잃어 닫힌 방에서는, 다시 연결되기를 기다리라고 하지 않는다', async () => {
    await enter(pastRows);
    click('전송');
    refuse('FORBIDDEN');
    click('재전송');
    expect(toast.error).toHaveBeenLastCalledWith('메시지를 보내지 못했습니다.');
    expect(bubbles().at(-1)).toBe('새 질문(미전송)');
  });

  it.each([
    ['MODEL_UNAVAILABLE', false],
    // 까닭을 가리지 않는 오류로 실패하면, 실패한 답변이 먼저 오고 이 오류가 뒤따른다.
    ['INTERNAL_ERROR', true],
  ])(
    '답변이 실패했다는 알림(%s)의 "다시 시도"는, 그 아래에 있는 미전송 질문이 아니라 답을 못 받은 질문을 다시 묻는다',
    async (code, failedFrame) => {
      await enter(pastRows);
      click('전송');
      const turnId = lastTurnId();
      echo('새 질문');
      click('고쳐 묻기');
      refuse('RATE_LIMITED');
      expect(bubbles().at(-1)).toBe('고친 질문(미전송)');

      if (failedFrame) {
        receive({ ...answer(turnId, 'done', ''), status: 'failed' } as WsFrame);
      }
      receive({
        type: 'error',
        threadId: THREAD,
        code,
        message: '',
        traceId: 't',
        clientMsgId: null,
      });
      retry();
      expect(lastSent()).toMatchObject({ content: '새 질문' });
    },
  );

  it('끊겨 있을 때 재전송을 누르면 알리고 그대로 둔다', async () => {
    await loseQuestion();
    mocks.online = false;
    click('재전송');
    expect(toast.error).toHaveBeenCalledWith(
      '연결이 끊겨 있어 메시지를 보내지 못했습니다.',
    );
    expect(bubbles().at(-1)).toBe('파일 질문+규정.pdf(미전송)');
    expect(waiting()).toBe(false);
  });

  it.each(['재전송', '삭제'])(
    '거절된 질문도 미전송으로 보이고, %s을 누른 뒤에는 오류 알림의 "다시 시도"가 또 보내지 않는다',
    async (button) => {
      await enter(pastRows);
      click('첨부해 보내기');
      refuse();
      expect(bubbles().at(-1)).toBe('파일 질문+규정.pdf(미전송)');

      const notice = noticeButton();
      click(button);
      const sent = mocks.sent.length;
      expect(notice.press()).toBe(false);
      expect(mocks.sent).toHaveLength(sent);
      cleanup();
      expect(notice.press()).toBe(false);
      expect(failedTexts()).toBeUndefined();
    },
  );

  it('첨부를 쓸 수 없어 거절된 질문은 파일 없이 미전송으로 보인다', async () => {
    await enter(pastRows);
    click('첨부해 보내기');
    refuse('INVALID_ATTACHMENT');
    expect(bubbles().at(-1)).toBe('파일 질문(미전송)');
    click('재전송');
    expect(lastSent()).not.toHaveProperty('attachmentIds');
  });

  it('답변이 실패해 다시 물은 것이 거절돼도, 이미 보이는 질문을 미전송으로 또 보이지 않는다', async () => {
    await enter(pastRows);
    click('전송');
    const { clientMsgId } = lastSent();
    echo('새 질문');
    receive({
      type: 'error',
      threadId: THREAD,
      code: 'MODEL_UNAVAILABLE',
      message: '',
      traceId: 't',
      clientMsgId: null,
    });
    retry();
    refuse('RATE_LIMITED');
    expect(bubbles()).toEqual(['지난질문', '지난답변', '새 질문']);

    retry();
    expect(mocks.sent).toHaveLength(3);
    expect(lastSent()).toMatchObject({ content: '새 질문', clientMsgId });
  });

  it('어느 질문의 것인지 모르는 오류의 "다시 시도"도, 마지막이 미전송 질문이면 그것을 첨부까지 다시 보낸다', async () => {
    await enter([], true);
    click('첨부해 보내기');
    const { clientMsgId } = lastSent();
    await setOpen(false);
    await setOpen(true);
    receive({
      type: 'error',
      threadId: THREAD,
      code: 'INTERNAL_ERROR',
      message: '',
      traceId: 't',
      clientMsgId: null,
    });
    retry();
    expect(lastSent()).toMatchObject({ clientMsgId, attachmentIds: ['f1'] });
    expect(bubbles()).toEqual(['파일 질문+규정.pdf']);
  });
});

describe('답을 받지 못한 질문을 다시 묻는 1:1 화면(이슈 #572)', () => {
  const click = (name: string) => fireEvent.click(screen.getByText(name));
  const files = [{ id: 'f1', fileName: '규정.pdf' }];

  /** 이 화면이 보내지 않은 질문. 다른 탭에서 보냈거나 새로고침해 이력으로만 안다. */
  const savedQuestion = row('질문', 3, {
    clientMsgId: 'c3',
    content: '파일 질문',
    attachments: files,
  });
  const savedAnswer = (
    seq: number,
    status: ThreadMessageItem['status'],
    askedMsgId = '질문',
  ) => ({ ...answerRow(`답변${seq}`, seq, status), askedMsgId });
  /** 앞의 질문은 실패했고, 그 뒤에 물은 질문은 답을 받은 방. */
  const askedLater = [
    ...past,
    savedQuestion,
    savedAnswer(4, 'FAILED'),
    row('뒤 질문', 5, { clientMsgId: 'c5' }),
    savedAnswer(6, 'COMPLETE', '뒤 질문'),
  ];

  /** 이 방의 답변 프레임. 번호가 다르면 다른 답변이다. */
  const reply = (
    turnId: string,
    seq: number,
    status: 'streaming' | 'done' | 'cancelled' | 'failed' | 'denied',
    askedMsgId = '질문',
  ) =>
    ({
      ...answer(turnId, 'done', ''),
      msgId: `답변${seq}`,
      seq,
      status,
      content: status === 'streaming' || status === 'done' ? '답' : '',
      askedMsgId,
    }) as WsFrame;

  /** 답변이 실패하거나 거절된 것을 서버처럼 알린다. 실패는 답변이, 거절은 오류가 먼저 온다. */
  function fail(
    turnId: string,
    seq: number,
    status: 'failed' | 'denied' = 'failed',
    askedMsgId = '질문',
  ) {
    const frames: WsFrame[] = [
      reply(turnId, seq, status, askedMsgId),
      {
        type: 'error',
        threadId: THREAD,
        code: status === 'failed' ? 'MODEL_UNAVAILABLE' : 'RATE_LIMITED',
        message: '',
        traceId: turnId,
        clientMsgId: null,
      },
    ];
    for (const frame of status === 'failed' ? frames : frames.reverse()) {
      receive(frame);
    }
  }

  /** 파일을 붙여 물었는데 답변이 실패한 화면. 그 질문의 clientMsgId를 돌려준다. */
  async function askAndFail(status?: 'failed' | 'denied') {
    await enter();
    click('첨부해 보내기');
    echo('파일 질문', files);
    fail(lastTurnId(), 4, status);
    expect(waiting()).toBe(false);
    return lastSent().clientMsgId as string;
  }

  /** 다시 물은 뒤의 화면. 질문은 하나고 새 답변은 맨 아래다. */
  const askedOnce = ['지난질문', '지난답변', '파일 질문+규정.pdf', '', '답'];

  it.each([
    ['첨부해 보내기', '파일 질문', 'failed' as const],
    ['파일만 보내기', '', 'failed' as const],
    ['첨부해 보내기', '파일 질문', 'denied' as const],
  ])(
    '"다시 시도"는 질문을 또 만들지 않게 같은 id와 첨부로, 지금 고른 모델에 묻는다 — %s, "%s", %s',
    async (button, content, status) => {
      await enter();
      click(button);
      const first = lastSent();
      echo(content, files);
      fail(lastTurnId(), 4, status);
      expect(waiting()).toBe(false);

      click('모델 바꾸기');
      retry();
      expect(mocks.sent).toHaveLength(2);
      expect(lastSent()).toMatchObject({
        content,
        clientMsgId: first.clientMsgId,
        attachmentIds: ['f1'],
        model: '다른 모델',
      });
      // 앞의 실패는 새 답변이 아니다 — 질문이 다시 보여도 기다린다.
      echo(content, files);
      expect(waiting()).toBe(true);
      receive(reply(lastTurnId(), 5, 'streaming'));
      expect(waiting()).toBe(true);
      receive(reply(lastTurnId(), 5, 'done'));
      expect(waiting()).toBe(false);
      expect(bubbles()).toEqual([
        '지난질문',
        '지난답변',
        `${content}+규정.pdf`,
        '',
        '답',
      ]);
    },
  );

  it('보낸 적 없는 탭의 "다시 시도"도 그 질문의 id와 첨부로 묻고, 거절돼도 질문이 하나 더 보이지 않는다', async () => {
    await enter([...past, savedQuestion]);
    fail('다른 탭의 턴', 4);
    retry();
    const again = {
      content: '파일 질문',
      clientMsgId: 'c3',
      attachmentIds: ['f1'],
    };
    expect(lastSent()).toMatchObject(again);

    refuse('RATE_LIMITED');
    expect(bubbles()).toEqual([
      '지난질문',
      '지난답변',
      '파일 질문+규정.pdf',
      '',
    ]);
    retry();
    expect(mocks.sent).toHaveLength(2);
    expect(lastSent()).toMatchObject(again);
  });

  it.each([
    ['알림의 "다시 시도"', true],
    ['"답변 다시 생성"', false],
  ])(
    '끊긴 채 누르면 질문을 하나 더 만들지 않고, 다시 연결된 뒤 누르면 같은 id로 묻는다 — %s',
    async (_name, byNotice) => {
      const clientMsgId = await askAndFail();
      const notice = noticeButton();
      mocks.online = false;
      await setOpen(false);
      if (byNotice) expect(notice.press()).toBe(true);
      else click('답변4 다시 생성');
      expect(vi.mocked(toast.error).mock.lastCall).toEqual([
        '연결이 끊겨 보내지 못했습니다. 다시 연결되면 눌러 주세요.',
      ]);
      expect(waiting()).toBe(false);
      expect(bubbles()).toEqual(askedOnce.slice(0, -1));

      mocks.online = true;
      await setOpen(true);
      if (byNotice) expect(notice.press()).toBe(false);
      else click('답변4 다시 생성');
      expect(mocks.sent).toHaveLength(2);
      expect(lastSent()).toMatchObject({ clientMsgId, attachmentIds: ['f1'] });
      expect(waiting()).toBe(true);
    },
  );

  it('다시 물은 질문이 방에 다시 보인 뒤에 처리하지 못했다는 오류가 와도, 그 질문을 다시 물을 수 있다', async () => {
    const clientMsgId = await askAndFail();
    retry();
    echo('파일 질문', files);
    refuse();
    expect(waiting()).toBe(false);
    retry();
    expect(mocks.sent).toHaveLength(3);
    expect(lastSent()).toMatchObject({ clientMsgId, attachmentIds: ['f1'] });
  });

  it('거절된 질문을 다시 보낸 뒤 그 답변이 실패해도, 첨부만 있던 질문까지 같은 id와 첨부로 다시 묻는다', async () => {
    await enter();
    click('파일만 보내기');
    const { clientMsgId } = refuse();
    retry();
    echo('', files);
    fail(lastTurnId(), 4);
    retry();
    expect(mocks.sent).toHaveLength(3);
    expect(lastSent()).toMatchObject({
      content: '',
      clientMsgId,
      attachmentIds: ['f1'],
    });
  });

  it('첨부만 보낸 질문을 다시 물었는데 그 첨부를 쓸 수 없으면 버튼이 없다 — 다시 물어도 같다', async () => {
    await enter([
      ...past,
      { ...savedQuestion, content: '' },
      savedAnswer(4, 'FAILED'),
    ]);
    click('답변4 다시 생성');
    refuse('INVALID_ATTACHMENT');
    expect(waiting()).toBe(false);
    expect(noticeButton().label).toBeUndefined();
  });

  it.each([
    ['그 대화를 떠난 뒤', '답변이 실패한', false, cleanup],
    ['그 대화를 떠난 뒤', '다시 물은 것이 거절된', true, cleanup],
    [
      '권한을 잃어 닫힌 방에서',
      '답변이 실패한',
      false,
      () =>
        receive({
          type: 'error',
          threadId: THREAD,
          code: 'FORBIDDEN',
          message: '',
          traceId: 't',
          clientMsgId: null,
        }),
    ],
    [
      '권한을 잃어 닫힌 방에서',
      '다시 물은 것이 거절된',
      true,
      () => refuse('FORBIDDEN'),
    ],
  ])(
    '%s %s 알림의 "다시 시도"를 누르면 보내지 못했다고 알리고, 방에 있는 질문을 "미전송"으로 또 남기지 않는다',
    async (_when, _what, refusedAgain, leave) => {
      useChatSessionsStore
        .getState()
        .createSession({ id: THREAD, modelId: 'm' });
      await askAndFail();
      if (refusedAgain) {
        retry();
        refuse('RATE_LIMITED');
      }
      const notice = noticeButton();
      const { length } = mocks.sent;
      leave();
      expect(notice.press()).toBe(false);
      expect(vi.mocked(toast.error).mock.lastCall?.[0]).toBe(
        '메시지를 보내지 못했습니다.',
      );
      expect(mocks.sent).toHaveLength(length);
      expect(failedTexts()).toEqual([]);
    },
  );

  it('두 탭에서 모두 눌러 다른 탭의 턴이 답해도, 늦게 누른 탭의 입력창이 풀린다', async () => {
    await enter([...past, savedQuestion]);
    fail('다른 탭의 턴', 4);
    const notice = noticeButton();
    receive(reply('다른 탭이 다시 물은 턴', 5, 'streaming'));
    notice.press();
    expect(lastSent().clientMsgId).toBe('c3');
    // 서버는 만들고 있던 답변을 이 탭이 보낸 턴으로도 돌려준다.
    receive(reply(lastTurnId(), 5, 'streaming'));
    expect(waiting()).toBe(true);
    receive(reply('다른 탭이 다시 물은 턴', 5, 'done'));
    expect(waiting()).toBe(false);
    expect(bubbles()).toEqual(askedOnce);

    // 답이 끝난 뒤에 눌러도 새 질문을 만들지 않고, 기다리지도 않는다.
    notice.press();
    expect(lastSent().clientMsgId).toBe('c3');
    expect(waiting()).toBe(false);
  });

  it('다시 묻는 중에 끊겼다 연결돼도 아직 만들고 있으면 답변 중이고, 끊긴 사이 끝났으면 풀린다', async () => {
    const clientMsgId = await askAndFail();
    retry();
    const saved = [...past, { ...savedQuestion, clientMsgId }];
    const making = [
      ...saved,
      savedAnswer(4, 'FAILED'),
      savedAnswer(5, 'PENDING'),
    ];
    serverHas(making);
    await setOpen(false);
    await setOpen(true);
    expect(waiting()).toBe(true);

    serverHas([...making.slice(0, -1), savedAnswer(5, 'COMPLETE')]);
    await setOpen(false);
    expect(waiting()).toBe(true);
    await setOpen(true);
    expect(shown()).toBe('지난질문 지난답변 질문 답변4 답변5');
    expect(waiting()).toBe(false);
  });

  it('다시 물은 것이 끊겨 서버에 닿지 못했으면, 이력을 받은 뒤 풀리고 또 물을 수 있다', async () => {
    // 그 앞에 끝나지 않은 채 남은 답변이 있어도 기다리지 않는다.
    const saved = [
      row('지난질문', 1),
      savedAnswer(2, 'PENDING', '지난질문'),
      savedQuestion,
      savedAnswer(4, 'FAILED'),
    ];
    await enter(saved);
    click('답변4 다시 생성');
    serverHas(saved);
    const receiveHistory = holdHistory([]);
    await setOpen(false);
    await setOpen(true);
    expect(waiting()).toBe(true);
    await receiveHistory();
    expect(waiting()).toBe(false);
    expect(bubbles()).toEqual(['지난질문', '파일 질문+규정.pdf', '']);
    // 한 번 풀린 것은 또 끊겨도 다시 기다리지 않는다.
    await setOpen(false);
    expect(waiting()).toBe(false);
    await setOpen(true);

    click('답변4 다시 생성');
    expect(mocks.sent).toHaveLength(2);
    expect(lastSent().clientMsgId).toBe('c3');
  });

  describe('끊겼다는 알림 없이 연결이 바뀐 때(토큰 갱신)', () => {
    const failedRoom = [...past, savedQuestion, savedAnswer(4, 'FAILED')];

    /** 연결이 바뀌고 에코를 기다리는 시간이 지났다. 돌려준 함수를 부르면 다시 조회한 이력을 받는다. */
    async function swapConnection(history: ThreadMessageItem[]) {
      const receiveHistory = holdHistory(history);
      vi.useFakeTimers();
      try {
        await setOpen(true);
        await act(async () => {
          await vi.advanceTimersByTimeAsync(2_000);
        });
      } finally {
        vi.useRealTimers();
      }
      return receiveHistory;
    }

    it.each([
      [
        '이력으로만 아는 질문',
        async () => {
          await enter(failedRoom);
          click('답변4 다시 생성');
        },
      ],
      [
        '이 화면이 보낸 질문',
        async () => {
          await askAndFail();
          retry();
        },
      ],
      [
        '다시 물은 것이 거절돼 또 물은 질문',
        async () => {
          await askAndFail();
          retry();
          refuse('RATE_LIMITED');
          retry();
        },
      ],
    ])(
      '옛 연결이 죽어 있어 닿지 못했으면, 이력을 받은 뒤 풀리고 또 물을 수 있다 — %s',
      async (_name, askAgain) => {
        await askAgain();
        const { clientMsgId } = lastSent();
        const receiveHistory = await swapConnection([]);
        expect(waiting()).toBe(true);
        await receiveHistory();
        expect(waiting()).toBe(false);
        expect(bubbles()).toEqual(askedOnce.slice(0, -1));

        const { length } = mocks.sent;
        click('답변4 다시 생성');
        expect(mocks.sent).toHaveLength(length + 1);
        expect(lastSent().clientMsgId).toBe(clientMsgId);
        expect(waiting()).toBe(true);
      },
    );

    it('에코만 놓치고 닿아 답변을 만들고 있으면 끝날 때까지 답변 중이다', async () => {
      await enter(failedRoom);
      click('답변4 다시 생성');
      const receiveHistory = await swapConnection([savedAnswer(5, 'PENDING')]);
      await receiveHistory();
      expect(waiting()).toBe(true);
      receive(reply(lastTurnId(), 5, 'done'));
      expect(waiting()).toBe(false);
      expect(bubbles()).toEqual(askedOnce);
    });
  });

  it.each(['FAILED', 'DENIED'] as const)(
    '새로고침한 화면에서 %s 답변의 "답변 다시 생성"은 이력의 id와 첨부로 묻는다',
    async (status) => {
      await enter([...past, savedQuestion, savedAnswer(4, status)]);
      click('답변4 다시 생성');
      expect(lastSent()).toMatchObject({
        content: '파일 질문',
        clientMsgId: 'c3',
        attachmentIds: ['f1'],
      });
      echo('파일 질문', files);
      expect(waiting()).toBe(true);
    },
  );

  it.each([
    ['성공한 답변', [savedAnswer(4, 'COMPLETE')]],
    ['멈춘 답변', [savedAnswer(4, 'CANCELLED')]],
    // 같은 id로 보내면 저장된 답만 돌아온다.
    [
      '그 뒤에 답을 받은 질문의 실패한 답변',
      [savedAnswer(4, 'FAILED'), savedAnswer(5, 'COMPLETE')],
    ],
  ])('%s의 "답변 다시 생성"은 새 질문으로 묻는다', async (_name, answers) => {
    await enter([...past, savedQuestion, ...answers]);
    click('답변4 다시 생성');
    expect(lastSent()).toMatchObject({ content: '파일 질문' });
    expect(lastSent().clientMsgId).not.toBe('c3');
    expect(lastSent()).not.toHaveProperty('attachmentIds');
  });

  it('그 사이에 다른 질문을 했어도, 옛 실패 알림과 "답변 다시 생성"은 제 질문을 다시 묻는다', async () => {
    const clientMsgId = await askAndFail();
    const oldNotice = noticeButton();
    click('전송');
    echo('뒤 질문', [], { msgId: '뒤 질문', seq: 5 });
    receive(reply(lastTurnId(), 6, 'done', '뒤 질문'));

    const again = { content: '파일 질문', clientMsgId, attachmentIds: ['f1'] };
    oldNotice.press();
    expect(lastSent()).toMatchObject(again);
    // 다시 거절된 것은 오류가 먼저 와서, 그때 마지막 줄은 답을 받은 뒤 질문이다.
    fail(lastTurnId(), 7, 'denied');
    expect(waiting()).toBe(false);
    retry();
    expect(lastSent()).toMatchObject(again);
    fail(lastTurnId(), 8);
    retry();
    expect(lastSent()).toMatchObject(again);
    fail(lastTurnId(), 9);
    click('답변9 다시 생성');
    expect(lastSent()).toMatchObject(again);
    receive(reply(lastTurnId(), 10, 'done'));
    expect(bubbles().at(-1)).toBe('답');
    expect(waiting()).toBe(false);

    click('답변10 다시 생성');
    expect(lastSent()).toMatchObject({ content: '파일 질문' });
    expect(lastSent().clientMsgId).not.toBe(clientMsgId);
  });

  it('다른 탭이 다시 물은 옛 질문이 거절됐다는 알림도, 마지막 질문이 아니라 그 질문을 다시 묻는다', async () => {
    await enter([
      ...askedLater.slice(0, -1),
      savedAnswer(6, 'FAILED', '뒤 질문'),
    ]);
    fail('다른 탭의 턴', 7, 'denied');
    retry();
    expect(lastSent().clientMsgId).toBe('c3');
  });

  it('질문을 아직 불러오지 않았으면 다른 질문을 대신 묻지 않고, 이전 대화를 불러오라고 알린다', async () => {
    await enter(askedLater);
    fail('다른 탭의 턴', 7, 'failed', '불러오지 않은 질문');
    expect(noticeButton().press()).toBe(true);
    click('답변7 다시 생성');
    expect(mocks.sent).toHaveLength(0);
    expect(vi.mocked(toast.error).mock.lastCall?.[0]).toContain('이전 대화');
  });

  it('이력에 id가 없는 옛 질문은 새 질문으로 묻는다 — 첨부는 앞 질문에 붙어 있어 싣지 않고, 끊겨 있으면 만들지 않는다', async () => {
    const old = { ...savedQuestion, clientMsgId: null };
    await enter([...past, old, savedAnswer(4, 'FAILED')]);
    mocks.online = false;
    click('답변4 다시 생성');
    expect(bubbles()).toEqual(askedOnce.slice(0, -1));

    mocks.online = true;
    click('답변4 다시 생성');
    expect(lastSent()).toMatchObject({ content: '파일 질문' });
    expect(lastSent()).not.toHaveProperty('attachmentIds');
    // 새 질문도 실패하면 그 id로 다시 묻는다.
    const { clientMsgId } = lastSent();
    echo('파일 질문', [], { msgId: '새 질문', seq: 5 });
    fail(lastTurnId(), 6, 'failed', '새 질문');
    retry();
    expect(lastSent().clientMsgId).toBe(clientMsgId);
  });

  it('이력에 id가 없고 첨부만 있던 옛 질문은, 보낼 것이 없어 물어볼 내용을 적으라고 알린다', async () => {
    const old = { ...savedQuestion, clientMsgId: null, content: '' };
    await enter([...past, old, savedAnswer(4, 'FAILED')]);
    click('답변4 다시 생성');
    expect(mocks.sent).toHaveLength(0);
    expect(vi.mocked(toast.error).mock.lastCall?.[0]).toContain(
      '물어볼 내용을 입력해',
    );
  });

  it('방에 보이기 전에 어느 메시지인지 밝히지 않고 거절된 첫 질문은, 보낸 id와 첨부로 다시 보낸다', async () => {
    await enter([], true);
    click('파일만 보내기');
    const { clientMsgId } = lastSent();
    receive({
      type: 'error',
      threadId: THREAD,
      code: 'INTERNAL_ERROR',
      message: '',
      traceId: 't',
      clientMsgId: null,
    });
    const notice = noticeButton();
    mocks.online = false;
    expect(notice.press()).toBe(true);
    expect(screen.queryAllByRole('listitem')).toEqual([]);
    mocks.online = true;
    notice.press();
    expect(lastSent()).toMatchObject({ clientMsgId, attachmentIds: ['f1'] });
  });

  it('어느 질문의 것인지 모르는 오류의 "다시 시도"는, 서버로 나간 적 없는 미전송 질문을 보내지 않는다', async () => {
    await enter([...past, savedQuestion]);
    mocks.online = false;
    click('전송');
    mocks.online = true;
    expect(bubbles().at(-1)).toBe('새 질문(미전송)');
    receive({
      type: 'error',
      threadId: THREAD,
      code: 'INTERNAL_ERROR',
      message: '',
      traceId: 't',
      clientMsgId: null,
    });
    retry();
    expect(lastSent().clientMsgId).toBe('c3');
  });
});
