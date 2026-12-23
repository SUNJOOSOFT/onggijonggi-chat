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

import type { ThreadMessageItem } from '@/lib/api/thread-history';
import type { RoomListener } from '@/lib/api/ws-rooms';
import type { ChatMessageFrame, WsFrame } from '@/lib/transport/frames';
import { act, renderHook, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { isAskPending } from './room-state';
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
      expect(result.current.resendUnsent(first)).toBe(true);
    });
    expect(result.current.unsent).toMatchObject([{ sending: true }]);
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
      ['연결 끊김', () => act(() => latestListener().onOpenChange?.(false))],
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
      expect(result.current.resendUnsent(first)).toBe(false);
    });
    expect(result.current.unsent).toHaveLength(1);

    act(() => result.current.discardUnsent(first));
    expect(result.current.unsent).toEqual([]);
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
