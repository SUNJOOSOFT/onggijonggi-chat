// @vitest-environment jsdom

/********************************************************
 파일명 : collab-room-meeting-hidden.test.tsx (components/collab)
 설 명 : 실제 서버에 붙은 방 화면(이슈 #620) — 서버가 준비될 때까지 회의 기록의 버튼과 목록이 보이지 않는지 본다.
 *********************************************************/

import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';

import { fetchCollabThreads, fetchThreadParticipants } from '@/lib/api/collab';
import { listThreadApprovals } from '@/lib/api/thread-approvals';
import { type RoomMessage, initialRoomState } from '@/lib/chat/room-state';
import { useCollabRoom } from '@/lib/collab/use-collab-room';
import { CollabRoom } from './collab-room';

// 주소는 모듈을 읽을 때 정해지므로 import보다 먼저 넣는다.
vi.hoisted(() => {
  process.env.NEXT_PUBLIC_BFF_BASE_URL = 'https://bff.example';
});
vi.mock('@/lib/api/agents', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/lib/api/agents')>()),
  listAgentTenants: () => Promise.reject(new Error('403')),
}));
vi.mock('@/lib/collab/use-mark-read', () => ({ useMarkRead: vi.fn() }));
vi.mock('@/lib/collab/use-collab-room', () => ({ useCollabRoom: vi.fn() }));
vi.mock('@/lib/api/collab', () => ({
  fetchCollabThreads: vi.fn(),
  fetchThreadParticipants: vi.fn(),
}));
vi.mock('@/lib/api/thread-approvals', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/lib/api/thread-approvals')>()),
  listThreadApprovals: vi.fn(),
}));
vi.mock('@/components/sidebar-toggle', () => ({ SidebarToggle: () => null }));
vi.mock('next/navigation', () => ({ useRouter: () => ({ push: vi.fn() }) }));
vi.mock('@/components/theme-toggle', () => ({ ThemeToggle: () => null }));
vi.mock('@/components/thread-documents', () => ({
  ThreadDocumentsProvider: ({ children }: { children: React.ReactNode }) =>
    children,
  ThreadDocumentsButton: () => null,
  ThreadDocumentsPanel: () => null,
}));
vi.mock('@/components/use-scroll-to-bottom', () => ({
  useScrollToBottom: () => [{ current: null }, { current: null }],
}));

const answer = (change: Partial<RoomMessage> = {}): RoomMessage => ({
  id: 'a1',
  seq: 1,
  from: null,
  content: '회의록입니다',
  streaming: false,
  terminalStatus: null,
  turnId: null,
  mine: false,
  citations: [],
  restrictedResultsOmitted: false,
  groundingNotice: null,
  agent: 'sol',
  attachments: [],
  createdAt: null,
  minutes: true,
  ...change,
});

beforeEach(() => {
  vi.mocked(fetchCollabThreads).mockResolvedValue([
    { id: 'room-1', title: '방', status: 'ACTIVE' } as Awaited<
      ReturnType<typeof fetchCollabThreads>
    >[number],
  ]);
  vi.mocked(fetchThreadParticipants).mockResolvedValue([]);
  vi.mocked(listThreadApprovals).mockResolvedValue([]);
});
afterEach(cleanup);

it('회의록 답변에도, 이미 남긴 답변에도, 방 위쪽에도 회의 기록이 보이지 않는다', async () => {
  vi.mocked(useCollabRoom).mockReturnValue({
    state: {
      ...initialRoomState,
      messages: [
        answer(),
        answer({ id: 'a2', meeting: { id: 'm2', status: 'SAVED' } }),
      ],
    },
    connection: 'open',
    caughtUp: true,
    send: vi.fn(() => ({ clientMsgId: 'c1', turnId: 't1' })),
    ask: vi.fn(),
    cancel: vi.fn(),
    cancellableTurnId: null,
    dismissError: vi.fn(),
    dismissNotice: vi.fn(),
    participantsRevision: 0,
    approvalsRevision: 0,
    typing: [],
    setTyping: vi.fn(),
    loadOlder: vi.fn(),
    loadingOlder: false,
    olderFailed: false,
    closed: false,
    unsent: [],
    resendUnsent: vi.fn(),
    discardUnsent: vi.fn(),
    historyFailed: false,
    historyPending: false,
  });
  render(<CollabRoom threadId="room-1" />);
  await screen.findByText('방');
  expect(screen.getAllByText('회의록입니다')).toHaveLength(2);
  // 다른 헤더 버튼은 그대로 있다.
  screen.getByRole('button', { name: '이 방에서 쓰이는 기억' });
  for (const name of [
    '이 회의 기억하기',
    '회의 기록으로 남김',
    '이 방의 회의 기록',
  ])
    expect(screen.queryByRole('button', { name })).toBeNull();
});
