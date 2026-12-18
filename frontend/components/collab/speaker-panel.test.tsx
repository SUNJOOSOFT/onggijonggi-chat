// @vitest-environment jsdom
/********************************************************
 파일명 : speaker-panel.test.tsx (components/collab)
 설 명 : 대화 상대 목록(#357 후속) — 명단(REST)과 접속자(WS)를 합치는 규칙, 에이전트를 눌러 멘션을 넘기는 것, 좁은 화면
 서랍, 그리고 예전 ParticipantsSheet(#173)가 맡던 참여자 관리(초대·초대 취소·제거·위임·나가기)를 본다.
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
import { afterEach, describe, expect, it, vi } from 'vitest';

import type { InviteCandidate, ThreadParticipant } from '@/lib/api/collab';
import { ParticipantActionDialog } from './participant-action-dialog';
import {
  SpeakerColumn,
  SpeakerDrawer,
  SpeakerList,
  mergeSpeakers,
} from './speaker-panel';
import { useParticipantManager } from './use-participant-manager';

const mocks = vi.hoisted(() => ({
  inviteParticipant: vi.fn(),
  removeParticipant: vi.fn(),
  revokeInvitation: vi.fn(),
  searchInviteCandidates: vi.fn(),
  transferOwnership: vi.fn(),
  fetchThreadParticipants: vi.fn(),
  router: { push: vi.fn() },
  toastError: vi.fn(),
}));

vi.mock('@/lib/api/collab', () => ({
  inviteParticipant: mocks.inviteParticipant,
  removeParticipant: mocks.removeParticipant,
  revokeInvitation: mocks.revokeInvitation,
  searchInviteCandidates: mocks.searchInviteCandidates,
  transferOwnership: mocks.transferOwnership,
  fetchThreadParticipants: mocks.fetchThreadParticipants,
}));
vi.mock('next/navigation', () => ({ useRouter: () => mocks.router }));
vi.mock('sonner', () => ({ toast: { error: mocks.toastError } }));

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

function person(
  subject: string,
  overrides: Partial<ThreadParticipant> = {},
): ThreadParticipant {
  return {
    subject,
    role: 'MEMBER',
    self: false,
    displayName: subject,
    pending: false,
    workspaceAccess: true,
    ...overrides,
  };
}

const owner = person('owner', {
  role: 'OWNER',
  self: true,
  displayName: '방장',
});
const member = person('member', { displayName: '참가자' });
const waiting = person('waiting', { displayName: '대기 초대', pending: true });
const candidate: InviteCandidate = {
  subject: 'cand',
  displayName: '초대 후보',
};
/** 내가 평범한 참가자일 때의 방 소유자 줄. */
const boss = person('boss', { role: 'OWNER', displayName: '방장님' });
const me = person('me', { self: true, displayName: '나' });

type Presence = { subject: string; displayName: string }[];

/** 방(CollabRoom)처럼 매니저 하나를 목록과 확인 대화상자가 함께 쓴다. */
function Harness({
  roster,
  presence = [],
  onCall = () => {},
  rosterStatus = 'loaded',
  onReloadRoster = () => {},
  rosterError = null,
  canCall = true,
}: {
  roster: ThreadParticipant[];
  presence?: Presence;
  onCall?: (mention: string) => void;
  rosterStatus?: 'loading' | 'loaded' | 'error';
  onReloadRoster?: () => void;
  rosterError?: string | null;
  canCall?: boolean;
}) {
  const manager = useParticipantManager('thread-id', roster);
  return (
    <>
      <SpeakerList
        roster={roster}
        rosterStatus={rosterStatus}
        rosterError={rosterError}
        onReloadRoster={onReloadRoster}
        presence={presence}
        manager={manager}
        onCall={onCall}
        canCall={canCall}
      />
      <ParticipantActionDialog manager={manager} />
    </>
  );
}

