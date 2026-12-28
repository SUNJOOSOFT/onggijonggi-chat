// @vitest-environment jsdom
/********************************************************
 파일명 : agent-roles.test.tsx (lib/collab)
 설 명 : 회사가 바꾼 역할 설명(이슈 #535)이 입력창 칩과 대화 상대 목록에 보이고, 못 받으면 기본 설명이 보이는지 본다. 이름과
 멘션은 바뀌지 않아야 한다.
 *********************************************************/

import { cleanup, render, screen, waitFor } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';

import { CollabInput } from '@/components/collab/collab-input';
import { SpeakerList } from '@/components/collab/speaker-panel';
import type { ParticipantManager } from '@/components/collab/use-participant-manager';
import { fetchAgentRoles } from '@/lib/api/agents';
import { AgentRolesProvider } from './agent-roles';

vi.mock('@/lib/api/agents', () => ({ fetchAgentRoles: vi.fn() }));
vi.mock('sonner', () => ({ toast: { error: vi.fn() } }));
vi.mock('next/navigation', () => ({ useRouter: () => ({ push: vi.fn() }) }));

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

function room() {
  render(
    <AgentRolesProvider>
      <SpeakerList
        roster={[]}
        rosterStatus="loaded"
        rosterError={null}
        onReloadRoster={vi.fn()}
        presence={[]}
        manager={{} as ParticipantManager}
        onCall={vi.fn()}
      />
      <CollabInput canSend onSend={() => true} />
    </AgentRolesProvider>,
  );
}
/** 대화 상대 목록과 입력창 칩, 두 곳. */
const callers = (name: string) => screen.queryAllByRole('button', { name });

it('바꾼 설명은 칩과 대화 상대 목록에 함께 보이고, 나머지는 기본 설명이다', async () => {
  vi.mocked(fetchAgentRoles).mockResolvedValue([
    { key: 'fin', role: '자금 검토' },
  ]);
  room();
  await waitFor(() =>
    expect(callers('FIN 부르기 — 자금 검토')).toHaveLength(2),
  );
  expect(callers('LAW 부르기 — 법률·노무 검토')).toHaveLength(2);
  expect(screen.getByTitle('@FIN — 자금 검토')).toBeTruthy();
  expect(fetchAgentRoles).toHaveBeenCalledTimes(1);
});

it('못 받으면 기본 설명을 보인다', async () => {
  vi.mocked(fetchAgentRoles).mockRejectedValue(new Error('404'));
  room();
  await waitFor(() => expect(fetchAgentRoles).toHaveBeenCalled());
  await Promise.resolve();
  expect(callers('FIN 부르기 — 재무 분석')).toHaveLength(2);
});
