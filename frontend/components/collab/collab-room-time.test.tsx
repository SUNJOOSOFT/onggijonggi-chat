// @vitest-environment jsdom

/********************************************************
 파일명 : collab-room-time.test.tsx (components/collab)
 설 명 : 협업방 메시지에 보낸 시각이 붙고, 날짜가 바뀌는 지점에만 날짜 구분선이 들어가는지(이슈 #417)를 본다. 시각은 보는
 사람의 시간대로 표시되어 값 자체는 시간대에 따라 달라지므로, 형식과 개수만 확인한다. 변환 규칙은 message-time.test.ts가 본다.
 *********************************************************/

import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { fetchThreadParticipants } from '@/lib/api/collab';
import { listThreadApprovals } from '@/lib/api/thread-approvals';
import {
  type RoomEntry,
  type RoomMessage,
  initialRoomState,
} from '@/lib/chat/room-state';
import { useCollabRoom } from '@/lib/collab/use-collab-room';
import { CollabRoom } from './collab-room';

vi.mock('sonner', () => ({
  toast: Object.assign(vi.fn(), { success: vi.fn() }),
}));
vi.mock('@/lib/collab/use-mark-read', () => ({ useMarkRead: vi.fn() }));
vi.mock('@/lib/collab/use-collab-room', () => ({ useCollabRoom: vi.fn() }));
vi.mock('@/lib/api/collab', () => ({
  fetchCollabThreads: vi.fn().mockResolvedValue([]),
  fetchThreadParticipants: vi.fn(),
}));
vi.mock('@/lib/api/thread-approvals', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/lib/api/thread-approvals')>()),
  listThreadApprovals: vi.fn(),
}));
vi.mock('@/components/sidebar-toggle', () => ({ SidebarToggle: () => null }));
vi.mock('@/components/theme-toggle', () => ({ ThemeToggle: () => null }));
vi.mock('@/components/thread-documents', () => ({
  ThreadDocumentsProvider: ({ children }: { children: React.ReactNode }) =>
    children,
  ThreadDocumentsButton: () => null,
  ThreadDocumentsPanel: () => null,
}));
vi.mock('next/navigation', () => ({ useRouter: () => ({ push: vi.fn() }) }));
vi.mock('./collab-input', () => ({ CollabInput: () => null }));
vi.mock('@/components/use-scroll-to-bottom', () => ({
  useScrollToBottom: () => [{ current: null }, { current: null }],
}));

const useRoom = vi.mocked(useCollabRoom);

function said(
  id: string,
  seq: number,
  content: string,
  createdAt: string | null,
  from: { subject: string; displayName: string } = {
    subject: 'sujin',
    displayName: '수진',
  },
): RoomMessage {
  return {
    id,
    seq,
    from,
    content,
    streaming: false,
    terminalStatus: null,
    turnId: null,
    mine: false,
    citations: [],
    restrictedResultsOmitted: false,
    groundingNotice: null,
    agent: null,
    attachments: [],
    createdAt,
  };
}

