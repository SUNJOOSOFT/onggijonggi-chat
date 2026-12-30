// @vitest-environment jsdom

/********************************************************
 파일명 : collab-room-memory.test.tsx (components/collab)
 설 명 : 답변 아래의 기억 확인 문구와 [취소](이슈 #541). 방 화면에 실제로 붙는지와, 취소 성공·실패 뒤의 모습을 본다.
 *********************************************************/

import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import { toast } from 'sonner';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { fetchCollabThreads, fetchThreadParticipants } from '@/lib/api/collab';
import { listThreadApprovals } from '@/lib/api/thread-approvals';
import { cancelThreadMemory } from '@/lib/api/thread-memories';
import { type RoomMessage, initialRoomState } from '@/lib/chat/room-state';
import { useCollabRoom } from '@/lib/collab/use-collab-room';
import type { SavedMemory, SkillDraft } from '@/lib/transport/frames';
import { CollabRoom } from './collab-room';

vi.mock('sonner', () => ({
  toast: Object.assign(vi.fn(), { success: vi.fn(), error: vi.fn() }),
}));
vi.mock('@/lib/api/thread-memories', () => ({ cancelThreadMemory: vi.fn() }));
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

const cancelMemory = vi.mocked(cancelThreadMemory);

function memory(change: Partial<SavedMemory> = {}): SavedMemory {
  return {
    id: 'mem-1',
    agent: 'fin',
    nodeName: '재무팀',
    fact: '품의 기준은 500만 원이다',
    status: 'CONFIRMED',
    cancellable: true,
    ...change,
  };
}

