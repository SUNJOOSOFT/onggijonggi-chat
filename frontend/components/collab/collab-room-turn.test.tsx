// @vitest-environment jsdom

/********************************************************
 파일명 : collab-room-turn.test.tsx (components/collab)
 설 명 : 협업방 말풍선이 AI 답변의 끝 상태(중지·거부·실패)를 1:1과 같은 문구로 보이는지(이슈 #413 결정 11), 첫 글자가
 나오기 전의 답변과 차례를 기다리는 요청이 전문가 이름과 함께 보이는지(이슈 #551), AI가 파일을 만들기 전에 묻는 확인창이
 AI를 부른 사람의 화면에만 뜨는지(이슈 #435)를 본다. 방 훅과 REST는 목으로 대체한다.
 *********************************************************/

import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { toast } from 'sonner';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { fetchThreadParticipants } from '@/lib/api/collab';
import { listThreadApprovals } from '@/lib/api/thread-approvals';
import { decideToolConfirmation } from '@/lib/api/tool-confirmations';
import {
  type RoomActivity,
  type RoomConfirmation,
  type RoomMessage,
  type TerminalStatus,
  type WaitingAnswer,
  initialRoomState,
} from '@/lib/chat/room-state';
import { useCollabRoom } from '@/lib/collab/use-collab-room';
import { CollabRoom } from './collab-room';
import { SPEAKER_COLORS } from './speaker-color';
import { MAX_SEEK_PAGES } from './use-jump-to-message';

