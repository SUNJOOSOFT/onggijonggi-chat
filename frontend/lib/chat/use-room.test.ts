// @vitest-environment jsdom

/********************************************************
 파일명 : use-room.test.ts (lib/chat)
 설 명 : 1:1 방의 bootstrap 승격(이슈 #162, §2.1) 검증. 협업방 쪽 동작은
 use-collab-room.test.ts가 래퍼를 통해 이미 덮으므로, 여기서는 방 종류로 갈리는 부분만 본다 —
 구독을 어떻게 시작하는지와, 무엇을 근거로 승격하는지다.

 승격을 "내가 보낸 발화의 에코"로 한정하는 것이 핵심이다. 서버는 bootstrap이 성공한 그
 커넥션만 자동 구독시키므로, 남의 발화 에코로 승격하면 구독되지 않은 방을 구독된 것으로 착각해
 재연결 뒤 복구 대상에서 빠진다. 에코를 놓쳤으면 이력으로 방이 있는 것을 확인하고 구독을 직접 건다(이슈 #573).
 *********************************************************/

import { notifyRateLimited, resetRateLimitForTest } from '@/lib/api/rate-limit';
import type { HistoryPaging } from '@/lib/api/config';
import type { ThreadMessageItem } from '@/lib/api/thread-history';
import type { SocketLike, WsConnectionOptions } from '@/lib/api/ws-connection';
import type { RoomListener } from '@/lib/api/ws-rooms';
import type { ChatMessageFrame, WsFrame } from '@/lib/transport/frames';
import { act, cleanup, renderHook, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { isAskPending } from './room-state';
import { HISTORY_PAGE_SIZE, useRoom } from './use-room';

const THREAD = 'thread-1';

const mocks = vi.hoisted(() => ({
  subscribeRoom: vi.fn(),
  listenRoom: vi.fn(),
  promote: vi.fn(),
  subscribe: vi.fn(),
}));

vi.mock('@/lib/api/ws-rooms', () => ({
  subscribeRoom: mocks.subscribeRoom,
  listenRoom: mocks.listenRoom,
}));

vi.mock('sonner', () => ({
  toast: { info: vi.fn(), error: vi.fn() },
}));

let capturedListeners: RoomListener[] = [];

function latestListener(): RoomListener {
  const listener = capturedListeners.at(-1);
  if (!listener) throw new Error('아직 구독하지 않았다');
  return listener;
}

function captureAnd(extra: Record<string, unknown>) {
  return (_threadId: string, listener: RoomListener) => {
    capturedListeners.push(listener);
    return { close: vi.fn(), send: vi.fn(() => true), ...extra };
  };
}

mocks.subscribeRoom.mockImplementation(captureAnd({}));
mocks.listenRoom.mockImplementation(
  captureAnd({ promote: mocks.promote, subscribe: mocks.subscribe }),
);

/** 서버가 돌려주는 발화 에코. clientMsgId가 누구 것인지가 승격 판단의 전부다. */
function echo(clientMsgId: string | null, msgId: string): WsFrame {
  return {
    type: 'chat.message',
    threadId: THREAD,
    msgId,
    clientMsgId,
    turnId: null,
    seq: 0,
    from: 'someone',
    fromDisplayName: '누군가',
    content: '안녕',
    attachments: [],
  };
}

const emptyHistory = () => Promise.resolve([]);

/** 구독이 걸렸다는 서버의 답이 왔다. */
const subscribed = () => act(async () => latestListener().onSubscribed?.());

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
  capturedListeners = [];
});

describe('useRoom — 구독 시작 방식', () => {
  it('기본값은 곧바로 room.subscribe를 건다 — 서버가 이미 아는 방이다', () => {
    renderHook(() => useRoom(THREAD, { fetchHistory: emptyHistory }));
    expect(mocks.subscribeRoom).toHaveBeenCalledTimes(1);
    expect(mocks.listenRoom).not.toHaveBeenCalled();
  });

  it('startPromoted:false면 듣기만 한다 — 아직 없는 방은 구독할 수 없다', () => {
    renderHook(() =>
      useRoom(THREAD, { fetchHistory: emptyHistory, startPromoted: false }),
    );
    expect(mocks.listenRoom).toHaveBeenCalledTimes(1);
    expect(mocks.subscribeRoom).not.toHaveBeenCalled();
  });
});

describe('useRoom — bootstrap 승격(이슈 #162, §2.1)', () => {
  it('내 발화의 에코를 받으면 승격한다', () => {
    const { result } = renderHook(() =>
      useRoom(THREAD, { fetchHistory: emptyHistory, startPromoted: false }),
    );

    let ids: { clientMsgId: string; turnId: string } | null = null;
    act(() => {
      ids = result.current.send('안녕');
    });
    expect(ids).not.toBeNull();
    expect(mocks.promote).not.toHaveBeenCalled();

    act(() => {
      latestListener().onFrame(
        echo((ids as { clientMsgId: string }).clientMsgId, 'server-msg-1'),
      );
    });
    expect(mocks.promote).toHaveBeenCalledTimes(1);
  });

  it('남의 발화 에코로는 승격하지 않는다', () => {
    renderHook(() =>
      useRoom(THREAD, { fetchHistory: emptyHistory, startPromoted: false }),
    );
    act(() => {
      latestListener().onFrame(echo('남의-clientMsgId', 'server-msg-1'));
      // clientMsgId가 없는 에코(이력 재생 등)도 근거가 되지 않는다.
      latestListener().onFrame(echo(null, 'server-msg-2'));
    });
    expect(mocks.promote).not.toHaveBeenCalled();
  });

  it('한 번 승격한 뒤에는 다시 부르지 않는다', () => {
    const { result } = renderHook(() =>
      useRoom(THREAD, { fetchHistory: emptyHistory, startPromoted: false }),
    );

    const sent: Array<{ clientMsgId: string }> = [];
    act(() => {
      const first = result.current.send('하나');
      const second = result.current.send('둘');
      if (first) sent.push(first);
      if (second) sent.push(second);
    });

    act(() => {
      latestListener().onFrame(echo(sent[0].clientMsgId, 'server-msg-1'));
      latestListener().onFrame(echo(sent[1].clientMsgId, 'server-msg-2'));
    });
    expect(mocks.promote).toHaveBeenCalledTimes(1);
  });
});

describe('useRoom — 이력 실패', () => {
  it('실패를 호출부에 넘긴다 — 방을 못 여는 실패인지는 호출부가 가른다', async () => {
    const onHistoryError = vi.fn();
    const failure = new Error('404');
    renderHook(() =>
      useRoom(THREAD, {
        fetchHistory: () => Promise.reject(failure),
        onHistoryError,
      }),
    );
    await act(async () => {
      await Promise.resolve();
    });
    expect(onHistoryError).toHaveBeenCalledWith(failure);
  });
});

describe('useRoom — 입력 중 알림', () => {
  function sentFrames() {
    const subscription = mocks.subscribeRoom.mock.results.at(-1)?.value as {
      send: ReturnType<typeof vi.fn>;
    };
    return subscription.send.mock.calls
      .map(([frame]) => frame)
      .filter((frame) => frame.type === 'chat.typing');
  }

  it('입력 중은 다시 알리는 간격에 한 번만, 멈춤은 바뀔 때 한 번만 보낸다', () => {
    vi.useFakeTimers();
    try {
      const { result } = renderHook(() =>
        useRoom(THREAD, { fetchHistory: emptyHistory }),
      );

      act(() => {
        result.current.setTyping(true);
        result.current.setTyping(true);
      });
      vi.advanceTimersByTime(3_000);
      act(() => {
        result.current.setTyping(true);
        result.current.setTyping(false);
        result.current.setTyping(false);
      });

      expect(sentFrames()).toEqual([
        { type: 'chat.typing', threadId: THREAD, active: true },
        { type: 'chat.typing', threadId: THREAD, active: true },
        { type: 'chat.typing', threadId: THREAD, active: false },
      ]);
    } finally {
      vi.useRealTimers();
    }
  });

  it('받은 알림으로 입력 중인 사람을 보이고, 갱신이 끊기면 지운다', () => {
    vi.useFakeTimers();
    try {
      const { result } = renderHook(() =>
        useRoom(THREAD, { fetchHistory: emptyHistory }),
      );

      act(() => {
        latestListener().onFrame({
          type: 'chat.typing',
          threadId: THREAD,
          subject: 'kc-2',
          displayName: '이한결',
          active: true,
        });
      });
      expect(result.current.typing.map((peer) => peer.displayName)).toEqual([
        '이한결',
      ]);

      act(() => {
        vi.advanceTimersByTime(6_000);
      });
      expect(result.current.typing).toEqual([]);
    } finally {
      vi.useRealTimers();
    }
  });
});

/** 이슈 #413 — 방을 떠났다 돌아온 화면. 이 화면은 보낸 적이 없어도 서버가 알려 준 mine으로 중지할 수 있고,
 * 다시 붙을 때 따라잡기는 흐르는 중인 답 앞에서 시작한다. */
describe('useRoom — 돌아온 화면(이슈 #413)', () => {
  const streamingAnswer = (mine: boolean | null): WsFrame => ({
    type: 'chat.answer',
    threadId: THREAD,
    msgId: 'answer-1',
    turnId: 'turn-1',
    model: 'm',
    seq: 7,
    delta: '',
    citations: [],
    restrictedResultsOmitted: false,
    status: 'streaming',
    groundingNotice: null,
    agent: null,
    offset: null,
    content: '지금까지',
    mine,
  });

  it('보낸 적 없는 턴도 서버가 내 것(mine)이라 하면 중지할 수 있고, 남의 것이면 못 한다', () => {
    const { result } = renderHook(() =>
      useRoom(THREAD, { fetchHistory: emptyHistory }),
    );
    act(() => latestListener().onFrame(streamingAnswer(false)));
    expect(result.current.cancellableTurnId).toBeNull();
    act(() => latestListener().onFrame(streamingAnswer(true)));
    expect(result.current.cancellableTurnId).toBe('turn-1');
  });

  it('다시 붙으면 흐르는 중인 답 앞에서부터 따라잡는다 — 끊긴 사이 끝난 답을 다시 가져온다', async () => {
    const fetchHistory = vi.fn((_threadId: string, _afterSeq?: number) =>
      Promise.resolve([]),
    );
    renderHook(() => useRoom(THREAD, { fetchHistory }));
    await act(async () => {
      latestListener().onOpenChange?.(true);
      await Promise.resolve();
    });
    act(() => latestListener().onFrame(streamingAnswer(true)));
    act(() => latestListener().onOpenChange?.(false));
    await act(async () => {
      latestListener().onOpenChange?.(true);
      await Promise.resolve();
    });
    expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, 6);
  });
});

describe('useRoom — 신호가 끊긴 사이의 진행 표시(이슈 #551)', () => {
  const thinking: WsFrame = {
    type: 'chat.activity',
    threadId: THREAD,
    msgId: 'a1',
    turnId: 't1',
    kind: 'THINKING',
    target: null,
    active: true,
    agent: null,
  };
  const queued: WsFrame = {
    type: 'chat.queued',
    threadId: THREAD,
    turnId: 't2',
    status: 'queued',
    agent: 'fin',
    askedMsgId: null,
  };

  function roomWithProgress() {
    const { result } = renderHook(() =>
      useRoom(THREAD, { fetchHistory: emptyHistory }),
    );
    act(() => {
      latestListener().onOpenChange?.(true);
      latestListener().onFrame(thinking);
      latestListener().onFrame(queued);
    });
    expect(result.current.state.activity?.msgId).toBe('a1');
    expect(result.current.state.waiting).toHaveLength(1);
    return result;
  }

  it('연결이 끊기면 준비 중·기다리는 중 표시를 모두 지운다', () => {
    const result = roomWithProgress();
    act(() => latestListener().onOpenChange?.(false));
    expect(result.current.state.activity).toBeNull();
    expect(result.current.state.waiting).toEqual([]);
  });

  it('소켓은 살아 있고 이 방 구독만 풀려도 지우고, 다시 구독해 받은 지금 모습으로 채운다', () => {
    const result = roomWithProgress();
    act(() =>
      latestListener().onFrame({
        type: 'error',
        threadId: THREAD,
        code: 'NOT_SUBSCRIBED',
        message: 'm',
        traceId: 't',
      }),
    );
    expect(result.current.state.activity).toBeNull();
    expect(result.current.state.waiting).toEqual([]);

    act(() => {
      latestListener().onFrame({ ...thinking, msgId: 'a2', turnId: 't2' });
    });
    expect(result.current.state.activity?.msgId).toBe('a2');
  });
});

