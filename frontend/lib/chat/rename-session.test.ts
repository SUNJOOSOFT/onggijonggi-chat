/********************************************************
 파일명 : rename-session.test.ts (lib/chat)
 설 명 : 이름 바꾸기가 실패하면 이전 이름으로 되돌리는지(이슈 #509). 저장 요청이 겹쳐도 나중 이름을 지키는지 본다.
 *********************************************************/

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { renameSessionOnServer } from '@/lib/api/chat';
import { useChatSessionsStore } from '@/lib/store/chat-sessions';
import { renameChatSession } from './rename-session';

const toastError = vi.hoisted(() => vi.fn());
vi.mock('sonner', () => ({ toast: { error: toastError } }));
vi.mock('@/lib/api/chat', () => ({ renameSessionOnServer: vi.fn() }));
const save = vi.mocked(renameSessionOnServer);

function deferred() {
  let resolve!: () => void;
  let reject!: (cause: Error) => void;
  const promise = new Promise<void>((ok, fail) => {
    resolve = ok;
    reject = fail;
  });
  return { promise, resolve, reject };
}

/** 걸린 약속들이 다 끝나게 한 바퀴 돌린다. */
const settle = () => new Promise((resolve) => setTimeout(resolve, 0));

const session = () =>
  useChatSessionsStore.getState().sessions.find((s) => s.id === 'a');

beforeEach(() => {
  useChatSessionsStore.setState({
    currentSessionId: 'a',
    sessions: [
      {
        id: 'a',
        title: '처음 이름',
        modelId: '',
        createdAt: 0,
        failedMessages: [],
        titleCustomized: false,
      },
    ],
  });
});

afterEach(() => {
  vi.clearAllMocks();
});

describe('renameChatSession', () => {
  it('화면을 먼저 바꾸고 바꾼 이름을 서버에 저장한다', async () => {
    save.mockResolvedValue();

    renameChatSession('a', '  새 이름  ');

    expect(session()?.title).toBe('새 이름');
    expect(save).toHaveBeenCalledWith('a', '새 이름');
    await Promise.resolve();
    expect(session()).toMatchObject({
      title: '새 이름',
      titleCustomized: true,
    });
    expect(toastError).not.toHaveBeenCalled();
  });

  it('저장이 실패하면 이전 이름과 자동 제목 상태로 되돌리고 알린다', async () => {
    save.mockRejectedValue(
      new Error(JSON.stringify({ error: { code: 'RATE_LIMITED' } })),
    );

    renameChatSession('a', '새 이름');

    await vi.waitFor(() =>
      expect(session()).toMatchObject({
        title: '처음 이름',
        titleCustomized: false,
      }),
    );
    expect(toastError).toHaveBeenCalledWith(
      '이름을 저장하지 못해 이전 이름으로 되돌렸어요. 다시 시도해 주세요.',
    );
  });

  it('서버에 없는 대화(404)는 로컬 이름을 그대로 둔다 — 전송 실패로만 남은 새 대화', async () => {
    save.mockRejectedValue(
      new Error(JSON.stringify({ error: { code: 'NOT_FOUND' } })),
    );

    renameChatSession('a', '새 이름');
    await Promise.resolve();
    await Promise.resolve();

    expect(session()?.title).toBe('새 이름');
    expect(toastError).not.toHaveBeenCalled();
  });

  it('빈 이름이거나 바뀐 게 없으면 서버에 보내지 않는다', () => {
    renameChatSession('a', '   ');
    expect(save).not.toHaveBeenCalled();

    save.mockResolvedValue();
    renameChatSession('a', '새 이름');
    renameChatSession('a', '새 이름');
    expect(save).toHaveBeenCalledTimes(1);
  });

  it('겹친 저장에서 먼저 보낸 것이 늦게 실패해도, 나중 것이 저장됐으면 되돌리지 않는다', async () => {
    const first = deferred();
    const second = deferred();
    save.mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise);

    renameChatSession('a', '둘째 이름');
    renameChatSession('a', '셋째 이름');
    second.resolve();
    first.reject(new Error('boom'));
    await settle();

    expect(session()?.title).toBe('셋째 이름');
    expect(toastError).not.toHaveBeenCalled();
  });

  it('겹친 저장이 둘 다 실패하면 서버에 남은 처음 이름으로 되돌린다', async () => {
    const first = deferred();
    const second = deferred();
    save.mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise);

    renameChatSession('a', '둘째 이름');
    renameChatSession('a', '셋째 이름');
    first.reject(new Error('boom'));
    second.reject(new Error('boom'));

    await vi.waitFor(() =>
      expect(session()).toMatchObject({
        title: '처음 이름',
        titleCustomized: false,
      }),
    );
    expect(toastError).toHaveBeenCalledTimes(1);
  });

  it('나중 것이 먼저 실패해도 앞의 것이 끝날 때까지 기다렸다가, 앞의 것이 저장됐으면 그 이름으로 맞춘다', async () => {
    const first = deferred();
    const second = deferred();
    save.mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise);

    renameChatSession('a', '둘째 이름');
    renameChatSession('a', '셋째 이름');
    second.reject(new Error('boom'));
    await settle();
    expect(session()?.title).toBe('셋째 이름');

    first.resolve();
    await vi.waitFor(() => expect(session()?.title).toBe('둘째 이름'));
  });

  it('같은 이름으로 돌아온 시도(A→X→Y→X)도 순번으로 가려, 첫 시도가 늦게 실패해도 마지막 X를 지킨다', async () => {
    const first = deferred();
    save
      .mockReturnValueOnce(first.promise)
      .mockResolvedValueOnce()
      .mockResolvedValueOnce();

    renameChatSession('a', 'X');
    renameChatSession('a', 'Y');
    renameChatSession('a', 'X');
    first.reject(new Error('boom'));
    await settle();

    expect(session()?.title).toBe('X');
    expect(toastError).not.toHaveBeenCalled();
  });

  it('겹친 저장에서 나중 것만 실패하면 그 직전 이름(먼저 저장된 이름)으로 되돌린다', async () => {
    const first = deferred();
    const second = deferred();
    save.mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise);

    renameChatSession('a', '둘째 이름');
    renameChatSession('a', '셋째 이름');
    first.resolve();
    second.reject(new Error('boom'));

    await vi.waitFor(() => expect(session()?.title).toBe('둘째 이름'));
    expect(session()?.titleCustomized).toBe(true);
  });
});
