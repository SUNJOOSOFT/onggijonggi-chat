// @vitest-environment jsdom
/********************************************************
 파일명 : knowledge-admin.test.tsx (components/permissions)
 설 명 : 전문가 지식 관리 화면의 틀(이슈 #538) — 탭과 주소, 탭을 오가도 남는 회사, 저장하지 않은 글이 있을 때의 탭 이동, 예전 주소.
 *********************************************************/

import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import { redirect } from 'next/navigation';
import { useState, useSyncExternalStore } from 'react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';

import AgentsPage from '@/app/(chat)/admin/agents/page';
import { listAgentTenants } from '@/lib/api/agents';
import { RbacApiError } from '@/lib/api/rbac-management';
import { KnowledgeAdmin } from './knowledge-admin';

const address = vi.hoisted(() => ({
  query: '',
  changed: () => {},
  replace: vi.fn(),
}));
vi.mock('next/navigation', () => ({
  redirect: vi.fn(),
  usePathname: () => '/admin/knowledge',
  useRouter: () => ({ replace: address.replace }),
  useSearchParams: () =>
    new URLSearchParams(
      useSyncExternalStore(
        (changed) => {
          address.changed = changed;
          return () => {};
        },
        () => address.query,
      ),
    ),
}));
vi.mock('@/lib/api/agents', () => ({ listAgentTenants: vi.fn() }));
vi.mock('@/components/sidebar-toggle', () => ({ SidebarToggle: () => null }));
vi.mock('./agent-instructions-admin', () => ({
  AgentInstructions: ({
    tenantKey,
    onDirty,
  }: {
    tenantKey: string;
    onDirty: (key: string, dirty: boolean) => void;
  }) => (
    <button type="button" onClick={() => onDirty('fin', true)}>
      지침 화면 {tenantKey}
    </button>
  ),
}));
vi.mock('./knowledge-documents', () => ({
  // 실제 화면처럼 처음 받은 회사의 상태를 품는다 — 회사를 바꿀 때 새로 열지 않으면 앞 회사가 남는다.
  KnowledgeDocuments: ({ tenant }: { tenant: { name: string } }) => {
    const [opened] = useState(tenant.name);
    return <p>서류철 화면 {opened}</p>;
  },
}));
vi.mock('./knowledge-skills', () => ({
  KnowledgeSkills: ({
    tenant,
    onDirty,
    mayLeave,
  }: {
    tenant: { name: string };
    onDirty: (key: string, dirty: boolean) => void;
    mayLeave: () => boolean;
  }) => (
    <>
      <p>스킬 화면 {tenant.name}</p>
      <button type="button" onClick={() => onDirty('skill', true)}>
        쓰기
      </button>
      <button type="button" onClick={mayLeave}>
        조직 바꾸기
      </button>
    </>
  ),
}));
vi.mock('./knowledge-memories', () => ({
  useMemoryCounts: (tenantKey: string) => [
    tenantKey === 'beta' ? { waiting: 3, nodes: {} } : null,
    vi.fn(),
  ],
  KnowledgeMemories: ({
    tenant,
    initialView,
  }: { tenant: { name: string }; initialView: string | null }) => (
    <p>
      기억 화면 {tenant.name}
      {initialView && ` ${initialView}`}
    </p>
  ),
}));

const tab = (name: string) => screen.getByRole('tab', { name });

beforeEach(() => {
  address.query = '';
  address.replace.mockReset().mockImplementation((url: string) => {
    address.query = url.split('?')[1];
    address.changed();
  });
  vi.mocked(listAgentTenants).mockResolvedValue([
    { key: 'acme', name: '에이스' },
    { key: 'beta', name: '베타' },
  ]);
});
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

it('기본은 지침이고, 탭을 바꾸면 주소가 바뀌며 고른 회사는 그대로다', async () => {
  render(<KnowledgeAdmin />);
  await screen.findByText('지침 화면 acme');
  expect(tab('지침').getAttribute('aria-selected')).toBe('true');
  fireEvent.change(screen.getByLabelText(/회사/), {
    target: { value: 'beta' },
  });
  screen.getByText('지침 화면 beta');

  fireEvent.click(tab('서류철'));
  await screen.findByText('서류철 화면 베타');
  expect(address.replace).toHaveBeenCalledWith(
    '/admin/knowledge?tab=documents',
    { scroll: false },
  );

  fireEvent.change(screen.getByLabelText(/회사/), {
    target: { value: 'acme' },
  });
  await screen.findByText('서류철 화면 에이스');
  fireEvent.change(screen.getByLabelText(/회사/), {
    target: { value: 'beta' },
  });

  fireEvent.keyDown(tab('서류철'), { key: 'ArrowRight' });
  await screen.findByText('스킬 화면 베타');
  fireEvent.keyDown(tab('스킬'), { key: 'ArrowRight' });
  await screen.findByText('기억 화면 베타');
  // 처리할 것의 수가 탭 이름에 붙는다.
  fireEvent.keyDown(tab('기억 3'), { key: 'ArrowRight' });
  await screen.findByText('지침 화면 beta');
});

