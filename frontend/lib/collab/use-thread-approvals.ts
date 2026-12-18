/********************************************************
 파일명 : use-thread-approvals.ts (lib/collab)
 설 명 : 협업방의 승인 요청 목록을 들고 토스트를 띄우는 훅(이슈 #407). approval.changed 프레임에는 요청 내용이
 없으므로, 방에 들어올 때·연결이 다시 열릴 때·프레임이 올 때마다(revision) REST 목록을 다시 읽는다. 접속하지
 않았던 동안의 대기 요청도 이 조회로 보인다.

 토스트 여부는 서버가 거르지 않고 이 화면이 이전 목록과 견줘 정한다(approval-diff.ts). 이름은 참여자 명단에서
 subject로 찾으며, 명단에 없는 사람(이미 나간 사람)은 subject를 그대로 보인다.
 *********************************************************/

import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { toast } from 'sonner';

import {
  type ThreadParticipant,
  fetchThreadParticipants,
} from '@/lib/api/collab';
import { resolveChatError } from '@/lib/api/errors';
import { useRateLimitRecovery } from '@/lib/api/rate-limit';
import {
  type ThreadApproval,
  listThreadApprovals,
} from '@/lib/api/thread-approvals';
import { approvalToasts } from './approval-diff';

export type RosterStatus = 'loading' | 'loaded' | 'error';

/** 조회가 실패했을 때 다시 읽는 횟수와 첫 대기(ms). 대기는 두 배씩 늘어난다(3s, 6s, 12s). */
const MAX_RETRIES = 3;
const RETRY_BASE_MS = 3000;

export interface ThreadApprovals {
  approvals: ThreadApproval[];
  /** 내가 지금 승인·반려할 수 있는 요청. 오래된 것부터다. */
  decidable: ThreadApproval[];
  /** 방 참여자 명단(대기 초대 포함). 방에 들어올 때와 participant.changed 때 읽은 마지막 결과다. 화자 목록이 같은 조회를 재사용한다. */
  participants: ThreadParticipant[];
  /** 명단 조회 상태. 한 번이라도 읽었으면 이후 갱신이 실패해도 loaded로 남는다(옛 목록을 지우지 않는다). */
  rosterStatus: RosterStatus;
  /** 명단 조회가 마지막으로 실패한 까닭(사용자에게 보일 문구). 읽는 데 성공하면 null이다. */
  rosterError: string | null;
  /** 명단을 다시 읽는다(조회가 실패했을 때의 "다시 시도"). */
  reloadRoster: () => void;
  /** subject의 표시 이름. 명단에 없으면 subject다. */
  nameOf: (subject: string) => string;
  /** 나의 subject. 명단을 읽기 전에는 null이다. */
  self: string | null;
  /** 목록을 다시 읽는다. 내가 요청하거나 처리한 직후 호출한다. */
  reload: () => void;
}

