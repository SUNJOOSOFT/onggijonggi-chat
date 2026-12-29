/********************************************************
 파일명 : use-room.ts (lib/chat)
 설 명 : 방 하나에 붙어 프레임을 상태로 접고, 메시지를 올려보내는 훅(이슈 #19).
 연결 유지·재연결·재로그인은 전부 ws-connection.ts(#4)의 몫이고 여기서 다시 하지 않는다. 커넥션은
 탭이 공유하고(ws-rooms.ts, 이슈 #161) 이 훅은 그 위에 방 하나를 구독한다 — 화면을 떠나도 커넥션은
 남고 이 방 구독만 풀린다.

 협업방과 1:1 방이 이 훅을 함께 쓴다. 둘의 차이는 옵션 두 개로 좁혀진다(UseRoomOptions) —
 이력을 어느 엔드포인트에서 읽는지, 그리고 처음부터 구독을 걸지 첫 발화가 bootstrap을 겸할지다.
 나머지(최초 연결 따라잡기 #208, 재연결 따라잡기 #190, 커서 오염 방지, stalled 판정)는 방 종류와
 무관해서 한 벌만 둔다 — 복사해 두면 같은 함정을 두 곳에서 각각 밟게 된다.

 이 훅이 실제로 더하는 것은 화면이 알아야 하는 "지금 붙어 있나"의 네 단계다. 붙지 못한 이유를
 클라이언트가 알 수 없다는 제약(브라우저가 핸드셰이크 status를 안 준다, #4 주석) 때문에 처음
 연결이 오래 걸리는 것과 방 접근이 거부된 것이 똑같이 보인다 — 그래서 시간을 근거로 stalled를
 따로 두고, 화면은 단정하지 않는 문구로 안내한다. 인가 실패를 핸드셰이크 거부로 줄지 error
 프레임으로 줄지는 아직 #22에 미결이라 양쪽 다 대비해야 한다(프레임 쪽은 room-state.ts).
 *********************************************************/

import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { toast } from 'sonner';
import type { HistoryPaging } from '@/lib/api/config';
import { getRateLimitSnapshot, subscribeRateLimit } from '@/lib/api/rate-limit';
import type { ThreadMessageItem } from '@/lib/api/thread-history';
import {
  type RoomListenSubscription,
  type RoomListener,
  type RoomSubscription,
  listenRoom,
  subscribeRoom,
} from '@/lib/api/ws-rooms';
import {
  type RoomState,
  applyFrame,
  applyHistory,
  applyHistoryPage,
  applyOlderHistory,
  catchUpCursor,
  clearLiveProgress,
  clearRoomError,
  dismissNotice as dismissNoticeIn,
  historyCursor,
  initialRoomState,
  isAnswerError,
  isForbidden,
  isNotice,
  markAsked,
  noticeMessage,
} from '@/lib/chat/room-state';
import {
  TYPING_RESEND_MS,
  type TypingPeer,
  applyTypingFrame,
  pruneTyping,
} from '@/lib/chat/typing';
import type { ClientFrame } from '@/lib/transport/frames';
import { generateUUID } from '@/lib/utils';

/** 첫 연결이 이만큼 지나도 열리지 않으면 화면이 "붙지 못하고 있다"고 말한다. #4의 백오프가
 * 0·1·3초에 재시도하므로, 5초면 세 번은 두드려 본 뒤다. */
const STALLED_MS = 5_000;

/** 이력을 한 번에 받는 건수(이슈 #480). 방에 들어올 때와 위로 스크롤해 이어 받을 때 같다. */
export const HISTORY_PAGE_SIZE = 50;

/** 따라잡기가 실패하면 이만큼씩 기다렸다 다시 조회한다(이슈 #568). 다 쓰면 다음 재연결이나 한도가 풀리는 때를 기다린다. */
const CATCH_UP_RETRY_MS = [2_000, 10_000, 30_000];

/** 연결을 갈아 끼운 뒤, 옛 연결로 보낸 메시지의 에코를 기다리는 시간. 살아 있던 연결이면 그 안에 온다(이슈 #564). */
const SWAP_ECHO_WAIT_MS = 2_000;

/** 받은 메시지를 방에 보이지 못했다는 오류 코드(이슈 #557). 보낸 사람에게만 온다. */
const MESSAGE_NOT_SENT_CODE = 'MESSAGE_NOT_SENT';

/** 실은 첨부를 쓸 수 없어 거절했다는 오류 코드(이슈 #561). */
export const INVALID_ATTACHMENT_CODE = 'INVALID_ATTACHMENT';

/**
 * 서버가 잃었거나(이슈 #557) 받아들이지 않았거나(이슈 #561) 서버에 닿지 못해(이슈 #564) 방에 보이지 못한 내 메시지. 그대로 다시
 * 보낼 수 있게 보낸 값을 든다.
 */
export interface UnsentMessage {
  clientMsgId: string;
  content: string;
  model?: string;
  attachmentIds: string[];
  /** 이어서 물은 앞 답변의 id(이슈 #547). 다시 보낼 때 그대로 싣는다. */
  handoffMsgId?: string;
  /** 다시 보내고 방에 보이기를 기다리는 중. */
  sending: boolean;
  /** 이미 대화에 보이는 것. 못 보낸 메시지로 또 그리지 않지만, 거절된 이유와 함께 뜬 "다시 시도"가 쓰도록 남긴다(이슈 #564). */
  shown?: boolean;
}

function withoutUnsent(messages: UnsentMessage[], clientMsgId: string) {
  return messages.some((entry) => entry.clientMsgId === clientMsgId)
    ? messages.filter((entry) => entry.clientMsgId !== clientMsgId)
    : messages;
}

/** 다시 보낸 것을 "보내지 못함"으로 되돌린다. */
function stopSending(messages: UnsentMessage[]) {
  return messages.some((entry) => entry.sending)
    ? messages.map((entry) => ({ ...entry, sending: false }))
    : messages;
}

/** 받은 최근 이력 한 페이지가 커서까지 거슬러 올라가는지. 아니면 그 사이가 비어 있다. */
function reaches(items: ThreadMessageItem[], cursor: number | null) {
  return cursor === null || items.some((item) => item.seq <= cursor);
}

export type RoomConnection =
  /** 아직 한 번도 열리지 않았다. */
  | 'connecting'
  /** 열려 있다 — 메시지를 보낼 수 있다. */
  | 'open'
  /** 열렸다가 끊겼고 #4가 되살리는 중이다. 한 번 열렸으니 접근 거부는 아니다. */
  | 'reconnecting'
  /** 한 번도 열리지 못한 채 STALLED_MS가 지났다. 서버 문제일 수도, 방 접근 거부일 수도 있다. */
  | 'stalled';

/**
 * 방 종류가 갈리는 두 지점. 나머지는 협업방과 1:1이 완전히 같아서 옵션으로 두지 않는다.
 */