function openMenu(name: string) {
  fireEvent.keyDown(screen.getByRole('button', { name: `${name} 관리` }), {
    key: 'Enter',
  });
}

describe('mergeSpeakers', () => {
  it('명단보다 접속 프레임이 먼저 와도 접속자를 빼지 않는다', () => {
    const merged = mergeSpeakers([], [{ subject: 'a', displayName: '가' }]);

    expect(merged).toEqual([
      {
        subject: 'a',
        displayName: '가',
        online: true,
        self: false,
        status: 'member',
        person: null,
      },
    ]);
  });

  it('명단이 도착하면 같은 사람이 두 줄이 되지 않는다', () => {
    const merged = mergeSpeakers(
      [person('a', { displayName: '가', self: true })],
      [{ subject: 'a', displayName: '가' }],
    );

    expect(merged).toHaveLength(1);
    expect(merged[0]).toMatchObject({ online: true, self: true });
  });

  it('접속 중 → 오프라인 → 대기 초대 순으로 놓고, 같은 순위에서는 명단 순서를 지킨다', () => {
    const merged = mergeSpeakers(
      [
        person('off1'),
        person('wait', { pending: true }),
        person('on1'),
        person('off2'),
        person('on2'),
      ],
      [
        { subject: 'on2', displayName: 'on2' },
        { subject: 'on1', displayName: 'on1' },
      ],
    );

    expect(merged.map((entry) => entry.subject)).toEqual([
      'on1',
      'on2',
      'off1',
      'off2',
      'wait',
    ]);
  });

  it('권한을 잃은 참가자와 대기 초대를 구분해 표시한다', () => {
    const merged = mergeSpeakers(
      [person('x', { workspaceAccess: false }), person('y', { pending: true })],
      [],
    );

    expect(merged.map((entry) => entry.status)).toEqual([
      'noAccess',
      'pending',
    ]);
  });
});

describe('SpeakerList — 에이전트와 명단', () => {
  it('에이전트 넷(AI·SOL·FIN·LAW)을 역할과 함께 보이고, 누르면 멘션 표기를 넘긴다', () => {
    const onCall = vi.fn();
    render(<Harness roster={[owner]} onCall={onCall} />);

    for (const label of ['AI', 'SOL', 'FIN', 'LAW']) {
      expect(
        screen.getByLabelText(new RegExp(`^${label} 부르기`)),
      ).toBeTruthy();
    }
    expect(screen.getByText('법률·노무 검토')).toBeTruthy();
    fireEvent.click(screen.getByLabelText('FIN 부르기 — 재무 분석'));
    expect(onCall).toHaveBeenCalledWith('@FIN');
  });

  it('안내 문구를 따로 두지 않는다', () => {
    render(<Harness roster={[owner]} />);

    expect(screen.queryByText(/입력창에 멘션이 들어갑니다/)).toBeNull();
  });

  it('참여자 수와 접속 수를 머리글에 보인다', () => {
    render(
      <Harness
        roster={[owner, member, waiting]}
        presence={[{ subject: 'owner', displayName: '방장' }]}
      />,
    );

    expect(screen.getByText('참여자 3명 · 접속 1')).toBeTruthy();
    expect(screen.getByText('초대 대기')).toBeTruthy();
    expect(screen.getByText('소유자')).toBeTruthy();
  });

  it('워크스페이스 권한을 잃은 참가자에게만 권한 없음을 표시한다', () => {
    render(
      <Harness
        roster={[
          owner,
          person('lost', {
            displayName: '권한 잃은 참가자',
            workspaceAccess: false,
          }),
        ]}
      />,
    );

    expect(screen.getAllByText('권한 없음')).toHaveLength(1);
    expect(
      screen.getByText('권한 잃은 참가자').parentElement?.textContent,
    ).toContain('권한 없음');
  });

  it('명단을 못 읽었으면 알리고 다시 시도할 수 있다', () => {
    const onReloadRoster = vi.fn();
    render(
      <Harness
        roster={[]}
        rosterStatus="error"
        onReloadRoster={onReloadRoster}
      />,
    );

    expect(screen.getByText('명단을 불러오지 못했어요.')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '다시 시도' }));
    expect(onReloadRoster).toHaveBeenCalledTimes(1);
  });

  it('명단을 못 읽은 까닭(서버 오류 문구)을 함께 보인다', () => {
    render(
      <Harness
        roster={[]}
        rosterStatus="error"
        rosterError="요청이 너무 많아요. 잠시 후 다시 시도해 주세요."
      />,
    );

    expect(
      screen.getByText(
        '명단을 불러오지 못했어요. 요청이 너무 많아요. 잠시 후 다시 시도해 주세요.',
      ),
    ).toBeTruthy();
  });

  it('연결이 끊겨 부를 수 없는 동안은 에이전트 항목을 끈다', () => {
    const onCall = vi.fn();
    render(<Harness roster={[]} canCall={false} onCall={onCall} />);

    const fin = screen.getByLabelText('FIN 부르기 — 재무 분석');
    // disabled가 아니라 aria-disabled다 — 포커스가 있던 항목이 꺼져도 포커스를 잃지 않게.
    expect(fin.getAttribute('aria-disabled')).toBe('true');
    fireEvent.click(fin);
    expect(onCall).not.toHaveBeenCalled();
  });

  it('명단을 읽는 중에는 그렇게 알린다', () => {
    render(<Harness roster={[]} rosterStatus="loading" />);

    expect(screen.getByText('명단을 불러오는 중…')).toBeTruthy();
  });
});

