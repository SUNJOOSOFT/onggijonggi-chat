// @vitest-environment jsdom

import { cleanup, render, screen, waitFor } from '@testing-library/react';
import { cloneElement } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as api from '@/lib/api/collab';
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
});
afterEach(() => {
  cleanup();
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