export interface UseRoomOptions {
  /**
   * 이력 조회. 방 종류마다 엔드포인트만 다르다(이슈 #190). afterSeq를 주면 그보다 큰 것만
   * 돌려줘야 한다 — 재연결 따라잡기가 그 계약에 기댄다.
   *
   * paging을 주면 최근 limit건씩 나눠 받는다(이슈 #480) — afterSeq와 함께 주지 않는다.
   *
   * 실패는 예외로 알린다. 훅은 이력을 못 얻어도 빈 흐름으로 계속 간다 — 과거를 못 읽는 것이
   * 방을 못 여는 이유는 아니기 때문이다. "못 여는 실패"인지는 호출부가 onHistoryError에서 가른다.
   */
  fetchHistory: (
    threadId: string,
    afterSeq?: number,
    paging?: HistoryPaging,
  ) => Promise<ThreadMessageItem[]>;
  /**
   * 서버가 이미 아는 방이면 true(기본) — 곧바로 room.subscribe를 건다.
   *
   * 새 1:1 draft는 false로 둔다(이슈 #162, §2.1). 아직 존재하지 않는 방이라 구독을 걸 수 없고,
   * 첫 chat.message가 방 생성을 겸한다. 서버가 그때 이 커넥션을 자동 구독시키므로, 자기
   * clientMsgId가 실린 에코를 본 뒤에 로컬 장부만 승격하면 된다(두 번째 room.subscribe를
   * 보내지 않는다). 에코를 놓쳤으면 이력으로 방이 있는 것을 확인하고 구독을 건다(이슈 #573).
   */
  startPromoted?: boolean;
  /** 이력 조회가 실패했을 때. 404·403처럼 "방을 못 연다"로 읽을지는 호출부가 정한다. */
  onHistoryError?: (error: unknown) => void;
}

export interface Room {
  state: RoomState;
  connection: RoomConnection;
  /**
   * 끊긴 사이의 이력까지 state에 들어왔는지(이슈 #563). 끊기거나 구독을 잃거나, 끊긴 줄 모르고 바뀐 연결로 보낸 것이 닿았는지 가려야
   * 하면(이슈 #572) false가 되고, 그 뒤 이력을 받아야 true로 돌아온다 — 그 전에는 화면의 마지막 메시지가 서버의 마지막 메시지인지 알
   * 수 없다. 이력을 받지 못하면 다시 조회해 받을 때까지 false다.
   */
  caughtUp: boolean;
  /** 진입 때 이력 조회가 실패해 비어 있는 상태(이슈 #442). 빈 방 안내 대신 불러오지 못했다고 알린다. */
  historyFailed: boolean;
  /** 진입 때 이력 조회가 아직 끝나지 않았다(이슈 #442). 429 재시도로 수십 초 걸릴 수 있어, 그동안 빈 방 안내를 보이지 않는다. */
  historyPending: boolean;
  /**
   * 메시지를 올려보낸다. 보냈으면 이 발화에 붙인 식별자를, 끊겨 있어 보내지 못했으면 null을
   * 돌려준다 — 화면이 그 자리에서 안내한다.
   *
   * clientMsgId는 서버가 에코에 돌려주는 임시 메시지 id이고, turnId는 이 발화가 부른 AI 턴의
   * 답변·대기 프레임에 돌려주는 값이자 cancel로 그 턴을 멈출 때 쓰는 값이다(이슈 #160). model을 주면
   * @AI 멘션일 때 그 모델로 답한다.
   *
   * reuseClientMsgId를 주면 새로 만들지 않고 그 값을 그대로 쓴다(이슈 #233) — WS 전송 확인을
   * 잃은 재시도와 답변이 실패한 질문을 다시 묻는 것(이슈 #572)이 서버 idempotency(DirectChatTurnService,
   * DIRECT 전용)에 걸리려면 clientMsgId가 원래 시도와 같아야 한다. turnId는 재시도여도 항상 새로 만든다 —
   * 재접속 응답은 이 새 turnId로 이 화면에만 유니캐스트된다.
   *
   * attachmentIds는 미리 올려 둔 첨부다(lib/api/attachments.ts). 비었으면 싣지 않는다.
   * handoffMsgId는 이어서 물을 앞 답변이다(이슈 #547).
   */
  send: (
    content: string,
    model?: string,
    reuseClientMsgId?: string,
    attachmentIds?: string[],
    handoffMsgId?: string,
  ) => { clientMsgId: string; turnId: string } | null;
  /** 권한을 잃어 이 방의 구독을 닫았는지(이슈 #561). 다시 연결돼도 풀리지 않아, 방에 다시 들어오기 전에는 보낼 수 없다. */
  closed: boolean;
  /**
   * 이 화면에서 보냈지만 서버가 잃었거나(이슈 #557) 받아들이지 않은(이슈 #561) 메시지와, 보낸 직후 연결이 끊겨 서버에 닿지 못한
   * 메시지(이슈 #564). 받아들이지 않은 이유는 state.error로 오고, 닿지 못한 것은 다시 연결해 이력을 받은 뒤에 넣는다. 방을 나가거나
   * 새로고침하면 사라진다.
   */
  unsent: UnsentMessage[];
  /**
   * 보내지 못한 메시지를 같은 id로 다시 보낸다. 방에 보이면 목록에서 빠지고, 또 실패하면 남는다. model을 주면 그 모델로 묻는다.
   * 끊겨 있어 못 보냈으면 'offline', 이미 다시 보냈거나 목록에서 빠져 보낼 것이 없으면 'already'.
   */
  resendUnsent: (
    clientMsgId: string,
    model?: string,
  ) => { clientMsgId: string; turnId: string } | 'offline' | 'already';
  /** 보내지 못한 메시지를 다시 보내지 않고 목록에서 뺀다. */
  discardUnsent: (clientMsgId: string) => void;
  /**
   * 이미 올린 내 메시지를 그대로 AI에게 묻는다(이슈 #486). 협업방 전용이다. 새 메시지는 생기지 않고 답변만 온다. 끊겨 있으면 null.
   * 물을 수 있는지는 서버가 정한다 — 어긋나면 error 프레임이 온다.
   */
  ask: (msgId: string, model?: string) => { turnId: string } | null;
  /** 이 화면(이 커넥션)에서 보낸 발화가 부른 @AI 턴을 멈춘다(이슈 #160). 실제로 멈췄는지는
   * chat.answer(done)나 chat.queued(cancelled)로 온다 — 이미 끝난 턴이면 아무것도 오지 않는다.
   * 끊겨 있으면 false. */
  cancel: (turnId: string) => boolean;
  /**
   * 지금 중지할 수 있는 턴, 없으면 null. 흐르는 중인 AI 답변 중 이 화면이 부른 것만 고른다 —
   * 방에는 남이 부른 턴도 함께 흐르고, 서버는 자기 커넥션의 취소만 인정하기 때문이다.
   */
  cancellableTurnId: string | null;
  /** 방을 막지 않는 최신 오류 알림을 닫는다. */
  dismissError: () => void;
  /** 방 위에 얹힌 시스템 알림(#29) 하나를 닫는다. */
  dismissNotice: (code: string) => void;
  /**
   * 참여자 명단이 바뀌었다는 통보를 받을 때마다 1씩 오르는 눈금(이슈 #129·#172). 명단 자체는
   * 이 훅이 들지 않는다 — REST로 읽는 참여자 시트가 들고, 이 값은 그쪽에 "다시 불러와"만
   * 전한다. 값의 크기에는 의미가 없다.
   */
  participantsRevision: number;
  /**
   * 승인 요청이 생기거나 처리됐다는 통보(approval.changed)를 받을 때마다 1씩 오르는 눈금(이슈 #407).
   * 요청 내용은 프레임에 없어 이 훅이 들지 않는다 — 승인 목록을 읽는 쪽에 "다시 불러와"만 전한다.
   */
  approvalsRevision: number;
  /** 지금 입력 중인 다른 사람(협업방). 1:1 방에는 서버가 보내지 않아 늘 비어 있다. */
  typing: TypingPeer[];
  /**
   * 내 입력창이 비었는지 바뀔 때마다 부른다. 입력 중이면 TYPING_RESEND_MS에 한 번만 알리고, 비면
   * 멈췄다고 한 번 알린다 — 키를 누를 때마다 불러도 프레임이 그만큼 나가지 않는다. 메시지를 보내면
   * 받는 쪽이 그 메시지로 지우므로 따로 멈춤을 알리지 않는다.
   */
  setTyping: (active: boolean) => void;
  /**
   * 위로 스크롤해 이 방의 더 오래된 이력을 한 분 이어 받는다(이슈 #480). 받는 중이거나 더 받을 것이 없으면 아무것도 하지 않는다.
   * 실패하면 onHistoryError로 알리고 olderFailed를 세운다. 다시 부르면 다시 받는다.
   */
  loadOlder: () => void;
  /** loadOlder가 받는 중인지. */
  loadingOlder: boolean;
  /**
   * 마지막 이어 받기가 실패했는지. 다시 받기를 시작하면 내린다. 맨 위 막대는 이게 서 있는 동안 자동으로 다시 받지 않는다 —
   * 막대가 보이는 채로 실패하면 받기가 끝나자마자 다시 받는 일이 끝없이 되풀이되기 때문이다.
   */
  olderFailed: boolean;
}