vi.mock('sonner', () => ({
  toast: Object.assign(vi.fn(), { success: vi.fn(), error: vi.fn() }),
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
vi.mock('@/lib/api/tool-confirmations', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/lib/api/tool-confirmations')>()),
  decideToolConfirmation: vi.fn(),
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
    createdAt: null,
  };
}

function room(
  messages: RoomMessage[],
  activity: RoomActivity | null = null,
  history: Partial<typeof initialRoomState> = {},
) {
  return {
    state: { ...initialRoomState, messages, activity, ...history },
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
  vi.mocked(toast.error).mockClear();
  vi.mocked(listThreadApprovals).mockResolvedValue([]);
  vi.mocked(fetchThreadParticipants).mockResolvedValue([]);
  vi.mocked(decideToolConfirmation).mockReset();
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
});

describe('CollabRoom — 첫 글자가 나오기 전의 답변(이슈 #551)', () => {
  const thinking: RoomActivity = {
    msgId: 'not-yet',
    kind: 'THINKING',
    target: null,
    agent: 'law',
  };
  const waiting: WaitingAnswer[] = [
    { turnId: 't2', agent: 'fin' },
    { turnId: 't3', agent: null },
  ];
  /** 화면 읽기 프로그램이 읽는 자리의 글. 셋째 자리는 메시지 찾기(이슈 #531)라 뺀다. */
  const announced = () =>
    screen
      .getAllByRole('status')
      .slice(0, 2)
      .map((region) => region.textContent);

  it('준비 중인 답변은 전문가 배지와 함께 보이고, 도구를 쓰면 도구 문구로 바뀐다', () => {
    useRoom.mockReturnValue(room([], thinking));
    const { unmount } = render(<CollabRoom threadId="room-1" />);
    const row = screen.getByText('답변 준비 중…').closest('.border-l-4');
    expect(within(row as HTMLElement).getByText('LAW')).toBeTruthy();
    expect(screen.queryByText('생각 중…')).toBeNull();
    unmount();

    useRoom.mockReturnValue(
      room([], { ...thinking, kind: 'WEB_SEARCH', target: '날씨' }),
    );
    render(<CollabRoom threadId="room-1" />);
    expect(screen.getByText('웹 검색 중… 날씨')).toBeTruthy();
    expect(screen.queryByText('답변 준비 중…')).toBeNull();
  });

  it('기다리는 요청은 준비 중인 답변 뒤에 요청마다 따로 보인다', () => {
    useRoom.mockReturnValue(room([], thinking, { waiting }));
    render(<CollabRoom threadId="room-1" />);

    const rows = screen
      .getAllByText('앞 답변이 끝나면 시작합니다')
      .map((line) => line.closest('.border-l-4') as HTMLElement);
    expect(rows).toHaveLength(2);
    expect(within(rows[0]).getByText('FIN')).toBeTruthy();
    expect(within(rows[1]).getByText('AI')).toBeTruthy();
    const preparing = screen.getByText('답변 준비 중…');
    expect(
      preparing.compareDocumentPosition(rows[0]) &
        Node.DOCUMENT_POSITION_FOLLOWING,
    ).toBeTruthy();
  });

  it('화면 읽기 프로그램에는 늘 있는 자리에서 전문가 이름까지 알리고, 답변의 도구가 바뀌어도 대기 문구 자리는 그대로다', () => {
    useRoom.mockReturnValue(room([]));
    const { rerender } = render(<CollabRoom threadId="room-1" />);
    expect(announced()).toEqual(['', '']);

    useRoom.mockReturnValue(room([], thinking, { waiting }));
    rerender(<CollabRoom threadId="room-1" />);
    const waitingLine =
      'FIN 앞 답변이 끝나면 시작합니다, AI 앞 답변이 끝나면 시작합니다';
    expect(announced()).toEqual(['LAW 답변 준비 중…', waitingLine]);

    useRoom.mockReturnValue(
      room(
        [],
        { ...thinking, kind: 'WEB_SEARCH', target: '날씨' },
        { waiting },
      ),
    );
    rerender(<CollabRoom threadId="room-1" />);
    expect(announced()).toEqual(['LAW 웹 검색 중… 날씨', waitingLine]);
  });

  it('첫 글자가 나오면 바로 사라지고, 새 말풍선 아래에 잠깐이라도 남지 않는다', () => {
    useRoom.mockReturnValue(room([], thinking));
    const { rerender } = render(<CollabRoom threadId="room-1" />);
    expect(screen.getByText('답변 준비 중…')).toBeTruthy();

    useRoom.mockReturnValue(room([aiAnswer('not-yet', '첫 글자', null)]));
    rerender(<CollabRoom threadId="room-1" />);

    expect(screen.getByText('첫 글자')).toBeTruthy();
    expect(screen.queryByText('답변 준비 중…')).toBeNull();
    expect(screen.queryByText('생각 중…')).toBeNull();
    expect(announced()).toEqual(['', '']);
  });

  it('앞 답변이 흐르는 동안에도 기다리는 요청은 보인다', () => {
    useRoom.mockReturnValue(
      room([aiAnswer('a1', '흐르는 답', null)], null, { waiting }),
    );
    render(<CollabRoom threadId="room-1" />);
    expect(screen.getAllByText('앞 답변이 끝나면 시작합니다')).toHaveLength(2);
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

  it('물은 메시지의 버튼만 감춰 연달아 누르지 못하게 하고, 취소되면 다시 보인다(이슈 #556)', () => {
    const messages = [myMessage('m1', true), myMessage('m2', true)];
    const askButtons = () =>
      screen.queryAllByRole('button', { name: 'AI에게 묻기' });
    const asked = room(messages, null, { asked: new Map([['m1', 't1']]) });
    useRoom.mockReturnValue(asked);
    const { rerender } = render(<CollabRoom threadId="room-1" />);

    expect(askButtons()).toHaveLength(1);
    fireEvent.click(askButtons()[0]);
    expect(asked.ask).toHaveBeenCalledWith('m2');

    const released = room(messages);
    useRoom.mockReturnValue(released);
    rerender(<CollabRoom threadId="room-1" />);

    expect(askButtons()).toHaveLength(2);
    fireEvent.click(askButtons()[0]);
    expect(released.ask).toHaveBeenCalledWith('m1');
  });

  it('물은 뒤 끊겼으면 그사이의 이력을 받은 다음에, 서버가 진행 중이라고 하지 않는 것만 다시 보인다(이슈 #558)', () => {
    const messages = [myMessage('m1', true), myMessage('m2', true)];
    const interrupted = {
      asked: new Map([
        ['m1', 't1'],
        ['m2', 't2'],
      ]),
      interruptedAsks: new Set(['t1', 't2']),
      waiting: [{ turnId: 't2', agent: null }],
    };
    const current = room(messages, null, interrupted);
    useRoom.mockReturnValue({ ...current, caughtUp: false });
    const { rerender } = render(<CollabRoom threadId="room-1" />);
    expect(screen.queryByRole('button', { name: 'AI에게 묻기' })).toBeNull();

    useRoom.mockReturnValue(current);
    rerender(<CollabRoom threadId="room-1" />);
    fireEvent.click(screen.getByRole('button', { name: 'AI에게 묻기' }));
    expect(current.ask).toHaveBeenCalledWith('m1');
  });
});

describe('CollabRoom — "AI 질의됨" 표식(이슈 #486)', () => {
  it('AI 답변이 응한 메시지에만 칩을 달고, 그 메시지의 묻기 버튼은 감춘다', () => {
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

    expect(screen.getAllByText('AI 질의됨')).toHaveLength(1);
    expect(screen.getAllByRole('button', { name: 'AI에게 묻기' })).toHaveLength(
      1,
    );
  });
});

describe('CollabRoom — 답변 위 원문 인용(이슈 #488)', () => {
  const human = (
    id: string,
    content: string,
    attachments = 0,
  ): RoomMessage => ({
    ...aiAnswer(id, content, null),
    from: { subject: 'kim', displayName: '김' },
    attachments: Array.from({ length: attachments }, (_, i) => ({
      id: `f${i}`,
      fileName: 'a.png',
    })),
  });
  const answerTo = (id: string, askedMsgId: string | null) => ({
    ...aiAnswer(id, '답', null),
    askedMsgId,
  });

  it('응한 메시지의 작성자와 원문을 한 줄로 인용한다', () => {
    useRoom.mockReturnValue(
      room([
        human('m1', '첫 질문'),
        human('m2', '딴 이야기'),
        answerTo('a1', 'm1'),
      ]),
    );
    render(<CollabRoom threadId="room-1" />);
    expect(screen.getByTestId('reply-quote').textContent).toBe('↩ 김: 첫 질문');
  });

  it('바로 위 메시지에 답했어도 인용한다', () => {
    useRoom.mockReturnValue(room([human('m1', '질문'), answerTo('a1', 'm1')]));
    render(<CollabRoom threadId="room-1" />);
    expect(screen.getByTestId('reply-quote').textContent).toBe('↩ 김: 질문');
  });

  it('원문을 불러오지 않았으면 대체 문구를 보인다', () => {
    useRoom.mockReturnValue(
      room([human('m2', '딴 이야기'), answerTo('a1', 'old')]),
    );
    render(<CollabRoom threadId="room-1" />);
    expect(screen.getByTestId('reply-quote').textContent).toBe(
      '↩ 이전 메시지에 대한 답',
    );
  });

  it('앞의 @AI는 떼고, 첨부만 있으면 (첨부)로 보인다', () => {
    useRoom.mockReturnValue(
      room([
        human('m1', '@AI  요약해줘'),
        human('m2', '', 1),
        human('m3', '끼어들기'),
        answerTo('a1', 'm1'),
        answerTo('a2', 'm2'),
      ]),
    );
    render(<CollabRoom threadId="room-1" />);
    const quotes = screen
      .getAllByTestId('reply-quote')
      .map((q) => q.textContent);
    expect(quotes).toEqual(['↩ 김: 요약해줘', '↩ 김: (첨부)']);
  });

  // 인용은 줄을 바꾸지 않아, 대화 칸이 내용보다 좁아질 수 없으면 긴 질문이 화면을 옆으로 넓힌다.
  it('긴 질문을 인용해도 대화 칸은 화면 폭에 맞춰 줄어들 수 있다', () => {
    useRoom.mockReturnValue(
      room([human('m1', '긴 질문 '.repeat(40)), answerTo('a1', 'm1')]),
    );
    render(<CollabRoom threadId="room-1" />);
    expect(
      screen.getByTestId('reply-quote').closest('main')?.className,
    ).toContain('min-w-0');
  });

  it('askedMsgId가 없는 답변과 사람 메시지에는 인용이 없다', () => {
    useRoom.mockReturnValue(room([human('m1', '말'), answerTo('a1', null)]));
    render(<CollabRoom threadId="room-1" />);
    expect(screen.queryByTestId('reply-quote')).toBeNull();
  });
});

describe('CollabRoom — 인용을 눌러 원 메시지로 이동(이슈 #488)', () => {
  const human = (id: string, content: string): RoomMessage => ({
    ...aiAnswer(id, content, null),
    from: { subject: 'kim', displayName: '김' },
  });
  const answerTo = (id: string, askedMsgId: string): RoomMessage => ({
    ...aiAnswer(id, '답', null),
    askedMsgId,
  });
  const messages = [
    human('m1', '첫 질문'),
    human('m2', '딴 이야기'),
    answerTo('a1', 'm1'),
  ];

  it('불러온 원 메시지면 그 메시지를 강조한다', () => {
    useRoom.mockReturnValue(room(messages));
    render(<CollabRoom threadId="room-1" />);

    fireEvent.click(screen.getByTestId('reply-quote'));

    expect(document.getElementById('entry-m1')?.className).toContain('ring-2');
  });

  it('불러오지 않은 과거면 이전 대화를 불러온다', () => {
    const current = room(
      [human('m2', '딴 이야기'), answerTo('a1', 'old')],
      null,
      { hasMoreHistory: true, oldestSeq: 10 },
    );
    useRoom.mockReturnValue(current);
    render(<CollabRoom threadId="room-1" />);

    fireEvent.click(screen.getByTestId('reply-quote'));

    expect(current.loadOlder).toHaveBeenCalledTimes(1);
    expect(screen.getByTestId('reply-quote').textContent).toBe(
      '↩ 원 메시지를 찾는 중…',
    );
  });

  it('이어 받은 뒤 원 메시지가 나타나면 이동하고 찾기를 멈춘다', () => {
    const before = room(
      [human('m2', '딴 이야기'), answerTo('a1', 'm1')],
      null,
      {
        hasMoreHistory: true,
        oldestSeq: 10,
      },
    );
    useRoom.mockReturnValue(before);
    const { rerender } = render(<CollabRoom threadId="room-1" />);
    fireEvent.click(screen.getByTestId('reply-quote'));

    useRoom.mockReturnValue(
      room(messages, null, { hasMoreHistory: true, oldestSeq: 1 }),
    );
    rerender(<CollabRoom threadId="room-1" />);

    expect(screen.getByTestId('reply-quote').textContent).toBe('↩ 김: 첫 질문');
    expect(toast.error).not.toHaveBeenCalled();
  });

  it('더 받을 과거가 없는데도 없으면 알리고 멈춘다', () => {
    const current = room(
      [human('m2', '딴 이야기'), answerTo('a1', 'old')],
      null,
      { hasMoreHistory: false, oldestSeq: 0 },
    );
    useRoom.mockReturnValue(current);
    render(<CollabRoom threadId="room-1" />);

    fireEvent.click(screen.getByTestId('reply-quote'));

    expect(toast.error).toHaveBeenCalledWith('원 메시지를 찾지 못했어요');
    expect(current.loadOlder).not.toHaveBeenCalled();
    expect(screen.getByTestId('reply-quote').textContent).toBe(
      '↩ 이전 메시지에 대한 답',
    );
  });

  it('이어 받았는데 가장 오래된 seq가 그대로면 실패로 보고 멈춘다', () => {
    const state = { hasMoreHistory: true, oldestSeq: 10 };
    const msgs = [human('m2', '딴 이야기'), answerTo('a1', 'old')];
    const first = room(msgs, null, state);
    useRoom.mockReturnValue(first);
    const { rerender } = render(<CollabRoom threadId="room-1" />);
    fireEvent.click(screen.getByTestId('reply-quote'));
    expect(first.loadOlder).toHaveBeenCalledTimes(1);

    // 받는 중 → 끝났는데 seq가 그대로(실패)
    useRoom.mockReturnValue({ ...first, loadingOlder: true });
    rerender(<CollabRoom threadId="room-1" />);
    useRoom.mockReturnValue({ ...first, loadingOlder: false });
    rerender(<CollabRoom threadId="room-1" />);

    expect(toast.error).toHaveBeenCalledTimes(1);
    expect(first.loadOlder).toHaveBeenCalledTimes(1);
  });
});

describe('CollabRoom — 방 대화 출처를 눌러 그 메시지로 이동(이슈 #531)', () => {
  const human = (id: string, content: string): RoomMessage => ({
    ...aiAnswer(id, content, null),
    from: { subject: 'kim', displayName: '김' },
  });
  const answerCiting = (msgId: string): RoomMessage => ({
    ...aiAnswer('a1', '정리한 답', null),
    citations: [
      {
        kind: 'CONVERSATION',
        docId: null,
        title: '12/24 09:00 김',
        snippet: '근거가 된 말',
        score: 0,
        msgId,
      },
    ],
  });
  it('기밀 문서를 인용한 답변 아래에 등급을 보인다(이슈 #544)', () => {
    const answer = answerCiting('m1');
    useRoom.mockReturnValue(
      room([
        {
          ...answer,
          citations: [
            {
              docId: 'd1',
              title: '예산안',
              snippet: '3억',
              score: 1,
              grade: 'SECRET',
            },
          ],
        },
      ]),
    );
    render(<CollabRoom threadId="room-1" />);

    expect(screen.getByText('기밀 근거 포함')).toBeTruthy();
  });

  const openSource = () => {
    fireEvent.click(screen.getByRole('button', { name: '방 대화 (1건)' }));
    fireEvent.click(screen.getByRole('button', { name: /근거가 된 말/ }));
  };

  it('불러온 메시지면 그 메시지를 강조한다', () => {
    useRoom.mockReturnValue(
      room([human('m1', '근거'), human('m2', '딴 말'), answerCiting('m1')]),
    );
    render(<CollabRoom threadId="room-1" />);

    openSource();

    expect(document.getElementById('entry-m1')?.className).toContain('ring-2');
    expect(document.getElementById('entry-m2')?.className).not.toContain(
      'ring-2',
    );
  });

  it('불러오지 않은 과거면 이전 대화를 불러오며 찾는 중이라고 알린다', () => {
    const current = room([human('m2', '딴 말'), answerCiting('old')], null, {
      hasMoreHistory: true,
      oldestSeq: 10,
    });
    useRoom.mockReturnValue(current);
    render(<CollabRoom threadId="room-1" />);

    openSource();

    expect(current.loadOlder).toHaveBeenCalledTimes(1);
    // 누른 항목과, 늘 있는 안내 자리에서 함께 알린다.
    const notices = screen.getAllByText('메시지를 찾는 중…');
    expect(notices).toHaveLength(2);
    expect(notices.filter((it) => it.getAttribute('role'))).toHaveLength(1);
  });

  it('찾는 중에 불러온 메시지로 이동하면 찾기를 그만둔다', () => {
    const answer = answerCiting('old');
    const current = room(
      [
        human('m1', '근거'),
        {
          ...answer,
          citations: [
            ...(answer.citations ?? []),
            {
              kind: 'CONVERSATION',
              docId: null,
              title: '12/24 09:01 김',
              snippet: '불러온 말',
              score: 0,
              msgId: 'm1',
            },
          ],
        },
      ],
      null,
      { hasMoreHistory: true, oldestSeq: 10 },
    );
    useRoom.mockReturnValue(current);
    const { rerender } = render(<CollabRoom threadId="room-1" />);
    fireEvent.click(screen.getByRole('button', { name: '방 대화 (2건)' }));
    fireEvent.click(screen.getByRole('button', { name: /근거가 된 말/ }));

    fireEvent.click(screen.getByRole('button', { name: /불러온 말/ }));

    expect(document.getElementById('entry-m1')?.className).toContain('ring-2');
    expect(screen.queryByText('메시지를 찾는 중…')).toBeNull();
    useRoom.mockReturnValue({
      ...current,
      state: { ...current.state, oldestSeq: 5 },
    });
    rerender(<CollabRoom threadId="room-1" />);
    expect(current.loadOlder).toHaveBeenCalledTimes(1);
  });

  it('한 번에 볼 수 있는 만큼 찾아도 없으면 다시 누르라고 알린다', () => {
    let oldestSeq = 5000;
    const messages = [human('m2', '딴 말'), answerCiting('old')];
    const at = (seq: number) =>
      room(messages, null, { hasMoreHistory: true, oldestSeq: seq });
    useRoom.mockReturnValue(at(oldestSeq));
    const { rerender } = render(<CollabRoom threadId="room-1" />);
    openSource();

    for (let page = 0; page < MAX_SEEK_PAGES; page++) {
      oldestSeq -= 50;
      useRoom.mockReturnValue(at(oldestSeq));
      rerender(<CollabRoom threadId="room-1" />);
    }

    expect(toast.error).toHaveBeenCalledExactlyOnceWith(
      '더 오래된 메시지예요. 다시 누르면 이어서 찾아요',
    );
  });
});

describe('CollabRoom — "AI 질의됨" 칩을 눌러 답변으로 이동(이슈 #488)', () => {
  const human = (id: string, content: string): RoomMessage => ({
    ...aiAnswer(id, content, null),
    from: { subject: 'kim', displayName: '김' },
  });
  const answerTo = (id: string, askedMsgId: string): RoomMessage => ({
    ...aiAnswer(id, '답', null),
    askedMsgId,
  });

  it('칩을 누르면 그 메시지에 대한 답변을 강조한다', () => {
    useRoom.mockReturnValue(
      room([
        human('m1', '첫 질문'),
        human('m2', '그냥 한 말'),
        answerTo('a1', 'm1'),
        human('m3', '또 한 말'),
        answerTo('a2', 'm3'),
      ]),
    );
    render(<CollabRoom threadId="room-1" />);

    const chips = screen.getAllByRole('button', { name: 'AI 질의됨' });
    expect(chips).toHaveLength(2);
    fireEvent.click(chips[0]);

    expect(document.getElementById('entry-a1')?.className).toContain('ring-2');
    expect(document.getElementById('entry-a2')?.className).not.toContain(
      'ring-2',
    );
  });

  it('질의되지 않은 메시지에는 칩이 없다', () => {
    useRoom.mockReturnValue(room([human('m1', '말')]));
    render(<CollabRoom threadId="room-1" />);
    expect(screen.queryByRole('button', { name: 'AI 질의됨' })).toBeNull();
  });
});

describe('CollabRoom — 에이전트 구분(#357)', () => {
  it('답한 에이전트를 이름 배지와 색 띠로 구분한다', () => {
    useRoom.mockReturnValue(
      room([
        { ...aiAnswer('a1', '재무 의견', null), agent: 'fin' },
        { ...aiAnswer('a2', '법률 의견', null), agent: 'law' },
        aiAnswer('a3', '기본 답', null),
      ]),
    );

    render(<CollabRoom threadId="room-1" />);

    // 대화 상대 목록에도 같은 배지가 있으므로 말풍선 안에서만 찾는다.
    const bubble = (text: string) =>
      screen.getByText(text).closest('div[id]') as HTMLElement;
    const fin = within(bubble('재무 의견')).getByText('FIN');
    expect(fin.getAttribute('title')).toBe('재무 분석');
    expect(fin.className).toContain('emerald');
    expect(bubble('재무 의견').className).toContain('border-l-emerald-500');
    expect(within(bubble('법률 의견')).getByText('LAW')).toBeTruthy();
    expect(within(bubble('기본 답')).getByText('AI')).toBeTruthy();
  });

  it('대화 상대 목록은 명단을 따로 읽지 않고 입장 때 읽은 결과를 접속자와 합쳐 보인다', async () => {
    vi.mocked(fetchThreadParticipants).mockClear();
    vi.mocked(fetchThreadParticipants).mockResolvedValue([
      {
        subject: 'me',
        role: 'OWNER',
        self: true,
        displayName: '나',
        pending: false,
        workspaceAccess: true,
      },
      {
        subject: 'other',
        role: 'MEMBER',
        self: false,
        displayName: '남',
        pending: false,
        workspaceAccess: true,
      },
    ]);
    const base = room([]);
    useRoom.mockReturnValue({
      ...base,
      state: {
        ...base.state,
        participants: [{ subject: 'me', displayName: '나' }],
      },
    });

    render(<CollabRoom threadId="room-1" />);

    expect(await screen.findByText('참여자 2명 · 접속 1')).toBeTruthy();
    expect(fetchThreadParticipants).toHaveBeenCalledTimes(1);
  });
});

describe('CollabRoom — 사람마다 다른 말풍선 색', () => {
  it('참여자 명단 순서대로 색을 나눠 주어 여섯 명의 말풍선 배경이 모두 다르다', async () => {
    const people = ['p0', 'p1', 'p2', 'p3', 'p4', 'p5'];
    vi.mocked(fetchThreadParticipants).mockResolvedValue(
      people.map((subject) => ({
        subject,
        role: 'MEMBER' as const,
        self: false,
        displayName: `이름${subject}`,
        pending: false,
        workspaceAccess: true,
      })),
    );
    useRoom.mockReturnValue(
      room(
        people.map((subject) => ({
          ...aiAnswer(`m-${subject}`, `${subject}의 말`, null),
          from: { subject, displayName: `이름${subject}` },
        })),
      ),
    );

    render(<CollabRoom threadId="room-1" />);

    await waitFor(() => {
      people.forEach((subject, index) => {
        const bubble = screen
          .getByText(`${subject}의 말`)
          .closest('div[id]') as HTMLElement;
        expect(bubble.className).toContain(SPEAKER_COLORS[index].bubble);
      });
    });
  });
});

describe('CollabRoom — 보내지 못한 메시지(이슈 #557)', () => {
  it('배너와 따로, 대화 목록 밖에 보이고 그 메시지를 다시 보낸다', () => {
    const resendUnsent = vi
      .fn<ReturnType<typeof useCollabRoom>['resendUnsent']>()
      .mockReturnValue({ clientMsgId: 'c1', turnId: 't1' });
    useRoom.mockReturnValue({
      ...room([], null, {
        error: {
          code: 'MESSAGE_DELIVERY_FAILED',
          message: '대기 중인 AI 요청이 취소되었습니다.',
          traceId: 't',
        },
      }),
      unsent: [
        {
          clientMsgId: 'c1',
          content: '잃어버린 말',
          attachmentIds: [],
          sending: false,
        },
        {
          clientMsgId: 'c2',
          content: '이미 보이는 말',
          attachmentIds: [],
          sending: false,
          shown: true,
        },
      ],
      resendUnsent,
    });

    render(<CollabRoom threadId="room-1" />);

    const row = screen.getByText('잃어버린 말').closest('li') as HTMLElement;
    expect(row.closest('.overflow-y-scroll')).toBeNull();
    expect(
      screen.getAllByRole('alert').map((alert) => alert.textContent),
    ).toHaveLength(2);
    fireEvent.click(within(row).getByRole('button', { name: '재전송' }));
    expect(resendUnsent).toHaveBeenCalledWith('c1');
    expect(toast.error).not.toHaveBeenCalled();
    // 대화에 이미 있는 메시지는 못 보낸 것으로 또 보이지 않는다(이슈 #564).
    expect(screen.queryByText('이미 보이는 말')).toBeNull();

    resendUnsent.mockReturnValue('offline');
    fireEvent.click(within(row).getByRole('button', { name: '재전송' }));
    expect(toast.error).toHaveBeenCalledTimes(1);
  });
});

describe('CollabRoom — AI 도구 실행 확인창(이슈 #435)', () => {
  const waiting = (mine: boolean): RoomConfirmation => ({
    confirmationId: 'confirm-1',
    msgId: 'agent-msg-1',
    kind: 'DOCUMENT_REVISE',
    target: '규정.docx',
    expiresInMs: 60_000,
    mine,
  });

  it('AI를 부른 사람의 화면에는 창을 띄우고, 답을 이 방으로 보낸다', () => {
    useRoom.mockReturnValue(room([], null, { confirmation: waiting(true) }));

    render(<CollabRoom threadId="room-1" />);

    expect(
      within(screen.getByRole('alertdialog')).getByText(
        '「규정.docx」의 개정본을 만들어 방 문서로 등록할까요?',
      ),
    ).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '만들지 않기' }));
    expect(decideToolConfirmation).toHaveBeenCalledWith(
      'room-1',
      'confirm-1',
      false,
    );
  });

  it('같은 방의 다른 사람 화면은 창으로 막지 않는다', () => {
    useRoom.mockReturnValue(room([], null, { confirmation: waiting(false) }));

    render(<CollabRoom threadId="room-1" />);

    // 창은 화면 전체를 막아서, 다른 사람에게 뜨면 AI를 부른 사람이 답할 때까지 그 사람은 아무것도 못 한다.
    expect(screen.queryByRole('alertdialog')).toBeNull();
  });
});
