'use client';

/********************************************************
 파일명 : use-participant-manager.ts (components/collab)
 설 명 : 협업방 참여자 관리 동작(이슈 #23·#172) — 초대 검색·초대, 초대 취소, 제거·나가기, 소유권 위임. 예전에는
 헤더의 ParticipantsSheet가 갖고 있던 것을 대화 상대 목록으로 옮기며 훅으로 뺐다. 동작·문구·서버 호출은 그대로다.

 명단은 이 훅이 읽지 않는다. 방 입장 때 읽는 조회(use-thread-approvals)의 결과를 받아 쓰고, 동작이 성공해도 직접 다시
 읽지 않는다 — 서버가 보내는 participant.changed(#129)가 그 조회를 다시 돌린다(#173). 대화 상대 목록은 고정 열과 서랍이
 같은 목록을 그리므로 상태는 방(CollabRoom)에 하나만 둔다.
 *********************************************************/

import { useRouter } from 'next/navigation';
import { useEffect, useState } from 'react';
import { toast } from 'sonner';

import {
  type InviteCandidate,
  type ThreadParticipant,
  inviteParticipant,
  removeParticipant,
  revokeInvitation,
  searchInviteCandidates,
  transferOwnership,
} from '@/lib/api/collab';
import { resolveChatError } from '@/lib/api/errors';

export interface PendingParticipantAction {
  kind: 'remove' | 'transfer';
  target: ThreadParticipant;
  /** 확인 대화상자를 닫은 뒤 포커스를 돌려줄 자리(그 줄의 메뉴 버튼). 메뉴 항목에서 연 대화상자는 스스로
   * 돌아갈 자리를 잃는다 — 대화상자가 열릴 때 포커스가 있던 메뉴 항목이 메뉴와 함께 사라지기 때문이다. */
  returnFocus?: HTMLElement | null;
}

export interface ParticipantManager {
  /** 내 역할. 명단을 아직 못 읽었으면 undefined다. 초대·제거·위임은 OWNER만 한다. */
  callerRole: ThreadParticipant['role'] | undefined;
  busy: boolean;
  /** 확인 대화상자가 기다리는 동작. 없으면 null이다. */
  pending: PendingParticipantAction | null;
  /** 제거·나가기·위임은 확인을 거친다. 대화상자를 연다. */
  request: (action: PendingParticipantAction) => void;
  cancel: () => void;
  confirm: () => Promise<void>;
  revoke: (target: ThreadParticipant) => Promise<void>;
  invite: {
    query: string;
    setQuery: (query: string) => void;
    candidates: InviteCandidate[];
    searching: boolean;
    submit: (candidate: InviteCandidate) => Promise<void>;
  };
}

export function useParticipantManager(
  threadId: string,
  roster: ThreadParticipant[],
  /** 내가 스스로 나가는 데 성공했을 때, 방 목록으로 보내기 직전에 부른다. 그 뒤에 오는 명단 404를 "제거당했다"로 알리지 않게 한다. */
  onLeave?: () => void,
): ParticipantManager {
  const router = useRouter();
  const [pending, setPending] = useState<PendingParticipantAction | null>(null);
  const [busy, setBusy] = useState(false);
  const [query, setQuery] = useState('');
  const [candidates, setCandidates] = useState<InviteCandidate[]>([]);
  const [searching, setSearching] = useState(false);
  const callerRole = roster.find((person) => person.self)?.role;

  /**
   * 검색어가 멎으면 후보를 불러온다. 타이핑마다 부르면 Keycloak Admin API를 글자 수만큼
   * 두드리게 된다 — 250ms는 사람이 한 단어를 마치는 간격이다.
   *
   * 두 글자 미만은 서버가 빈 목록으로 답하므로 아예 부르지 않는다. 응답이 늦게 도착한 이전
   * 검색이 최신 결과를 덮지 않도록 cancelled 플래그로 막는다.
   */
  useEffect(() => {
    const trimmed = query.trim();
    if (callerRole !== 'OWNER' || trimmed.length < 2) {
      setCandidates([]);
      setSearching(false);
      return;
    }
    let cancelled = false;
    setSearching(true);
    const timer = setTimeout(() => {
      searchInviteCandidates(threadId, trimmed)
        .then((found) => {
          if (!cancelled) setCandidates(found);
        })
        .catch((err) => {
          if (!cancelled) {
            setCandidates([]);
            toast.error(resolveChatError(err as Error).message);
          }
        })
        .finally(() => {
          if (!cancelled) setSearching(false);
        });
    }, 250);
    return () => {
      cancelled = true;
      clearTimeout(timer);
    };
  }, [query, threadId, callerRole]);

  /** 한 번에 하나의 동작만 — 진행 중이면 누른 것을 무시한다. */
  async function run(action: () => Promise<void>) {
    if (busy) return;
    setBusy(true);
    try {
      await action();
    } catch (err) {
      toast.error(resolveChatError(err as Error).message);
    } finally {
      setBusy(false);
    }
  }

  /**
   * 고른 사람을 초대한다. subject는 검색 결과가 들고 있던 값을 그대로 되돌려 주는 것이라
   * 사람이 UUID를 볼 일이 없다(이슈 #172).
   */
  const submit = (candidate: InviteCandidate) =>
    run(async () => {
      await inviteParticipant(threadId, candidate.subject);
      setQuery('');
      setCandidates([]);
    });

  /** 대기 초대를 거둔다. 성공하면 서버 변경 알림으로 명단이 다시 읽혀 그 줄이 사라진다. */
  const revoke = (target: ThreadParticipant) =>
    run(async () => {
      await revokeInvitation(threadId, target.subject);
    });

  async function confirm() {
    const action = pending;
    if (!action) return;
    setPending(null);
    setBusy(true);
    try {
      if (action.kind === 'remove') {
        await removeParticipant(threadId, action.target.subject);
        if (action.target.self) {
          // 나 자신을 제거해 성공했다 — 더 이상 참가자가 아니므로 방 목록으로 보낸다.
          onLeave?.();
          router.push('/collab');
          return;
        }
      } else {
        await transferOwnership(threadId, action.target.subject);
      }
    } catch (err) {
      const { code, message } = resolveChatError(err as Error);
      // OWNER 본인이 위임 없이 나가려 한 409만 예외 — 경합을 전제한 공용 문구가 틀린 조언이 된다.
      if (
        action.kind === 'remove' &&
        action.target.self &&
        code === 'PARTICIPANT_STATE_CONFLICT'
      ) {
        toast.error('다른 사람에게 먼저 위임해야 나갈 수 있어요.');
      } else {
        toast.error(message);
      }
    } finally {
      setBusy(false);
    }
  }

  return {
    callerRole,
    busy,
    pending,
    request: setPending,
    cancel: () => setPending(null),
    confirm,
    revoke,
    invite: { query, setQuery, candidates, searching, submit },
  };
}