describe('SpeakerList — 참여자 관리(#23·#172·#173)', () => {
  it('소유자가 아니면 남을 관리하는 메뉴도 초대 검색도 없고, 내 줄에는 나가기만 있다', () => {
    render(<Harness roster={[me, boss, member]} />);

    expect(screen.queryByRole('button', { name: '참가자 관리' })).toBeNull();
    expect(screen.queryByRole('button', { name: '방장님 관리' })).toBeNull();
    expect(screen.queryByLabelText('사람 초대')).toBeNull();
    openMenu('나');
    expect(screen.getByRole('menuitem', { name: '나가기' })).toBeTruthy();
    expect(screen.queryByRole('menuitem', { name: '제거' })).toBeNull();
  });

  it('초대: 두 글자 이상 검색해 고르면 초대하고, 명단을 직접 다시 읽지 않는다', async () => {
    mocks.searchInviteCandidates.mockResolvedValue([candidate]);
    mocks.inviteParticipant.mockResolvedValue(undefined);
    render(<Harness roster={[owner, member]} />);

    fireEvent.change(screen.getByLabelText('사람 초대'), {
      target: { value: '후보' },
    });
    fireEvent.click(await screen.findByRole('button', { name: '초대' }));

    await waitFor(() =>
      expect(mocks.inviteParticipant).toHaveBeenCalledWith(
        'thread-id',
        candidate.subject,
      ),
    );
    expect(mocks.fetchThreadParticipants).not.toHaveBeenCalled();
  });

  it('지우기 버튼으로 검색어를 한 번에 지우고 입력창에 포커스를 돌려준다', () => {
    render(<Harness roster={[owner]} />);
    const input = screen.getByLabelText('사람 초대') as HTMLInputElement;
    expect(screen.queryByLabelText('검색어 지우기')).toBeNull();

    fireEvent.change(input, { target: { value: 'demo1' } });
    fireEvent.click(screen.getByLabelText('검색어 지우기'));

    expect(input.value).toBe('');
    expect(document.activeElement).toBe(input);
    expect(screen.queryByLabelText('검색어 지우기')).toBeNull();
  });

  it('한 글자만 쓰면 검색하지 않고 안내한다', () => {
    render(<Harness roster={[owner]} />);

    fireEvent.change(screen.getByLabelText('사람 초대'), {
      target: { value: '가' },
    });

    expect(screen.getByText('두 글자 이상 입력하세요.')).toBeTruthy();
    expect(mocks.searchInviteCandidates).not.toHaveBeenCalled();
  });

  it('초대 취소: 대기 초대 줄의 메뉴에서 취소한다', async () => {
    mocks.revokeInvitation.mockResolvedValue(undefined);
    render(<Harness roster={[owner, member, waiting]} />);

    openMenu('대기 초대');
    fireEvent.click(await screen.findByRole('menuitem', { name: '초대 취소' }));

    await waitFor(() =>
      expect(mocks.revokeInvitation).toHaveBeenCalledWith(
        'thread-id',
        waiting.subject,
      ),
    );
    expect(mocks.fetchThreadParticipants).not.toHaveBeenCalled();
  });

  it('제거: 확인을 거친 뒤에야 제거한다', async () => {
    mocks.removeParticipant.mockResolvedValue(undefined);
    render(<Harness roster={[owner, member]} />);

    openMenu('참가자');
    fireEvent.click(await screen.findByRole('menuitem', { name: '제거' }));
    expect(mocks.removeParticipant).not.toHaveBeenCalled();
    expect(await screen.findByText('참여자를 제거할까요?')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '확인' }));

    await waitFor(() =>
      expect(mocks.removeParticipant).toHaveBeenCalledWith(
        'thread-id',
        member.subject,
      ),
    );
    expect(mocks.fetchThreadParticipants).not.toHaveBeenCalled();
  });

  it('확인 대화상자를 취소하면 그 줄의 메뉴 버튼으로 포커스가 돌아간다', async () => {
    render(<Harness roster={[owner, member]} />);
    const trigger = screen.getByRole('button', { name: '참가자 관리' });

    openMenu('참가자');
    fireEvent.click(await screen.findByRole('menuitem', { name: '제거' }));
    expect(await screen.findByText('참여자를 제거할까요?')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '취소' }));

    await waitFor(() =>
      expect(screen.queryByText('참여자를 제거할까요?')).toBeNull(),
    );
    await waitFor(() => expect(document.activeElement).toBe(trigger));
  });

  it('확인으로 닫으면(명단이 바뀌어 메뉴 버튼이 꺼지거나 사라진다) 참여자 목록 구역으로 포커스를 둔다', async () => {
    mocks.transferOwnership.mockResolvedValue(undefined);
    render(<Harness roster={[owner, member]} />);

    openMenu('참가자');
    fireEvent.click(
      await screen.findByRole('menuitem', { name: '소유권 위임' }),
    );
    fireEvent.click(await screen.findByRole('button', { name: '확인' }));

    await waitFor(() =>
      expect(screen.queryByText('소유권을 넘길까요?')).toBeNull(),
    );
    await waitFor(() =>
      expect(document.activeElement).toBe(
        screen.getByRole('region', { name: '참여자' }),
      ),
    );
  });

  it('소유권 위임: 확인 뒤 위임한다', async () => {
    mocks.transferOwnership.mockResolvedValue(undefined);
    render(<Harness roster={[owner, member]} />);

    openMenu('참가자');
    fireEvent.click(
      await screen.findByRole('menuitem', { name: '소유권 위임' }),
    );
    fireEvent.click(await screen.findByRole('button', { name: '확인' }));

    await waitFor(() =>
      expect(mocks.transferOwnership).toHaveBeenCalledWith(
        'thread-id',
        member.subject,
      ),
    );
    expect(mocks.fetchThreadParticipants).not.toHaveBeenCalled();
  });

  it('나가기에 성공하면 알린 뒤 방 목록으로 보낸다 — 뒤따르는 명단 404를 제거당했다고 알리지 않게', async () => {
    mocks.removeParticipant.mockResolvedValue(undefined);
    const order: string[] = [];
    mocks.router.push.mockImplementationOnce(() => order.push('push'));
    function LeaveHarness() {
      const manager = useParticipantManager('thread-id', [me, boss], () =>
        order.push('leave'),
      );
      return (
        <>
          <button
            type="button"
            onClick={() => manager.request({ kind: 'remove', target: me })}
          >
            나가기 요청
          </button>
          <button type="button" onClick={() => manager.confirm()}>
            나가기 확정
          </button>
        </>
      );
    }
    render(<LeaveHarness />);
    fireEvent.click(screen.getByRole('button', { name: '나가기 요청' }));
    fireEvent.click(screen.getByRole('button', { name: '나가기 확정' }));

    await waitFor(() => expect(order).toEqual(['leave', 'push']));
  });

  it('나가기에 성공하면 방 목록으로 보낸다', async () => {
    mocks.removeParticipant.mockResolvedValue(undefined);
    render(<Harness roster={[me, boss]} />);

    openMenu('나');
    fireEvent.click(await screen.findByRole('menuitem', { name: '나가기' }));
    expect(await screen.findByText('이 방에서 나갈까요?')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '확인' }));

    await waitFor(() =>
      expect(mocks.router.push).toHaveBeenCalledWith('/collab'),
    );
  });

  it('소유자가 위임 없이 나가려다 409를 받으면 위임을 먼저 하라고 알린다', async () => {
    mocks.removeParticipant.mockRejectedValue(
      new Error(
        JSON.stringify({ error: { code: 'PARTICIPANT_STATE_CONFLICT' } }),
      ),
    );
    render(<Harness roster={[owner, member]} />);

    openMenu('방장');
    fireEvent.click(await screen.findByRole('menuitem', { name: '나가기' }));
    fireEvent.click(await screen.findByRole('button', { name: '확인' }));

    await waitFor(() =>
      expect(mocks.toastError).toHaveBeenCalledWith(
        '다른 사람에게 먼저 위임해야 나갈 수 있어요.',
      ),
    );
    expect(mocks.router.push).not.toHaveBeenCalled();
  });
});

