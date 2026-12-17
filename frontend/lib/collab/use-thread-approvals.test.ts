// @vitest-environment jsdom

/********************************************************
 파일명 : use-thread-approvals.test.ts (lib/collab)
 설 명 : 방에 들어올 때 참여자 명단이나 승인 목록 조회가 한 번 실패해도, 뒤에 오는 승인 요청 토스트가 뜨고
 요청자 이름이 보이는지 본다(이슈 #442 완료 기준 ③).
 *********************************************************/

import type { ThreadApproval } from '@/lib/api/thread-approvals';
import { act, renderHook, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useThreadApprovals } from './use-thread-approvals';

const THREAD = 'thread-1';

const mocks = vi.hoisted(() => ({
  fetchThreadParticipants: vi.fn(),
  listThreadApprovals: vi.fn(),
  toast: vi.fn(),
}));

vi.mock('@/lib/api/collab', () => ({
  fetchThreadParticipants: mocks.fetchThreadParticipants,
}));
vi.mock('@/lib/api/thread-approvals', () => ({
  listThreadApprovals: mocks.listThreadApprovals,
}));
vi.mock('sonner', () => ({ toast: mocks.toast }));

const approval = (
  id: string,
  overrides: Partial<ThreadApproval> = {},
): ThreadApproval => ({
  id,
  messageId: 'm1',
  requesterSubject: 'sujin',
  targetSubject: 'minho',
  status: 'PENDING',
  reason: null,
  createdAt: new Date().toISOString(),
  completedAt: null,
  canDecide: true,
  ...overrides,
});

const participants = [
  { subject: 'sujin', displayName: '수진', self: false },
  { subject: 'minho', displayName: '민호', self: true },
];

const options = (revision: number) => ({
  revision,
  open: true,
  participantsRevision: 0,
  onOpenRequest: vi.fn(),
});

beforeEach(() => {
  vi.useFakeTimers({ shouldAdvanceTime: true });
  mocks.fetchThreadParticipants.mockReset();
  mocks.listThreadApprovals.mockReset();
  mocks.toast.mockReset();
});
afterEach(() => vi.useRealTimers());

describe('useThreadApprovals — 진입 조회 실패', () => {
  it('참여자 명단 조회가 한 번 실패해도 다시 읽어 요청자 이름이 보인다', async () => {
    mocks.fetchThreadParticipants
      .mockRejectedValueOnce(new Error('429'))
      .mockResolvedValue(participants);
    mocks.listThreadApprovals.mockResolvedValue([]);

    const { result } = renderHook(() => useThreadApprovals(THREAD, options(0)));
    await waitFor(() =>
      expect(mocks.fetchThreadParticipants).toHaveBeenCalledTimes(1),
    );
    expect(result.current.nameOf('sujin')).toBe('sujin');

    await act(async () => {
      await vi.advanceTimersByTimeAsync(3_100);
    });

    await waitFor(() => expect(result.current.nameOf('sujin')).toBe('수진'));
  });

  it('승인 목록 첫 조회가 실패해도 다시 읽고, 그 사이 들어온 요청은 토스트로 알린다', async () => {
    mocks.fetchThreadParticipants.mockResolvedValue(participants);
    mocks.listThreadApprovals
      .mockRejectedValueOnce(new Error('429'))
      // 재시도에서 성공한 첫 목록 — 방에 들어온 뒤 만든 요청이 들어 있다.
      .mockResolvedValue([approval('a')]);

    renderHook(() => useThreadApprovals(THREAD, options(0)));
    await waitFor(() =>
      expect(mocks.listThreadApprovals).toHaveBeenCalledTimes(1),
    );
    expect(mocks.toast).not.toHaveBeenCalled();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(3_100);
    });

    await waitFor(() => expect(mocks.toast).toHaveBeenCalledTimes(1));
    expect(mocks.toast.mock.calls[0][0]).toContain(
      '수진님이 승인을 요청했습니다',
    );
  });

  it('방에 들어오기 전부터 쌓여 있던 대기 요청은 첫 조회가 실패했다 성공해도 알리지 않는다', async () => {
    mocks.fetchThreadParticipants.mockResolvedValue(participants);
    mocks.listThreadApprovals
      .mockRejectedValueOnce(new Error('429'))
      .mockResolvedValue([
        approval('old', { createdAt: '2020-01-01T00:00:00Z' }),
      ]);

    renderHook(() => useThreadApprovals(THREAD, options(0)));
    await waitFor(() =>
      expect(mocks.listThreadApprovals).toHaveBeenCalledTimes(1),
    );
    await act(async () => {
      await vi.advanceTimersByTimeAsync(3_100);
    });
    await waitFor(() =>
      expect(mocks.listThreadApprovals).toHaveBeenCalledTimes(2),
    );

    expect(mocks.toast).not.toHaveBeenCalled();
  });
});
