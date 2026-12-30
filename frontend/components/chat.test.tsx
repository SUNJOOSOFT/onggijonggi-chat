// @vitest-environment jsdom

// 새 draft의 미전송 보존과 서버 에코 뒤 세션 생성, AI 도구 실행 확인창(이슈 #435)을 실제 화면 배선으로 검증한다.
import {
  cleanup,
  fireEvent,
  render,
  screen,
  within,
} from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { Chat } from './chat';
import { decideToolConfirmation } from '@/lib/api/tool-confirmations';
import type { RoomConfirmation } from '@/lib/chat/room-state';
import { useChatSessionsStore } from '@/lib/store/chat-sessions';
import { toast } from 'sonner';

const mocks = vi.hoisted(() => ({
  send: vi.fn(),
  roomOptions: null as null | {
    fetchHistory: (threadId: string) => Promise<unknown>;
    onHistoryError: (error: unknown) => void;
  },
  fetchThreadMessages: vi.fn(),
  messages: [] as Array<Record<string, unknown>>,
  confirmation: null as RoomConfirmation | null,
}));
vi.mock('@/app/(chat)/actions', () => ({ saveModelId: vi.fn() }));
vi.mock('sonner', () => ({ toast: { error: vi.fn() } }));
vi.mock('@/lib/store/chat-sessions', async (importOriginal) => ({
  ...(await importOriginal<Record<string, unknown>>()),
  useChatSessionsHydrated: () => true,
}));
vi.mock('@/lib/chat/use-room', () => ({
  useRoom: (_id: string, options: typeof mocks.roomOptions) => {
    mocks.roomOptions = options;
    return {
      state: {
        messages: mocks.messages,
        error: null,
        notices: [],
        pendingAnswers: {},
        confirmation: mocks.confirmation,
      },
      connection: 'open',
      caughtUp: true,
      send: mocks.send,
      unsent: [],
      resendUnsent: vi.fn(),
      discardUnsent: vi.fn(),
      cancel: vi.fn(),
      cancellableTurnId: null,
      dismissError: vi.fn(),
      dismissNotice: vi.fn(),
    };
  },
}));
vi.mock('@/lib/api/thread-history', async (importOriginal) => ({
  ...(await importOriginal<Record<string, unknown>>()),
  fetchThreadMessages: mocks.fetchThreadMessages,
}));
vi.mock('@/lib/api/tool-confirmations', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/lib/api/tool-confirmations')>()),
  decideToolConfirmation: vi.fn(),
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
  }: { onSend: (text: string, attachments: []) => void }) => (
    <button type="button" onClick={() => onSend('보존할 첫 질문', [])}>
      전송
    </button>
  ),
}));
vi.mock('./messages', () => ({
  Messages: ({
    messages,
    citationsByMessageId,
    failedMessageIds,
    onResendFailedMessage,
    onDiscardFailedMessage,
  }: {
    messages: Array<{
      id: string;
      content: string;
      webNotice?: string;
      stoppedSecret?: boolean;
    }>;
    citationsByMessageId: Record<string, { citations?: unknown[] }>;
    failedMessageIds: string[];
    onResendFailedMessage: (id: string) => void;
    onDiscardFailedMessage: (id: string) => void;
  }) => (
    <div>
      {messages.map((message) => (
        <div key={message.id}>
          {message.content}
          {citationsByMessageId[message.id] &&
            ` 근거 ${citationsByMessageId[message.id].citations?.length}건`}
          {message.webNotice && ` 웹 ${message.webNotice}`}
          {message.stoppedSecret && ' 기밀'}
          {failedMessageIds.includes(message.id) && (
            <button
              type="button"
              onClick={() => onResendFailedMessage(message.id)}
            >
              재전송
            </button>
          )}
          {failedMessageIds.includes(message.id) && (
            <button
              type="button"
              onClick={() => onDiscardFailedMessage(message.id)}
            >
              삭제
            </button>
          )}
        </div>
      ))}
    </div>
  ),
}));

const props = {
  id: 'draft-262',
  availableModels: ['model'],
  selectedModelId: 'model',
  isNewDraft: true,
};
beforeEach(() => {
  mocks.messages = [];
  mocks.confirmation = null;
  mocks.send.mockReset();
  vi.mocked(decideToolConfirmation).mockReset();
  useChatSessionsStore.setState({ sessions: [], currentSessionId: null });
});
afterEach(cleanup);

