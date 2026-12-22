// @vitest-environment jsdom

/********************************************************
 파일명 : sidebar-collab-rooms.test.tsx (components/collab)
 설 명 : 사이드바 협업방 목록의 표시·재조회와 안 읽은 메시지 배지(이슈 #236)를 본다.
 *********************************************************/

import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import { cloneElement } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as api from '@/lib/api/collab';
import { notifyRateLimited, resetRateLimitForTest } from '@/lib/api/rate-limit';
import { fetchUnreadCounts } from '@/lib/api/thread-read';
import { UNREAD_POLL_MS } from '@/lib/collab/use-unread-counts';
import { SidebarCollabRooms } from './sidebar-collab-rooms';

let pathname = '/collab';
vi.mock('next/navigation', () => ({ usePathname: () => pathname }));
vi.mock('@/components/ui/sidebar', () => ({
  SidebarMenu: ({ children }: { children?: React.ReactNode }) => (
    <ul>{children}</ul>
  ),
  SidebarMenuItem: ({ children }: { children?: React.ReactNode }) => (
    <li>{children}</li>
  ),
  // 실제 SidebarMenuButton은 asChild일 때 속성을 자식(링크)에 합친다.
  SidebarMenuButton: ({
    children,
    asChild,
    isActive: _isActive,
    size: _size,
    ...rest
  }: Record<string, unknown> & { children?: React.ReactElement }) =>
    asChild && children ? (
      cloneElement(children, rest)
    ) : (
      <div {...(rest as object)}>{children}</div>
    ),
  useSidebar: () => ({ setOpenMobile: vi.fn() }),
}));
vi.mock('@/lib/api/collab', () => ({
  fetchCollabThreads: vi.fn(),
  fetchWorkspaces: vi.fn(),
}));
vi.mock('@/lib/api/thread-read', () => ({ fetchUnreadCounts: vi.fn() }));

const room = (id: string, title: string, workspaceId: string | null = null) =>
  ({
    id,
    title,
    workspaceId,
    participants: ['김'],
  }) as unknown as api.CollabThreadSummary;

beforeEach(() => {
  pathname = '/collab';
  vi.mocked(api.fetchCollabThreads).mockResolvedValue([
    room('r1', '첫 방'),
    room('r2', '둘째 방'),
  ]);
  vi.mocked(api.fetchWorkspaces).mockResolvedValue([]);
  vi.mocked(fetchUnreadCounts).mockResolvedValue(new Map());
});
afterEach(() => {
  cleanup();
  resetRateLimitForTest();
  vi.clearAllMocks();
});

describe('사이드바 협업방 목록', () => {
  it('워크스페이스가 비어 있어도 방을 평면으로 보인다', async () => {
    render(<SidebarCollabRooms />);
    expect(await screen.findByText('첫 방')).toBeTruthy();
    expect(screen.getByText('둘째 방')).toBeTruthy();
  });

  it('워크스페이스만 못 불러와도 방을 평면으로 보인다', async () => {
    vi.mocked(api.fetchWorkspaces).mockRejectedValue(new Error('boom'));
    render(<SidebarCollabRooms />);
    expect(await screen.findByText('첫 방')).toBeTruthy();
  });

  it('방 목록을 못 불러오면 아무것도 그리지 않는다', async () => {
    vi.mocked(api.fetchCollabThreads).mockRejectedValue(new Error('boom'));
    const { container } = render(<SidebarCollabRooms />);
    await waitFor(() => expect(api.fetchCollabThreads).toHaveBeenCalled());
    expect(container.querySelector('a')).toBeNull();
  });

  it('요청 한도(429)로 못 불러왔으면 한도가 풀린 뒤 다시 불러온다(이슈 #442)', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    vi.mocked(api.fetchCollabThreads).mockRejectedValueOnce(new Error('429'));
    const { container } = render(<SidebarCollabRooms />);
    await waitFor(() =>
      expect(api.fetchCollabThreads).toHaveBeenCalledTimes(1),
    );
    expect(container.querySelector('a')).toBeNull();

    act(() => notifyRateLimited('0', 'read'));
    await act(async () => {
      vi.advanceTimersByTime(1_000);
    });

    expect(await screen.findByText('첫 방')).toBeTruthy();
    vi.useRealTimers();
  });

  it('지금 보는 방에만 aria-current를 단다', async () => {
    pathname = '/collab/r2';
    render(<SidebarCollabRooms />);
    const current = (await screen.findByText('둘째 방')).closest('a');
    expect(current?.getAttribute('aria-current')).toBe('page');
    expect(
      screen.getByText('첫 방').closest('a')?.getAttribute('aria-current'),
    ).toBeNull();
  });
});

