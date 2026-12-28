// @vitest-environment jsdom
/********************************************************
 파일명 : app-sidebar.test.tsx (components)
 설 명 : 사이드바의 관리 메뉴가 권한에 맞게 보이는지 본다(이슈 #535). 전문가 지침은 플랫폼 관리자만 쓰므로, 워크스페이스 관리
 권한만 있는 사람에게는 권한 관리만 보인다.
 *********************************************************/

import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, beforeAll, expect, it, vi } from 'vitest';

import { managementAccess } from '@/lib/api/rbac-management';
import { AppSidebar } from './app-sidebar';
import { SidebarProvider } from './ui/sidebar';

vi.mock('@/lib/api/rbac-management', () => ({ managementAccess: vi.fn() }));
vi.mock('@/lib/api/chat', () => ({
  fetchChatSessions: vi.fn().mockResolvedValue([]),
}));
vi.mock('@/components/collab/sidebar-collab-rooms', () => ({
  SidebarCollabRooms: () => null,
}));
vi.mock('next/navigation', () => ({
  usePathname: () => '/',
  useRouter: () => ({ push: vi.fn(), refresh: vi.fn() }),
}));

beforeAll(() => {
  // jsdom에는 화면 폭 조회가 없다.
  window.matchMedia = vi.fn().mockReturnValue({
    matches: false,
    addEventListener: vi.fn(),
    removeEventListener: vi.fn(),
  });
});
afterEach(cleanup);

it.each([
  { platform: true, link: 1 },
  { platform: false, link: 0 },
])(
  '플랫폼 관리자($platform)에게만 전문가 지침 메뉴를 보인다',
  async ({ platform, link }) => {
    vi.mocked(managementAccess).mockResolvedValue({
      workspace: true,
      platform,
    });
    render(
      <SidebarProvider>
        <AppSidebar />
      </SidebarProvider>,
    );
    await screen.findByRole('link', { name: '권한 관리' });
    expect(screen.queryAllByRole('link', { name: '전문가 지침' })).toHaveLength(
      link,
    );
  },
);