describe('useRoom — 답변이 준비 중일 때 연결이 끊긴 화면(이슈 #555)', () => {
  const row = (id: string, seq: number, rest: Partial<ThreadMessageItem>) => ({
    id,
    seq,
    athKind: 'HUMAN' as const,
    status: 'COMPLETE' as const,
    content: id,
    authorSubject: 'sujin',
    authorDisplayName: 'sujin 님',
    createdAt: '2026-09-10T01:00:00Z',
    completedAt: '2026-09-10T01:00:00Z',
    attachments: [],
    ...rest,
  });
  const question = row('질문', 10, {});
  const answered = row('답변', 11, { athKind: 'AGENT', authorSubject: null });
  const aside = row('다른 말', 12, {});

  /** 답변을 만들기 시작했다는 알림. 번호를 싣지 않는 옛 서버면 seq가 없다. */
  const thinking = (seq?: number): WsFrame => ({
    type: 'chat.activity',
    threadId: THREAD,
    msgId: '답변',
    turnId: 't1',
    kind: 'THINKING',
    target: null,
    active: true,
    agent: null,
    ...(seq === undefined ? {} : { seq }),
  });
  const said = (id: string, seq: number): WsFrame => ({
    ...(echo(null, id) as ChatMessageFrame),
    seq,
    content: id,
  });
  const notSubscribed: WsFrame = {
    type: 'error',
    threadId: THREAD,
    code: 'NOT_SUBSCRIBED',
    message: 'm',
    traceId: 't',
  };
  const reconnect = () => {
    act(() => latestListener().onOpenChange?.(false));
    act(() => latestListener().onOpenChange?.(true));
  };

  /**
   * 이력에 질문만 있는 방에 들어와 최초 따라잡기까지 마친 화면. 다음 이력 조회는 release가 불릴 때, 서버처럼 요청한 번호보다
   * 큰 행만 답한다.
   */
  async function enter() {
    let release: (items: ThreadMessageItem[]) => void = () => undefined;
    const fetchHistory = vi
      .fn()
      .mockResolvedValueOnce([question])
      .mockResolvedValueOnce([])
      .mockImplementation(
        (_threadId: string, afterSeq: number) =>
          new Promise((resolve) => {
            release = (items) =>
              resolve(items.filter((item) => item.seq > afterSeq));
          }),
      );
    const { result } = renderHook(() => useRoom(THREAD, { fetchHistory }));
    act(() => latestListener().onOpenChange?.(true));
    await waitFor(() => expect(fetchHistory).toHaveBeenCalledTimes(2));
    return {
      result,
      fetchHistory,
      release: (items: ThreadMessageItem[]) => act(async () => release(items)),
      ids: () => result.current.state.messages.map((message) => message.id),
    };
  }

  it.each([
    ['연결이 끊기면', [thinking(11), said('다른 말', 12)], reconnect],
    [
      '다른 말이 시작 알림보다 먼저 와도',
      [said('다른 말', 12), thinking(11)],
      reconnect,
    ],
    [
      '이 방 구독만 풀려도',
      [thinking(11), said('다른 말', 12)],
      () => act(() => latestListener().onFrame(notSubscribed)),
    ],
  ])(
    '%s 답변 앞에서부터 다시 받아, 그사이 끝난 답변이 제자리에 한 번만 보인다',
    async (_name, frames, drop) => {
      const { result, fetchHistory, release, ids } = await enter();
      for (const frame of frames) act(() => latestListener().onFrame(frame));

      drop();
      expect(fetchHistory).toHaveBeenCalledTimes(3);
      expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, 10);
      // 이력을 기다리는 사이에 온 말도 이력과 겹치지 않는다.
      act(() => latestListener().onFrame(said('늦은 말', 13)));
      await release([answered, aside, row('늦은 말', 13, {})]);

      expect(ids()).toEqual(['질문', '답변', '다른 말', '늦은 말']);
      expect(result.current.state.activity).toBeNull();

      // 답변을 받았으니 다음에 끊기면 마지막으로 받은 것 뒤부터 받는다.
      reconnect();
      expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, 13);
    },
  );

  it('다시 연결됐을 때도 아직 준비 중이면, 또 끊겨도 답변 앞에서부터 받는다', async () => {
    const { fetchHistory, release, ids } = await enter();
    act(() => latestListener().onFrame(thinking(11)));
    act(() => latestListener().onFrame(said('다른 말', 12)));
    reconnect();
    // 답변 행은 시작을 알린 뒤에 저장돼, 이력에 아직 없을 수 있다.
    await release([aside]);
    reconnect();
    expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, 10);
    await release([answered, aside]);
    expect(ids()).toEqual(['질문', '답변', '다른 말']);
  });

  it.each([
    ['FAILED', 'failed'],
    ['CANCELLED', 'cancelled'],
  ] as const)(
    '끊긴 사이 답변이 %s로 끝났으면 그렇게 보인다',
    async (status, terminalStatus) => {
      const { result, release, ids } = await enter();
      act(() => latestListener().onFrame(thinking(11)));
      act(() => latestListener().onFrame(said('다른 말', 12)));
      reconnect();
      await release([{ ...answered, status, content: '' }, aside]);
      expect(ids()).toEqual(['질문', '답변', '다른 말']);
      expect(result.current.state.messages[1]).toMatchObject({
        streaming: false,
        terminalStatus,
      });
    },
  );

  it('번호를 싣지 않는 옛 서버면 예전처럼 마지막으로 받은 것 뒤부터 받는다', async () => {
    const { fetchHistory } = await enter();
    act(() => latestListener().onFrame(thinking()));
    act(() => latestListener().onFrame(said('다른 말', 12)));
    reconnect();
    expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, 12);
  });

  it('이력을 읽지 못한 방에서는 준비 중인 답변이 있어도 최근 대화를 통째로 다시 받는다', async () => {
    let fail: (error: Error) => void = () => undefined;
    const fetchHistory = vi
      .fn()
      .mockImplementationOnce(
        () =>
          new Promise((_resolve, reject) => {
            fail = reject;
          }),
      )
      .mockResolvedValue([question]);
    const { result } = renderHook(() => useRoom(THREAD, { fetchHistory }));
    act(() => latestListener().onOpenChange?.(true));
    act(() => latestListener().onFrame(thinking(11)));
    await act(async () => fail(new Error('일시 오류')));
    await waitFor(() => expect(fetchHistory).toHaveBeenCalledTimes(2));
    expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, undefined, {
      limit: HISTORY_PAGE_SIZE,
    });
    await waitFor(() => expect(result.current.state.messages).toHaveLength(1));
  });
});

describe('useRoom.ask — 이미 올린 메시지를 그대로 AI에게 묻기(이슈 #486)', () => {
  it('chat.ask 프레임을 보내고 턴 식별자를 돌려준다', () => {
    const send = vi.fn(() => true);
    mocks.subscribeRoom.mockImplementationOnce(captureAnd({ send }));
    const { result } = renderHook(() =>
      useRoom(THREAD, { fetchHistory: emptyHistory }),
    );

    let asked: { turnId: string } | null = null;
    act(() => {
      asked = result.current.ask('msg-1', 'some-model');
    });

    expect(asked).not.toBeNull();
    expect(send).toHaveBeenCalledWith(
      expect.objectContaining({
        type: 'chat.ask',
        threadId: THREAD,
        msgId: 'msg-1',
        model: 'some-model',
        turnId: (asked as unknown as { turnId: string }).turnId,
      }),
    );
  });

  it('끊겨 있어 보내지 못하면 null이다', () => {
    const send = vi.fn(() => false);
    mocks.subscribeRoom.mockImplementationOnce(captureAnd({ send }));
    const { result } = renderHook(() =>
      useRoom(THREAD, { fetchHistory: emptyHistory }),
    );

    let asked: { turnId: string } | null = { turnId: 'x' };
    act(() => {
      asked = result.current.ask('msg-1');
    });

    expect(asked).toBeNull();
    expect(result.current.state.asked.size).toBe(0);
  });

  it('보낸 메시지를 물었다고 적고, 시작하지 못하고 취소되면 푼다(이슈 #556)', () => {
    capturedListeners = [];
    mocks.subscribeRoom.mockImplementationOnce(
      captureAnd({ send: vi.fn(() => true) }),
    );
    const { result } = renderHook(() =>
      useRoom(THREAD, { fetchHistory: emptyHistory }),
    );

    let turnId = '';
    act(() => {
      turnId = result.current.ask('msg-1')?.turnId ?? '';
    });
    expect([...result.current.state.asked]).toEqual([['msg-1', turnId]]);

    act(() => {
      capturedListeners[0].onFrame({
        type: 'chat.queued',
        threadId: THREAD,
        turnId,
        status: 'cancelled',
        agent: null,
        askedMsgId: 'msg-1',
      });
    });
    expect(result.current.state.asked.size).toBe(0);
  });

  it.each(['끊겼다 다시 연결되면', '서버가 방 구독을 잃으면'])(
    '%s 이력을 다시 받을 때까지 감추고, 서버가 말하지 않은 요청은 다시 물을 수 있게 한다(이슈 #558)',
    async (how) => {
      capturedListeners = [];
      mocks.subscribeRoom.mockImplementationOnce(
        captureAnd({ send: vi.fn(() => true) }),
      );
      const fetchHistory = vi.fn().mockResolvedValue([]);
      const { result } = renderHook(() => useRoom(THREAD, { fetchHistory }));
      const listener = capturedListeners[0];
      const pending = () => {
        const { state, caughtUp } = result.current;
        return isAskPending(state, 'msg-1', caughtUp);
      };
      act(() => listener.onOpenChange?.(true));
      await waitFor(() => expect(fetchHistory).toHaveBeenCalledTimes(2));
      act(() => {
        result.current.ask('msg-1');
      });
      expect(pending()).toBe(true);

      let release: (items: ThreadMessageItem[]) => void = () => undefined;
      fetchHistory.mockImplementation(
        () =>
          new Promise((resolve) => {
            release = resolve;
          }),
      );
      if (how.startsWith('서버')) {
        act(() =>
          listener.onFrame({
            type: 'error',
            threadId: THREAD,
            code: 'NOT_SUBSCRIBED',
            message: '',
            traceId: '구독',
          }),
        );
      } else {
        act(() => listener.onOpenChange?.(false));
        expect(pending()).toBe(true);
        act(() => listener.onOpenChange?.(true));
      }
      expect(fetchHistory).toHaveBeenCalledTimes(3);
      expect(pending()).toBe(true);

      await act(async () => release([]));
      expect(pending()).toBe(false);
    },
  );
});

describe('이전 대화 이어 받기(이슈 #480)', () => {
  /** seq from..to-1의 사람 메시지 행. */
  function rows(from: number, to: number) {
    return Array.from({ length: to - from }, (_, index) => ({
      id: `m${from + index}`,
      seq: from + index,
      athKind: 'HUMAN' as const,
      status: 'COMPLETE' as const,
      content: `메시지 ${from + index}`,
      authorSubject: 'sujin',
      authorDisplayName: 'sujin 님',
      createdAt: '2026-09-10T01:00:00Z',
      completedAt: '2026-09-10T01:00:00Z',
      attachments: [],
    }));
  }

  it('입장 때 최근 한 분만 받고, loadOlder가 그 앞의 분을 이어 받아 앞에 붙인다', async () => {
    capturedListeners = [];
    const fetchHistory = vi
      .fn()
      .mockResolvedValueOnce(rows(50, 100)) // 최근 한 분 — 꽉 찼으니 더 있다
      .mockResolvedValueOnce(rows(40, 50)); // 이전 분 — 모자라니 처음에 닿았다
    const { result } = renderHook(() => useRoom(THREAD, { fetchHistory }));

    await waitFor(() => expect(result.current.state.messages).toHaveLength(50));
    expect(fetchHistory).toHaveBeenNthCalledWith(1, THREAD, undefined, {
      limit: HISTORY_PAGE_SIZE,
    });
    expect(result.current.state.hasMoreHistory).toBe(true);

    act(() => result.current.loadOlder());
    await waitFor(() => expect(result.current.state.messages).toHaveLength(60));
    expect(fetchHistory).toHaveBeenNthCalledWith(2, THREAD, undefined, {
      beforeSeq: 50,
      limit: HISTORY_PAGE_SIZE,
    });
    expect(result.current.state.messages[0].id).toBe('m40');
    expect(result.current.state.hasMoreHistory).toBe(false);
    expect(result.current.loadingOlder).toBe(false);
  });

  it('받는 중이거나 더 받을 것이 없으면 요청하지 않는다', async () => {
    capturedListeners = [];
    let release: (items: ReturnType<typeof rows>) => void = () => undefined;
    const fetchHistory = vi
      .fn()
      .mockResolvedValueOnce(rows(50, 100))
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            release = resolve;
          }),
      );
    const { result } = renderHook(() => useRoom(THREAD, { fetchHistory }));
    await waitFor(() => expect(result.current.state.messages).toHaveLength(50));

    act(() => {
      result.current.loadOlder();
      result.current.loadOlder();
    });
    expect(fetchHistory).toHaveBeenCalledTimes(2);
    expect(result.current.loadingOlder).toBe(true);

    await act(async () => release(rows(40, 50)));
    await waitFor(() => expect(result.current.loadingOlder).toBe(false));
    act(() => result.current.loadOlder());
    expect(fetchHistory).toHaveBeenCalledTimes(2);
  });

  it('이어 받기가 실패하면 알리고, 다시 부르면 다시 받는다', async () => {
    capturedListeners = [];
    const onHistoryError = vi.fn();
    const fetchHistory = vi
      .fn()
      .mockResolvedValueOnce(rows(50, 100))
      .mockRejectedValueOnce(new Error('일시 오류'))
      .mockResolvedValueOnce(rows(0, 50));
    const { result } = renderHook(() =>
      useRoom(THREAD, { fetchHistory, onHistoryError }),
    );
    await waitFor(() => expect(result.current.state.messages).toHaveLength(50));

    act(() => result.current.loadOlder());
    await waitFor(() => expect(onHistoryError).toHaveBeenCalledTimes(1));
    await waitFor(() => expect(result.current.loadingOlder).toBe(false));
    expect(result.current.state.messages).toHaveLength(50);
    expect(result.current.olderFailed).toBe(true);

    act(() => result.current.loadOlder());
    expect(result.current.olderFailed).toBe(false);
    await waitFor(() =>
      expect(result.current.state.messages).toHaveLength(100),
    );
  });
});

