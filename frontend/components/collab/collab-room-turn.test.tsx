// @vitest-environment jsdom

/********************************************************
 파일명 : collab-room-turn.test.tsx (components/collab)
 설 명 : 협업방 말풍선이 AI 답변의 끝 상태(중지·거부·실패)를 1:1과 같은 문구로 보이는지(이슈 #413 결정 11), 방에 막
 들어와 받은 "생각 중"(THINKING)은 협업방에서 자리 표시를 만들지 않는지(이슈 #413 결정 9)를 본다. 방 훅과 REST는 목으로 대체한다.
 *********************************************************/

import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { fetchThreadParticipants } from '@/lib/api/collab';
import { listThreadApprovals } from '@/lib/api/thread-approvals';
import {
  type RoomActivity,
  type RoomMessage,
  type TerminalStatus,
  initialRoomState,
} from '@/lib/chat/room-state';
import { useCollabRoom } from '@/lib/collab/use-collab-room';
import { CollabRoom } from './collab-room';

vi.mock('sonner', () => ({
  toast: Object.assign(vi.fn(), { success: vi.fn() }),
}));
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
vi.mock('@/components/thread-documents', () => ({
  ThreadDocumentsProvider: ({ children }: { children: React.ReactNode }) =>
    children,
  ThreadDocumentsButton: () => null,
  ThreadDocumentsPanel: () => null,
}));
vi.mock('./participants-sheet', () => ({ ParticipantsSheet: () => null }));
vi.mock('./collab-input', () => ({ CollabInput: () => null }));
vi.mock('@/components/use-scroll-to-bottom', () => ({
  useScrollToBottom: () => [{ current: null }, { current: null }],
}));

const useRoom = vi.mocked(useCollabRoom);

function aiAnswer(
  id: string,
  content: string,
  terminalStatus: TerminalStatus | null,
): RoomMessage {
  return {
    id,
    seq: 1,
    from: null,
    content,
    streaming: false,
    terminalStatus,
    turnId: null,
    mine: false,
    citations: [],
    restrictedResultsOmitted: false,
    groundingNotice: null,
    agent: null,
    attachments: [],
  };
}

function room(messages: RoomMessage[], activity: RoomActivity | null = null) {
  return {
    state: { ...initialRoomState, messages, activity },
    connection: 'open' as const,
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
  };
}

beforeEach(() => {
  vi.mocked(listThreadApprovals).mockResolvedValue([]);
  vi.mocked(fetchThreadParticipants).mockResolvedValue([]);
});

afterEach(cleanup);

describe('CollabRoom — AI 답변의 끝 상태(이슈 #413)', () => {
  it('중지·거부·실패를 1:1과 같은 문구로 보인다 — 본문이 있으면 그 아래, 없으면 이 줄만', () => {
    useRoom.mockReturnValue(
      room([
        aiAnswer('a1', '받은 데까지', 'cancelled'),
        aiAnswer('a2', '', 'denied'),
        aiAnswer('a3', '', 'failed'),
        aiAnswer('a4', '평범한 답', null),
      ]),
    );

    render(<CollabRoom threadId="room-1" />);

    expect(screen.getByText('받은 데까지')).toBeTruthy();
    expect(screen.getByText('응답이 중단되었습니다.')).toBeTruthy();
    expect(
      screen.getByText(
        '요청이 많아 이번 응답은 처리되지 않았습니다. 다시 시도해 주세요.',
      ),
    ).toBeTruthy();
    expect(screen.getByText('답변을 만들지 못했습니다.')).toBeTruthy();
  });

  it('말풍선이 생기기 전의 "생각 중"은 자리 표시를 만들지 않고, 도구 진행은 지금처럼 만든다', () => {
    const thinking: RoomActivity = {
      msgId: 'not-yet',
      kind: 'THINKING',
      target: null,
      agent: null,
    };
    useRoom.mockReturnValue(room([], thinking));
    const { unmount } = render(<CollabRoom threadId="room-1" />);
    expect(screen.queryByText('생각 중…')).toBeNull();
    unmount();

    useRoom.mockReturnValue(
      room([], { ...thinking, kind: 'WEB_SEARCH', target: '날씨' }),
    );
    render(<CollabRoom threadId="room-1" />);
    expect(screen.getByText(/웹 검색 중…/)).toBeTruthy();
  });
});

describe('CollabRoom — 이미 올린 메시지를 AI에게 묻기(이슈 #486)', () => {
  function myMessage(id: string, askable: boolean): RoomMessage {
    return {
      ...aiAnswer(id, '나중에 묻는 말', null),
      from: { subject: 'me', displayName: '나' },
      askable,
    };
  }

  it('물을 수 있는 메시지에만 버튼이 보이고, 누르면 그 메시지를 묻는다', () => {
    const current = room([myMessage('m1', true), myMessage('m2', false)]);
    useRoom.mockReturnValue(current);
    render(<CollabRoom threadId="room-1" />);

    const buttons = screen.getAllByRole('button', { name: 'AI에게 묻기' });
    expect(buttons).toHaveLength(1);

    current.ask.mockReturnValue({ turnId: 't1' });
    fireEvent.click(buttons[0]);

    expect(current.ask).toHaveBeenCalledWith('m1');
  });

  it('누른 뒤에는 같은 메시지의 버튼을 감춰 연달아 누르지 못하게 한다', () => {
    const current = room([myMessage('m1', true)]);
    current.ask.mockReturnValue({ turnId: 't1' });
    useRoom.mockReturnValue(current);
    render(<CollabRoom threadId="room-1" />);

    fireEvent.click(screen.getByRole('button', { name: 'AI에게 묻기' }));

    expect(screen.queryByRole('button', { name: 'AI에게 묻기' })).toBeNull();
  });

  it('보내지 못했으면(끊김) 버튼을 그대로 둔다', () => {
    const current = room([myMessage('m1', true)]);
    current.ask.mockReturnValue(null);
    useRoom.mockReturnValue(current);
    render(<CollabRoom threadId="room-1" />);

    fireEvent.click(screen.getByRole('button', { name: 'AI에게 묻기' }));

    expect(screen.getByRole('button', { name: 'AI에게 묻기' })).toBeTruthy();
  });
});

describe('CollabRoom — "AI에게 질의함" 표식(이슈 #486)', () => {
  it('나중에 물어서 생긴 답변이 가리키는 메시지에만 표식을 달고, 그 메시지의 묻기 버튼은 감춘다', () => {
    const asked = { ...aiAnswer('m1', '물어본 말', null), askable: true };
    const other = { ...aiAnswer('m2', '그냥 한 말', null), askable: true };
    const answer = { ...aiAnswer('a1', '답', null), askedMsgId: 'm1' };
    useRoom.mockReturnValue(
      room([
        { ...asked, from: { subject: 'me', displayName: '나' } },
        { ...other, from: { subject: 'me', displayName: '나' } },
        answer,
      ]),
    );

    render(<CollabRoom threadId="room-1" />);

    expect(screen.getAllByText('✦ AI에게 질의함')).toHaveLength(1);
    expect(screen.getAllByRole('button', { name: 'AI에게 묻기' })).toHaveLength(
      1,
    );
  });
});