it('주소가 고른 회사로 열고, 모르는 회사면 첫 회사를 연다', async () => {
  address.query = 'tab=skills&tenant=beta';
  render(<KnowledgeAdmin />);
  await screen.findByText('스킬 화면 베타');
  cleanup();
  address.query = 'tab=skills&tenant=gone';
  render(<KnowledgeAdmin />);
  await screen.findByText('스킬 화면 에이스');
});

it('주소의 탭으로 열고, 모르는 탭이면 지침을 연다', async () => {
  address.query = 'tab=documents';
  render(<KnowledgeAdmin />);
  await screen.findByText('서류철 화면 에이스');
  cleanup();
  address.query = 'tab=skills';
  render(<KnowledgeAdmin />);
  await screen.findByText('스킬 화면 에이스');
  cleanup();
  address.query = 'tab=memories';
  render(<KnowledgeAdmin />);
  await screen.findByText('기억 화면 에이스');
  tab('기억');
  cleanup();
  address.query = 'tab=memories&tenant=beta&view=ended';
  render(<KnowledgeAdmin />);
  await screen.findByText('기억 화면 베타 ended');
  for (const company of ['acme', 'beta'])
    fireEvent.change(screen.getByLabelText(/회사/), {
      target: { value: company },
    });
  await screen.findByText('기억 화면 베타');
  cleanup();
  address.query = 'tab=unknown';
  render(<KnowledgeAdmin />);
  await screen.findByText('지침 화면 acme');
});

it('저장하지 않은 글이 있으면 탭을 바꾸기 전에 묻고, 거절하면 그대로 있는다', async () => {
  const ask = vi.spyOn(window, 'confirm').mockReturnValue(false);
  render(<KnowledgeAdmin />);
  fireEvent.click(await screen.findByText('지침 화면 acme'));

  fireEvent.click(tab('서류철'));
  fireEvent.keyDown(tab('지침'), { key: 'ArrowRight' });
  expect(ask).toHaveBeenCalledTimes(2);
  expect(address.replace).not.toHaveBeenCalled();
  screen.getByText('지침 화면 acme');

  ask.mockReturnValue(true);
  fireEvent.click(tab('서류철'));
  await screen.findByText('서류철 화면 에이스');
});

it('쓰던 스킬이 있으면 회사와 탭, 조직을 바꾸기 전에 묻는다', async () => {
  const ask = vi.spyOn(window, 'confirm').mockReturnValue(false);
  address.query = 'tab=skills';
  render(<KnowledgeAdmin />);
  fireEvent.click(await screen.findByText('조직 바꾸기'));
  expect(ask).not.toHaveBeenCalled();
  fireEvent.click(screen.getByText('쓰기'));

  fireEvent.click(tab('지침'));
  fireEvent.change(screen.getByLabelText(/회사/), {
    target: { value: 'beta' },
  });
  fireEvent.click(screen.getByText('조직 바꾸기'));
  expect(ask).toHaveBeenCalledTimes(3);
  screen.getByText('스킬 화면 에이스');
});

it('플랫폼 관리자가 아니면 이유만 보이고 회사도 탭도 나오지 않는다', async () => {
  vi.mocked(listAgentTenants).mockRejectedValue(
    new RbacApiError(403, '권한 없음'),
  );
  render(<KnowledgeAdmin />);
  await waitFor(() =>
    expect(screen.getByRole('alert').textContent).toContain('권한 없음'),
  );
  expect(screen.queryByRole('tab')).toBeNull();
});

it('예전 주소는 지침 탭으로 보낸다', () => {
  AgentsPage();
  expect(redirect).toHaveBeenCalledWith('/admin/knowledge?tab=instructions');
});

it('지식 감사에서 넘어오면 보던 회사로 열고, 모르는 회사면 첫 회사를 연다', async () => {
  address.query = 'tab=documents&tenant=beta';
  render(<KnowledgeAdmin />);
  await screen.findByText('서류철 화면 베타');
  cleanup();
  address.query = 'tab=documents&tenant=gone';
  render(<KnowledgeAdmin />);
  await screen.findByText('서류철 화면 에이스');
});
