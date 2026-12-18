/********************************************************
 파일명 : delete-session.test.ts (lib/chat)
 설 명 : 대화 삭제는 서버가 지운 뒤에 목록에서 뺀다(이슈 #509). 실패하면 목록에 남고, 지우는 사이 다른 대화로
 옮겼으면 화면을 옮기지 않는다.
 *********************************************************/

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { deleteSessionOnServer } from '@/lib/api/chat';
import { useChatSessionsStore } from '@/lib/store/chat-sessions';
import { deleteChatSession } from './delete-session';

const toastError = vi.hoisted(() => vi.fn());
vi.mock('sonner', () => ({ toast: { error: toastError } }));
vi.mock('@/lib/api/chat', () => ({ deleteSessionOnServer: vi.fn() }));
const remove = vi.mocked(deleteSessionOnServer);

const chat = (id: string) => ({
  id,
  title: id,
  modelId: '',
  createdAt: 0,
  failedMessages: [],
  titleCustomized: false,
});
const ids = () => useChatSessionsStore.getState().sessions.map((s) => s.id);

beforeEach(() => {
  useChatSessionsStore.setState({
    currentSessionId: 'b',
    sessions: [chat('a'), chat('b')],
  });
});

afterEach(() => {
  vi.clearAllMocks();
});

describe('deleteChatSession', () => {
  it('서버가 지우기 전에는 목록에 두고, 지운 뒤에 빼며, 보던 대화면 다음 대화를 알려 준다', async () => {
    let done!: () => void;
    remove.mockReturnValue(
      new Promise<void>((resolve) => {
        done = resolve;
      }),
    );

    const result = deleteChatSession('b');
    expect(ids()).toEqual(['a', 'b']);

    done();
    expect(await result).toEqual({ ok: true, wasCurrent: true, nextId: 'a' });
    expect(ids()).toEqual(['a']);
  });

  it('서버 삭제가 실패하면 목록에 그대로 두고 알린다', async () => {
    remove.mockRejectedValue(
      new Error(JSON.stringify({ error: { code: 'RATE_LIMITED' } })),
    );

    expect(await deleteChatSession('b')).toEqual({ ok: false });
    expect(ids()).toEqual(['a', 'b']);
    expect(useChatSessionsStore.getState().currentSessionId).toBe('b');
    expect(toastError).toHaveBeenCalledWith(
      '대화를 삭제하지 못했어요. 다시 시도해 주세요.',
    );
  });

  it('서버에 없는 대화(404)는 지워진 것으로 보고 목록에서 뺀다', async () => {
    remove.mockRejectedValue(
      new Error(JSON.stringify({ error: { code: 'NOT_FOUND' } })),
    );

    expect(await deleteChatSession('a')).toEqual({
      ok: true,
      wasCurrent: false,
      nextId: 'b',
    });
    expect(ids()).toEqual(['b']);
    expect(toastError).not.toHaveBeenCalled();
  });

  it('지우는 사이 다른 대화로 옮겼으면 그 화면을 옮기지 않는다', async () => {
    let done!: () => void;
    remove.mockReturnValue(
      new Promise<void>((resolve) => {
        done = resolve;
      }),
    );

    const result = deleteChatSession('b');
    useChatSessionsStore.getState().switchSession('a');
    done();

    expect(await result).toEqual({ ok: true, wasCurrent: false, nextId: 'a' });
    expect(ids()).toEqual(['a']);
  });
});