describe('useRoom — 보내지 못한 메시지(이슈 #557)', () => {
  function notSent(clientMsgId: string | null): WsFrame {
    return {
      type: 'error',
      threadId: THREAD,
      code: 'MESSAGE_NOT_SENT',
      message: '메시지를 보내지 못했습니다.',
      traceId: 't',
      clientMsgId,
    };
  }

  function openRoom(send = vi.fn((_frame: unknown) => true)) {
    mocks.subscribeRoom.mockImplementationOnce(captureAnd({ send }));
    const { result } = renderHook(() =>
      useRoom(THREAD, { fetchHistory: emptyHistory }),
    );
    const say = (content: string, attachmentIds?: string[]) => {
      let id = '';
      act(() => {
        id =
          result.current.send(content, undefined, undefined, attachmentIds)
            ?.clientMsgId ?? '';
      });
      return id;
    };
    const receive = (frame: WsFrame) =>
      act(() => latestListener().onFrame(frame));
    return { result, send, say, receive };
  }

  it('잃은 메시지마다 보낸 순서대로 되돌려 주고, 배너로는 알리지 않는다', () => {
    const { result, say, receive } = openRoom();
    const first = say('첫 말');
    const shown = say('보인 말');
    const second = say('', ['f1']);
    receive(notSent(first));
    receive(echo(shown, 'server-1'));
    receive(notSent(second));

    expect(result.current.unsent).toMatchObject([
      { clientMsgId: first, content: '첫 말', attachmentIds: [] },
      { clientMsgId: second, content: '', attachmentIds: ['f1'] },
    ]);
    expect(result.current.state.error).toBeNull();
  });

  it('다시 보내면 같은 내용·첨부를 보내고, 방에 보이면 목록에서 뺀다', () => {
    const { result, send, say, receive } = openRoom();
    const first = say('@AI 요약해줘', ['f1', 'f2']);
    receive(notSent(first));
    // 그 사이 방의 AI 작업이 취소됐다는 배너가 와도 되돌려 준 메시지는 그대로다.
    receive({
      type: 'error',
      threadId: THREAD,
      code: 'MESSAGE_DELIVERY_FAILED',
      message: '대기 중인 AI 요청이 취소되었습니다.',
      traceId: 't',
    });
    expect(result.current.unsent).toHaveLength(1);
    expect(result.current.state.error).not.toBeNull();

    act(() => {
      expect(result.current.resendUnsent(first)).toMatchObject({
        clientMsgId: first,
      });
      // 다시 그리기 전에 또 눌러도 한 번만 보낸다.
      expect(result.current.resendUnsent(first)).toBe('already');
    });
    expect(result.current.unsent).toMatchObject([{ sending: true }]);
    expect(send).toHaveBeenCalledTimes(2);
    expect(send.mock.lastCall?.[0]).toMatchObject({
      type: 'chat.message',
      clientMsgId: first,
      content: '@AI 요약해줘',
      attachmentIds: ['f1', 'f2'],
    });

    receive(echo(first, 'server-1'));
    expect(result.current.unsent).toEqual([]);
  });

  it('다시 보낸 것이 또 실패하면 내용을 잃지 않고 제자리로 되돌린다', () => {
    const { result, say, receive } = openRoom();
    const first = say('첫 말');
    const second = say('둘째 말');
    receive(notSent(first));
    receive(notSent(second));
    const failed = [
      { clientMsgId: first, content: '첫 말', sending: false },
      { clientMsgId: second, content: '둘째 말', sending: false },
    ];
    const failures: [string, () => void][] = [
      ['또 잃음', () => receive(notSent(first))],
      // 옛 서버는 거절한 메시지의 clientMsgId를 싣지 않아 어느 것인지 모른다(이슈 #561).
      [
        '옛 서버가 거절',
        () =>
          receive({
            type: 'error',
            threadId: THREAD,
            code: 'INTERNAL_ERROR',
            message: '메시지를 처리하지 못했습니다.',
            traceId: 't',
            clientMsgId: null,
          }),
      ],
      // 토큰을 갱신하며 연결을 갈아 끼우면 끊겼다는 알림 없이 열렸다고만 온다.
      ['연결 교체', () => act(() => latestListener().onOpenChange?.(true))],
    ];
    for (const [name, fail] of failures) {
      act(() => {
        result.current.resendUnsent(first);
      });
      expect(result.current.unsent[0].sending, name).toBe(true);
      expect(result.current.unsent[1].sending, name).toBe(false);
      fail();
      expect(result.current.unsent, name).toMatchObject(failed);
    }
  });

  it('다시 보내는 사이 남의 AI 답변이 실패해도 내 것이 실패한 것으로 읽지 않는다', () => {
    const { result, say, receive } = openRoom();
    const first = say('첫 말');
    receive(notSent(first));
    act(() => {
      result.current.resendUnsent(first);
    });
    for (const code of ['MODEL_UNAVAILABLE', 'MESSAGE_DELIVERY_FAILED']) {
      receive({
        type: 'error',
        threadId: THREAD,
        code,
        message: '',
        traceId: 't',
      });
      expect(result.current.unsent, code).toMatchObject([{ sending: true }]);
    }
  });

  it('같은 알림이 두 번 와도 한 줄만 남고, 늦게라도 방에 보이면 목록에서 뺀다', () => {
    const { result, say, receive } = openRoom();
    const first = say('첫 말');
    receive(notSent(first));
    receive(notSent(first));
    expect(result.current.unsent).toHaveLength(1);
    expect(result.current.state.error).toBeNull();

    // 두 번 다시 보내, 앞의 것은 잃고 뒤의 것은 보인 경우다.
    act(() => {
      result.current.resendUnsent(first);
    });
    receive(notSent(first));
    receive(echo(first, 'server-1'));
    expect(result.current.unsent).toEqual([]);
  });

  it('끊겨 있어 다시 보내지 못했으면 그대로 두고, 지우면 뺀다', () => {
    const send = vi.fn((_frame: unknown) => true);
    const { result, say, receive } = openRoom(send);
    const first = say('첫 말');
    receive(notSent(first));

    send.mockReturnValue(false);
    act(() => {
      expect(result.current.resendUnsent(first)).toBe('offline');
    });
    expect(result.current.unsent).toHaveLength(1);

    act(() => result.current.discardUnsent(first));
    expect(result.current.unsent).toEqual([]);
    expect(result.current.resendUnsent(first)).toBe('already');
  });

  it('이 화면이 모르는 메시지면 배너로 알린다 — 새로고침했거나 다른 탭에서 보냈다', () => {
    const { result, receive } = openRoom();
    for (const clientMsgId of [null, '다른-탭의-id']) {
      receive(notSent(clientMsgId));
      expect(result.current.unsent).toEqual([]);
      expect(result.current.state.error?.message).toBe(
        '보내지 못한 메시지가 있어요. 대화에 보이지 않으면 다시 보내 주세요.',
      );
      act(() => result.current.dismissError());
    }
  });

  /** 받아들이기 전에 거절했다는 오류(이슈 #561). */
  function refused(clientMsgId: string, code: string): WsFrame {
    return {
      type: 'error',
      threadId: THREAD,
      code,
      message: '',
      traceId: 't',
      clientMsgId,
    };
  }

  it.each(['INTERNAL_ERROR', 'RATE_LIMITED'])(
    '받아들이기 전에 거절된 메시지는 이유를 알리면서 내용도 되돌려 준다 — %s(이슈 #561)',
    (code) => {
      const { result, say, receive } = openRoom();
      const first = say('첫 말', ['f1']);
      receive(refused(first, code));

      expect(result.current.unsent).toEqual([
        {
          clientMsgId: first,
          content: '첫 말',
          attachmentIds: ['f1'],
          sending: false,
        },
      ]);
      expect(result.current.state.error).toMatchObject({
        code,
        clientMsgId: first,
      });
    },
  );

  it('첨부를 쓸 수 없어 거절되면 빼고 되돌려 준다 — 남는 글이 없으면 다시 보낼 것도 없다(이슈 #564)', () => {
    const { result, send, say, receive } = openRoom();
    const withText = say('요약해줘', ['f1']);
    const other = say('다른 말');
    const fileOnly = say('', ['f2']);
    receive(notSent(other));
    receive(notSent(fileOnly));
    act(() => {
      result.current.resendUnsent(other);
      result.current.resendUnsent(fileOnly);
    });

    receive(refused(withText, 'INVALID_ATTACHMENT'));
    receive(refused(fileOnly, 'INVALID_ATTACHMENT'));

    expect(result.current.unsent).toMatchObject([
      { clientMsgId: other, sending: true },
      { clientMsgId: withText, content: '요약해줘', attachmentIds: [] },
    ]);
    expect(result.current.state.error).toMatchObject({ clientMsgId: fileOnly });
    // 같은 메시지의 알림이 또 오거나, 다시 보낸 것을 또 잃어도 쓸 수 없는 첨부가 되살아나지 않는다.
    receive(notSent(withText));
    expect(result.current.unsent[1]).toMatchObject({ attachmentIds: [] });
    act(() => {
      result.current.resendUnsent(withText);
    });
    expect(send.mock.lastCall?.[0]).not.toHaveProperty('attachmentIds');
    receive(notSent(withText));
    expect(result.current.unsent[1]).toMatchObject({ attachmentIds: [] });
  });

  it('다시 보낸 것이 거절되면 그것만 되돌리고, 함께 다시 보낸 다른 것은 기다린다(이슈 #561)', () => {
    const { result, say, receive } = openRoom();
    const first = say('첫 말');
    const second = say('둘째 말');
    receive(notSent(first));
    receive(notSent(second));
    act(() => {
      result.current.resendUnsent(first);
      result.current.resendUnsent(second);
    });

    receive(refused(first, 'RATE_LIMITED'));

    expect(result.current.unsent).toMatchObject([
      { clientMsgId: first, sending: false },
      { clientMsgId: second, sending: true },
    ]);
  });

  it('서버가 구독을 잃어 거절해도, 내용을 되돌려 주면서 놓친 대화도 받는다(이슈 #561)', () => {
    const fetchHistory = vi.fn(emptyHistory);
    const { result } = renderHook(() => useRoom(THREAD, { fetchHistory }));
    let first = '';
    act(() => {
      first = result.current.send('첫 말')?.clientMsgId ?? '';
    });
    expect(fetchHistory).toHaveBeenCalledTimes(1);

    act(() => latestListener().onFrame(refused(first, 'NOT_SUBSCRIBED')));

    expect(result.current.unsent).toMatchObject([
      { clientMsgId: first, content: '첫 말' },
    ]);
    expect(fetchHistory).toHaveBeenCalledTimes(2);
  });
});

