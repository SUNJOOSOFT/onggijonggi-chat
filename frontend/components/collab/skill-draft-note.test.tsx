// @vitest-environment jsdom

/********************************************************
 파일명 : skill-draft-note.test.tsx (components/collab)
 설 명 : 답변 아래 스킬 초안의 확인 문구(이슈 #540) — 저장된 이름으로 그리는지, 관리 화면 링크가 플랫폼 관리자에게만 보이는지를 본다.
 *********************************************************/

import { cleanup, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';

import { listAgentTenants } from '@/lib/api/agents';
import { SkillDraftNote } from './skill-draft-note';

vi.mock('@/lib/api/agents', () => ({ listAgentTenants: vi.fn() }));
const tenants = vi.mocked(listAgentTenants);

const draft = {
  id: 'skill-1',
  tenantKey: 'beta',
  label: '품의 확인',
  waiting: true,
};

afterEach(() => {
  cleanup();
  vi.resetAllMocks();
});

describe('SkillDraftNote', () => {
  it('승인을 기다린다고 알리고, 플랫폼 관리자에게만 관리 화면 링크를 보인다', async () => {
    tenants.mockResolvedValue([]);
    render(
      <>
        <SkillDraftNote draft={draft} />
        <SkillDraftNote draft={{ ...draft, id: 'skill-2', label: '둘째' }} />
      </>,
    );
    screen.getByText(
      /스킬 초안을 만들었어요. 관리자가 승인하면 쓰입니다: '품의 확인'/,
    );
    const links = await screen.findAllByRole('link');
    expect(links.map((link) => link.getAttribute('href'))).toEqual([
      '/admin/knowledge?tab=skills&tenant=beta',
      '/admin/knowledge?tab=skills&tenant=beta',
    ]);
    expect(tenants).toHaveBeenCalledTimes(1);
  });

  it('관리자가 아니면 문구만 보인다', async () => {
    tenants.mockRejectedValue(new Error('403'));
    render(<SkillDraftNote draft={draft} />);
    await waitFor(() => expect(tenants).toHaveBeenCalled());
    await Promise.resolve();
    screen.getByText(/관리자가 승인하면 쓰입니다/);
    expect(screen.queryByRole('link')).toBeNull();
  });

  it('검토가 끝난 초안은 기다린다고 하지 않고 권한도 묻지 않는다', () => {
    render(<SkillDraftNote draft={{ ...draft, waiting: false }} />);
    screen.getByText("관리자가 확인을 마친 스킬 초안이에요: '품의 확인'");
    expect(tenants).not.toHaveBeenCalled();
  });
});
