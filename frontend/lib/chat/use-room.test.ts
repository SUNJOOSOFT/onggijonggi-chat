// @vitest-environment jsdom

/********************************************************
 파일명 : use-room.test.ts (lib/chat)
 설 명 : 1:1 방의 bootstrap 승격(이슈 #162, §2.1) 검증. 협업방 쪽 동작은
 use-collab-room.test.ts가 래퍼를 통해 이미 덮으므로, 여기서는 방 종류로 갈리는 부분만 본다 —
 구독을 어떻게 시작하는지와, 무엇을 근거로 승격하는지다.

 승격을 "내가 보낸 발화의 에코"로 한정하는 것이 핵심이다. 서버는 bootstrap이 성공한 그
 커넥션만 자동 구독시키므로, 남의 발화 에코로 승격하면 구독되지 않은 방을 구독된 것으로 착각해
 재연결 뒤 복구 대상에서 빠진다.
 *********************************************************/

import type { RoomListener } from '@/lib/api/ws-rooms';
import type { WsFrame } from '@/lib/transport/frames';
import { act, renderHook, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { HISTORY_PAGE_SIZE, useRoom } from './use-room';

const THREAD = 'thread-1';

const mocks = vi.hoisted(() => ({
  subscribeRoom: vi.fn(),
  listenRoom: vi.fn(),
  promote: vi.fn(),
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
mocks.listenRoom.mockImplementation(captureAnd({ promote: mocks.promote }));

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

afterEach(() => {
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