describe('useRoom — 다시 연결한 뒤의 이력 조회가 실패한 방(이슈 #568)', () => {
  const row = (
    id: string,
    seq: number,
    rest: Partial<ThreadMessageItem> = {},
  ) => ({
    id,
    seq,
    athKind: 'HUMAN' as const,
    status: 'COMPLETE' as const,
    content: id,
    authorSubject: 'sujin',
    authorDisplayName: 'sujin 님',
    createdAt: '2026-09-10T01:00:00Z',
    completedAt: '2026-09-10T01:00:00Z',
    attachments: [],
    ...rest,
  });
  const said = (id: string, seq: number): WsFrame => ({
    ...(echo(null, id) as ChatMessageFrame),
    seq,
    content: id,
  });
  /** 쓰는 중인 답변 조각. */
  const streaming = (id: string, seq: number): WsFrame => ({
    type: 'chat.answer',
    threadId: THREAD,
    msgId: id,
    turnId: 't1',
    model: 'gemma',
    seq,
    delta: '쓰다 만',
    citations: [],
    restrictedResultsOmitted: false,
    status: 'streaming',
    groundingNotice: null,
    agent: null,
  });
  const setOpen = (open: boolean) =>
    act(async () => latestListener().onOpenChange?.(open));
  const reconnect = async () => {
    await setOpen(false);
    await setOpen(true);
  };
  const receive = (frame: WsFrame) =>
    act(async () => latestListener().onFrame(frame));
  const wait = (ms: number) =>
    act(async () => {
      await vi.advanceTimersByTimeAsync(ms);
    });

  /** 서버에 저장된 이력. 커서를 주면 그 뒤를 모두, 안 주면 (beforeSeq 앞의) 최근 한 페이지만 답한다. */
  let stored: ThreadMessageItem[] = [];
  const serverAnswer = (afterSeq?: number, paging?: HistoryPaging) =>
    afterSeq !== undefined
      ? stored.filter((item) => item.seq > afterSeq)
      : stored
          .filter(
            (item) =>
              item.seq < (paging?.beforeSeq ?? Number.POSITIVE_INFINITY),
          )
          .slice(-(paging?.limit ?? stored.length));
  /** 참인 동안 이력 조회가 모두 실패한다. */
  let failing = false;
  const fetchHistory = vi.fn(
    async (_threadId: string, afterSeq?: number, paging?: HistoryPaging) => {
      if (failing) throw new Error('일시 오류');
      return serverAnswer(afterSeq, paging);
    },
  );
  /** 브라우저처럼, 답을 받아 이어서 조회를 보낸 뒤에 화면을 다시 그린다. */
  const beforeRender = (settle: () => void) =>
    act(async () => {
      settle();
      await vi.advanceTimersByTimeAsync(0);
    });
  /** 다음 이력 조회 하나를 붙잡아 둔다. 답은 요청한 때의 이력으로 정해진다 — readLate면 답하는 때의 이력이다. */
  function hold({ readLate = false } = {}) {
    const held = {
      answer: async () => {},
      fail: async () => {},
      resolve: () => {},
    };
    fetchHistory.mockImplementationOnce(
      (_threadId, afterSeq, paging) =>
        new Promise((resolve, reject) => {
          const items = serverAnswer(afterSeq, paging);
          held.resolve = () =>
            resolve(readLate ? serverAnswer(afterSeq, paging) : items);
          held.answer = () => beforeRender(held.resolve);
          held.fail = () => beforeRender(() => reject(new Error('일시 오류')));
        }),
    );
    return held;
  }
  /** seq from부터 to까지의 말. id는 번호 그대로다. */
  const talk = (from: number, to: number) =>
    Array.from({ length: to - from + 1 }, (_, index) =>
      row(`${from + index}`, from + index),
    );
  /** 방에 들어왔지만 첫 이력을 아직 받지 못한 화면. */
  function enterWaiting(options?: { readLate: boolean }) {
    const entry = hold(options);
    const { result } = renderHook(() => useRoom(THREAD, { fetchHistory }));
    return {
      entry,
      result,
      /** 화면에 이어서 보이는 번호 구간들. 빠진 곳이 없으면 하나다. */
      spans: () => {
        const spans: [number, number][] = [];
        for (const { seq } of result.current.state.messages) {
          const last = spans.at(-1);
          if (last !== undefined && last[1] === seq - 1) last[1] = seq;
          else spans.push([seq, seq]);
        }
        return spans;
      },
    };
  }

  /** 첫 말만 있는 방에 들어와 최초 따라잡기까지 마친 화면. 뒤의 조회 횟수는 0부터 센다. */
  async function enter() {
    stored = [row('첫 말', 10)];
    const { result, unmount } = renderHook(() =>
      useRoom(THREAD, { fetchHistory }),
    );
    await setOpen(true);
    fetchHistory.mockClear();
    return {
      result,
      unmount,
      ids: () => result.current.state.messages.map((message) => message.id),
    };
  }

  beforeEach(() => {
    vi.useFakeTimers();
    vi.spyOn(console, 'error').mockImplementation(() => undefined);
    failing = false;
  });

  afterEach(() => {
    resetRateLimitForTest();
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it('잠시 뒤 다시 조회해, 끊긴 사이의 대화를 보인다', async () => {
    const { result, ids } = await enter();
    stored.push(row('끊긴 사이', 11));
    failing = true;
    await reconnect();
    expect(result.current.caughtUp).toBe(false);

    failing = false;
    await wait(2_000);

    expect(fetchHistory).toHaveBeenCalledTimes(2);
    expect(ids()).toEqual(['첫 말', '끊긴 사이']);
    expect(result.current.caughtUp).toBe(true);
    // 받았으니 더 조회하지 않는다.
    await wait(120_000);
    expect(fetchHistory).toHaveBeenCalledTimes(2);
  });

  it('다시 조회하기 전에 새 말이 와도, 빠진 대화가 제자리에 보인다', async () => {
    const { ids } = await enter();
    stored.push(row('끊긴 사이', 11));
    failing = true;
    await reconnect();
    stored.push(row('새 말', 12));
    await receive(said('새 말', 12));

    failing = false;
    await wait(2_000);

    expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, 10);
    expect(ids()).toEqual(['첫 말', '끊긴 사이', '새 말']);
    // 메웠으니 다음에 끊기면 마지막으로 받은 것 뒤부터 받는다.
    await reconnect();
    expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, 12);
  });

  it('다시 조회하기 전에 또 끊겨도, 처음 실패한 구간부터 받는다', async () => {
    const { ids } = await enter();
    stored.push(row('끊긴 사이', 11));
    failing = true;
    await reconnect();
    stored.push(row('새 말', 12));
    await receive(said('새 말', 12));

    failing = false;
    await reconnect();

    expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, 10);
    expect(ids()).toEqual(['첫 말', '끊긴 사이', '새 말']);
    // 다시 연결되며 받았으니, 기다리던 조회는 나가지 않는다.
    await wait(120_000);
    expect(fetchHistory).toHaveBeenCalledTimes(2);
  });

  it('조회하는 중에 새 말이 오고 또 끊긴 뒤 그 조회가 실패해도, 빠진 대화를 받는다', async () => {
    const { result, ids } = await enter();
    stored.push(row('끊긴 사이', 11));
    const early = hold();
    await reconnect();
    stored.push(row('새 말', 12));
    await receive(said('새 말', 12));

    await reconnect();
    expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, 10);
    expect(ids()).toEqual(['첫 말', '끊긴 사이', '새 말']);

    // 뒤에 보낸 조회가 이미 받았으니, 앞 조회가 늦게 실패해도 다시 받지 않는다.
    await early.fail();
    await wait(120_000);
    expect(fetchHistory).toHaveBeenCalledTimes(2);
    expect(result.current.caughtUp).toBe(true);
  });

  it('앞 조회가 늦게 성공해도, 뒤에 보낸 조회가 실패했으면 그 구간을 다시 받는다', async () => {
    const { result, ids } = await enter();
    const early = hold();
    await reconnect();
    await setOpen(false);
    // 앞 조회의 응답에는 없는 말이다.
    stored.push(row('끊긴 사이', 11), row('새 말', 12));
    const late = hold();
    await setOpen(true);
    await receive(said('새 말', 12));

    await early.answer();
    expect(result.current.caughtUp).toBe(false);
    await late.fail();
    await wait(2_000);

    expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, 10);
    expect(ids()).toEqual(['첫 말', '끊긴 사이', '새 말']);
    expect(result.current.caughtUp).toBe(true);
  });

  it('실패한 뒤 더 앞 번호의 답변이 준비 중이라고 알려 오면, 그 답변 앞에서부터 받는다', async () => {
    const { ids } = await enter();
    await receive(said('다른 말', 12));
    failing = true;
    await reconnect();
    expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, 12);
    await receive({
      type: 'chat.activity',
      threadId: THREAD,
      msgId: '답변',
      turnId: 't1',
      kind: 'THINKING',
      target: null,
      active: true,
      agent: null,
      seq: 11,
    });
    stored.push(
      row('답변', 11, { athKind: 'AGENT', authorSubject: null }),
      row('다른 말', 12),
    );

    failing = false;
    await wait(2_000);

    expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, 10);
    expect(ids()).toEqual(['첫 말', '답변', '다른 말']);
  });

  it('계속 실패하면 간격을 늘려 세 번까지만 다시 조회하고, 다음에 연결되면 그 구간부터 받는다', async () => {
    const { ids } = await enter();
    stored.push(row('끊긴 사이', 11));
    failing = true;
    await reconnect();

    await wait(1_999);
    expect(fetchHistory).toHaveBeenCalledTimes(1);
    await wait(1);
    expect(fetchHistory).toHaveBeenCalledTimes(2);
    await wait(10_000);
    expect(fetchHistory).toHaveBeenCalledTimes(3);
    await wait(30_000);
    expect(fetchHistory).toHaveBeenCalledTimes(4);
    await wait(600_000);
    expect(fetchHistory).toHaveBeenCalledTimes(4);

    await receive(said('새 말', 12));
    stored.push(row('새 말', 12));
    failing = false;
    await reconnect();
    expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, 10);
    expect(ids()).toEqual(['첫 말', '끊긴 사이', '새 말']);
  });

  it('끊겨 있는 동안에는 다시 조회하지 않는다 — 다시 연결되면 바로 받는다', async () => {
    const { ids } = await enter();
    stored.push(row('끊긴 사이', 11));
    failing = true;
    await reconnect();
    await setOpen(false);
    await wait(120_000);
    expect(fetchHistory).toHaveBeenCalledTimes(1);

    failing = false;
    await setOpen(true);
    expect(ids()).toEqual(['첫 말', '끊긴 사이']);
  });

  it('방을 떠나면 다시 조회하지 않는다', async () => {
    const { unmount } = await enter();
    failing = true;
    await reconnect();
    unmount();
    await wait(120_000);
    expect(fetchHistory).toHaveBeenCalledTimes(1);
  });

  it('요청 한도에 걸려 실패했으면, 시간을 재지 않고 한도가 풀릴 때 한 번 받는다', async () => {
    const { result, ids } = await enter();
    stored.push(row('끊긴 사이', 11));
    failing = true;
    act(() => notifyRateLimited('30', 'read'));
    await reconnect();
    await wait(30_000);
    expect(fetchHistory).toHaveBeenCalledTimes(1);

    failing = false;
    await wait(500);
    expect(ids()).toEqual(['첫 말', '끊긴 사이']);
    expect(result.current.caughtUp).toBe(true);
    await wait(120_000);
    expect(fetchHistory).toHaveBeenCalledTimes(2);
  });

  it('다시 조회하기를 기다리는 사이 다른 요청의 한도가 풀리면 그때 받고, 또 조회하지 않는다', async () => {
    const { ids } = await enter();
    stored.push(row('끊긴 사이', 11));
    failing = true;
    await reconnect();
    failing = false;
    act(() => notifyRateLimited('0', 'write'));
    await wait(500);
    expect(ids()).toEqual(['첫 말', '끊긴 사이']);
    await wait(120_000);
    expect(fetchHistory).toHaveBeenCalledTimes(2);
  });

  it('조회하는 중에 다른 요청의 한도가 풀려도 겹쳐 조회하지 않는다', async () => {
    await enter();
    failing = true;
    await reconnect();
    // 다시 조회했고, 아직 답이 오지 않았다.
    hold();
    await wait(2_000);
    expect(fetchHistory).toHaveBeenCalledTimes(2);
    act(() => notifyRateLimited('0', 'read'));
    await wait(1_000);
    expect(fetchHistory).toHaveBeenCalledTimes(2);
  });

  it('방에 들어올 때부터 이력을 못 읽었으면, 사이에 새 말이 와도 최근 대화를 통째로 다시 받는다', async () => {
    stored = [row('첫 말', 10), row('둘째 말', 11)];
    failing = true;
    const { result } = renderHook(() => useRoom(THREAD, { fetchHistory }));
    await setOpen(true);
    expect(result.current.historyFailed).toBe(true);
    stored.push(row('새 말', 12));
    await receive(said('새 말', 12));

    failing = false;
    await wait(2_000);

    expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, undefined, {
      limit: HISTORY_PAGE_SIZE,
    });
    expect(result.current.state.messages.map(({ id }) => id)).toEqual([
      '첫 말',
      '둘째 말',
      '새 말',
    ]);
    expect(result.current.historyFailed).toBe(false);
  });

  it('첫 이력을 받는 중에 끊겼다 연결되면, 첫 이력의 끝부터 받아 그사이 온 대화가 빠지지 않는다', async () => {
    stored = talk(1, 100);
    const { entry, result, spans } = enterWaiting();
    await setOpen(true);
    await setOpen(false);
    stored.push(...talk(101, 180));
    const recent = hold();
    await setOpen(true);

    await entry.answer();
    // 앞서 보낸 "최근 한 페이지"의 답은 첫 이력과 이어지지 않으므로 쓰지 않는다.
    await recent.answer();

    expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, 100);
    expect(spans()).toEqual([[51, 180]]);
    expect(result.current.caughtUp).toBe(true);
  });

  it('첫 이력을 받는 중에 끊긴 뒤 조회가 이어서 실패해도, 첫 이력의 끝부터 다시 받는다', async () => {
    stored = talk(1, 100);
    const { entry, spans } = enterWaiting();
    await setOpen(true);
    failing = true;
    await reconnect();
    await entry.answer();
    await setOpen(false);
    stored.push(...talk(101, 180));

    failing = false;
    await setOpen(true);
    expect(spans()).toEqual([[51, 180]]);
  });

  it('다시 연결돼 최근 대화를 받은 뒤 첫 이력이 늦게 오면 쓰지 않는다 — 쓰면 그 사이를 다시 받을 때까지 중간이 비어 보인다', async () => {
    stored = talk(1, 100);
    const { entry, result, spans } = enterWaiting();
    await setOpen(true);
    await setOpen(false);
    stored.push(...talk(101, 180));
    await setOpen(true);

    await entry.answer();
    expect(spans()).toEqual([[131, 180]]);
    // 그 앞은 위로 스크롤해 빠짐없이 이어 받는다.
    await act(async () => result.current.loadOlder());
    expect(spans()).toEqual([[81, 180]]);
  });

  it('최근 대화를 받자마자 첫 이력이 와도, 이어지는 조회는 받은 것 뒤부터다', async () => {
    stored = talk(1, 60);
    const { entry, spans } = enterWaiting();
    await setOpen(true);
    await setOpen(false);
    const recent = hold();
    await setOpen(true);

    await beforeRender(() => {
      recent.resolve();
      entry.resolve();
    });

    expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, 60);
    expect(spans()).toEqual([[11, 60]]);
  });

  it('다시 연결돼 최근 대화를 받았으면, 첫 이력이 늦게 실패해도 실패로 알리지 않고 받은 것 뒤부터 받는다', async () => {
    stored = talk(1, 3);
    const { entry, result, spans } = enterWaiting();
    await setOpen(true);
    await reconnect();
    await setOpen(false);
    stored.push(...talk(4, 80));
    failing = true;
    await setOpen(true);
    await entry.fail();
    expect(result.current.historyFailed).toBe(false);

    failing = false;
    await wait(10_000);
    expect(spans()).toEqual([[1, 80]]);
  });

  it('최근 대화를 겹쳐 조회했으면 뒤의 것만 쓴다 — 앞의 것과는 이어지지 않는다', async () => {
    stored = talk(1, 30);
    const { entry, spans } = enterWaiting();
    await entry.fail();
    const early = hold();
    await setOpen(true);
    await setOpen(false);
    stored.push(...talk(31, 130));
    const late = hold();
    await setOpen(true);

    await early.answer();
    await late.answer();
    expect(spans()).toEqual([[81, 130]]);
  });

  it('첫 이력보다 실시간 말이 먼저 와도, 그 사이의 말이 빠지지 않는다', async () => {
    stored = talk(1, 9);
    const { entry, spans } = enterWaiting();
    await setOpen(true);
    stored.push(...talk(10, 11));
    await receive(said('11', 11));

    await entry.answer();
    expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, 9);
    expect(spans()).toEqual([[1, 11]]);
  });

  it('첫 이력을 못 읽은 방에서 최근 대화가 화면의 말에 닿지 않으면, 그 사이도 마저 받아 끝난 답변을 끝난 것으로 보인다', async () => {
    stored = talk(1, 10);
    const { entry, result, spans } = enterWaiting();
    await entry.fail();
    failing = true;
    await setOpen(true);
    await receive(said('11', 11));
    await receive(streaming('12', 12));
    await setOpen(false);
    stored.push(
      row('11', 11),
      row('12', 12, { athKind: 'AGENT', authorSubject: null }),
      ...talk(13, 80),
    );

    failing = false;
    await setOpen(true);

    expect(spans()).toEqual([[11, 80]]);
    expect(
      result.current.state.messages.some(
        (entry) => 'streaming' in entry && entry.streaming,
      ),
    ).toBe(false);
    expect(result.current.caughtUp).toBe(true);
    // 그 앞의 대화는 위로 스크롤해 받는다.
    await act(async () => result.current.loadOlder());
    expect(spans()).toEqual([[1, 80]]);
  });

  it('첫 이력을 못 읽은 방에서 끊기기 전과 뒤에 말이 왔으면, 최근 대화가 끊기기 전의 말에 닿을 때까지 받는다', async () => {
    stored = talk(1, 10);
    const { entry, result, spans } = enterWaiting();
    await entry.fail();
    failing = true;
    await setOpen(true);
    stored.push(...talk(11, 80));
    await receive(said('11', 11));
    await reconnect();
    stored.push(...talk(81, 81));
    await receive(said('81', 81));
    expect(spans()).toEqual([
      [11, 11],
      [81, 81],
    ]);

    failing = false;
    await wait(2_000);
    expect(spans()).toEqual([[11, 81]]);
    expect(result.current.caughtUp).toBe(true);
  });

  it('첫 이력이 빈 방에서 이력보다 실시간 말이 먼저 와도, 그 앞에 빠진 말부터 받는다', async () => {
    stored = [];
    const { entry, spans } = enterWaiting();
    await setOpen(true);
    stored.push(...talk(0, 3));
    await receive(said('3', 3));

    await entry.answer();
    expect(spans()).toEqual([[0, 3]]);
  });

  it('첫 이력을 서버가 늦게 읽어 끊기기 전에 온 말에 닿지 않으면, 그 말 뒤부터 받는다', async () => {
    stored = talk(1, 11);
    const { entry, spans } = enterWaiting({ readLate: true });
    await setOpen(true);
    await receive(said('11', 11));
    await setOpen(false);
    stored.push(...talk(12, 80));
    hold();
    await setOpen(true);
    stored.push(...talk(81, 81));
    await receive(said('81', 81));

    await entry.answer();
    expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, 11);
    expect(spans()).toEqual([[11, 81]]);
  });

  it('최근 대화를 받는 중에 새 말이 오고 끊겨, 받은 것이 그 말에 닿지 않아도 그 사이를 받는다', async () => {
    stored = talk(1, 10);
    const { entry, spans } = enterWaiting();
    await entry.fail();
    const recent = hold({ readLate: true });
    await setOpen(true);
    stored.push(...talk(11, 11));
    await receive(said('11', 11));
    await setOpen(false);
    stored.push(...talk(12, 80));

    await recent.answer();
    await setOpen(true);
    expect(spans()).toEqual([[11, 80]]);
  });

  it('첫 이력과 최근 대화가 한꺼번에 와도, 그 사이의 말이 빠지지 않는다', async () => {
    stored = talk(1, 100);
    const { entry, spans } = enterWaiting();
    await setOpen(true);
    await setOpen(false);
    stored.push(...talk(101, 180));
    const recent = hold();
    await setOpen(true);

    await beforeRender(() => {
      entry.resolve();
      recent.resolve();
    });
    expect(spans()).toEqual([[51, 180]]);
  });

  it('최근 대화보다 앞에서 쓰던 답변이 끊긴 사이 실패로 끝났으면, 받자마자 다시 연결돼도 끝난 것으로 보인다', async () => {
    const answer = { athKind: 'AGENT' as const, authorSubject: null };
    stored = [
      ...talk(1, 9),
      row('10', 10, { ...answer, status: 'PENDING', content: '' }),
      ...talk(11, 70),
    ];
    const { entry, result, spans } = enterWaiting();
    await entry.fail();
    const recent = hold();
    await setOpen(true);
    await receive(streaming('10', 10));
    stored[9] = row('10', 10, { ...answer, status: 'FAILED' });
    await setOpen(false);

    await beforeRender(() => {
      recent.resolve();
      // 답을 받은 뒤, 화면이 다시 그려지기 전에 연결된다.
      setTimeout(() => latestListener().onOpenChange?.(true), 0);
    });
    expect(spans()).toEqual([[10, 70]]);
    expect(result.current.state.messages[0]).toMatchObject({
      streaming: false,
      terminalStatus: 'failed',
    });
  });

  it('빈 방에서 조회가 실패한 뒤 새 말이 와도, 그 앞에 빠진 말부터 받는다', async () => {
    stored = [];
    const { entry, spans } = enterWaiting();
    await setOpen(true);
    await entry.answer();
    failing = true;
    await setOpen(false);
    stored.push(...talk(0, 3));
    await setOpen(true);
    await receive(said('3', 3));

    failing = false;
    await wait(2_000);
    expect(spans()).toEqual([[0, 3]]);
  });

  it('첫 이력을 받는 중에 끊긴 사이 답변이 끝났으면, 그 답변이 첫 이력보다 앞에 있어도 끝난 것으로 보인다', async () => {
    const answer = { athKind: 'AGENT' as const, authorSubject: null };
    stored = [
      row('1', 1, { ...answer, status: 'PENDING', content: '' }),
      ...talk(2, 60),
    ];
    const { entry, result, spans } = enterWaiting();
    await setOpen(true);
    await receive(streaming('1', 1));
    await setOpen(false);
    stored[0] = row('1', 1, answer);
    const recent = hold();
    await setOpen(true);

    await entry.answer();
    await recent.answer();

    expect(spans()).toEqual([[1, 60]]);
    expect(result.current.state.messages[0]).toMatchObject({
      streaming: false,
      content: '1',
    });
    expect(result.current.caughtUp).toBe(true);
  });

  it('끊기기 전에 누른 "AI에게 묻기"는, 다시 조회해 시작하지 않은 것이 확인되면 다시 누를 수 있다', async () => {
    const { result } = await enter();
    act(() => {
      result.current.ask('첫 말');
    });
    const pending = () =>
      isAskPending(result.current.state, '첫 말', result.current.caughtUp);
    failing = true;
    await reconnect();
    expect(pending()).toBe(true);

    failing = false;
    await wait(2_000);
    expect(pending()).toBe(false);
  });

  describe('이력을 읽은 뒤 이 방 구독이 걸리기 전에 나간 대화', () => {
    const notSubscribed: WsFrame = {
      type: 'error',
      threadId: THREAD,
      code: 'NOT_SUBSCRIBED',
      message: 'm',
      traceId: 't',
    };

    /** 첫 말만 있는 방에 실제 허브(ws-rooms.ts)로 붙은 화면. 구독의 답을 서버가 보내는 프레임 그대로 받는다. */
    async function enterThroughHub(answer: WsFrame) {
      const { createRoomHub } =
        await vi.importActual<typeof import('@/lib/api/ws-rooms')>(
          '@/lib/api/ws-rooms',
        );
      let connection: WsConnectionOptions | undefined;
      const hub = createRoomHub((options) => {
        connection = options;
        return { send: () => true, close: () => undefined };
      });
      mocks.subscribeRoom.mockImplementationOnce(hub.subscribeRoom);
      stored = [row('첫 말', 10)];
      const { result } = renderHook(() => useRoom(THREAD, { fetchHistory }));
      const open = (value: boolean) =>
        act(async () => connection?.onOpenChange?.(value));
      const frame = (value: WsFrame) =>
        act(async () => connection?.onMessage(JSON.stringify(value)));
      return { result, open, frame, answerSubscribe: () => frame(answer) };
    }

    const answers: [string, WsFrame][] = [
      [
        '협업방',
        { type: 'presence.snapshot', threadId: THREAD, participants: [] },
      ],
      ['1:1', { type: 'room.subscribed', threadId: THREAD }],
    ];
    const situations = ['처음 연결', '다시 연결', '구독이 풀림'] as const;
    it.each(
      answers.flatMap(([kind, answer]) =>
        situations.map((situation) => ({ kind, answer, situation })),
      ),
    )(
      '$kind, $situation: 구독이 걸렸다는 답을 받으면 마저 받아, 뒤에 온 말과 함께 한 번씩 순서대로 보인다',
      async ({ answer, situation }) => {
        const { result, open, frame, answerSubscribe } =
          await enterThroughHub(answer);
        await open(true);
        if (situation !== '처음 연결') await answerSubscribe();
        if (situation === '다시 연결') {
          await open(false);
          await open(true);
        }
        if (situation === '구독이 풀림') await frame(notSubscribed);

        // 여기까지 이력을 읽었지만 아직 구독 전이라, 이 말은 실시간으로 오지 않는다.
        stored.push(row('빠진 말', 11));
        const reading = hold();
        await answerSubscribe();
        stored.push(row('뒤의 말', 12));
        await frame(said('뒤의 말', 12));
        await reading.answer();

        expect(result.current.state.messages.map(({ id }) => id)).toEqual([
          '첫 말',
          '빠진 말',
          '뒤의 말',
        ]);
        expect(result.current.caughtUp).toBe(true);
      },
    );

    it('빠진 것이 없으면 화면은 그대로다', async () => {
      const { result } = await enter();
      const before = result.current.state.messages;
      const reading = hold();
      await subscribed();
      expect(result.current.caughtUp).toBe(true);
      await reading.answer();

      expect(fetchHistory).toHaveBeenCalledTimes(1);
      expect(result.current.state.messages).toBe(before);
      expect(result.current.caughtUp).toBe(true);
    });

    describe('소켓만 가짜인 실제 연결로 붙은 화면', () => {
      const OTHER = 'other-room';
      const joined = (threadId: string) => ({
        type: 'presence.snapshot',
        threadId,
        participants: [],
      });

      /** 심장박동에만 스스로 답하는 소켓. 나머지 프레임은 시험이 보낸다. */
      class FakeSocket implements SocketLike {
        readonly sent: string[] = [];
        closed = false;
        private readonly listeners: [
          string,
          (event: { data?: unknown; code?: number }) => void,
        ][] = [];
        addEventListener(
          type: string,
          listener: (event: { data?: unknown; code?: number }) => void,
        ) {
          this.listeners.push([type, listener]);
        }
        emit(type: string, event: { data?: unknown; code?: number } = {}) {
          for (const [name, listener] of this.listeners) {
            if (name === type) listener(event);
          }
        }
        send(data: string) {
          this.sent.push(data);
          if (data.includes('"ping"')) {
            this.emit('message', { data: '{"type":"pong"}' });
          }
        }
        close() {
          this.closed = true;
          this.emit('close', { code: 1000 });
        }
        open = () => act(async () => this.emit('open'));
        receive = (frame: object) =>
          act(async () =>
            this.emit('message', { data: JSON.stringify(frame) }),
          );
        /** 이 방을 구독해 달라고 보낸 횟수. */
        asked = (threadId: string) =>
          this.sent.filter(
            (data) =>
              data === JSON.stringify({ type: 'room.subscribe', threadId }),
          ).length;
      }

      /** 다른 방 하나를 열어 연결된 화면. */
      async function connect() {
        const { createRoomHub } =
          await vi.importActual<typeof import('@/lib/api/ws-rooms')>(
            '@/lib/api/ws-rooms',
          );
        const { openWsConnection } = await vi.importActual<
          typeof import('@/lib/api/ws-connection')
        >('@/lib/api/ws-connection');
        const sockets: FakeSocket[] = [];
        /** 5분 뒤 만료되는 토큰. 만료가 가까워지면 연결이 스스로 새 토큰으로 갈아 끼운다. */
        const session = async () => {
          const iat = Math.floor(Date.now() / 1000);
          return {
            accessToken: `h.${btoa(JSON.stringify({ iat, exp: iat + 300 }))}.s`,
          } as never;
        };
        const hub = createRoomHub((options) =>
          openWsConnection(options, {
            createSocket: () => {
              const socket = new FakeSocket();
              sockets.push(socket);
              return socket;
            },
            getSession: session,
            forceRefreshSession: session,
            signIn: vi.fn() as never,
            sleep: (ms) => new Promise((resolve) => setTimeout(resolve, ms)),
          }),
        );
        async function openRoom(
          threadId: string,
          options: Parameters<typeof useRoom>[1],
        ) {
          mocks.subscribeRoom.mockImplementationOnce(hub.subscribeRoom);
          const room = renderHook(() => useRoom(threadId, options));
          await wait(0);
          return room;
        }
        /** 아직 서버에 없는 새 1:1. */
        async function openDraft() {
          mocks.listenRoom.mockImplementationOnce(hub.listenRoom);
          const room = renderHook(() =>
            useRoom(THREAD, { fetchHistory, startPromoted: false }),
          );
          await wait(0);
          return room;
        }

        vi.spyOn(console, 'info').mockImplementation(() => undefined);
        await openRoom(OTHER, { fetchHistory: emptyHistory });
        await sockets[0].open();
        await sockets[0].receive(joined(OTHER));
        /** 토큰을 갱신할 때가 되어 새 소켓이 열렸다. 옛 소켓도 아직 듣고 있다. */
        const startSwap = async () => {
          await wait(271_000);
          expect(sockets).toHaveLength(2);
          await sockets[1].open();
        };
        return { sockets, openRoom, openDraft, startSwap };
      }
      const texts = (room: {
        result: { current: ReturnType<typeof useRoom> };
      }) =>
        room.result.current.state.messages.map((message) =>
          'content' in message ? message.content : null,
        );

      it('연결을 갈아 끼우는 사이 연 방은 옛 연결이 닫히며 다시 구독한다. 그 구독이 걸리기 전에 나간 말도 보인다', async () => {
        const { sockets, openRoom, startSwap } = await connect();
        stored = [row('첫 말', 10)];
        await startSwap();
        const room = await openRoom(THREAD, { fetchHistory });
        await sockets[0].receive(joined(THREAD));

        await sockets[1].receive(joined(OTHER));
        await wait(0);
        expect(sockets[0].closed).toBe(true);
        expect(sockets[1].asked(THREAD)).toBe(1);
        stored.push(row('빠진 말', 11));
        await sockets[1].receive(joined(THREAD));
        stored.push(row('뒤의 말', 12));
        await sockets[1].receive(said('뒤의 말', 12));

        expect(texts(room)).toEqual(['첫 말', '빠진 말', '뒤의 말']);
        expect(room.result.current.caughtUp).toBe(true);
      });

      it('연결을 갈아 끼우는 사이 새 1:1에서 처음 물은 답이, 다시 구독하기 전에 끝나도 다 보인다', async () => {
        const { sockets, openDraft, startSwap } = await connect();
        stored = [];
        await startSwap();
        const room = await openDraft();
        let clientMsgId: string | null = null;
        act(() => {
          clientMsgId = room.result.current.send('질문')?.clientMsgId ?? null;
        });
        const answer = row('답변', 2, {
          athKind: 'AGENT',
          authorSubject: null,
          status: 'PENDING',
          content: '',
        });
        stored = [row('질문', 1, { clientMsgId }), answer];
        await sockets[0].receive({ type: 'room.subscribed', threadId: THREAD });
        await sockets[0].receive({ ...said('질문', 1), clientMsgId });
        await sockets[0].receive(streaming('답변', 2));
        expect(texts(room)).toEqual(['질문', '쓰다 만']);

        await sockets[1].receive(joined(OTHER));
        await wait(0);
        expect(sockets[0].closed).toBe(true);
        expect(sockets[1].asked(THREAD)).toBe(1);
        stored = [stored[0], { ...answer, status: 'COMPLETE', content: '답' }];
        await sockets[1].receive({ type: 'room.subscribed', threadId: THREAD });

        expect(texts(room)).toEqual(['질문', '답']);
        expect(room.result.current.state.messages.at(-1)).toMatchObject({
          streaming: false,
        });
      });

      it('옛 연결로 오던 말이 그 연결이 닫히며 버려져도 보인다', async () => {
        const { sockets, openRoom, startSwap } = await connect();
        stored = [row('첫 말', 10)];
        const room = await openRoom(THREAD, { fetchHistory });
        await sockets[0].receive(joined(THREAD));
        await startSwap();
        // 서버는 옛 연결로 보냈지만, 새 연결의 답이 먼저 닿아 옛 연결이 닫혔다.
        stored.push(row('빠진 말', 11));
        await sockets[1].receive(joined(OTHER));
        await sockets[1].receive(joined(THREAD));
        await wait(0);
        expect(sockets[0].closed).toBe(true);
        stored.push(row('뒤의 말', 12));
        await sockets[1].receive(said('뒤의 말', 12));

        expect(texts(room)).toEqual(['첫 말', '빠진 말', '뒤의 말']);
      });

      it('구독의 답이 오기 전에 나갔다 다시 들어오면, 앞 구독의 답이 아니라 지금 구독의 답이 온 뒤까지 받는다', async () => {
        const { sockets, openRoom } = await connect();
        stored = [row('첫 말', 10)];
        (await openRoom(THREAD, { fetchHistory })).unmount();
        const room = await openRoom(THREAD, { fetchHistory });
        expect(sockets[0].asked(THREAD)).toBe(2);
        await sockets[0].receive(joined(THREAD));
        stored.push(row('빠진 말', 11));
        await sockets[0].receive(joined(THREAD));
        stored.push(row('뒤의 말', 12));
        await sockets[0].receive(said('뒤의 말', 12));

        expect(texts(room)).toEqual(['첫 말', '빠진 말', '뒤의 말']);
      });
    });

    it('첫 이력을 받기 전에 구독이 걸렸으면 더 받지 않는다 — 이어지는 최초 따라잡기가 구독 뒤에 읽는다', async () => {
      stored = talk(10, 10);
      const { entry, spans } = enterWaiting();
      fetchHistory.mockClear();
      await setOpen(true);
      stored.push(...talk(11, 11));
      await subscribed();
      expect(fetchHistory).not.toHaveBeenCalled();
      stored.push(...talk(12, 12));
      await receive(said('12', 12));
      await entry.answer();

      expect(fetchHistory).toHaveBeenCalledTimes(1);
      expect(spans()).toEqual([[10, 12]]);
    });

    it('첫 이력이 늦는 사이 다시 연결해 따라잡았으면 바로 마저 받는다 — 첫 이력을 기다리면 뒤에 온 말이 커서를 빈 곳 너머로 옮긴다', async () => {
      stored = talk(10, 10);
      const { entry, spans } = enterWaiting();
      await setOpen(true);
      await subscribed();
      await reconnect();
      stored.push(...talk(11, 11));
      await subscribed();
      stored.push(...talk(12, 12));
      await receive(said('12', 12));
      await entry.answer();

      expect(spans()).toEqual([[10, 12]]);
    });
  });
});