describe('안 읽은 메시지 배지(이슈 #236)', () => {
  const badgeOf = (title: string) =>
    screen.getByText(title).parentElement?.querySelector('.tabular-nums')
      ?.textContent ?? null;

  it('안 읽은 방에만 수를 보이고 99를 넘으면 99+로 줄인다', async () => {
    vi.mocked(fetchUnreadCounts).mockResolvedValue(
      new Map([
        ['r1', 3],
        ['r2', 100],
      ]),
    );
    render(<SidebarCollabRooms />);
    await screen.findByText('첫 방');
    await waitFor(() => expect(badgeOf('첫 방')).toBe('안 읽은 메시지 3'));
    expect(badgeOf('둘째 방')).toBe('안 읽은 메시지 99+');
  });

  it('지금 보는 방에는 붙이지 않는다', async () => {
    pathname = '/collab/r1';
    vi.mocked(fetchUnreadCounts).mockResolvedValue(
      new Map([
        ['r1', 3],
        ['r2', 1],
      ]),
    );
    render(<SidebarCollabRooms />);
    await screen.findByText('첫 방');
    await waitFor(() => expect(badgeOf('둘째 방')).toBe('안 읽은 메시지 1'));
    expect(badgeOf('첫 방')).toBeNull();
  });

  it('접은 폴더에는 안에 있는 방의 합을 붙인다', async () => {
    vi.mocked(api.fetchWorkspaces).mockResolvedValue([
      { id: 'hr', parentId: null, name: '인사팀', kind: 'ORG', depth: 1 },
      { id: 'w', parentId: 'hr', name: '채용', kind: 'WORK', depth: 2 },
    ]);
    vi.mocked(api.fetchCollabThreads).mockResolvedValue([
      room('r1', '첫 방', 'hr'),
      room('r2', '둘째 방', 'w'),
    ]);
    vi.mocked(fetchUnreadCounts).mockResolvedValue(
      new Map([
        ['r1', 2],
        ['r2', 3],
      ]),
    );
    render(<SidebarCollabRooms />);
    await screen.findByText('첫 방');
    await waitFor(() => expect(badgeOf('첫 방')).toBe('안 읽은 메시지 2'));
    expect(badgeOf('인사팀')).toBeNull();
    fireEvent.click(screen.getByText('인사팀'));
    expect(badgeOf('인사팀')).toBe('안 읽은 메시지 5');
  });

  it('가만히 있어도 주기적으로 다시 묻고, 못 읽으면 마지막 수를 둔다', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    vi.mocked(fetchUnreadCounts).mockResolvedValueOnce(new Map([['r1', 1]]));
    render(<SidebarCollabRooms />);
    await screen.findByText('첫 방');
    await waitFor(() => expect(badgeOf('첫 방')).toBe('안 읽은 메시지 1'));

    vi.mocked(fetchUnreadCounts).mockRejectedValueOnce(new Error('boom'));
    await act(async () => {
      vi.advanceTimersByTime(UNREAD_POLL_MS);
    });
    expect(badgeOf('첫 방')).toBe('안 읽은 메시지 1');

    vi.mocked(fetchUnreadCounts).mockResolvedValueOnce(new Map([['r1', 2]]));
    await act(async () => {
      vi.advanceTimersByTime(UNREAD_POLL_MS);
    });
    expect(badgeOf('첫 방')).toBe('안 읽은 메시지 2');
    vi.useRealTimers();
  });
});