describe('새 대화 첫 전송', () => {
  it('연결 실패 본문을 보존하고 재전송하되 에코 전에는 세션을 만들지 않는다', () => {
    mocks.send.mockReturnValue(null);
    render(<Chat {...props} />);
    fireEvent.click(screen.getByText('전송'));
    expect(screen.getByText('보존할 첫 질문')).toBeTruthy();
    expect(useChatSessionsStore.getState().sessions).toHaveLength(0);
    mocks.send.mockReturnValue({ clientMsgId: 'client-1', turnId: 'turn-1' });
    fireEvent.click(screen.getByText('재전송'));
    expect(mocks.send).toHaveBeenLastCalledWith(
      '보존할 첫 질문',
      'model',
      undefined,
      [],
    );
    expect(screen.queryByText('재전송')).toBeNull();
    expect(useChatSessionsStore.getState().sessions).toHaveLength(0);
  });

  it('실패한 메시지는 삭제할 수 있다', () => {
    mocks.send.mockReturnValue(null);
    render(<Chat {...props} />);
    fireEvent.click(screen.getByText('전송'));
    expect(screen.getByText('보존할 첫 질문')).toBeTruthy();
    fireEvent.click(screen.getByText('삭제'));
    expect(screen.queryByText('보존할 첫 질문')).toBeNull();
    expect(mocks.send).toHaveBeenCalledTimes(1);
  });

  it('실패한 메시지는 이후 메시지가 와도 보낸 자리에 남는다', () => {
    mocks.messages = [
      {
        id: 's1',
        seq: 1,
        from: 'owner',
        content: '앞선 질문',
        turnId: 't0',
        streaming: false,
        terminalStatus: null,
        attachments: [],
      },
    ];
    mocks.send.mockReturnValue(null);
    const view = render(<Chat {...props} />);
    fireEvent.click(screen.getByText('전송'));
    mocks.messages = [
      ...mocks.messages,
      {
        id: 's2',
        seq: 2,
        from: 'owner',
        content: '나중 질문',
        turnId: 't1',
        streaming: false,
        terminalStatus: null,
        attachments: [],
      },
    ];
    view.rerender(<Chat {...props} />);
    const texts = screen.getAllByText(/질문/).map((node) => node.textContent);
    expect(texts[0]).toContain('앞선 질문');
    expect(texts[1]).toContain('보존할 첫 질문');
    expect(texts[2]).toContain('나중 질문');
  });

  it('첫 발화의 서버 에코가 도착한 뒤에만 세션을 만든다', () => {
    mocks.send.mockReturnValue({ clientMsgId: 'client-1', turnId: 'turn-1' });
    const view = render(<Chat {...props} />);
    fireEvent.click(screen.getByText('전송'));
    expect(useChatSessionsStore.getState().sessions).toHaveLength(0);
    mocks.messages = [
      {
        id: 'server-1',
        from: 'owner',
        content: '보존할 첫 질문',
        turnId: 'turn-1',
        streaming: false,
        terminalStatus: null,
        attachments: [],
      },
    ];
    view.rerender(<Chat {...props} />);
    expect(
      useChatSessionsStore.getState().sessions.map((session) => session.id),
    ).toEqual([props.id]);
  });
});

it('근거를 부른 질문(패널)과 답변 자신(보안 등급, 이슈 #544)에 함께 건다', () => {
  mocks.messages = [
    { id: 'q', from: 'owner', content: '질문', attachments: [] },
    {
      id: 'a',
      from: null,
      content: '답변',
      attachments: [],
      citations: [{ docId: 'd', title: '규정', snippet: '', score: 1 }],
      groundingNotice: null,
    },
  ];
  render(<Chat {...props} />);
  expect(screen.getByText('질문 근거 1건')).toBeTruthy();
  expect(screen.getByText('답변 근거 1건')).toBeTruthy();

  // 질문이 아직 불러오지 않은 이전 대화에 있어도 답변에는 건다.
  cleanup();
  mocks.messages = mocks.messages.slice(1);
  render(<Chat {...props} />);
  expect(screen.getByText('답변 근거 1건')).toBeTruthy();
});