describe('useRoom — 보낸 직후 연결이 끊긴 메시지(이슈 #564)', () => {
  const row = (
    id: string,
    seq: number,
    clientMsgId: string | null | undefined = null,
  ): ThreadMessageItem => ({
    id,
    seq,
    athKind: 'HUMAN',
    status: 'COMPLETE',
    content: id,
    authorSubject: 'me',
    authorDisplayName: '나',
    clientMsgId,
    createdAt: '2026-09-10T01:00:00Z',
    completedAt: '2026-09-10T01:00:00Z',
    attachments: [],
  });
  /** 이력에 id를 싣지 않는 옛 서버가 주는 행. */
  const withoutId = ({
    clientMsgId: _omitted,
    ...item
  }: ThreadMessageItem): ThreadMessageItem => item;
  /** 서버에 저장된 이력. 커서를 주면 그 뒤를 모두, 안 주면 (beforeSeq 앞의) 최근 한 페이지만 답한다. */
  let stored: ThreadMessageItem[] = [];
  let failing = false;
  const read = (afterSeq?: number, paging?: HistoryPaging) =>
    afterSeq !== undefined
      ? stored.filter((item) => item.seq > afterSeq)
      : stored
          .filter(
            (item) =>
              item.seq < (paging?.beforeSeq ?? Number.POSITIVE_INFINITY),
          )
          .slice(-(paging?.limit ?? stored.length));
  const fetchHistory = vi.fn(
    async (_threadId: string, afterSeq?: number, paging?: HistoryPaging) => {
      if (failing) throw new Error('일시 오류');
      return read(afterSeq, paging);
    },
  );
  /** 다음 이력 조회 하나를 붙잡아 둔다. 돌려준 함수를 부르면 그때의 이력으로 답한다. */
  function hold() {
    let answer = () => {};
    fetchHistory.mockImplementationOnce(
      (_threadId, afterSeq, paging) =>
        new Promise((resolve) => {
          answer = () => resolve(read(afterSeq, paging));
        }),
    );
    return () => act(async () => answer());
  }
  const setOpen = (open: boolean) =>
    act(async () => latestListener().onOpenChange?.(open));
  const reconnect = async () => {
    await setOpen(false);
    await setOpen(true);
  };
  const receive = (frame: WsFrame) =>
    act(async () => latestListener().onFrame(frame));

  /** 이력을 다 받은 방. draft면 서버가 아직 모르는 새 1:1이다. */
  async function enter({ draft = false } = {}) {
    const send = vi.fn((_frame: unknown) => true);
    (draft ? mocks.listenRoom : mocks.subscribeRoom).mockImplementationOnce(
      captureAnd(
        draft
          ? { send, promote: mocks.promote, subscribe: mocks.subscribe }
          : { send },
      ),
    );
    const { result, rerender, unmount } = renderHook(
      ({ threadId }) =>
        useRoom(threadId, { fetchHistory, startPromoted: !draft }),
      { initialProps: { threadId: THREAD } },
    );
    await setOpen(true);
    const say = (
      content: string,
      model?: string,
      reuse?: string,
      attachmentIds?: string[],
    ) => {
      let id = '';
      act(() => {
        id =
          result.current.send(content, model, reuse, attachmentIds)
            ?.clientMsgId ?? '';
      });
      return id;
    };
    return {
      result,
      rerender,
      unmount,
      send,
      say,
      /** 못 보낸 것으로 보이는 글. */
      unsentTexts: () =>
        result.current.unsent
          .filter((entry) => !entry.shown)
          .map((entry) => entry.content),
    };
  }

  beforeEach(() => {
    vi.spyOn(console, 'error').mockImplementation(() => undefined);
    stored = [row('첫 말', 1)];
    failing = false;
    fetchHistory.mockClear();
  });
  afterEach(() => {
    vi.useRealTimers();
    vi.mocked(console.error).mockRestore();
  });

  it('다시 연결해 받은 이력에 없으면 되돌려 주고, 같은 id로 다시 보내 방에 보이면 뺀다', async () => {
    const { result, send, say, unsentTexts } = await enter();
    const lost = say('@AI 요약해줘', 'gemma', undefined, ['f1']);
    const answer = hold();
    await reconnect();
    // 이력을 받기 전에는 닿았는지 모른다.
    expect(unsentTexts()).toEqual([]);

    await answer();
    expect(result.current.unsent).toEqual([
      {
        clientMsgId: lost,
        content: '@AI 요약해줘',
        model: 'gemma',
        attachmentIds: ['f1'],
        sending: false,
      },
    ]);
    act(() => {
      result.current.resendUnsent(lost);
    });
    expect(send.mock.lastCall?.[0]).toMatchObject({
      type: 'chat.message',
      clientMsgId: lost,
      content: '@AI 요약해줘',
      model: 'gemma',
      attachmentIds: ['f1'],
    });
    await receive(echo(lost, 'server-1'));
    expect(unsentTexts()).toEqual([]);
  });

  it('되돌려 준 넘겨주기를 다시 보내면 같은 앞 답변을 잇고, 앞의 에코가 늦게 와도 한 번만 보인다(이슈 #547)', async () => {
    const { result, send } = await enter();
    const handoff = { msgId: 'a1', agent: 'fin' as const };
    let lost = '';
    act(() => {
      lost =
        result.current.send('@LAW 검토', undefined, undefined, [], 'a1')
          ?.clientMsgId ?? '';
    });
    expect(send.mock.lastCall?.[0]).toMatchObject({ handoffMsgId: 'a1' });

    await reconnect();
    expect(result.current.unsent).toHaveLength(1);
    act(() => {
      result.current.resendUnsent(lost);
    });
    expect(send.mock.lastCall?.[0]).toMatchObject({
      clientMsgId: lost,
      content: '@LAW 검토',
      handoffMsgId: 'a1',
    });

    const late = { ...echo(lost, 'server-1'), handoff } as WsFrame;
    await receive(late);
    await receive(late);
    expect(result.current.unsent).toEqual([]);
    expect(
      result.current.state.messages.filter((entry) => entry.id === 'server-1'),
    ).toMatchObject([{ handoff }]);
  });

  it('잠긴 방이라 거절된 넘겨주기도 다시 보낼 때 앞 답변을 잇는다(이슈 #547)', async () => {
    const { result, send } = await enter();
    let refused = '';
    act(() => {
      refused =
        result.current.send('@LAW 검토', undefined, undefined, [], 'a1')
          ?.clientMsgId ?? '';
    });
    await receive({
      type: 'error',
      threadId: THREAD,
      code: 'THREAD_LOCKED',
      message: '',
      traceId: 't',
      clientMsgId: refused,
    });
    act(() => {
      result.current.resendUnsent(refused);
    });
    expect(send).toHaveBeenCalledTimes(2);
    expect(send.mock.lastCall?.[0]).toMatchObject({ handoffMsgId: 'a1' });
  });

  it('토큰을 갱신하며 연결을 갈아 끼워도, 조용히 죽어 있던 옛 연결로 보내 잃은 것은 되돌려 준다', async () => {
    vi.useFakeTimers();
    const { say, unsentTexts } = await enter();
    fetchHistory.mockClear();
    say('잃은 말');
    const saved = say('닿은 말');
    const late = say('에코가 조금 늦은 말');
    // 끊겼다는 알림 없이 열렸다고만 온다.
    await setOpen(true);
    say('갈아 끼운 뒤의 말');
    await receive(echo(late, 'server-3'));
    stored.push(row('닿은 말', 2, saved));

    // 살아 있던 연결이면 에코가 곧 온다. 그 전에는 잃었다고 하지 않는다.
    await act(async () => {
      await vi.advanceTimersByTimeAsync(1_999);
    });
    expect(fetchHistory).not.toHaveBeenCalled();
    expect(unsentTexts()).toEqual([]);
    await act(async () => {
      await vi.advanceTimersByTimeAsync(1);
    });
    expect(unsentTexts()).toEqual(['잃은 말']);
  });

  it('연결을 갈아 끼울 때 기다리는 에코가 없거나 곧 오면, 이력을 또 받지 않는다', async () => {
    vi.useFakeTimers();
    const { result, say, unsentTexts } = await enter();
    const deleted = say('다시 보내다 지울 말');
    say('이미 되돌려 준 말');
    const saved = say('이력으로 닿은 것을 안 말');
    stored.push(row('이력으로 닿은 것을 안 말', 2, saved));
    await reconnect();
    expect(unsentTexts()).toEqual(['다시 보내다 지울 말', '이미 되돌려 준 말']);
    fetchHistory.mockClear();

    act(() => {
      result.current.resendUnsent(deleted);
    });
    await setOpen(true);
    act(() => result.current.discardUnsent(deleted));
    const quick = say('곧 닿을 말');
    await setOpen(true);
    await receive(echo(quick, 'server-2'));
    await act(async () => {
      await vi.advanceTimersByTimeAsync(60_000);
    });
    expect(fetchHistory).not.toHaveBeenCalled();
  });

  it('연결을 갈아 끼우면 이미 보이는 질문을 다시 물은 것도 닿았는지 이력으로 한 번 가리고, 그때까지는 따라잡지 못한 화면이다(이슈 #572)', async () => {
    vi.useFakeTimers();
    const pass = (ms: number) =>
      act(async () => {
        await vi.advanceTimersByTimeAsync(ms);
      });
    stored = [
      {
        ...row('만드는 중', 1),
        athKind: 'AGENT',
        status: 'PENDING',
        content: '',
      },
      row('질문', 2, 'other'),
    ];
    const answerEntry = hold();
    const answerCatchUp = hold();
    const { result, say, unsentTexts } = await enter();
    await answerEntry();
    say('질문', undefined, 'other');
    // 이력에 그 질문이 또 와도, 다시 물은 것이 닿았다는 뜻은 아니다.
    await answerCatchUp();
    fetchHistory.mockClear();

    const answer = hold();
    await setOpen(true);
    await pass(1_999);
    expect(fetchHistory).not.toHaveBeenCalled();
    await pass(1);
    expect(fetchHistory).toHaveBeenCalledTimes(1);
    expect(result.current.caughtUp).toBe(false);
    await answer();
    expect(result.current.caughtUp).toBe(true);
    expect(unsentTexts()).toEqual([]);

    // 이미 가린 것으로는 또 조회하지 않는다.
    await setOpen(true);
    await pass(60_000);
    expect(fetchHistory).toHaveBeenCalledTimes(1);

    // 곧 에코가 오거나 거절되면 닿은 것이다.
    say('질문', undefined, 'other');
    await setOpen(true);
    await receive(echo('other', '질문'));
    await pass(60_000);
    say('질문', undefined, 'other');
    await setOpen(true);
    await receive({
      type: 'error',
      threadId: THREAD,
      code: 'RATE_LIMITED',
      message: '',
      traceId: 't',
      clientMsgId: 'other',
    });
    await pass(60_000);
    expect(fetchHistory).toHaveBeenCalledTimes(1);
    expect(result.current.caughtUp).toBe(true);
  });

  it('갈아 끼운 뒤 확인하기 전에 끊기거나 방을 나가면, 그 확인은 하지 않는다', async () => {
    vi.useFakeTimers();
    const { say, unsentTexts, unmount } = await enter();
    say('잃은 말');
    await setOpen(true);
    await setOpen(false);
    fetchHistory.mockClear();
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2_000);
    });
    expect(fetchHistory).not.toHaveBeenCalled();
    await setOpen(true);
    expect(unsentTexts()).toEqual(['잃은 말']);

    say('나가기 전의 말');
    await setOpen(true);
    unmount();
    fetchHistory.mockClear();
    await vi.advanceTimersByTimeAsync(2_000);
    expect(fetchHistory).not.toHaveBeenCalled();
  });

  it('다시 보낼 때 모델을 고르면 그 모델로, 아니면 처음 보낸 모델로 나간다', async () => {
    const { result, send, say } = await enter();
    const first = say('첫 말', 'gemma');
    const second = say('둘째 말', 'gemma');
    await reconnect();
    act(() => {
      result.current.resendUnsent(first, 'qwen');
    });
    expect(send.mock.lastCall?.[0]).toMatchObject({ model: 'qwen' });
    act(() => {
      result.current.resendUnsent(second);
    });
    expect(send.mock.lastCall?.[0]).toMatchObject({ model: 'gemma' });
  });

  it('서버에는 닿고 에코만 놓친 것은 되돌려 주지 않는다 — 닿지 못한 것만, 보낸 순서대로', async () => {
    const { say, unsentTexts } = await enter();
    say('잃은 말 1');
    const saved = say('닿은 말');
    say('잃은 말 2');
    stored.push(row('닿은 말', 2, saved), row('남의 말', 3, '남의-id'));

    await reconnect();
    expect(unsentTexts()).toEqual(['잃은 말 1', '잃은 말 2']);
    // 다음에 또 끊겨도 같다. 그때의 이력에는 닿은 말이 없다 — 이미 받은 것이라 그 뒤부터 받는다.
    await reconnect();
    expect(fetchHistory.mock.lastCall?.[1]).toBe(3);
    expect(unsentTexts()).toEqual(['잃은 말 1', '잃은 말 2']);
  });

  it('다시 연결된 뒤 보낸 것은 그때 받은 이력으로 가리지 않는다 — 다음에 끊기면 가린다', async () => {
    const { say, unsentTexts } = await enter();
    say('끊기며 잃은 말');
    const answer = hold();
    await reconnect();
    say('다시 연결된 뒤의 말');
    await answer();
    expect(unsentTexts()).toEqual(['끊기며 잃은 말']);

    await reconnect();
    expect(unsentTexts()).toEqual(['끊기며 잃은 말', '다시 연결된 뒤의 말']);
  });

  it('같은 id로 다시 보낸 것도 앞의 끊김으로 가리지 않는다', async () => {
    const { result, say, unsentTexts } = await enter();
    const id = say('한 말');
    const answer = hold();
    await reconnect();
    say('한 말', undefined, id);
    await answer();
    expect(unsentTexts()).toEqual([]);

    await reconnect();
    expect(unsentTexts()).toEqual(['한 말']);

    // 목록에 있던 것도 같다.
    const answerNext = hold();
    await reconnect();
    act(() => {
      result.current.resendUnsent(id);
    });
    await answerNext();
    expect(result.current.unsent).toMatchObject([{ sending: true }]);
  });

  it('이력을 기다리는 사이 또 끊기면, 앞 연결의 이력으로 가리지 않는다', async () => {
    const { say, unsentTexts } = await enter();
    const answerFirst = hold();
    await reconnect();
    const saved = say('뒤늦게 저장된 말');
    await setOpen(false);
    await answerFirst();
    expect(unsentTexts()).toEqual([]);

    stored.push(row('뒤늦게 저장된 말', 2, saved));
    await setOpen(true);
    expect(unsentTexts()).toEqual([]);
  });

  it('이력을 받지 못하면 가리지 않고, 다시 조회해 받았을 때 가린다', async () => {
    vi.useFakeTimers();
    const { say, unsentTexts } = await enter();
    say('잃은 말');
    failing = true;
    await reconnect();
    expect(unsentTexts()).toEqual([]);

    failing = false;
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2_000);
    });
    expect(unsentTexts()).toEqual(['잃은 말']);
  });

  it('되돌려 준 뒤에라도 에코가 오면 뺀다', async () => {
    const { result, say, unsentTexts } = await enter();
    const late = say('늦게 닿은 말');
    await reconnect();
    expect(unsentTexts()).toEqual(['늦게 닿은 말']);

    await receive(echo(late, 'server-1'));
    expect(unsentTexts()).toEqual([]);
    expect(result.current.state.messages).toHaveLength(2);
    await reconnect();
    expect(unsentTexts()).toEqual([]);
  });

  it('저장이 늦어 잃은 것으로 보였어도, 뒤에 받은 이력에 있으면 뺀다', async () => {
    const { result, say, unsentTexts } = await enter();
    const saved = say('저장이 늦은 말');
    const answerFirst = hold();
    await reconnect();
    await reconnect();
    expect(unsentTexts()).toEqual(['저장이 늦은 말']);

    stored.push(row('저장이 늦은 말', 2, saved));
    // 늦게 와서 대화에 넣지 않는 이력으로는 빼지 않는다 — 빼면 대화에도 목록에도 없다.
    await answerFirst();
    expect(result.current.state.messages).toHaveLength(1);
    expect(unsentTexts()).toEqual(['저장이 늦은 말']);

    await reconnect();
    expect(result.current.state.messages).toHaveLength(2);
    expect(unsentTexts()).toEqual([]);
  });

  it('다시 보내다 끊기면 이력을 받을 때까지 보내는 중으로 두고, 그 이력에 없으면 또 보낼 수 있게 푼다', async () => {
    const { result, say, unsentTexts } = await enter();
    const lost = say('잃은 말');
    const saved = say('닿은 말');
    await reconnect();
    act(() => {
      result.current.resendUnsent(lost);
      result.current.resendUnsent(saved);
    });
    stored.push(row('닿은 말', 2, saved));

    const answer = hold();
    await reconnect();
    expect(result.current.unsent).toMatchObject([
      { content: '잃은 말', sending: true },
      { content: '닿은 말', sending: true },
    ]);
    await answer();
    expect(unsentTexts()).toEqual(['잃은 말']);
    expect(result.current.unsent[0].sending).toBe(false);
    expect(result.current.resendUnsent(lost)).not.toBe('already');
  });

  it('다시 조회해도 끝내 이력을 받지 못하면 되돌려 준다 — 잃었는지 몰라도 내용을 볼 수 없게 두지 않는다', async () => {
    vi.useFakeTimers();
    const { say, unsentTexts } = await enter();
    say('닿았는지 모르는 말');
    failing = true;
    await reconnect();
    const wait = (ms: number) =>
      act(async () => {
        await vi.advanceTimersByTimeAsync(ms);
      });
    await wait(2_000);
    await wait(10_000);
    expect(unsentTexts()).toEqual([]);

    await wait(30_000);
    expect(unsentTexts()).toEqual(['닿았는지 모르는 말']);
  });

  it('끊긴 채로 마지막 조회가 실패하면, 다시 연결해 받은 이력으로 가린다', async () => {
    vi.useFakeTimers();
    const { say, unsentTexts } = await enter();
    const saved = say('닿은 말');
    failing = true;
    await reconnect();
    await act(async () => {
      await vi.advanceTimersByTimeAsync(12_000);
    });
    let fail = () => {};
    fetchHistory.mockImplementationOnce(
      () =>
        new Promise((_resolve, reject) => {
          fail = () => reject(new Error('일시 오류'));
        }),
    );
    await act(async () => {
      await vi.advanceTimersByTimeAsync(30_000);
    });
    await setOpen(false);
    await act(async () => fail());
    expect(unsentTexts()).toEqual([]);

    failing = false;
    stored.push(row('닿은 말', 2, saved));
    await setOpen(true);
    expect(unsentTexts()).toEqual([]);
  });

  it('거절된 것이 이력에 있으면 목록에서 보이지 않지만, 오류 알림으로 다시 보낼 수는 있다', async () => {
    const { result, say, unsentTexts } = await enter();
    const refused = say('저장된 뒤 거절된 말');
    await receive({
      type: 'error',
      threadId: THREAD,
      code: 'INTERNAL_ERROR',
      message: '',
      traceId: 't',
      clientMsgId: refused,
    });
    expect(unsentTexts()).toEqual(['저장된 뒤 거절된 말']);

    stored.push(row('저장된 뒤 거절된 말', 2, refused));
    await reconnect();
    expect(unsentTexts()).toEqual([]);
    let resent: unknown;
    act(() => {
      resent = result.current.resendUnsent(refused);
    });
    expect(resent).toMatchObject({ clientMsgId: refused });
  });

  it('빈 글과, 쓸 수 없는 첨부만 있던 것은 다음에 끊겨도 되돌아오지 않는다 — 되돌려 줄 것이 없다', async () => {
    const { say, unsentTexts } = await enter();
    say(' ');
    const fileOnly = say('', undefined, undefined, ['f1']);
    await receive({
      type: 'error',
      threadId: THREAD,
      code: 'INVALID_ATTACHMENT',
      message: '',
      traceId: 't',
      clientMsgId: fileOnly,
    });
    await reconnect();
    expect(unsentTexts()).toEqual([]);
  });

  it('최근 한 페이지보다 앞에 있던 것은, 위로 스크롤해 받으면 뺀다', async () => {
    // 첫 이력을 받지 못해, 다시 연결된 뒤에도 최근 한 페이지만 받는 방이다.
    failing = true;
    const { result, say, unsentTexts } = await enter();
    const saved = say('닿은 말');
    stored = [
      row('닿은 말', 1, saved),
      ...Array.from({ length: 50 }, (_, index) =>
        row(`${index + 2}`, index + 2),
      ),
    ];
    failing = false;
    await reconnect();
    expect(unsentTexts()).toEqual(['닿은 말']);

    await act(async () => result.current.loadOlder());
    expect(unsentTexts()).toEqual([]);
  });

  it('늦게 와서 대화에 넣지 않는 첫 이력으로는 빼지 않는다 — 빼면 대화에도 목록에도 없다', async () => {
    const answerEntry = hold();
    const { result, say, unsentTexts } = await enter();
    const saved = say('저장이 늦은 말');
    await reconnect();
    expect(unsentTexts()).toEqual(['저장이 늦은 말']);

    stored.push(row('저장이 늦은 말', 2, saved));
    // 이어지는 조회도 실패해, 대화에 넣을 기회가 없다.
    failing = true;
    await answerEntry();
    expect(result.current.state.messages).toHaveLength(1);
    expect(unsentTexts()).toEqual(['저장이 늦은 말']);
  });

  it('첫 이력에서 찾아도 닿은 것이다 — 이어지는 조회는 그 뒤부터라 거기에는 없다', async () => {
    vi.useFakeTimers();
    const answerEntry = hold();
    const { say, unsentTexts } = await enter();
    const saved = say('닿은 말');
    stored = [row('닿은 말', 1, saved)];
    failing = true;
    await reconnect();
    await answerEntry();

    failing = false;
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2_000);
    });
    expect(fetchHistory.mock.lastCall?.[1]).toBe(1);
    expect(unsentTexts()).toEqual([]);
  });

  it('지운 것은 다음에 끊겨도 되돌아오지 않는다', async () => {
    const { result, say, unsentTexts } = await enter();
    const lost = say('지울 말');
    await reconnect();
    act(() => result.current.discardUnsent(lost));
    await reconnect();
    expect(unsentTexts()).toEqual([]);
  });

  it('방을 옮기면 앞 방에서 보낸 것을 새 방의 못 보낸 메시지로 되돌려 주지 않는다', async () => {
    const { rerender, say, unsentTexts } = await enter();
    say('앞 방의 말');
    rerender({ threadId: 'thread-2' });
    await setOpen(true);
    fetchHistory.mockClear();
    vi.useFakeTimers();
    await setOpen(true);
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2_000);
    });
    expect(fetchHistory).not.toHaveBeenCalled();
    await reconnect();
    expect(unsentTexts()).toEqual([]);
  });

  it('이력에 id를 싣지 않는 옛 서버면 되돌려 주지 않는다 — 닿았는지 알 수 없다. 이미 되돌려 준 것은 또 보낼 수 있게 푼다', async () => {
    const { result, say, unsentTexts } = await enter();
    const lost = say('서버가 잃은 말');
    await receive({
      type: 'error',
      threadId: THREAD,
      code: 'MESSAGE_NOT_SENT',
      message: '',
      traceId: 't',
      clientMsgId: lost,
    });
    act(() => {
      result.current.resendUnsent(lost);
    });
    say('닿았는지 모르는 말');
    stored.push(withoutId(row('닿았는지 모르는 말', 2)));
    await reconnect();
    expect(unsentTexts()).toEqual(['서버가 잃은 말']);
    expect(result.current.unsent[0].sending).toBe(false);
  });

  it('이력에 id를 싣지 않는 옛 서버면, 구독이 걸린 뒤 또 받은 이력이 비어도 앞의 이력에 있던 말을 되돌려 주지 않는다', async () => {
    const { result, say, unsentTexts } = await enter();
    const saved = say('닿은 말');
    stored.push(withoutId(row('닿은 말', 2, saved)));
    await reconnect();
    fetchHistory.mockClear();
    await subscribed();

    expect(fetchHistory).toHaveBeenCalledTimes(1);
    expect(result.current.state.messages).toHaveLength(2);
    expect(unsentTexts()).toEqual([]);
  });

  it('id를 싣지 않은 이력을 받은 적이 있어도, 그 뒤에 잃은 메시지는 되돌려 준다', async () => {
    const { say, unsentTexts } = await enter();
    stored.push(withoutId(row('다른 말', 2)));
    await reconnect();
    say('잃은 말');
    await reconnect();
    expect(unsentTexts()).toEqual(['잃은 말']);
  });

  it('이미 보이는 질문을 다시 물은 것은, 끊겨도 잃은 메시지로 보이지 않고 거절돼도 이미 보인다고 알린다', async () => {
    const { result, say, unsentTexts } = await enter();
    const asked = say('질문');
    await receive({ ...(echo(asked, 'q') as ChatMessageFrame), seq: 2 });
    say('질문', undefined, asked);
    await reconnect();
    expect(unsentTexts()).toEqual([]);

    say('질문', undefined, asked);
    await receive({
      type: 'error',
      threadId: THREAD,
      code: 'RATE_LIMITED',
      message: '',
      traceId: 't',
      clientMsgId: asked,
    });
    expect(result.current.unsent).toMatchObject([
      { clientMsgId: asked, shown: true, sending: false },
    ]);
    // 이력에서 또 보여도, 다시 물을 수 있게 남는다.
    stored.push(row('질문', 3, asked));
    await reconnect();
    expect(result.current.unsent).toMatchObject([{ clientMsgId: asked }]);
  });

  it('다른 화면에서 보낸 질문을 다시 물은 것도, 끊겨도 잃은 메시지로 보이지 않고 거절돼도 이미 보인다고 알린다(이슈 #572)', async () => {
    stored = [row('질문', 1, 'other')];
    const { result, say, unsentTexts } = await enter();
    say('질문', undefined, 'other');
    await reconnect();
    expect(result.current.unsent).toEqual([]);

    say('질문', undefined, 'other');
    await receive({
      type: 'error',
      threadId: THREAD,
      code: 'RATE_LIMITED',
      message: '',
      traceId: 't',
      clientMsgId: 'other',
    });
    expect(unsentTexts()).toEqual([]);
    expect(result.current.unsent).toMatchObject([
      { clientMsgId: 'other', shown: true },
    ]);
  });

  it('새 1:1의 첫 메시지도 되돌려 준다', async () => {
    stored = [];
    const { say, unsentTexts } = await enter({ draft: true });
    say('첫 질문');
    await reconnect();
    expect(unsentTexts()).toEqual(['첫 질문']);
  });

  describe('에코를 놓친 새 1:1(이슈 #573)', () => {
    const pendingAnswer: ThreadMessageItem = {
      ...row('답변', 2),
      athKind: 'AGENT',
      status: 'PENDING',
      content: '',
      authorSubject: null,
    };
    const doneAnswer: ThreadMessageItem = {
      ...pendingAnswer,
      status: 'COMPLETE',
      content: '답',
    };
    const shown = (result: { current: ReturnType<typeof useRoom> }) =>
      result.current.state.messages.map((message) => message.id);

    /** 구독을 한 번 건 다음에, 만드는 중인 답변(2) 앞에서부터 이력을 한 번 더 조회했다. */
    const expectSubscribedBeforeSecondRead = () => {
      expect(mocks.subscribe).toHaveBeenCalledTimes(1);
      expect(fetchHistory).toHaveBeenCalledTimes(2);
      expect(fetchHistory).toHaveBeenLastCalledWith(THREAD, 1);
      expect(mocks.subscribe.mock.invocationCallOrder[0]).toBeLessThan(
        fetchHistory.mock.invocationCallOrder[1],
      );
    };

    /** 첫 질문을 보낸 새 1:1. 서버에는 닿아 답변을 만드는 중이지만 에코는 아직 오지 않았다. */
    async function askFirst() {
      stored = [];
      const room = await enter({ draft: true });
      const first = room.say('첫 질문');
      stored = [row('첫 질문', 1, first), pendingAnswer];
      fetchHistory.mockClear();
      return { ...room, first };
    }

    it('다시 연결해 받은 이력에 내 질문이 있으면 구독하고, 답변 앞에서부터 이력을 한 번 더 받아 그사이 끝난 답도 보인다', async () => {
      const { result } = await askFirst();
      const answerFirst = hold();
      const answerSecond = hold();
      await reconnect();
      expect(mocks.subscribe).not.toHaveBeenCalled();
      await answerFirst();
      expectSubscribedBeforeSecondRead();
      expect(shown(result)).toEqual(['첫 질문']);
      // 그 이력을 받기 전에는 아직 다 따라잡지 못한 화면이다.
      expect(result.current.caughtUp).toBe(false);

      // 앞의 이력을 읽은 뒤 구독이 걸리기 전에 끝난 답변이다 — 끝났다는 프레임은 이 화면에 오지 않는다.
      stored = [stored[0], doneAnswer];
      await answerSecond();
      expect(shown(result)).toEqual(['첫 질문', '답변']);
      expect(result.current.caughtUp).toBe(true);
      expect(fetchHistory).toHaveBeenCalledTimes(2);
    });

    it('연결을 갈아 끼우며 에코를 놓쳐 새로 구독을 걸었으면, 그 구독이 걸리기 직전에 끝난 답도 보인다', async () => {
      vi.useFakeTimers();
      const { result } = await askFirst();
      // 서버는 첫 질문을 받은 옛 연결을 구독시켰다. 갈아 끼운 연결은 화면이 이력을 보고 건다.
      await subscribed();
      await setOpen(true);
      await act(async () => {
        await vi.advanceTimersByTimeAsync(2_000);
      });
      expectSubscribedBeforeSecondRead();
      stored = [stored[0], doneAnswer];
      await subscribed();
      expect(fetchHistory).toHaveBeenCalledTimes(3);
      expect(shown(result)).toEqual(['첫 질문', '답변']);
    });

    it('첫 질문을 받은 서버가 스스로 구독시켜 온 답으로는, 이력을 받거나 구독을 또 걸지 않는다', async () => {
      const { first } = await askFirst();
      await subscribed();
      await receive(echo(first, '첫 질문'));
      expect(mocks.promote).toHaveBeenCalledTimes(1);
      expect(mocks.subscribe).not.toHaveBeenCalled();
      expect(fetchHistory).not.toHaveBeenCalled();
    });

    it('이력이 비어 있으면 구독하지 않는다 — 서버에 방이 없으면 거절된다', async () => {
      const { unsentTexts } = await askFirst();
      stored = [];
      await reconnect();
      expect(mocks.subscribe).not.toHaveBeenCalled();
      expect(fetchHistory).toHaveBeenCalledTimes(1);
      expect(unsentTexts()).toEqual(['첫 질문']);
    });

    it('이력에 다른 화면에서 보낸 말만 있어도 구독하고, 닿지 못한 내 질문은 되돌려 준다', async () => {
      const { unsentTexts } = await askFirst();
      stored = [row('다른 화면에서 보낸 말', 1, '남의-clientMsgId')];
      await reconnect();
      expectSubscribedBeforeSecondRead();
      expect(unsentTexts()).toEqual(['첫 질문']);
    });

    it('첫 질문을 보내고 나갔다 돌아와 보낸 기억이 없는 화면도 구독하고, 그사이 끝난 답이 보인다', async () => {
      const { unmount } = await askFirst();
      unmount();
      const answerFirst = hold();
      const answerSecond = hold();
      const { result } = await enter({ draft: true });
      expect(mocks.subscribe).not.toHaveBeenCalled();
      await answerFirst();
      expectSubscribedBeforeSecondRead();
      expect(shown(result)).toEqual(['첫 질문']);

      stored = [stored[0], doneAnswer];
      await answerSecond();
      expect(shown(result)).toEqual(['첫 질문', '답변']);
    });

    it('미전송으로 돌아온 첫 질문을 지웠는데 실은 저장됐으면, 이력에 보일 때 구독한다', async () => {
      const { result, first, unsentTexts } = await askFirst();
      const saved = stored;
      stored = [];
      await reconnect();
      expect(unsentTexts()).toEqual(['첫 질문']);
      act(() => result.current.discardUnsent(first));

      stored = saved;
      fetchHistory.mockClear();
      await reconnect();
      expectSubscribedBeforeSecondRead();
      expect(shown(result)).toEqual(['첫 질문']);
      expect(unsentTexts()).toEqual([]);
    });

    it('이력에 id를 싣지 않는 옛 서버면, 구독한 뒤 받은 이력이 비어도 앞의 이력에 있던 질문을 되돌려 주지 않는다', async () => {
      const { result, unsentTexts } = await askFirst();
      stored = [stored[0], doneAnswer].map(withoutId);
      const answerFirst = hold();
      const answerSecond = hold();
      await reconnect();
      await answerFirst();
      expect(mocks.subscribe).toHaveBeenCalledTimes(1);
      // 한 번 더 받는 사이에 또 끊겼다 연결돼도 같다.
      await reconnect();
      await answerSecond();
      expect(fetchHistory).toHaveBeenCalledTimes(3);
      expect(shown(result)).toEqual(['첫 질문', '답변']);
      expect(unsentTexts()).toEqual([]);
    });

    it('한 번만 구독한다 — 또 끊겼다 연결되거나 뒤늦게 에코가 와도 다시 걸지 않는다', async () => {
      const { first, say } = await askFirst();
      await reconnect();
      expect(fetchHistory).toHaveBeenCalledTimes(2);

      // 다시 거는 것은 허브가 한다(ws-rooms.ts). 이력도 재연결마다 한 번이면 된다.
      await reconnect();
      expect(fetchHistory).toHaveBeenCalledTimes(3);
      await receive(echo(first, '첫 질문'));
      await receive(echo(say('둘째 질문'), '둘째 질문'));
      expect(mocks.subscribe).toHaveBeenCalledTimes(1);
      expect(mocks.promote).not.toHaveBeenCalled();
    });

    it('에코를 받아 승격했으면, 다시 연결해 받은 이력에 내 질문이 있어도 구독을 걸지 않고 이력도 한 번만 받는다', async () => {
      const { first } = await askFirst();
      await receive(echo(first, '첫 질문'));
      expect(mocks.promote).toHaveBeenCalledTimes(1);
      await reconnect();
      expect(mocks.subscribe).not.toHaveBeenCalled();
      expect(fetchHistory).toHaveBeenCalledTimes(1);
    });

    it('첫 이력이 에코보다 먼저 내 질문을 보여도 구독하고, 이어지는 따라잡기로 이력을 한 번 더 받는다', async () => {
      stored = [];
      const answerEntry = hold();
      const { result, say } = await enter({ draft: true });
      const first = say('첫 질문');
      stored = [row('첫 질문', 1, first), pendingAnswer];
      await answerEntry();
      expectSubscribedBeforeSecondRead();

      await receive(echo(first, '첫 질문'));
      expect(mocks.subscribe).toHaveBeenCalledTimes(1);
      expect(mocks.promote).not.toHaveBeenCalled();
      expect(shown(result)).toEqual(['첫 질문']);
    });

    it('이력을 받는 사이 또 끊겼으면 다시 연결될 때 이력을 받는다', async () => {
      const { result } = await askFirst();
      const answer = hold();
      await reconnect();
      await setOpen(false);
      await answer();
      // 허브가 기억했다가 다시 연결될 때 건다(ws-rooms.ts). 끊긴 채 이력을 더 받아도 그 뒤의 것이 또 빠진다.
      expect(mocks.subscribe).toHaveBeenCalledTimes(1);
      expect(fetchHistory).toHaveBeenCalledTimes(1);

      stored = [stored[0], doneAnswer];
      await setOpen(true);
      expect(fetchHistory).toHaveBeenCalledTimes(2);
      expect(shown(result)).toEqual(['첫 질문', '답변']);
      expect(result.current.caughtUp).toBe(true);
    });

    it('연결을 갈아 끼우며 에코를 놓쳤어도, 확인하려고 받은 이력에 내 질문이 있으면 구독한다', async () => {
      vi.useFakeTimers();
      const { result } = await askFirst();
      // 끊겼다는 알림 없이 열렸다고만 온다(토큰 갱신).
      await setOpen(true);
      expect(mocks.subscribe).not.toHaveBeenCalled();
      await act(async () => {
        await vi.advanceTimersByTimeAsync(2_000);
      });
      expectSubscribedBeforeSecondRead();
      expect(shown(result)).toEqual(['첫 질문']);
    });
  });
});
