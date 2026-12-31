// @vitest-environment jsdom

/********************************************************
 파일명 : collab-room-meeting.test.tsx (components/collab)
 설 명 : 방 화면에 붙은 회의 기록(이슈 #620) — 회의록 답변에만 버튼이 보이고, 남기면 표시가 바뀌며, 연결이 늦어도 열린 창을 지키는지 본다.
 *********************************************************/

import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';

import { fetchCollabThreads, fetchThreadParticipants } from '@/lib/api/collab';
import { listMeetings, saveMeeting, startMeeting } from '@/lib/api/meetings';
import { listThreadApprovals } from '@/lib/api/thread-approvals';
import { type RoomMessage, initialRoomState } from '@/lib/chat/room-state';
import { useCollabRoom } from '@/lib/collab/use-collab-room';
import { CollabRoom } from './collab-room';
import {
  draftLine,
  meeting,
  savedLine,
  savedMeeting,
} from './meeting-test-data';

vi.mock('sonner', () => ({
  toast: Object.assign(vi.fn(), { success: vi.fn(), error: vi.fn() }),
}));
vi.mock('@/lib/api/meetings', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/lib/api/meetings')>()),
  listMeetings: vi.fn(),
  startMeeting: vi.fn(),
  readMeeting: vi.fn(),
  saveMeeting: vi.fn(),
}));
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

function room(
  messages: RoomMessage[],
  connection: 'open' | 'reconnecting' | 'stalled' = 'open',
) {
  vi.mocked(useCollabRoom).mockReturnValue({
    state: { ...initialRoomState, messages },
    connection,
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
  return <CollabRoom threadId="room-1" />;
}
const threads = (status: 'ACTIVE' | 'LOCKED') =>
  vi
    .mocked(fetchCollabThreads)
    .mockResolvedValue([
      { id: 'room-1', title: '방', status } as Awaited<
        ReturnType<typeof fetchCollabThreads>
      >[number],
    ]);
const START = '이 회의 기억하기';
const SAVED = '회의 기록으로 남김';
const button = (name: string) => screen.queryByRole('button', { name });

beforeEach(() => {
  vi.resetAllMocks();
  threads('ACTIVE');
  vi.mocked(fetchThreadParticipants).mockResolvedValue([]);
  vi.mocked(listThreadApprovals).mockResolvedValue([]);
  vi.mocked(listMeetings).mockResolvedValue([]);
});
afterEach(cleanup);

it('회의록 답변에만 버튼을 두고, 남긴 답변에는 남겼다고 보인다', async () => {
  render(
    room([
      answer(),
      answer({ id: 'a2', minutes: false }),
      answer({ id: 'a3', meeting: { id: 'm3', status: 'DRAFTED' } }),
      answer({ id: 'a4', meeting: { id: 'm4', status: 'SAVED' } }),
    ]),
  );
  await screen.findByText('방');
  expect(screen.getAllByRole('button', { name: START })).toHaveLength(2);
  expect(screen.getAllByRole('button', { name: SAVED })).toHaveLength(1);
});

it('남기면 같은 버튼이 남겼다고 바뀌고 초점이 돌아온다', async () => {
  vi.mocked(startMeeting).mockResolvedValue(
    meeting({ draft: [draftLine('d1')] }),
  );
  vi.mocked(saveMeeting).mockResolvedValue(savedMeeting([savedLine('l1')]));
  render(room([answer()]));
  await screen.findByText('방');
  const opener = button(START) as HTMLElement;
  opener.focus();
  fireEvent.click(opener);
  fireEvent.click(await screen.findByRole('button', { name: '남기기' }));
  await waitFor(() => expect(button(SAVED)).toBe(opener));
  expect(startMeeting).toHaveBeenCalledWith('room-1', 'a1');
  await waitFor(() => expect(document.activeElement).toBe(opener));
});

it('잠긴 방에서는 새로 만들 수 없고 남긴 표시만 보인다', async () => {
  threads('LOCKED');
  render(
    room([
      answer(),
      answer({ id: 'a4', meeting: { id: 'm4', status: 'SAVED' } }),
    ]),
  );
  await waitFor(() => expect(button(START)).toBeNull());
  expect(button(SAVED)).not.toBeNull();
  // 남긴 표시를 누르면 목록이 그 기록으로 열린다.
  vi.mocked(listMeetings).mockResolvedValue([
    savedMeeting([savedLine('l1')], { id: 'm4', answerId: 'a4' }),
  ]);
  fireEvent.click(button(SAVED) as HTMLElement);
  const card = await screen.findByRole('region');
  await waitFor(() => expect(document.activeElement).toBe(card));
  screen.getByText('잠기거나 보관된 방이라 회의 기록은 보기만 할 수 있어요.');
});

it('연결이 늦어도 열린 창은 닫히지 않는다', async () => {
  vi.mocked(startMeeting).mockResolvedValue(
    meeting({ draft: [draftLine('d1')] }),
  );
  const { rerender } = render(room([answer()]));
  await screen.findByText('방');
  fireEvent.click(button(START) as HTMLElement);
  await screen.findByRole('button', { name: '남기기' });
  rerender(room([answer()], 'stalled'));
  screen.getByRole('alertdialog');
  fireEvent.click(button('취소') as HTMLElement);
  await screen.findByText('방에 연결하지 못했습니다');
});

it('잘 연결됐을 때의 글만 좁은 화면에서 감춘다', async () => {
  const { rerender } = render(room([answer()]));
  await screen.findByText('방');
  screen.getByRole('button', { name: '이 방의 회의 기록' });
  expect(screen.getByText('연결됨').className).toContain('hidden sm:inline');
  rerender(room([answer()], 'reconnecting'));
  expect(screen.getByText('다시 연결하는 중…').className).not.toContain(
    'hidden',
  );
});
