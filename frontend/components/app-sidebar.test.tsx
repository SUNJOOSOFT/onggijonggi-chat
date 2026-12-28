// @vitest-environment jsdom
/********************************************************
 파일명 : app-sidebar.test.tsx (components)
 설 명 : 사이드바의 관리 메뉴가 권한에 맞게 보이는지 본다(이슈 #535·#538·#546). 전문가 지식 관리는 플랫폼 관리자만 쓰고, 권한 기능이 꺼진
 배포에서도 보여야 해 권한 관리와 따로 판정한다.
 *********************************************************/

import { cleanup, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeAll, expect, it, vi } from 'vitest';

import { fetchAuditTenants } from '@/lib/api/knowledge-audit';
import { managementAccess } from '@/lib/api/rbac-management';
import { AppSidebar } from './app-sidebar';
import { SidebarProvider } from './ui/sidebar';

vi.mock('@/lib/api/rbac-management', () => ({ managementAccess: vi.fn() }));
vi.mock('@/lib/api/knowledge-audit', () => ({ fetchAuditTenants: vi.fn() }));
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

const off = { workspace: false, platform: false };
const open = () =>
  render(
    <SidebarProvider>
      <AppSidebar />
    </SidebarProvider>,
  );
const knowledge = () =>
  screen.queryByRole<HTMLAnchorElement>('link', { name: '전문가 지식 관리' });
const audit = () => screen.queryByRole('link', { name: '지식 감사' });

it('권한 기능이 꺼진 배포에서도 플랫폼 관리자에게는 전문가 지식 관리를 보인다', async () => {
  vi.mocked(managementAccess).mockResolvedValue(off);
  vi.mocked(fetchAuditTenants).mockResolvedValue({
    manages: true,
    tenants: [],
  });
  open();
  await waitFor(() =>
    expect(knowledge()?.getAttribute('href')).toBe('/admin/knowledge'),
  );
  expect(audit()?.getAttribute('href')).toBe('/admin/knowledge-audit');
  expect(screen.queryByRole('link', { name: '권한 관리' })).toBeNull();
});

it('권한 관리 판정이 실패해도 전문가 지식 관리는 보인다', async () => {
  vi.mocked(managementAccess).mockRejectedValue(new Error('장애'));
  vi.mocked(fetchAuditTenants).mockResolvedValue({
    manages: true,
    tenants: [],
  });
  open();
  await waitFor(() => expect(knowledge()).not.toBeNull());
});

it('워크스페이스 관리 권한만 있으면 권한 관리만 보인다', async () => {
  vi.mocked(managementAccess).mockResolvedValue({ ...off, workspace: true });
  vi.mocked(fetchAuditTenants).mockRejectedValue(new Error('403'));
  open();
  await screen.findByRole('link', { name: '권한 관리' });
  expect(knowledge()).toBeNull();
  expect(audit()).toBeNull();
});

it('판정을 받기 전에는 보이지 않는다', async () => {
  vi.mocked(managementAccess).mockResolvedValue({ ...off, platform: true });
  vi.mocked(fetchAuditTenants).mockReturnValue(new Promise(() => {}));
  open();
  await screen.findByRole('link', { name: '권한 관리' });
  expect(knowledge()).toBeNull();
  expect(audit()).toBeNull();
});

it('지식 감사자에게는 지식 감사만 보인다', async () => {
  vi.mocked(managementAccess).mockResolvedValue(off);
  vi.mocked(fetchAuditTenants).mockResolvedValue({
    manages: false,
    tenants: [],
  });
  open();
  await waitFor(() => expect(audit()).not.toBeNull());
  expect(knowledge()).toBeNull();
});
