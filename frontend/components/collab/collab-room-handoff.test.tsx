// @vitest-environment jsdom

/********************************************************
 파일명 : collab-room-handoff.test.tsx (components/collab)
 설 명 : 협업방에서 전문가의 답변을 다른 전문가에게 넘겨주는 흐름(이슈 #547) — 버튼이 보이는 답변과 방, 누른 뒤 보내기까지,
 메시지의 연결 칩으로 앞 답변에 가는 것을 본다. 입력창은 실제 것을 쓰고, 방 훅과 REST는 목으로 대체한다.
 *********************************************************/

import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  type CollabThreadSummary,
  fetchCollabThreads,
  fetchThreadParticipants,
} from '@/lib/api/collab';
import { listThreadApprovals } from '@/lib/api/thread-approvals';
import {
  type RoomMessage,
  type RoomState,
  initialRoomState,
} from '@/lib/chat/room-state';
import type { RoomConnection } from '@/lib/chat/use-room';
import { useCollabRoom } from '@/lib/collab/use-collab-room';
import { CollabRoom } from './collab-room';

vi.mock('sonner', () => ({
  toast: Object.assign(vi.fn(), { success: vi.fn(), error: vi.fn() }),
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

const useRoom = vi.mocked(useCollabRoom);
const TO_LAW = { name: 'LAW에게도 물어보기' };

function answer(id: string, change: Partial<RoomMessage> = {}): RoomMessage {
  return {
    id,
    seq: 1,
    from: null,
    content: `${id}의 글`,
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
    ...change,
  };
}

/** 앞 답변 msgId를 이어서 물은 사람 메시지. */
function handedOff(id: string, msgId: string): RoomMessage {
  return answer(id, {
    from: { subject: 'kim', displayName: '김' },
    agent: null,
    handoff: { msgId, agent: 'fin' },
  });
}

function room(
  messages: RoomMessage[],
  state: Partial<RoomState> = {},
  connection: RoomConnection = 'open',
) {
  return {
    state: { ...initialRoomState, messages, ...state },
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
  };
}

function listed(status?: CollabThreadSummary['status']): CollabThreadSummary[] {
  return [
    {
      id: 'room-1',
      title: '계약 검토',
      participants: [],
      workspaceId: null,
      workspaceName: null,
      status,
    },
  ];
}

/** 화면을 그리고 방 목록을 다 읽을 때까지 기다린다. */
async function enter(current: ReturnType<typeof room>) {
  useRoom.mockReturnValue(current);
  const view = render(<CollabRoom threadId="room-1" />);
  await act(async () => {});
  return {
    show: async (next: ReturnType<typeof room>) => {
      useRoom.mockReturnValue(next);
      view.rerender(<CollabRoom threadId="room-1" />);
      await act(async () => {});
    },
  };
}

beforeEach(() => {
  vi.mocked(listThreadApprovals).mockResolvedValue([]);
  vi.mocked(fetchThreadParticipants).mockResolvedValue([]);
  vi.mocked(fetchCollabThreads).mockReset();
  vi.mocked(fetchCollabThreads).mockResolvedValue(listed('ACTIVE'));
});

afterEach(cleanup);

describe('CollabRoom — 넘겨주기 버튼이 보이는 곳', () => {
  it('끝난 전문가 답변 아래에만, 전문가마다 정한 순서로 보인다', async () => {
    await enter(
      room([
        answer('f1'),
        answer('s1', { agent: 'sol' }),
        answer('l1', { agent: 'law' }),
        answer('ai', { agent: null }),
        answer('writing', { streaming: true }),
        answer('failed', { terminalStatus: 'failed' }),
        handedOff('m1', 'f1'),
      ]),
    );

    const groups = screen.getAllByRole('group').map((group) => ({
      name: group.getAttribute('aria-label'),
      buttons: within(group)
        .getAllByRole('button')
        .map((button) => button.textContent),
    }));
    expect(groups).toEqual([
      {
        name: 'FIN 답변 넘겨주기',
        buttons: ['LAW에게도 물어보기', 'SOL에게도 물어보기'],
      },
      {
        name: 'SOL 답변 넘겨주기',
        buttons: ['FIN에게도 물어보기', 'LAW에게도 물어보기'],
      },
      {
        name: 'LAW 답변 넘겨주기',
        buttons: ['FIN에게도 물어보기', 'SOL에게도 물어보기'],
      },
    ]);
  });

  it.each([
    ['잠긴 방', () => listed('LOCKED')],
    ['목록에 없는(보관된) 방', () => []],
  ])('%s에서는 보이지 않는다', async (_name, threads) => {
    vi.mocked(fetchCollabThreads).mockResolvedValue(threads());
    await enter(room([answer('f1')]));
    expect(screen.queryByRole('button', TO_LAW)).toBeNull();
  });

  it('목록을 못 읽었거나 옛 서버가 상태를 싣지 않으면 보인다 — 잠긴 방이면 서버가 막는다', async () => {
    vi.mocked(fetchCollabThreads).mockRejectedValue(new Error('boom'));
    await enter(room([answer('f1')]));
    expect(screen.getByRole('button', TO_LAW)).toBeTruthy();
    cleanup();

    vi.mocked(fetchCollabThreads).mockResolvedValue(listed());
    await enter(room([answer('f1')]));
    expect(screen.getByRole('button', TO_LAW)).toBeTruthy();
  });

  it('보는 사이 방이 잠겨 거절되면 사라지고, 배너를 닫거나 잠기기 전의 목록이 늦게 와도 되살아나지 않는다', async () => {
    let answerList = (_threads: CollabThreadSummary[]) => {};
    vi.mocked(fetchCollabThreads).mockReturnValue(
      new Promise((resolve) => {
        answerList = resolve;
      }),
    );
    const { show } = await enter(room([answer('f1')]));
    expect(screen.getByRole('button', TO_LAW)).toBeTruthy();

    await show(
      room([answer('f1')], {
        error: { code: 'THREAD_LOCKED', message: '잠긴 방', traceId: 't' },
      }),
    );
    expect(screen.queryByRole('button', TO_LAW)).toBeNull();

    await show(room([answer('f1')]));
    await act(async () => answerList(listed('ACTIVE')));
    expect(screen.queryByRole('button', TO_LAW)).toBeNull();
  });

  it('다른 이유로 거절되면 그대로 보인다', async () => {
    await enter(
      room([answer('f1')], {
        error: { code: 'RATE_LIMITED', message: '한도', traceId: 't' },
      }),
    );
    expect(screen.getByRole('button', TO_LAW)).toBeTruthy();
  });

  it('끊긴 동안은 잠그기만 하고, 다시 연결되면 목록을 한 번 더 읽어 그사이 잠긴 방이면 감춘다', async () => {
    const { show } = await enter(room([answer('f1')], {}, 'connecting'));
    await show(room([answer('f1')]));
    // 처음 연결될 때는 또 읽지 않는다.
    expect(fetchCollabThreads).toHaveBeenCalledTimes(1);

    vi.mocked(fetchCollabThreads).mockResolvedValue(listed('LOCKED'));
    await show(room([answer('f1')], {}, 'reconnecting'));
    const button = screen.getByRole('button', TO_LAW) as HTMLButtonElement;
    expect(button.disabled).toBe(true);
    expect(fetchCollabThreads).toHaveBeenCalledTimes(1);

    await show(room([answer('f1')]));
    expect(fetchCollabThreads).toHaveBeenCalledTimes(2);
    expect(screen.queryByRole('button', TO_LAW)).toBeNull();
  });

  it('다시 읽기가 실패하면 앞서 확인한 상태를 지킨다', async () => {
    vi.mocked(fetchCollabThreads).mockResolvedValue(listed('LOCKED'));
    const { show } = await enter(room([answer('f1')]));

    vi.mocked(fetchCollabThreads).mockRejectedValue(new Error('boom'));
    await show(room([answer('f1')], {}, 'reconnecting'));
    await show(room([answer('f1')]));

    expect(fetchCollabThreads).toHaveBeenCalledTimes(2);
    expect(screen.queryByRole('button', TO_LAW)).toBeNull();
  });
});

describe('CollabRoom — 넘겨주기 버튼을 눌러 보내기', () => {
  it('누른 답변을 잇는 글이 입력창에 채워지고, 보내면 그 답변의 id를 싣는다', async () => {
    const current = room([answer('f1'), answer('f2')]);
    await enter(current);

    fireEvent.click(screen.getAllByRole('button', TO_LAW)[1]);

    const textarea = screen.getByLabelText(
      '협업방 메시지 입력',
    ) as HTMLTextAreaElement;
    expect(textarea.value).toBe(
      '@LAW 위 FIN 답변을 법률 관점에서 검토해 주세요',
    );
    expect(document.activeElement).toBe(textarea);
    expect(screen.getByText('FIN 답변 이어서')).toBeTruthy();
    expect(current.send).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole('button', { name: '메시지 보내기' }));
    expect(current.send).toHaveBeenCalledExactlyOnceWith(
      '@LAW 위 FIN 답변을 법률 관점에서 검토해 주세요',
      undefined,
      undefined,
      [],
      'f2',
    );
  });

  it('쓰는 사이 다른 사람의 말과 다른 답변이 와도 처음 누른 답변을 잇는다', async () => {
    const { show } = await enter(room([answer('f1')]));
    fireEvent.click(screen.getByRole('button', TO_LAW));

    const later = room([answer('f1'), handedOff('m1', 'f1'), answer('f2')]);
    await show(later);
    fireEvent.click(screen.getByRole('button', { name: '메시지 보내기' }));

    expect(later.send).toHaveBeenCalledExactlyOnceWith(
      expect.stringContaining('@LAW 위 FIN 답변을'),
      undefined,
      undefined,
      [],
      'f1',
    );
  });
});

describe('CollabRoom — 메시지의 연결 칩', () => {
  const CHIP = { name: 'FIN 답변 이어서' };

  it('누르면 앞 답변으로 이동한다. 앞 답변이 없는 메시지에는 칩이 없다', async () => {
    const plain = { ...handedOff('m2', 'f1'), handoff: null };
    await enter(
      room([answer('f1'), answer('f2'), handedOff('m1', 'f1'), plain]),
    );

    fireEvent.click(screen.getByRole('button', CHIP));

    expect(document.getElementById('entry-f1')?.className).toContain('ring-2');
    expect(document.getElementById('entry-f2')?.className).not.toContain(
      'ring-2',
    );
  });

  it('불러오지 않은 답변이면 이전 대화를 불러오며 찾고, 그 사이 새 메시지가 와도 끝까지 찾아 이동한다', async () => {
    const more = { hasMoreHistory: true, oldestSeq: 100 };
    const first = room([handedOff('m1', 'old')], more);
    const { show } = await enter(first);

    fireEvent.click(screen.getByRole('button', CHIP));
    expect(first.loadOlder).toHaveBeenCalledTimes(1);
    const seeking = screen.getByRole('button', {
      name: 'FIN 답변을 찾는 중…',
    }) as HTMLButtonElement;
    expect(seeking.disabled).toBe(true);

    await show({
      ...room([handedOff('m1', 'old'), answer('new')], more),
      loadingOlder: true,
    });
    expect(
      screen.getByRole('button', { name: 'FIN 답변을 찾는 중…' }),
    ).toBeTruthy();

    await show(
      room([answer('old'), handedOff('m1', 'old'), answer('new')], {
        hasMoreHistory: true,
        oldestSeq: 50,
      }),
    );
    await waitFor(() =>
      expect(document.getElementById('entry-old')?.className).toContain(
        'ring-2',
      ),
    );
    expect(screen.getByRole('button', CHIP)).toBeTruthy();
  });
});