export function useRoom(threadId: string, options: UseRoomOptions): Room {
  const { fetchHistory, startPromoted = true, onHistoryError } = options;
  const [state, setState] = useState<RoomState>(initialRoomState);
  const [connection, setConnection] = useState<RoomConnection>('connecting');
  const [caughtUp, setCaughtUp] = useState(true);
  // 이 마운트의 구독이 승격됐는지(내 발화를 서버가 받았는지). 승격 전 1:1 초안의 거부는 구독을 닫지 않는다.
  const promotedRef = useRef(startPromoted);
  const subscriptionRef = useRef<
    RoomSubscription | RoomListenSubscription | null
  >(null);

  /**
   * 콜백·옵션을 ref로 받아 둔다. 구독 이펙트는 threadId로만 다시 돌아야 하는데(방을 바꾸지
   * 않았는데 재구독하면 그때마다 따라잡기가 다시 돈다), 호출부가 매 렌더 새 함수를 넘겨도
   * 안전해야 한다.
   */
  const fetchHistoryRef = useRef(fetchHistory);
  fetchHistoryRef.current = fetchHistory;
  const onHistoryErrorRef = useRef(onHistoryError);
  onHistoryErrorRef.current = onHistoryError;
  /** 아직 에코를 못 받은 내 메시지. bootstrap 승격 판단과 보내지 못한 메시지를 되찾는 데(이슈 #557·#561) 쓰고, 에코를 받는 즉시 지운다. */
  const pendingEchoesRef = useRef<Map<string, UnsentMessage>>(new Map());
  /** 그 가운데 보낸 뒤 연결이 끊긴 것. 닿았는지는 다시 연결해 받은 이력으로 가린다(이슈 #564). */
  const cutOffRef = useRef<Set<string>>(new Set());
  /** 에코나 이력으로 서버에 닿은 것을 확인한 내 메시지(이슈 #564). 에코를 아직 못 받았어도 잃은 것이 아니다. */
  const confirmedRef = useRef<Set<string>>(new Set());
  /**
   * 보냈지만 에코도 거절도 받지 못한 내 메시지. 끊긴 것은 cutOffRef로 옮긴다. 이미 방에 보이는 질문을 다시 물으면(이슈 #572) 질문은
   * confirmedRef에 있어도 이번에 보낸 것이 닿았는지는 몰라 따로 든다.
   */
  const unheardRef = useRef<Set<string>>(new Set());
  const [unsent, setUnsentState] = useState<UnsentMessage[]>([]);
  /** 다시 그리기 전에 또 눌러도 두 번 보내지 않게, 최신 목록을 바로 본다. */
  const unsentRef = useRef(unsent);
  const setUnsent = useCallback(
    (change: (current: UnsentMessage[]) => UnsentMessage[]) => {
      const next = change(unsentRef.current);
      // 대개 비어 있다 — 보낼 때마다 화면을 다시 그리지 않는다.
      if (next.length === 0 && unsentRef.current.length === 0) return;
      unsentRef.current = next;
      setUnsentState(next);
    },
    [],
  );
  const [closed, setClosed] = useState(false);
  /** 따라잡기 요청에 실을 커서. WS 콜백이 최신 값을 봐야 해서 ref로 따로 둔다. */
  const lastSeqRef = useRef<number | null>(null);
  /** 진입 이력 조회가 실패해 화면이 비어 있는 상태(이슈 #442). 빈 방 안내를 보이지 않고, 다시 읽어 받으면 끈다. */
  const [historyFailed, setHistoryFailed] = useState(false);
  const [historyPending, setHistoryPending] = useState(true);
  const [participantsRevision, setParticipantsRevision] = useState(0);
  const [approvalsRevision, setApprovalsRevision] = useState(0);
  const [typing, setTypingPeers] = useState<TypingPeer[]>([]);
  /** 마지막으로 알린 입력 상태와 그 시각. 다시 알릴지 판단하는 데만 쓴다. */
  const typingSentRef = useRef<{ active: boolean; at: number }>({
    active: false,
    at: 0,
  });

  /**
   * 받은 이력에 있는 내 메시지는 서버에 닿은 것이다 — 못 보낸 것으로 그리지 않는다(이슈 #564). 에코를 기다리던 기억은 지우지
   * 않는다 — 뒤늦게 온 에코나 거절이 내 것인지 그 기억으로 안다.
   */
  const confirmSaved = useCallback(
    (items: ThreadMessageItem[]) => {
      const saved = new Set(
        items.flatMap(({ clientMsgId }) =>
          clientMsgId && pendingEchoesRef.current.has(clientMsgId)
            ? [clientMsgId]
            : [],
        ),
      );
      if (saved.size === 0) return;
      for (const id of saved) confirmedRef.current.add(id);
      setUnsent((current) =>
        current.map((entry) =>
          saved.has(entry.clientMsgId) ? { ...entry, shown: true } : entry,
        ),
      );
    },
    [setUnsent],
  );

  /**
   * 끊긴 뒤의 이력을 다 받았다. 끊기기 전에 보내고 에코를 받지 못한 것이 그 이력에도 없으면, 서버에 닿지 못한 것으로 보고 되돌려
   * 준다(이슈 #564). 늦게라도 에코가 오면 목록에서 빠진다. 이력에 id를 싣지 않는 옛 서버면(knowsIds=false) 닿았는지 알 수 없어,
   * 이미 목록에 있던 것만 다시 보낼 수 있게 푼다.
   */
  const returnLost = useCallback(
    (knowsIds: boolean) => {
      const lost = [...pendingEchoesRef.current.values()].filter(
        ({ clientMsgId }) =>
          knowsIds &&
          cutOffRef.current.has(clientMsgId) &&
          !confirmedRef.current.has(clientMsgId) &&
          !unsentRef.current.some((entry) => entry.clientMsgId === clientMsgId),
      );
      setUnsent((current) => [
        ...current.map((entry) =>
          cutOffRef.current.has(entry.clientMsgId)
            ? { ...entry, sending: false }
            : entry,
        ),
        ...lost,
      ]);
      // 한 번 끊긴 것은 한 번만 가린다. 이어서 또 받는 이력은 이번 것의 뒤부터라, 이번에 있던 것도 거기에는 없다.
      cutOffRef.current.clear();
    },
    [setUnsent],
  );

  /**
   * 이력 로딩(REST)과 WS 연결을 한 이펙트에 묶는다. 원래는 둘로 나뉘어 있었지만(#190),
   * 최초 연결 따라잡기(#208)가 "이력이 끝났는가"와 "WS가 한 번이라도 열렸는가"를 서로
   * 넘겨다봐야 해서 조율 상태가 필요해졌다 — 그 상태(`historyLoaded`·`wsOpenedOnce`·
   * `initialCatchUpFired`·`alive`)를 훅 최상단의 ref로 공유하면 StrictMode 이중 마운트나
   * 빠른 재마운트에서 이전 인스턴스의 값이 새 인스턴스로 새는 문제가 생긴다(ref는 인스턴스가
   * 갈려도 안 갈린다). 이 값들은 "이번 마운트에서만" 의미가 있으므로 이펙트 클로저의 지역
   * 변수로 두는 편이 맞다 — 재연결(`dropped`)이 원래 그렇게 돼 있던 이유와 같다.
   * 그래서 두 이펙트를 하나로 합쳐 전부 지역 변수로 둔다.
   */
  useEffect(() => {
    let alive = true;
    let historyLoaded = false;
    let wsOpenedOnce = false;
    let initialCatchUpFired = false;
    // 방을 바꾸면 이전 방에서 입력 중이던 사람을 지운다.
    setTypingPeers([]);
    setUnsent(() => []);
    pendingEchoesRef.current.clear();
    cutOffRef.current.clear();
    confirmedRef.current.clear();
    unheardRef.current.clear();
    setClosed(false);
    setHistoryPending(true);
    setHistoryFailed(false);
    typingSentRef.current = { active: false, at: 0 };
    // 열렸다가 끊겨 있는지. 재연결의 따라잡기는 최초 연결 따라잡기와 별개라, 처음 열리기 전은 세지 않는다(이슈 #190).
    let dropped = false;
    // 최근 이력 한 페이지를 받았는지. 그 전에는 화면에 실시간으로 받은 것뿐이라, 커서 뒤만 받으면 이전 대화가 빠진다.
    let historyRead = false;
    // 아직 메우지 못한 구간의 시작 커서(이슈 #568). 메울 것이 없거나, 받은 것이 하나도 없으면(이때 historyRead는 false다)
    // null이다. lastSeqRef는 새 메시지가 오면 이 구간을 지나쳐 올라가므로, 받을 때까지 따로 든다.
    let gapFrom: number | null = null;
    // 마지막으로 보낸 따라잡기의 번호. 그 앞에 보낸 것의 결과는 버린다.
    let latestCatchUp = 0;
    // 내 메시지를 잃었는지 아직 가리지 않은 이력에 id가 없는 것(옛 서버)이 있었는지. 이어서 받은 것이 비어 있어도 앞의 이력에
    // 있던 메시지를 잃은 것으로 보지 않게 따로 든다(이슈 #573).
    let idsMissing = false;
    // 마지막 조회(첫 이력 포함)가 실패한 채인지.
    let catchUpFailed = false;
    let retryTimer: ReturnType<typeof setTimeout> | undefined;
    let swapTimer: ReturnType<typeof setTimeout> | undefined;
    setCaughtUp(true);

    // 이 마운트가 쓸 이력 조회를 여기서 한 번 집어 든다 — 이펙트의 다른 지역 변수와 수명을
    // 맞추려는 것이다. 호출부가 매 렌더 새 함수를 넘겨도 재구독이 일어나지 않는다.
    const fetchHistoryNow = fetchHistoryRef.current;

    /**
     * 최초 연결 따라잡기(#208). 이력 로딩과 WS open 둘 다 끝난 바로 그 순간 커서 있는
     * 따라잡기를 딱 한 번 쏜다 — 어느 쪽이 먼저 끝나든 상관없다.
     *
     * 재연결과 합치지 않는 이유: 이력이 아직 안 끝난 채 WS가 열리면 커서가 아직 null이다.
     * 재연결과 똑같이 그 자리에서 바로 쏘면 같은 이력을 겹쳐 또 받는다. 그래서 이력이
     * 아직이면 여기서 안 쏘고, 이력이 끝나 커서가 확정되는 순간 다시 불려 그때 쏜다.
     */
    function maybeFireInitialCatchUp() {
      if (initialCatchUpFired) return;
      if (!historyLoaded || !wsOpenedOnce) return;
      initialCatchUpFired = true;
      console.info(`[#208][room] 최초 연결 따라잡기 발동 threadId=${threadId}`);
      catchUp();
    }

    /** 메울 구간의 시작을 돌려준다. 지금 커서가 더 앞이면 그리로 옮긴다 — 준비 중인 답변 앞으로 되돌아갈 수 있다(이슈 #555). */
    const holdGapFrom = () => {
      const seen = lastSeqRef.current;
      if (gapFrom === null || (seen !== null && seen < gapFrom)) gapFrom = seen;
      return gapFrom;
    };

    /**
     * 과거 대화는 진입할 때 REST로 한 번만 불러온다(이슈 #190). 이후의 실시간은 아래 WS가
     * 맡는다.
     *
     * WS 연결을 기다리지 않고 나란히 시작한다 — 둘이 겹쳐 도착해도 applyHistory가 msgId로
     * 걸러 한 번만 남기므로 한쪽을 늦출 이유가 없다. 이력을 못 얻는 것은 방을 못 열 이유가
     * 아니라, 실패해도 빈 흐름으로 계속 간다.
     */
    fetchHistoryNow(threadId, undefined, { limit: HISTORY_PAGE_SIZE })
      .then((items) => {
        if (!alive) return;
        // 기다리는 사이 끊겼다 다시 붙어 더 나중의 이력을 이미 받았으면 쓰지 않는다 — 쓰면 둘 사이를 다시 받을 때까지 대화
        // 중간이 비어 보인다(이슈 #568).
        if (historyRead) return;
        confirmSaved(items);
        // 구독한 뒤의 이력은 이어지는 최초 연결 따라잡기가 받는다.
        subscribeSaved(items);
        // 빈 이력에는 커서로 삼을 번호가 없어, 이어지는 따라잡기도 최근 이력 한 페이지를 받는다.
        historyRead = items.length > 0;
        // 따라잡기는 이 이력의 끝부터다 — 이력보다 먼저 온 실시간 메시지로 앞서간 lastSeqRef를 쓰면 그 사이가 빠진다. 아직
        // 만들어지는 중인 답변(PENDING)이 있으면 그 앞부터다(이슈 #413). 이 이력이 먼저 받아 둔 것에 닿지 않으면, 그것
        // 뒤부터 받는다.
        if (reaches(items, holdGapFrom())) gapFrom = historyCursor(null, items);
        setState((current) =>
          applyHistoryPage(current, items, HISTORY_PAGE_SIZE),
        );
      })
      .catch((error) => {
        console.error('[room] 이력을 불러오지 못했습니다', error);
        // 못 읽은 것을 "비어 있다"로 그리지 않게 표시하고, 연결이 열리거나 한도가 풀리면 다시 읽는다(이슈 #442).
        // 그사이 다시 붙어 최근 대화를 받았으면 실패가 아니다(이슈 #568).
        if (!alive || historyRead) return;
        catchUpFailed = true;
        setHistoryFailed(true);
        // 훅은 빈 흐름으로 계속 간다. 이 실패가 "방을 못 연다"인지(404·403)는 호출부만
        // 판단할 수 있어 그대로 넘긴다 — alive로 감싸 떠난 화면에는 알리지 않는다.
        onHistoryErrorRef.current?.(error);
      })
      .finally(() => {
        // 성공이든 실패든 "이력 단계는 끝났다"로 친다(#208) — 실패했는데 여기서 안 켜면
        // 이력이 계속 실패하는 방에서는 최초 따라잡기가 영영 안 켜진다. 받은 이력이 없으니
        // 최근 이력 한 페이지를 다시 받는 것이 되고, 그게 여기서는 안전망이다.
        if (alive) setHistoryPending(false);
        historyLoaded = true;
        maybeFireInitialCatchUp();
      });

    /**
     * 끊겼다 다시 붙으면 그 동안 오간 메시지를 따라잡는다(이슈 #190). 방송은 그 순간 붙어
     * 있는 연결에만 가고 다시 틀어주지 않아, 재연결만으로는 구멍이 그대로 남는다.
     *
     * 마지막으로 받은 seq 이후만 요청한다 — "빠진 번호를 기다린다"가 아니다. 서버가 seq를
     * 블록으로 예약해 쓰지 않은 번호가 구멍으로 남으므로, 다음 번호를 기다리면 영영 멈춘다.
     * 아직 이력을 못 받았으면 커서 없이 최근 이력 한 페이지를 받는다.
     *
     * 앞서 메우지 못한 구간이 있으면 그 시작부터 받는다(이슈 #568). 실패하면 간격을 늘려 가며 다시 조회한다 — failures는
     * 이어서 실패한 횟수다.
     */
    const catchUp = (failures = 0) => {
      clearTimeout(retryTimer);
      const from = holdGapFrom();
      // 받은 것이 하나도 없다. 받을 때까지는 실시간 메시지가 와도 그 앞이 비어 있을 수 있다.
      if (from === null) historyRead = false;
      catchUpFailed = false;
      latestCatchUp += 1;
      const id = latestCatchUp;
      // 이력이 없으면 전부 받는 대신 최근 이력 한 페이지만 받는다 — 이력이 실패한 방이 서버가 힘든 때 통째로 몰리지 않게 한다(이슈 #480).
      const paging = historyRead ? undefined : { limit: HISTORY_PAGE_SIZE };
      (paging === undefined
        ? fetchHistoryNow(threadId, from ?? undefined)
        : fetchHistoryNow(threadId, undefined, paging)
      )
        .then((items) => {
          if (!alive) return;
          // 뒤에 보낸 것이 같은 구간을 다시 받는다. 요청한 때가 다른 두 페이지는 서로 이어지지 않아 함께 쓸 수도 없다.
          if (id !== latestCatchUp) return;
          confirmSaved(items);
          if (items.some((item) => item.clientMsgId === undefined))
            idsMissing = true;
          const subscribed = subscribeSaved(items);
          setState((current) =>
            paging === undefined
              ? applyHistory(current, items)
              : applyHistoryPage(current, items, paging.limit),
          );
          setHistoryFailed(false);
          if (paging !== undefined) {
            // 빈 응답도 받은 것이다 — 빈 방(새 1:1 등)은 그 뒤에 온 것부터 커서로 이어 받으면 된다.
            historyRead = true;
            const start = holdGapFrom();
            // 화면이 다시 그려지기 전에 또 조회할 수 있어, 아래 동기화 이펙트를 기다리지 않고 맞춘다.
            lastSeqRef.current = historyCursor(lastSeqRef.current, items);
            // 실시간으로 먼저 받아 둔 것에 닿지 못했으면 그 사이를 마저 받는다.
            if (!reaches(items, start)) {
              catchUp();
              return;
            }
          }
          // 이 이력을 읽은 뒤 구독이 걸리기 전에 온 것은 받지 못했다 — 그사이 끝난 답변까지 한 번 더 받는다. 끊겨 있으면 다시
          // 연결될 때 받는다(이슈 #573).
          if (subscribed && !dropped) {
            catchUp();
            return;
          }
          gapFrom = null;
          // 끊긴 채 받았으면 다시 연결될 때까지의 대화가 아직 빠져 있다(이슈 #563).
          if (dropped) return;
          setCaughtUp(true);
          returnLost(!idsMissing);
          idsMissing = false;
        })
        .catch((error) => {
          console.error('[room] 끊긴 동안의 대화를 따라잡지 못했습니다', error);
          if (!alive || id !== latestCatchUp) return;
          catchUpFailed = true;
          // 한도에 걸려 있으면 그 안에 다시 조회해도 또 거절된다 — 풀리면 아래 subscribeRateLimit 콜백이 다시 조회한다(이슈 #442).
          if (getRateLimitSnapshot().readsLimited) return;
          if (failures >= CATCH_UP_RETRY_MS.length) {
            // 더 조회하지 않는다. 닿았는지 모르는 것을 잃은 채로 두지 않는다 — 실은 닿았어도 다시 보내면 한 번만 올라간다. 협업방은
            // 서버가 기억하는 5분 안에서만 그렇다(이슈 #564).
            if (!dropped) returnLost(true);
            return;
          }
          retryTimer = setTimeout(() => {
            // 끊겨 있으면 쉰다 — 다시 연결될 때 바로 조회한다.
            if (!dropped) catchUp(failures + 1);
          }, CATCH_UP_RETRY_MS[failures]);
        });
    };

    // 한도(429)가 풀리면, 실패한 채인 이력을 다시 조회한다(이슈 #442·#568). 새로고침하지 않아도 회복된다.
    let seenRecovery = getRateLimitSnapshot().recoveredTick;
    const stopWatchingRateLimit = subscribeRateLimit(() => {
      const { recoveredTick } = getRateLimitSnapshot();
      if (recoveredTick === seenRecovery) return;
      seenRecovery = recoveredTick;
      if (catchUpFailed) catchUp();
    });

    // bootstrap 중이면 아직 서버가 모르는 방이라 구독을 걸지 않는다(이슈 #162, §2.1) — 듣기만
    // 하다가 자기 발화의 에코를 보고 승격한다. 이 마운트에서만 의미가 있어 지역 변수로 둔다.
    let promoted = startPromoted;
    promotedRef.current = promoted;

    /**
     * 새 1:1에 받은 이력이 있으면 서버에 방이 있고 내가 읽을 수 있는 것이다. 그런데 아직 승격 전이면 에코를 놓쳤거나, 첫 질문을
     * 보내고 나갔다 뒤로 가기로 돌아온 화면이다. 서버가 이 연결에 답변을 보내지 않으므로 구독을 건다(이슈 #573). 이력이 비어
     * 있으면 걸지 않는다 — 방이 없으면 FORBIDDEN으로 답한다. 이번에 걸었는지를 돌려준다.
     */
    const subscribeSaved = (items: ThreadMessageItem[]) => {
      if (promoted || items.length === 0) return false;
      promoted = true;
      promotedRef.current = true;
      const current = subscriptionRef.current;
      if (current !== null && 'subscribe' in current) current.subscribe();
      return true;
    };

    /** 닿았는지 이력으로 가려야 할 것. 못 보낸 메시지로 보이는 것은 그대로 다시 보낼 수 있어 뺀다. */
    const unheard = () =>
      [...unheardRef.current].filter(
        (id) =>
          !unsentRef.current.some(
            (entry) => entry.clientMsgId === id && !entry.shown,
          ),
      );

    /**
     * 옛 연결이 조용히 죽어 있었으면(하트비트가 알아채기 전) 그리로 보낸 것은 사라졌는데, 갈아 끼우면 끊긴 줄 모르고 넘어간다.
     * 살아 있었으면 에코가 곧 온다 — 잠깐 기다려도 오지 않은 것만 끊긴 때와 같이 이력으로 가린다(이슈 #564).
     */
    const checkSentBeforeSwap = () => {
      const sent = unheard();
      if (sent.length === 0) return;
      clearTimeout(swapTimer);
      swapTimer = setTimeout(() => {
        const waiting = unheard().filter((id) => sent.includes(id));
        if (waiting.length === 0) return;
        for (const id of waiting) {
          cutOffRef.current.add(id);
          unheardRef.current.delete(id);
        }
        // 이미 보이는 질문을 다시 물은 것은 잃었어도 되돌려 주지 않는다 — 끊긴 때처럼 알려야 화면이 답변을 그만 기다린다(이슈 #572).
        setCaughtUp(false);
        catchUp();
      }, SWAP_ECHO_WAIT_MS);
    };

    /** 서버가 잃었거나 받아들이지 않은 내 메시지를 되돌려 준다. */
    const giveBack = (sent: UnsentMessage, code: string) => {
      const { clientMsgId } = sent;
      unheardRef.current.delete(clientMsgId);
      // 쓸 수 없는 첨부는 다시 보내도 늘 거절된다 — 빼고 돌려준다. 남는 글이 없으면 다시 보낼 것도 없다.
      const message =
        code === INVALID_ATTACHMENT_CODE
          ? { ...sent, attachmentIds: [] }
          : sent;
      if (message.content.trim() === '' && message.attachmentIds.length === 0) {
        pendingEchoesRef.current.delete(clientMsgId);
        setUnsent((current) => withoutUnsent(current, clientMsgId));
        return;
      }
      // 기억은 지우지 않는다 — 같은 알림이 두 번 오거나(연결을 갈아 끼우는 동안), 다시 보낸 것이 이 알림 뒤에 보일 수 있다.
      pendingEchoesRef.current.set(clientMsgId, message);
      const returned = confirmedRef.current.has(clientMsgId)
        ? { ...message, shown: true }
        : message;
      setUnsent((current) =>
        current.some((entry) => entry.clientMsgId === clientMsgId)
          ? current.map((entry) =>
              entry.clientMsgId === clientMsgId ? returned : entry,
            )
          : [...current, returned],
      );
    };

    const listener: RoomListener = {
      onFrame: (frame) => {
        // 내 발화가 서버에 닿았다는 증거다 — 서버가 bootstrap 성공 시 이 커넥션을 이미
        // 자동 구독시켰으므로, 여기서는 로컬 장부만 승격한다(room.subscribe를 또 보내지 않는다).
        if (frame.type === 'chat.message' && frame.clientMsgId !== null) {
          const { clientMsgId } = frame;
          const mine = pendingEchoesRef.current.delete(clientMsgId);
          if (mine) {
            confirmedRef.current.add(clientMsgId);
            unheardRef.current.delete(clientMsgId);
            setUnsent((current) => withoutUnsent(current, clientMsgId));
          }
          if (mine && !promoted) {
            promoted = true;
            promotedRef.current = true;
            const current = subscriptionRef.current;
            if (current !== null && 'promote' in current) current.promote();
          }
        }
        if (frame.type === 'error') {
          console.error(`[room] WS error traceId=${frame.traceId}`);
          // 서버가 잃었거나(이슈 #557) 받아들이지 않은(이슈 #561) 내 메시지면 되돌려 준다. 이 화면이 모르는 것(보낸 뒤 방을
          // 나갔다 왔거나 새로고침했거나 다른 탭에서 보낸 것)은 배너로만 알린다.
          const sent = frame.clientMsgId
            ? pendingEchoesRef.current.get(frame.clientMsgId)
            : undefined;
          if (sent !== undefined) {
            giveBack(sent, frame.code);
            // 잃은 것은 되돌려 준 목록으로 충분하다. 거절은 이유가 따로 있어 아래로 흘려보내 함께 알린다(이슈 #561).
            if (frame.code === MESSAGE_NOT_SENT_CODE) return;
          } else if (!isAnswerError(frame.code)) {
            // 다시 보낸 메시지의 오류일 수 있지만 어느 것인지 모른다(거절에 clientMsgId를 싣지 않는 옛 서버, 구독이 풀려
            // 에코를 놓친 때). 모두 되돌린다 — 실패한 것이 아니면 에코가 올 때 목록에서 뺀다.
            setUnsent(stopSending);
          }
          // 서버가 이 방 구독을 잃었다(이슈 #161). 다시 거는 것은 허브가 이미 했고, 그 사이의
          // 구멍은 재연결과 같은 방법으로 메운다.
          // 끊긴 사이의 끝·시작 알림도 놓쳤으니 진행 표시를 비운다 — 다시 구독하면 서버가 지금 모습을 보낸다(이슈 #551).
          // 끊긴 것과 같아 이력을 새로 받을 때까지는 따라잡지 못한 화면이다(이슈 #558).
          if (frame.code === 'NOT_SUBSCRIBED') {
            setCaughtUp(false);
            setState(clearLiveProgress);
            catchUp();
          }
        }
        // info 알림(#29)은 지나가도 되는 안내라 토스트로만 띄운다 — 상태에 남기지 않아
        // applyFrame이 그대로 흘려보낸다. warning은 반대로 배너로 남는다.
        if (frame.type === 'system.notice' && frame.severity === 'info') {
          toast.info(noticeMessage(frame.message));
        }
        // 참여자 명단은 이 훅의 상태가 아니라 REST를 읽는 참여자 시트가 들고 있다.
        // 값을 세지 않고 눈금만 올려, 시트가 "다시 불러오라"는 신호로만 쓰게 한다 —
        // action으로 분기할 이유가 없다(어느 액션이든 답은 재조회다).
        if (frame.type === 'participant.changed') {
          setParticipantsRevision((current) => current + 1);
        }
        if (frame.type === 'approval.changed') {
          setApprovalsRevision((current) => current + 1);
        }
        setState((current) => applyFrame(current, frame));
        setTypingPeers((current) =>
          applyTypingFrame(current, frame, Date.now()),
        );
      },
      onOpenChange: (open) => {
        setConnection(open ? 'open' : 'reconnecting');
        if (!open) {
          // 보내던 것이 닿았는지는 다시 연결해 이력을 받은 뒤에 가린다(이슈 #564).
          dropped = true;
          clearTimeout(swapTimer);
          cutOffRef.current = new Set(pendingEchoesRef.current.keys());
          unheardRef.current.clear();
          setCaughtUp(false);
          // 끊긴 동안 끝·시작 알림을 놓칠 수 있어 진행 중·기다리는 중 표시를 지운다 — 다시 붙으면 서버가 지금 모습을
          // 보낸다(이슈 #397·#551).
          setState(clearLiveProgress);
          return;
        }
        // 최초 연결 따라잡기(#208) — 이 open이 이 마운트에서 처음이면 wsOpenedOnce를 세우고
        // maybeFireInitialCatchUp에 판단을 맡긴다. dropped는 아직 false라 바로 아래
        // 재연결 분기는 여기서 안 탄다 — 같은 open에서 두 따라잡기가 겹쳐 쏘지 않는다.
        if (!wsOpenedOnce) {
          wsOpenedOnce = true;
          maybeFireInitialCatchUp();
        }
        if (!dropped) {
          // 끊겼다는 알림 없이 연결이 바뀌었다(토큰 갱신) — 다시 보내던 것은 또 보낼 수 있게 푼다.
          setUnsent(stopSending);
          checkSentBeforeSwap();
          return;
        }
        dropped = false;
        catchUp();
      },
      /**
       * 구독을 보내며 받은 이력은 구독이 걸리기 전에 읽은 것일 수 있다 — 그사이 나간 말은 이력에도 실시간에도 없어, 걸린 뒤에
       * 한 번 더 받는다. 미루지 않고 이 자리에서 받는다 — 뒤이어 온 실시간 말이 커서를 빈 곳 너머로 옮긴다.
       *
       * 토큰을 갱신하며 연결을 갈아 끼울 때 온 답도 가리지 않는다. 옛 연결은 갈아 끼우는 사이 연 방이나 걸리는 중이던 구독을
       * 기다려 주지 않고 닫혀, 화면은 빠진 것이 있는지 알 수 없다.
       *
       * 아직 아무것도 따라잡지 않았으면 이어지는 최초 따라잡기가 구독 뒤에 읽는다. 승격 전 1:1 초안은 서버가 첫 발화를 받으며
       * 구독시킨 것이라 빠진 것이 없다.
       */
      onSubscribed: () => {
        if (promoted && latestCatchUp > 0) catchUp();
      },
    };

    // subscriptionRef를 먼저 비워 둔다 — listenRoom·subscribeRoom은 커넥션이 이미 열려 있으면
    // 그 자리에서 onOpenChange를 부르므로, 대입 전에 콜백이 먼저 돌 수 있다.
    subscriptionRef.current = null;
    const subscription = promoted
      ? subscribeRoom(threadId, listener)
      : listenRoom(threadId, listener);
    subscriptionRef.current = subscription;

    return () => {
      alive = false;
      clearTimeout(retryTimer);
      clearTimeout(swapTimer);
      stopWatchingRateLimit();
      subscription.close();
      subscriptionRef.current = null;
    };
  }, [threadId, startPromoted, confirmSaved, returnLost, setUnsent]);

  // 따라잡기 커서는 받은 가장 큰 seq가 아니라, 아직 끝나지 않은 AI 답변(흐르는 중이거나 준비 중) 앞에서 멈춘 값이다
  // (이슈 #413·#555) — 끊긴 사이 끝난 답을 다시 가져와 "생성 중"에 머물거나 빠지지 않게 한다.
  useEffect(() => {
    lastSeqRef.current = catchUpCursor(state);
  }, [state]);

  // 이전 분 이어 받기(이슈 #480). 콜백이 최신 상태와 방 id를 보도록 ref로 들고, 받는 동안 같은 요청이 겹치지 않게 막는다.
  const stateRef = useRef(state);
  stateRef.current = state;
  const threadIdRef = useRef(threadId);
  threadIdRef.current = threadId;
  const loadingOlderRef = useRef(false);
  const [loadingOlder, setLoadingOlder] = useState(false);
  const [olderFailed, setOlderFailed] = useState(false);

  const loadOlder = useCallback(() => {
    const { oldestSeq, hasMoreHistory } = stateRef.current;
    if (loadingOlderRef.current || !hasMoreHistory || oldestSeq === null)
      return;
    const requestedThreadId = threadId;
    loadingOlderRef.current = true;
    setLoadingOlder(true);
    setOlderFailed(false);
    fetchHistoryRef
      .current(requestedThreadId, undefined, {
        beforeSeq: oldestSeq,
        limit: HISTORY_PAGE_SIZE,
      })
      .then((items) => {
        // 받는 사이 방이 바뀌었으면 이 분은 이전 방의 것이다.
        if (threadIdRef.current !== requestedThreadId) return;
        confirmSaved(items);
        setState((current) =>
          applyOlderHistory(current, items, HISTORY_PAGE_SIZE),
        );
      })
      .catch((error) => {
        console.error('[room] 이전 대화를 불러오지 못했습니다', error);
        if (threadIdRef.current === requestedThreadId) {
          setOlderFailed(true);
          onHistoryErrorRef.current?.(error);
        }
      })
      .finally(() => {
        loadingOlderRef.current = false;
        setLoadingOlder(false);
      });
  }, [threadId, confirmSaved]);

  // 거부를 통보받았으면 이 방 구독을 푼다 — 커넥션은 다른 방과 함께 쓰므로 닫지 않는다(이슈 #161).
  // 구독을 남겨 두면 재연결할 때마다 권한 없는 방을 다시 두드린다.
  // 아직 승격 전인 1:1 초안(내 발화를 서버가 받기 전)은 예외다 — 첫 발화의 bootstrap이 거부돼도(팀 배정 없음 등)
  // 그 방은 내 것이라 구독을 닫으면 이후 보내기가 전부 실패한다. 거부 안내만 보이고 다시 보낼 수 있어야 한다.
  useEffect(() => {
    if (isForbidden(state.error) && promotedRef.current) {
      subscriptionRef.current?.close();
      setClosed(true);
    }
  }, [state.error]);

  // 입력 중인 사람이 있으면 가장 먼저 만료될 때 한 번 깨어나 지운다. 갱신이 오면 목록이 바뀌어 다시 잡힌다.
  useEffect(() => {
    if (typing.length === 0) return;
    const next = Math.min(...typing.map((peer) => peer.until));
    const timer = setTimeout(
      () => setTypingPeers((current) => pruneTyping(current, Date.now())),
      Math.max(0, next - Date.now()),
    );
    return () => clearTimeout(timer);
  }, [typing]);

  useEffect(() => {
    if (connection !== 'connecting') return;
    const timer = setTimeout(() => setConnection('stalled'), STALLED_MS);
    return () => clearTimeout(timer);
  }, [connection]);

  const sendFrame = useCallback(
    (frame: ClientFrame) => subscriptionRef.current?.send(frame) ?? false,
    [],
  );

  // 이 화면이 보낸 턴. 서버가 받는 사람마다 "내가 요청한 턴인지"(mine)를 알려 주지만(이슈 #413), 그 값이 없는 옛 서버와
  // 첫 프레임이 오기 전을 위해 남긴다. 서버는 요청한 사람의 취소만 인정하므로 남의 답변에는 버튼을 달지 않는다.
  const myTurnIdsRef = useRef<Set<string>>(new Set());

  const send = useCallback(
    (
      content: string,
      model?: string,
      reuseClientMsgId?: string,
      attachmentIds?: string[],
      handoffMsgId?: string,
    ) => {
      const ids = {
        clientMsgId: reuseClientMsgId ?? generateUUID(),
        turnId: generateUUID(),
      };
      const sent = sendFrame({
        type: 'chat.message',
        threadId,
        content,
        model,
        ...ids,
        ...(attachmentIds && attachmentIds.length > 0 ? { attachmentIds } : {}),
        timeZone: Intl.DateTimeFormat().resolvedOptions().timeZone,
        handoffMsgId,
      });
      if (!sent) return null;
      // 이미 방에 보이는 질문을 다시 물으면(이슈 #572) 질문은 서버에 닿아 있다. 다른 탭에서 보냈거나 새로고침해 이력으로만 아는
      // 질문도 거절되거나 잃었을 때 못 보낸 것으로 또 그리지 않는다.
      if (
        stateRef.current.messages.some(
          (entry) => !isNotice(entry) && entry.clientMsgId === ids.clientMsgId,
        )
      ) {
        confirmedRef.current.add(ids.clientMsgId);
      }
      // 받는 쪽은 이 메시지로 "입력 중"을 지운다. 다음 입력은 처음처럼 바로 알린다.
      typingSentRef.current = { active: false, at: 0 };
      myTurnIdsRef.current.add(ids.turnId);
      // 에코로 하는 bootstrap 승격은 "내가 보낸 발화의 에코"만 근거로 삼는다(이슈 #162, §2.1) — 남의
      // 발화 에코로 승격하면 서버가 이 커넥션을 구독시켰다는 보장이 없다. 이미 승격된
      // 방에서도 담아 두지만 onFrame이 곧바로 지우므로 쌓이지 않는다.
      // 빈 글은 서버가 읽을 수 없는 요청이라 거절한다 — 되돌려 줄 것이 없다.
      if (content.trim() !== '' || (attachmentIds ?? []).length > 0) {
        pendingEchoesRef.current.set(ids.clientMsgId, {
          clientMsgId: ids.clientMsgId,
          content,
          model,
          attachmentIds: attachmentIds ?? [],
          handoffMsgId,
          sending: false,
        });
        unheardRef.current.add(ids.clientMsgId);
      }
      // 다시 보낸 것이면 앞의 끊김은 이미 가렸다 — 이번 것은 또 끊겨야 가린다.
      cutOffRef.current.delete(ids.clientMsgId);
      setUnsent((current) =>
        current.map((entry) =>
          entry.clientMsgId === ids.clientMsgId
            ? { ...entry, sending: true }
            : entry,
        ),
      );
      return ids;
    },
    [sendFrame, threadId, setUnsent],
  );

  const discardUnsent = useCallback(
    (clientMsgId: string) => {
      // 기억도 지운다 — 남기면 다음에 끊겼다 연결될 때 또 잃은 것으로 되돌아온다(이슈 #564).
      pendingEchoesRef.current.delete(clientMsgId);
      unheardRef.current.delete(clientMsgId);
      setUnsent((current) => withoutUnsent(current, clientMsgId));
    },
    [setUnsent],
  );

  const resendUnsent = useCallback(
    (clientMsgId: string, model?: string) => {
      const message = unsentRef.current.find(
        (entry) => entry.clientMsgId === clientMsgId,
      );
      if (message === undefined || message.sending) return 'already';
      // 같은 id로 보낸다 — 그 에코가 오면 목록에서 빠지고, 또 잃으면 같은 자리로 되돌아온다. 앞의 것이 뒤늦게 닿아도 서버가 한
      // 번만 올린다(이슈 #564).
      const ids = send(
        message.content,
        model ?? message.model,
        clientMsgId,
        message.attachmentIds,
        message.handoffMsgId,
      );
      return ids ?? 'offline';
    },
    [send],
  );

  const ask = useCallback(
    (msgId: string, model?: string) => {
      const turnId = generateUUID();
      const sent = sendFrame({
        type: 'chat.ask',
        threadId,
        msgId,
        model,
        turnId,
        timeZone: Intl.DateTimeFormat().resolvedOptions().timeZone,
      });
      if (!sent) return null;
      // 이 턴의 답변에 중지 버튼을 다는 근거다(send와 같다).
      myTurnIdsRef.current.add(turnId);
      setState((current) => markAsked(current, msgId, turnId));
      return { turnId };
    },
    [sendFrame, threadId],
  );

  const setTyping = useCallback(
    (active: boolean) => {
      const last = typingSentRef.current;
      const now = Date.now();
      if (
        active === last.active &&
        (!active || now - last.at < TYPING_RESEND_MS)
      ) {
        return;
      }
      if (sendFrame({ type: 'chat.typing', threadId, active })) {
        typingSentRef.current = { active, at: now };
      }
    },
    [sendFrame, threadId],
  );

  const cancel = useCallback(
    (turnId: string) => sendFrame({ type: 'chat.cancel', threadId, turnId }),
    [sendFrame, threadId],
  );

  /**
   * 지금 중지할 수 있는 턴. 흐르는 중인 AI 답변 중 내가 부른 것을 뒤에서 찾는다 — 방에는 남이
   * 부른 턴도 함께 흐르기 때문이다(이슈 #160). 서버가 알려 준 mine으로 고른다 — 방을 떠났다 돌아와도(새로고침·다른
   * 탭) 내 턴을 멈출 수 있다(이슈 #413 결정 4).
   *
   * 아직 첫 delta가 오지 않은 턴은 말풍선이 없어 여기 잡히지 않는다. 협업방은 그 구간에 "답변 준비 중"·"차례를
   * 기다리는 중"을 보이지만(이슈 #551), 거기서 멈추는 버튼은 아직 두지 않았다.
   */
  const cancellableTurnId = useMemo(() => {
    for (let index = state.messages.length - 1; index >= 0; index -= 1) {
      const entry = state.messages[index];
      if (isNotice(entry)) continue;
      if (!entry.streaming || entry.from !== null) continue;
      if (
        entry.turnId !== null &&
        (entry.mine || myTurnIdsRef.current.has(entry.turnId))
      ) {
        return entry.turnId;
      }
    }
    return null;
  }, [state.messages]);

  const dismissError = useCallback(
    () => setState((current) => clearRoomError(current)),
    [],
  );

  const dismissNotice = useCallback(
    (code: string) => setState((current) => dismissNoticeIn(current, code)),
    [],
  );

  return {
    state,
    connection,
    caughtUp,
    historyFailed,
    historyPending,
    send,
    closed,
    unsent,
    resendUnsent,
    discardUnsent,
    ask,
    cancel,
    cancellableTurnId,
    dismissError,
    dismissNotice,
    participantsRevision,
    approvalsRevision,
    typing,
    setTyping,
    loadOlder,
    loadingOlder,
    olderFailed,
  };
}