describe('SpeakerDrawer', () => {
  function renderDrawer(
    onCall = vi.fn(),
    {
      onAfterClose,
      withColumn = false,
    }: { onAfterClose?: () => void; withColumn?: boolean } = {},
  ) {
    const roster = [owner, member];
    function DrawerHarness() {
      const manager = useParticipantManager('thread-id', roster);
      return (
        <>
          {withColumn && (
            <SpeakerColumn
              roster={roster}
              rosterStatus="loaded"
              onReloadRoster={() => {}}
              presence={[]}
              manager={manager}
              onCall={onCall}
            />
          )}
          <SpeakerDrawer
            roster={roster}
            rosterStatus="loaded"
            onReloadRoster={() => {}}
            presence={[]}
            manager={manager}
            onCall={onCall}
            onAfterClose={onAfterClose}
          />
          <ParticipantActionDialog manager={manager} />
        </>
      );
    }
    return render(<DrawerHarness />);
  }

  it('열기 전에는 목록을 그리지 않고, 에이전트를 고르면 멘션을 넘기고 닫는다', () => {
    const onCall = vi.fn();
    renderDrawer(onCall);
    expect(screen.queryByLabelText(/^FIN 부르기/)).toBeNull();

    fireEvent.click(screen.getByLabelText('대화 상대 열기'));
    fireEvent.click(screen.getByLabelText('FIN 부르기 — 재무 분석'));

    expect(onCall).toHaveBeenCalledWith('@FIN');
    expect(screen.queryByLabelText(/^FIN 부르기/)).toBeNull();
  });

  it('제거를 고르면 서랍을 연 채 확인 대화상자를 띄우고, 취소하면 서랍 안의 그 줄 메뉴 버튼으로 포커스가 돌아간다', async () => {
    renderDrawer();

    fireEvent.click(screen.getByLabelText('대화 상대 열기'));
    const trigger = screen.getByRole('button', { name: '참가자 관리' });
    openMenu('참가자');
    fireEvent.click(await screen.findByRole('menuitem', { name: '제거' }));

    expect(await screen.findByText('참여자를 제거할까요?')).toBeTruthy();
    // 실제 누름처럼 pointerdown부터 — 서랍이 대화상자 누름을 바깥 누름으로 보고 닫히지 않는지까지 본다.
    fireEvent.pointerDown(screen.getByRole('button', { name: '취소' }));
    fireEvent.click(screen.getByRole('button', { name: '취소' }));

    await waitFor(() =>
      expect(screen.queryByText('참여자를 제거할까요?')).toBeNull(),
    );
    expect(screen.getByLabelText('FIN 부르기 — 재무 분석')).toBeTruthy();
    await waitFor(() => expect(document.activeElement).toBe(trigger));
  });

  it('서랍을 연 채 창이 넓어져 고정 열이 나타나면 서랍을 닫는다', async () => {
    const listeners = new Set<() => void>();
    const media = {
      matches: false,
      addEventListener: (_: string, listener: () => void) =>
        listeners.add(listener),
      removeEventListener: (_: string, listener: () => void) =>
        listeners.delete(listener),
    };
    const original = window.matchMedia;
    window.matchMedia = vi.fn(
      () => media,
    ) as unknown as typeof window.matchMedia;
    try {
      const onAfterClose = vi.fn();
      renderDrawer(vi.fn(), { onAfterClose });
      fireEvent.click(screen.getByLabelText('대화 상대 열기'));
      expect(screen.getByLabelText('FIN 부르기 — 재무 분석')).toBeTruthy();

      act(() => {
        media.matches = true;
        for (const listener of listeners) listener();
      });

      expect(screen.queryByLabelText(/^FIN 부르기/)).toBeNull();
      // 트리거가 숨으므로 입력창으로 포커스를 돌려주고, 닫힌 서랍은 더 듣지 않는다.
      await waitFor(() => expect(onAfterClose).toHaveBeenCalledTimes(1));
      expect(listeners.size).toBe(0);
    } finally {
      window.matchMedia = original;
    }
  });

  it('확인 대화상자를 띄운 채 창이 넓어져 서랍이 닫히면, 취소한 뒤 고정 열의 참여자 목록으로 포커스를 둔다', async () => {
    const listeners = new Set<() => void>();
    const media = {
      matches: false,
      addEventListener: (_: string, listener: () => void) =>
        listeners.add(listener),
      removeEventListener: (_: string, listener: () => void) =>
        listeners.delete(listener),
    };
    const original = window.matchMedia;
    window.matchMedia = vi.fn(
      () => media,
    ) as unknown as typeof window.matchMedia;
    try {
      renderDrawer(vi.fn(), { withColumn: true });
      fireEvent.click(screen.getByLabelText('대화 상대 열기'));
      const drawer = screen.getByRole('dialog', { name: '대화 상대' });
      fireEvent.keyDown(
        within(drawer).getByRole('button', { name: '참가자 관리' }),
        { key: 'Enter' },
      );
      fireEvent.click(await screen.findByRole('menuitem', { name: '제거' }));
      expect(await screen.findByText('참여자를 제거할까요?')).toBeTruthy();

      act(() => {
        media.matches = true;
        for (const listener of listeners) listener();
      });
      await waitFor(() =>
        expect(screen.queryByRole('dialog', { name: '대화 상대' })).toBeNull(),
      );
      fireEvent.click(screen.getByRole('button', { name: '취소' }));

      await waitFor(() =>
        expect(screen.queryByText('참여자를 제거할까요?')).toBeNull(),
      );
      await waitFor(() =>
        expect(document.activeElement).toBe(
          screen.getByRole('region', { name: '참여자' }),
        ),
      );
    } finally {
      window.matchMedia = original;
    }
  });
});
