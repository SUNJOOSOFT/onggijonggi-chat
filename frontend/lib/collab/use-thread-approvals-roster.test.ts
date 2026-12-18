// @vitest-environment jsdom
/********************************************************
 파일명 : use-thread-approvals-roster.test.ts (lib/collab)
 설 명 : 대화 상대 목록이 쓰는 명단 조회(예전 ParticipantsSheet #173의 책임을 이어받은 부분) — 겹친 조회에서 늦은 응답이 최신 목록을 덮지
 않는 것, 404면 참가자가 아니라고 알리는 것, 실패하면 오류 상태가 되고 다시 시도로 회복하는 것을 본다.
 *********************************************************/

import { act, renderHook, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';

import {
  type ThreadParticipant,
  fetchThreadParticipants,
} from '@/lib/api/collab';
import { useThreadApprovals } from './use-thread-approvals';

vi.mock('sonner', () => ({
  toast: Object.assign(vi.fn(), { error: vi.fn() }),
}));
vi.mock('@/lib/api/collab', () => ({ fetchThreadParticipants: vi.fn() }));
vi.mock('@/lib/api/thread-approvals', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/lib/api/thread-approvals')>()),
  listThreadApprovals: vi.fn().mockResolvedValue([]),
}));

const fetchRoster = vi.mocked(fetchThreadParticipants);

function person(subject: string, displayName = subject): ThreadParticipant {
  return {
    subject,
    role: 'MEMBER',
    self: false,
    displayName,
    pending: false,
    workspaceAccess: true,
  };
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((next) => {
    resolve = next;
  });
  return { promise, resolve };
}

function setup(participantsRevision: number, onRosterGone = vi.fn()) {
  return renderHook(
    ({ rev }) =>
      useThreadApprovals('thread-id', {
        revision: 0,
        open: false,
        participantsRevision: rev,
        onOpenRequest: () => {},
        onRosterGone,
      }),
    { initialProps: { rev: participantsRevision } },
  );
}

afterEach(() => {
  vi.clearAllMocks();
});

describe('명단 조회', () => {
  it('겹친 조회에서 늦은 응답이 최신 목록을 덮어쓰지 않는다', async () => {
    const first = deferred<ThreadParticipant[]>();
    const second = deferred<ThreadParticipant[]>();
    fetchRoster
      .mockReturnValueOnce(first.promise)
      .mockReturnValueOnce(second.promise);

    const view = setup(0);
    view.rerender({ rev: 1 });
    await waitFor(() => expect(fetchRoster).toHaveBeenCalledTimes(2));

    await act(async () => {
      second.resolve([person('a', '최신 응답')]);
      await second.promise;
    });
    await waitFor(() =>
      expect(
        view.result.current.participants.map((p) => p.displayName),
      ).toEqual(['최신 응답']),
    );

    await act(async () => {
      first.resolve([person('a', '오래된 응답')]);
      await first.promise;
    });

    expect(view.result.current.participants.map((p) => p.displayName)).toEqual([
      '최신 응답',
    ]);
    expect(view.result.current.rosterStatus).toBe('loaded');
  });

  it('명단을 읽은 뒤 404면 더 이상 참가자가 아니라고 알린다', async () => {
    fetchRoster.mockResolvedValueOnce([person('a')]);
    const onRosterGone = vi.fn();
    const view = setup(0, onRosterGone);
    await waitFor(() =>
      expect(view.result.current.rosterStatus).toBe('loaded'),
    );

    fetchRoster.mockRejectedValueOnce(
      new Error(JSON.stringify({ error: { code: 'NOT_FOUND' } })),
    );
    view.rerender({ rev: 1 });

    await waitFor(() => expect(onRosterGone).toHaveBeenCalledTimes(1));
  });

  it('처음부터 404면(참가자인 적 없는 방) 알리지 않고 다시 읽지도 않는다', async () => {
    fetchRoster.mockRejectedValue(
      new Error(JSON.stringify({ error: { code: 'NOT_FOUND' } })),
    );
    const onRosterGone = vi.fn();
    const view = setup(0, onRosterGone);

    await waitFor(() => expect(view.result.current.rosterStatus).toBe('error'));
    expect(onRosterGone).not.toHaveBeenCalled();
    expect(fetchRoster).toHaveBeenCalledTimes(1);
  });

  it('못 읽은 까닭을 사용자 문구로 알리고, 다시 읽으면 지운다', async () => {
    fetchRoster.mockRejectedValueOnce(
      new Error(JSON.stringify({ error: { code: 'RATE_LIMITED' } })),
    );
    const view = setup(0);
    await waitFor(() =>
      expect(view.result.current.rosterError).toBe(
        '요청이 너무 많아요. 잠시 후 다시 시도해 주세요.',
      ),
    );

    fetchRoster.mockResolvedValueOnce([person('a')]);
    act(() => view.result.current.reloadRoster());
    await waitFor(() =>
      expect(view.result.current.rosterStatus).toBe('loaded'),
    );
    expect(view.result.current.rosterError).toBeNull();
  });

  it('처음 읽기가 실패하면 오류 상태가 되고, 다시 시도하면 회복한다', async () => {
    fetchRoster.mockRejectedValueOnce(new Error('boom'));
    const view = setup(0);
    await waitFor(() => expect(view.result.current.rosterStatus).toBe('error'));

    fetchRoster.mockResolvedValueOnce([person('a')]);
    act(() => view.result.current.reloadRoster());

    await waitFor(() =>
      expect(view.result.current.rosterStatus).toBe('loaded'),
    );
    expect(view.result.current.participants).toHaveLength(1);
  });

  it('한 번 읽은 뒤의 갱신 실패는 옛 목록을 지우지 않는다', async () => {
    fetchRoster.mockResolvedValueOnce([person('a')]);
    const view = setup(0);
    await waitFor(() =>
      expect(view.result.current.rosterStatus).toBe('loaded'),
    );

    fetchRoster.mockRejectedValueOnce(new Error('boom'));
    view.rerender({ rev: 1 });
    await waitFor(() => expect(fetchRoster).toHaveBeenCalledTimes(2));

    expect(view.result.current.rosterStatus).toBe('loaded');
    expect(view.result.current.participants).toHaveLength(1);
  });
});
