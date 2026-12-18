/********************************************************
 파일명 : delete-session.test.ts (lib/chat)
 설 명 : 대화 삭제는 서버가 지운 뒤에 목록에서 뺀다(이슈 #509). 실패하면 목록에 남는다. 보고 있던 대화를 지우면
 확정할 때 바로 옮길 경로를 정하는데, 보고 있는지는 실제 경로로 판단한다.
 *********************************************************/

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { deleteSessionOnServer } from '@/lib/api/chat';
import { useChatSessionsStore } from '@/lib/store/chat-sessions';
import { deleteChatSession, pathAfterDeleting } from './delete-session';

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
  it('서버가 지우기 전에는 목록에 두고, 지운 뒤에 뺀다', async () => {
    let done!: () => void;
    remove.mockReturnValue(
      new Promise<void>((resolve) => {
        done = resolve;
      }),
    );

    const result = deleteChatSession('b');
    expect(ids()).toEqual(['a', 'b']);

    done();
    expect(await result).toBe(true);
    expect(ids()).toEqual(['a']);
  });

  it('서버 삭제가 실패하면 목록에 그대로 두고 알린다', async () => {
    remove.mockRejectedValue(
      new Error(JSON.stringify({ error: { code: 'RATE_LIMITED' } })),
    );

    expect(await deleteChatSession('b')).toBe(false);
    expect(ids()).toEqual(['a', 'b']);
    expect(toastError).toHaveBeenCalledWith(
      '대화를 삭제하지 못했어요. 다시 시도해 주세요.',
    );
  });

  it('서버에 없는 대화(404)는 지워진 것으로 보고 목록에서 뺀다', async () => {
    remove.mockRejectedValue(
      new Error(JSON.stringify({ error: { code: 'NOT_FOUND' } })),
    );

    expect(await deleteChatSession('a')).toBe(true);
    expect(ids()).toEqual(['b']);
    expect(toastError).not.toHaveBeenCalled();
  });
});

describe('pathAfterDeleting', () => {
  const sessions = [chat('a'), chat('b'), chat('c')];

  it('지우는 대화를 보고 있으면 남은 대화 중 마지막으로, 없으면 새 대화 화면으로 옮긴다', () => {
    expect(pathAfterDeleting('/chat/c', 'c', sessions)).toBe('/chat/b');
    expect(pathAfterDeleting('/chat/a', 'a', [chat('a')])).toBe('/');
  });

  it('다른 화면에 있으면 옮기지 않는다 — 협업방에 있어도 마지막 1:1 대화를 가리키는 currentSessionId에 속지 않는다', () => {
    useChatSessionsStore.setState({ currentSessionId: 'c' });

    expect(pathAfterDeleting('/collab/room-1', 'c', sessions)).toBeNull();
    expect(pathAfterDeleting('/chat/a', 'c', sessions)).toBeNull();
    expect(pathAfterDeleting('/', 'c', sessions)).toBeNull();
  });
});