function room(messages: RoomEntry[]) {
  return {
    state: { ...initialRoomState, messages },
    connection: 'open' as const,
    caughtUp: true,
    send: vi.fn(),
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

beforeEach(() => {
  vi.mocked(listThreadApprovals).mockResolvedValue([]);
  vi.mocked(fetchThreadParticipants).mockResolvedValue([]);
});

afterEach(cleanup);

const CLOCK = /^(오전|오후) \d{1,2}:\d{2}$/;
const DAY = /^\d{4}년 \d{1,2}월 \d{1,2}일 .요일$/;

describe('CollabRoom — 보낸 시각과 날짜 구분선(이슈 #417)', () => {
  it('메시지마다 보낸 시각을 보이고, 첫 시각 앞에 날짜 구분선을 한 번 넣는다', () => {
    useRoom.mockReturnValue(
      room([
        said('m1', 1, '첫 말', '2026-10-16T05:41:07Z'),
        said('m2', 2, '이어진 말', '2026-10-16T05:55:00Z'),
      ]),
    );

    render(<CollabRoom threadId="room-1" />);

    expect(screen.getAllByText(CLOCK)).toHaveLength(2);
    expect(screen.getAllByText(DAY)).toHaveLength(1);
  });

  it('날짜가 바뀌면 그 메시지 앞에 구분선을 더 넣는다', () => {
    useRoom.mockReturnValue(
      room([
        said('m1', 1, '어제 말', '2026-10-14T05:41:07Z'),
        said('m2', 2, '이틀 뒤 말', '2026-10-16T05:41:07Z'),
      ]),
    );

    render(<CollabRoom threadId="room-1" />);

    expect(screen.getAllByText(DAY)).toHaveLength(2);
  });

  it('시각을 모르는 메시지에는 시각도 구분선도 그리지 않는다', () => {
    useRoom.mockReturnValue(room([said('m1', 1, '시각 없는 말', null)]));

    render(<CollabRoom threadId="room-1" />);

    expect(screen.getByText('시각 없는 말')).toBeTruthy();
    expect(screen.queryAllByText(CLOCK)).toHaveLength(0);
    expect(screen.queryAllByText(DAY)).toHaveLength(0);
  });
});

describe('CollabRoom — 같은 사람이 같은 분에 이어 보낸 메시지의 시각(이슈 #417)', () => {
  const MINHO = { subject: 'minho', displayName: '민호' };
  /** 메시지마다 시각이 보이는지. */
  const timeShown = (container: HTMLElement, ids: string[]) =>
    ids.map((id) => container.querySelector(`[id$="${id}"] time`) !== null);

  it('마지막 메시지에만 보인다', () => {
    useRoom.mockReturnValue(
      room([
        said('m1', 1, '하나', '2026-10-16T05:41:01Z'),
        said('m2', 2, '둘', '2026-10-16T05:41:20Z'),
        said('m3', 3, '셋', '2026-10-16T05:41:59Z'),
      ]),
    );

    const { container } = render(<CollabRoom threadId="room-1" />);

    expect(timeShown(container, ['m1', 'm2', 'm3'])).toEqual([
      false,
      false,
      true,
    ]);
  });

  it('분이 바뀌거나 다른 사람이 말하면 각각 보인다', () => {
    useRoom.mockReturnValue(
      room([
        said('m1', 1, '하나', '2026-10-16T05:41:59Z'),
        said('m2', 2, '둘', '2026-10-16T05:42:00Z'),
        said('m3', 3, '셋', '2026-10-16T05:42:10Z', MINHO),
      ]),
    );

    const { container } = render(<CollabRoom threadId="room-1" />);

    expect(timeShown(container, ['m1', 'm2', 'm3'])).toEqual([
      true,
      true,
      true,
    ]);
  });

  it('사이에 AI 답변이나 입퇴장 줄이 끼면 이어 말한 것으로 보지 않는다', () => {
    const at = '2026-10-16T05:41:10Z';
    useRoom.mockReturnValue(
      room([
        said('m1', 1, '하나', at),
        { ...said('m2', 2, '답변', at), from: null },
        said('m3', 3, '둘', at),
        {
          id: 'm4',
          seq: 4,
          event: 'join',
          participant: MINHO,
          createdAt: at,
        },
        said('m5', 5, '셋', at),
      ]),
    );

    const { container } = render(<CollabRoom threadId="room-1" />);

    expect(timeShown(container, ['m1', 'm2', 'm3', 'm4', 'm5'])).toEqual([
      true,
      true,
      true,
      true,
      true,
    ]);
  });
});

describe('CollabRoom — 보낸 사람 구분', () => {
  const MINHO = { subject: 'minho', displayName: '민호' };
  const nameClass = (name: string) =>
    screen.getAllByText(name)[0].closest('span')?.className ?? '';

  it('사람 메시지마다 이름 첫 글자 아바타를 단다 — 이어 말해도 생략하지 않는다', () => {
    useRoom.mockReturnValue(
      room([said('m1', 1, '첫 말', null), said('m2', 2, '이어진 말', null)]),
    );

    const { container } = render(<CollabRoom threadId="room-1" />);

    const avatars = [
      ...container.querySelectorAll('span[aria-hidden="true"].rounded-full'),
    ];
    expect(avatars.map((avatar) => avatar.textContent)).toEqual(['수', '수']);
  });

  it('같은 사람은 같은 색, 다른 사람은 다른 색이고 라이트 색은 대비가 충분한 -700이다', () => {
    useRoom.mockReturnValue(
      room([
        said('m1', 1, '수진 말', null),
        said('m2', 2, '민호 말', null, MINHO),
        said('m3', 3, '수진 다시', null),
      ]),
    );

    render(<CollabRoom threadId="room-1" />);

    const sujin = screen.getAllByText('수진').map((el) => el.className);
    const minho = screen.getByText('민호').className;
    expect(sujin[0]).toBe(sujin[1]);
    expect(minho).not.toBe(sujin[0]);
    for (const className of [sujin[0], minho]) {
      expect(className).toMatch(/\btext-\w+-700\b/);
      expect(className).not.toMatch(/\btext-\w+-600\b/);
    }
    expect(nameClass('민호')).toContain('font-semibold');
  });

  it('내가 보낸 메시지에만 "(나)"를 붙인다', async () => {
    vi.mocked(fetchThreadParticipants).mockResolvedValue([
      {
        subject: 'sujin',
        displayName: '수진',
        role: 'OWNER',
        self: true,
        pending: false,
        workspaceAccess: true,
      },
    ]);
    useRoom.mockReturnValue(
      room([
        said('m1', 1, '내 말', null),
        said('m2', 2, '민호 말', null, MINHO),
      ]),
    );

    render(<CollabRoom threadId="room-1" />);

    expect(await screen.findAllByText('(나)')).toHaveLength(1);
    expect(
      screen.getByText('(나)').closest('span')?.parentElement?.textContent,
    ).toContain('수진');
  });
});

describe('CollabRoom — 이력을 못 읽은 빈 방(이슈 #442)', () => {
  it('1:1 채팅과 같은 안내를 보인다 — 받을 때까지 자동으로 다시 읽는 것은 요청 한도(429)일 때뿐이라는 조건을 드러낸다', () => {
    useRoom.mockReturnValue({ ...room([]), historyFailed: true });

    render(<CollabRoom threadId="room-1" />);

    expect(
      screen.getByText(
        '대화를 불러오지 못했어요. 비어 있는 방이 아닙니다. 요청이 많아서 막힌 것이라면 잠시 뒤 자동으로 다시 불러옵니다.',
      ),
    ).toBeTruthy();
    expect(screen.queryByText('아직 메시지가 없습니다.')).toBeNull();
  });
});

describe('CollabRoom — 이력을 읽는 중인 빈 방(이슈 #442)', () => {
  it('이력을 다 읽기 전에는 "아직 메시지가 없습니다"를 보이지 않는다', () => {
    useRoom.mockReturnValue({ ...room([]), historyPending: true });

    render(<CollabRoom threadId="room-1" />);

    expect(screen.queryByText('아직 메시지가 없습니다.')).toBeNull();
  });
});