it('다시 물은 질문의 근거는 사이에 물은 질문이 아니라 제 질문에, 마지막 답변의 것만 건다(이슈 #572)', () => {
  const question = (id: string) => ({
    id,
    from: 'owner',
    content: id,
    attachments: [],
  });
  const answer = (id: string, askedMsgId: string, found: number) => ({
    id,
    from: null,
    askedMsgId,
    content: id,
    attachments: [],
    citations: Array.from({ length: found }, (_, index) => ({
      docId: `${id}-${index}`,
      title: '규정',
      snippet: '',
      score: 1,
    })),
    groundingNotice: null,
  });
  // 실패한 답변도 실패하기 전에 찾은 근거를 들고 있을 수 있다.
  const failed = { ...answer('실패', '앞 질문', 3), terminalStatus: 'failed' };
  mocks.messages = [
    question('앞 질문'),
    failed,
    question('뒤 질문'),
    answer('뒤 답변', '뒤 질문', 2),
    answer('다시 받은 답변', '앞 질문', 1),
  ];
  const { rerender } = render(<Chat {...props} />);
  expect(screen.getByText('앞 질문 근거 1건')).toBeTruthy();
  expect(screen.getByText('뒤 질문 근거 2건')).toBeTruthy();

  mocks.messages = [
    ...mocks.messages.slice(0, -1),
    answer('근거 없는 답변', '앞 질문', 0),
  ];
  rerender(<Chat {...props} />);
  expect(screen.getByText('앞 질문')).toBeTruthy();
  expect(screen.getByText('뒤 질문 근거 2건')).toBeTruthy();
});

it('부탁받은 웹 검색을 하지 않았다는 값을 그 답변에 넘긴다', () => {
  mocks.messages = [
    { id: 'q', from: 'owner', content: '질문', attachments: [] },
    {
      id: 'a',
      from: null,
      content: '답변',
      attachments: [],
      citations: [],
      groundingNotice: null,
      webNotice: 'not_searched',
    },
  ];
  render(<Chat {...props} />);
  expect(screen.getByText('답변 웹 not_searched')).toBeTruthy();
});

it('멈춘 답변에 저장된 등급이 기밀이라는 값을 그 답변에 넘긴다', () => {
  mocks.messages = [
    { id: 'q', from: 'owner', content: '질문', attachments: [] },
    {
      id: 'a',
      from: null,
      content: '쓰던 답',
      attachments: [],
      citations: [],
      groundingNotice: null,
      terminalStatus: 'cancelled',
      stoppedSecret: true,
    },
  ];
  render(<Chat {...props} />);
  expect(screen.getByText('쓰던 답 기밀')).toBeTruthy();
});

describe('이력을 못 읽었을 때의 토스트(이슈 #442)', () => {
  const failWith = async (status: number) => {
    mocks.fetchThreadMessages.mockResolvedValue({ status, messages: [] });
    render(<Chat {...props} id="thr-1" isNewDraft={false} />);
    const options = mocks.roomOptions;
    if (!options) throw new Error('useRoom이 불리지 않았다');
    const error = await options
      .fetchHistory('thr-1')
      .catch((cause: unknown) => cause);
    options.onHistoryError(error);
  };

  it('요청 한도(429)는 위쪽 배너가 알리므로 토스트를 띄우지 않는다', async () => {
    vi.mocked(toast.error).mockClear();
    await failWith(429);
    expect(toast.error).not.toHaveBeenCalled();
  });

  it('다른 오류는 그대로 토스트로 알린다', async () => {
    vi.mocked(toast.error).mockClear();
    await failWith(500);
    expect(toast.error).toHaveBeenCalledTimes(1);
  });
});

describe('AI 도구 실행 확인창(이슈 #435)', () => {
  const waiting = (mine: boolean): RoomConfirmation => ({
    confirmationId: 'confirm-1',
    msgId: 'agent-msg-1',
    kind: 'DOCUMENT_CREATE',
    target: '회의록',
    expiresInMs: 60_000,
    mine,
  });

  it('내가 부른 AI가 묻는 것이면 창을 띄우고, 답을 이 대화방으로 보낸다', () => {
    mocks.confirmation = waiting(true);
    render(<Chat {...props} id="thr-1" isNewDraft={false} />);

    expect(
      within(screen.getByRole('alertdialog')).getByText(
        '새 문서 「회의록」을(를) 만들어 방에 등록할까요?',
      ),
    ).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '만들기' }));
    expect(decideToolConfirmation).toHaveBeenCalledWith(
      'thr-1',
      'confirm-1',
      true,
    );
  });

  it('내가 부르지 않은 AI가 묻는 것이면 창을 띄우지 않는다', () => {
    mocks.confirmation = waiting(false);
    render(<Chat {...props} id="thr-1" isNewDraft={false} />);

    expect(screen.queryByRole('alertdialog')).toBeNull();
  });
});