export function useThreadApprovals(
  threadId: string,
  {
    revision,
    open,
    participantsRevision,
    onOpenRequest,
    onRosterGone,
  }: {
    /** approval.changed를 받을 때마다 오르는 눈금(Room.approvalsRevision). */
    revision: number;
    /** WS가 열려 있는지. 닫혔다 다시 열리면 끊긴 동안의 변화를 따라잡아야 한다. */
    open: boolean;
    participantsRevision: number;
    /** 토스트의 "확인"을 눌렀을 때 그 요청을 연다. */
    onOpenRequest: (approval: ThreadApproval) => void;
    /** 명단을 한 번 읽은 뒤 조회가 404면 — 더 이상 이 방의 참가자가 아니다(남이 먼저 제거했든 내가 나갔든 같다). 방 목록으로 보낸다. */
    onRosterGone?: () => void;
  },
): ThreadApprovals {
  const [approvals, setApprovals] = useState<ThreadApproval[]>([]);
  const [names, setNames] = useState<Map<string, string>>(new Map());
  const [roster, setRoster] = useState<ThreadParticipant[]>([]);
  const [rosterStatus, setRosterStatus] = useState<RosterStatus>('loading');
  const [rosterError, setRosterError] = useState<string | null>(null);
  const [rosterTick, setRosterTick] = useState(0);
  /** 이 방 명단을 한 번이라도 읽었는지. 읽은 적이 없는데 404면 처음부터 참가자가 아니었던 것이라(남의 방·지운 방 링크)
   * "더 이상 참가자가 아니다"로 알리지 않는다 — 그 경우는 방 화면이 들어갈 수 없다고 보인다. */
  const rosterLoadedRef = useRef(false);
  const onRosterGoneRef = useRef(onRosterGone);
  onRosterGoneRef.current = onRosterGone;
  const [self, setSelf] = useState<string | null>(null);
  const [reloadTick, setReloadTick] = useState(0);
  /** 마지막으로 읽은 목록. null이면 아직 한 번도 못 읽어 첫 조회에서 토스트를 띄우지 않는다. */
  const previousRef = useRef<ThreadApproval[] | null>(null);
  const selfRef = useRef<string | null>(null);
  selfRef.current = self;
  const nameOfRef = useRef<(subject: string) => string>((subject) => subject);
  const onOpenRequestRef = useRef(onOpenRequest);
  onOpenRequestRef.current = onOpenRequest;

  const nameOf = useCallback(
    (subject: string) => names.get(subject) ?? subject,
    [names],
  );
  nameOfRef.current = nameOf;

  // 방을 바꾸면 이전 방의 목록과 비교하지 않는다.
  // biome-ignore lint/correctness/useExhaustiveDependencies: threadId가 바뀔 때만 비운다
  useEffect(() => {
    previousRef.current = null;
    setApprovals([]);
    setRoster([]);
    setRosterStatus('loading');
    rosterLoadedRef.current = false;
    setRosterError(null);
    setNames(new Map());
    setSelf(null);
  }, [threadId]);

  // 참여자 명단·승인 목록을 못 읽으면(한도 429 등) 잠시 뒤 다시 읽는다(이슈 #442). 한도가 풀리는 순간에도 한 번 더 읽는다.
  const rateLimitRecovery = useRateLimitRecovery();
  const [participantsRetry, setParticipantsRetry] = useState(0);
  const [approvalsRetry, setApprovalsRetry] = useState(0);
  const participantsFailures = useRef(0);
  const approvalsFailures = useRef(0);
  /** 이 방에 들어온 시각. 첫 조회가 실패해 뒤늦게 성공하면, 이 시각 이후 만든 대기 요청은 알린다. */
  const enteredAtRef = useRef(Date.now());
  // biome-ignore lint/correctness/useExhaustiveDependencies: threadId가 바뀔 때만 다시 센다
  useEffect(() => {
    enteredAtRef.current = Date.now();
    participantsFailures.current = 0;
    approvalsFailures.current = 0;
  }, [threadId]);

  // biome-ignore lint/correctness/useExhaustiveDependencies: participantsRevision·participantsRetry·rateLimitRecovery·rosterTick은 재조회 신호다
  useEffect(() => {
    let alive = true;
    let retry: ReturnType<typeof setTimeout> | undefined;
    fetchThreadParticipants(threadId)
      .then((participants) => {
        if (!alive) return;
        participantsFailures.current = 0;
        rosterLoadedRef.current = true;
        setRoster(participants);
        setRosterStatus('loaded');
        setRosterError(null);
        setNames(new Map(participants.map((p) => [p.subject, p.displayName])));
        setSelf(participants.find((p) => p.self)?.subject ?? null);
      })
      // 이름은 부가 정보지만, 못 읽으면 요청자가 UUID로 보이고 처리 결과 토스트가 안 뜬다 — 다시 읽는다.
      // 404만은 참가자가 아니라는 확정 사실이라 다시 읽지 않는다. 명단을 읽은 뒤의 404만 "더 이상 참가자가 아니다"로 알린다. 명단을 한 번도 못 읽었으면 대화 상대 목록에 오류를 보인다.
      .catch((err) => {
        if (!alive) return;
        const { code, message } = resolveChatError(err as Error);
        setRosterError(message);
        if (code === 'NOT_FOUND') {
          if (rosterLoadedRef.current) onRosterGoneRef.current?.();
          else setRosterStatus('error');
          return;
        }
        setRosterStatus((status) => (status === 'loaded' ? status : 'error'));
        if (participantsFailures.current >= MAX_RETRIES) return;
        const wait = RETRY_BASE_MS * 2 ** participantsFailures.current;
        participantsFailures.current += 1;
        retry = setTimeout(
          () => setParticipantsRetry((tick) => tick + 1),
          wait,
        );
      });
    return () => {
      alive = false;
      if (retry) clearTimeout(retry);
    };
  }, [
    threadId,
    participantsRevision,
    participantsRetry,
    rateLimitRecovery,
    rosterTick,
  ]);

  // biome-ignore lint/correctness/useExhaustiveDependencies: revision·reloadTick·open·approvalsRetry·rateLimitRecovery는 재조회 신호다
  useEffect(() => {
    if (!open) return;
    const controller = new AbortController();
    let retry: ReturnType<typeof setTimeout> | undefined;
    listThreadApprovals(threadId, controller.signal)
      .then((next) => {
        approvalsFailures.current = 0;
        const toasts = approvalToasts(
          previousRef.current,
          next,
          selfRef.current,
          enteredAtRef.current,
        );
        previousRef.current = next;
        setApprovals(next);
        for (const entry of toasts) {
          const { approval } = entry;
          if (entry.kind === 'requested') {
            toast(
              `${nameOfRef.current(approval.requesterSubject)}님이 승인을 요청했습니다`,
              {
                action: {
                  label: '확인',
                  onClick: () => onOpenRequestRef.current(approval),
                },
              },
            );
          } else {
            const result = approval.status === 'APPROVED' ? '승인' : '반려';
            toast(
              `${nameOfRef.current(approval.targetSubject)}님이 요청을 ${result}했습니다`,
              approval.reason ? { description: approval.reason } : undefined,
            );
          }
        }
      })
      // 목록을 못 읽어도 방을 못 쓸 이유는 없다 — 잠시 뒤, 그리고 다음 신호에서 다시 읽는다.
      .catch(() => {
        if (
          controller.signal.aborted ||
          approvalsFailures.current >= MAX_RETRIES
        )
          return;
        const wait = RETRY_BASE_MS * 2 ** approvalsFailures.current;
        approvalsFailures.current += 1;
        retry = setTimeout(() => setApprovalsRetry((tick) => tick + 1), wait);
      });
    return () => {
      controller.abort();
      if (retry) clearTimeout(retry);
    };
  }, [threadId, revision, reloadTick, open, approvalsRetry, rateLimitRecovery]);

  const decidable = useMemo(
    () => approvals.filter((approval) => approval.canDecide),
    [approvals],
  );
  const reload = useCallback(() => setReloadTick((tick) => tick + 1), []);
  const reloadRoster = useCallback(() => {
    // "다시 시도"는 자동 재시도 횟수와 따로 센다 — 다 써 버렸어도 사람이 누르면 다시 읽는다.
    participantsFailures.current = 0;
    setRosterStatus('loading');
    setRosterError(null);
    setRosterTick((tick) => tick + 1);
  }, []);

  return {
    approvals,
    decidable,
    participants: roster,
    rosterStatus,
    rosterError,
    reloadRoster,
    nameOf,
    self,
    reload,
  };
}