function open(memories: SavedMemory[], change: Partial<RoomMessage> = {}) {
  const answer: RoomMessage = {
    id: 'a1',
    seq: 1,
    from: null,
    content: '알겠습니다',
    streaming: false,
    terminalStatus: null,
    turnId: null,
    mine: false,
    citations: [],
    restrictedResultsOmitted: false,
    groundingNotice: null,
    agent: 'fin',
    attachments: [],
    createdAt: null,
    memories,
    ...change,
  };
  vi.mocked(useCollabRoom).mockReturnValue({
    state: { ...initialRoomState, messages: [answer] },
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
}

const skillDraft: SkillDraft = {
  id: 'd1',
  tenantKey: 'acme',
  label: '품의 확인',
  waiting: true,
};
const line = () => screen.getByRole('list', { name: '저장한 기억' });
const cancelButton = () =>
  screen.queryByRole('button', { name: /^(기억|함께 쓰기 요청) 취소: / });

beforeEach(() => {
  vi.mocked(fetchCollabThreads).mockResolvedValue([]);
  vi.mocked(fetchThreadParticipants).mockResolvedValue([]);
  vi.mocked(listThreadApprovals).mockResolvedValue([]);
});
afterEach(() => {
  cleanup();
  vi.resetAllMocks();
});

describe('CollabRoom — 저장한 기억(이슈 #541)', () => {
  it('상태마다 정해진 문구를 보이고, 서버가 허용한 것에만 취소를 단다', () => {
    open([
      memory({ agents: ['fin', 'law'] }),
      memory({ id: 'mem-2', agent: 'common', cancellable: false }),
      memory({ id: 'mem-3', status: 'CANDIDATE', cancellable: false }),
      memory({ id: 'mem-4', status: 'CANCELLED', cancellable: false }),
      memory({ id: 'mem-5', status: 'NEW_STATE', cancellable: false }),
      memory({
        id: 'mem-6',
        status: 'CANDIDATE',
        secret: true,
        cancellable: false,
      }),
    ]);

    const items = [...line().children].map((item) => item.textContent);
    expect(items).toEqual([
      "📝 FIN · LAW 기억 · 재무팀 범위로 저장했어요: '품의 기준은 500만 원이다'취소",
      "📝 공통 기억 · 재무팀 범위로 저장했어요: '품의 기준은 500만 원이다'",
      "관리자 확인이 필요해요. 요청을 남겼어요: '품의 기준은 500만 원이다'",
      "취소한 기억이에요: '품의 기준은 500만 원이다'",
      "지금은 쓰지 않는 기억이에요: '품의 기준은 500만 원이다'",
      "기밀 근거가 쓰인 대화라 관리자 확인이 필요해요. 요청을 남겼어요: '품의 기준은 500만 원이다'",
    ]);
  });

  it('함께 쓰기는 함께 쓰는지로 보이고, 거두면 거두었다고 보인다(이슈 #617)', async () => {
    const share = { share: true, agents: ['law'], cancellable: false };
    open([
      memory({ ...share }),
      memory({ ...share, id: 'mem-2', agents: ['common'] }),
      memory({ ...share, id: 'mem-3', status: 'CANCELLED' }),
      memory({
        ...share,
        id: 'mem-4',
        status: 'CANDIDATE',
        cancellable: true,
      }),
    ]);
    const labels = () =>
      [...line().children].map((item) => item.textContent?.split(':')[0]);
    expect(labels()).toEqual([
      'LAW도 함께 쓰기로 했어요',
      '공통으로 함께 쓰기로 했어요',
      '지금은 함께 쓰지 않아요',
      'LAW도 함께 쓰게 해 달라고 요청했어요. 관리자 확인이 필요해요',
    ]);
    cancelMemory.mockResolvedValue();
    // 문장이 다른 전문가의 기억이라, 그 기억을 취소하는 것으로 들리지 않게 한다.
    expect(cancelButton()?.getAttribute('aria-label')).toBe(
      '함께 쓰기 요청 취소: 품의 기준은 500만 원이다',
    );
    fireEvent.click(cancelButton() as HTMLElement);
    await waitFor(() =>
      expect(labels()[3]).toBe('함께 쓰기 요청을 거두었어요'),
    );
  });

  it('고를 것이 있으면 카드를 붙이고, 저장한 기억이 없다고 하지 않는다(이슈 #617)', () => {
    open([], {
      nothingSaved: true,
      memoryChoices: [
        {
          ordinal: 1,
          fact: '교육비 한도는 60만 원이다',
          marks: ['law'],
          startsOn: null,
          memories: [],
          shared: true,
          choosable: false,
        },
      ],
    });
    screen.getByText('LAW도 함께 쓰기로 했어요');
    expect(screen.queryByText('이 답변에서 저장한 기억은 없어요.')).toBeNull();
  });

  it('취소하면 버튼이 사라지고 취소했다고 보인다', async () => {
    cancelMemory.mockResolvedValue();
    open([memory()]);

    fireEvent.click(cancelButton() as HTMLElement);

    await waitFor(() => expect(cancelButton()).toBeNull());
    expect(line().textContent).toContain('취소한 기억이에요');
    expect(cancelMemory).toHaveBeenCalledWith(
      'room-1',
      'mem-1',
      expect.any(String),
      'CONFIRMED',
    );
  });

  it('실패하면 이유를 알리고 그대로 두며, 다시 누르면 같은 요청으로 보낸다', async () => {
    cancelMemory.mockRejectedValueOnce(new Error('연결하지 못했어요'));
    cancelMemory.mockResolvedValueOnce();
    open([memory()]);

    fireEvent.click(cancelButton() as HTMLElement);
    await waitFor(() =>
      expect(toast.error).toHaveBeenCalledWith('연결하지 못했어요'),
    );
    expect(line().textContent).toContain('저장했어요');

    await waitFor(() =>
      expect((cancelButton() as HTMLButtonElement).disabled).toBe(false),
    );
    fireEvent.click(cancelButton() as HTMLElement);
    await waitFor(() => expect(cancelButton()).toBeNull());
    expect(cancelMemory.mock.calls[1][2]).toBe(cancelMemory.mock.calls[0][2]);
  });

  it('저장한 기억이 없는 답변에는 아무것도 붙이지 않는다', () => {
    open([]);
    expect(screen.queryByRole('list', { name: '저장한 기억' })).toBeNull();
    expect(screen.queryByText(/스킬 초안/)).toBeNull();
  });

  it('스킬 초안을 만든 답변에는 확인 문구를 붙인다(이슈 #540)', () => {
    open([], { skillDraft });
    screen.getByText(/관리자가 승인하면 쓰입니다: '품의 확인'/);
  });

  it('저장한 기억이 없다는 말과 스킬 초안의 말은 서로 다른 줄로 함께 보인다', () => {
    open([], { nothingSaved: true, skillDraft });
    const nothing = screen.getByText('이 답변에서 저장한 기억은 없어요.');
    const draft = screen.getByText(/관리자가 승인하면 쓰입니다: '품의 확인'/);
    expect(nothing.contains(draft) || draft.contains(nothing)).toBe(false);
    expect(
      nothing.compareDocumentPosition(draft) & Node.DOCUMENT_POSITION_FOLLOWING,
    ).toBeTruthy();
  });

  it('부탁받고 만든 스킬 초안이 없으면 그렇게 알린다. 만든 초안이 있으면 그것만 보인다(이슈 #540)', () => {
    const nothing = '이 답변에서 만든 스킬 초안은 없어요.';
    open([], { nothingDrafted: true });
    screen.getByText(nothing);
    cleanup();
    open([]);
    expect(screen.queryByText(nothing)).toBeNull();
    cleanup();
    open([], { nothingDrafted: true, skillDraft });
    expect(screen.queryByText(nothing)).toBeNull();
    screen.getByText(/관리자가 승인하면 쓰입니다: '품의 확인'/);
  });

  it('부탁받은 웹 검색을 하지 못했거나 하지 않은 답변에만 그렇게 알린다', () => {
    open([], { webNotice: 'failed' });
    screen.getByText('웹 검색을 하지 못했어요.');
    cleanup();
    open([], { webNotice: 'not_searched' });
    screen.getByText('이 답변에서는 웹 검색을 하지 않았어요.');
    cleanup();
    open([]);
    expect(screen.queryByText(/웹 검색을/)).toBeNull();
    cleanup();
    open([], { webNotice: 'later' as unknown as RoomMessage['webNotice'] });
    expect(screen.queryByText(/웹 검색을/)).toBeNull();
  });

  it('멈춘 답변에 저장된 등급이 기밀이면 근거 목록 없이 표시만 보인다(이슈 #544)', () => {
    const stopped = { citations: [], terminalStatus: 'cancelled' as const };
    for (const content of ['쓰던 답', '']) {
      open([], { ...stopped, content, stoppedSecret: true });
      screen.getByText('기밀 근거 포함');
      screen.getByText('응답이 중단되었습니다.');
      expect(screen.queryByText(/근거 검색됨/)).toBeNull();
      cleanup();
    }
    open([], { ...stopped, stoppedSecret: false });
    expect(screen.queryByText('기밀 근거 포함')).toBeNull();
  });

  it('부탁받고 저장한 것이 없으면 그렇게 알린다. 저장한 기억이 있으면 그것만 보인다', () => {
    const nothing = '이 답변에서 저장한 기억은 없어요.';
    open([], { nothingSaved: true });
    expect(screen.getByText(nothing)).toBeTruthy();
    cleanup();
    open([]);
    expect(screen.queryByText(nothing)).toBeNull();
    cleanup();
    open([memory()], { nothingSaved: true });
    expect(screen.queryByText(nothing)).toBeNull();
    expect(line().textContent).toContain('저장했어요');
  });
});
