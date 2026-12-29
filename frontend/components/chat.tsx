'use client';

/********************************************************
 파일명 : chat.tsx
 설 명 : 1:1 채팅 화면의 배선. 방 상태는 협업방과 공유하는 useRoom(lib/chat)이 들고, 이 파일은
 그 상태를 화면이 쓰는 모양으로 옮기고 전송·모델 선택·세션 스토어 연동만 맡는다.

 예전에는 AI SDK의 useChat이 메시지 배열을 들고, WS 프레임을 그 배열에 손으로 밀어 넣었다.
 그 방식은 원리적으로 어긋날 수밖에 없었다 — useChat은 답변 조각이 올 때마다 "요청 직전에
 찍어 둔 스냅샷"으로 배열 전체를 다시 쓰므로, 그 사이에 프레임으로 고쳐 둔 것이 덮인다.
 서버가 에코로 알려준 진짜 msgId를 말풍선에 달지 못하고 임시 id가 그대로 굳은 것이 그 탓이고,
 이력을 다시 읽으면 같은 메시지가 id가 달라 두 벌로 보였다.

 지금은 프레임을 접는 곳이 room-state 하나뿐이라 그 경합 자체가 없다. 낙관적 말풍선을 만들지
 않고 서버 에코가 온 뒤에 그리므로, 화면에 뜨는 메시지는 처음부터 서버 msgId를 달고 있다.

 대화 내용은 localStorage에 남기지 않는다 — 이력의 정본은 서버이고(이슈 #218), 로컬 사본은
 서버 이력과 id가 어긋나 중복을 만드는 원인이었다.
 *********************************************************/

import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { toast } from 'sonner';

import { saveModelId } from '@/app/(chat)/actions';
import { ChatHeader } from '@/components/chat-header';
import { renameChatSession } from '@/lib/chat/rename-session';
import { LoaderIcon } from '@/components/icons';
import { NoticeBanner } from '@/components/notice-banner';
import {
  ThreadDocumentsProvider,
  ThreadDocumentsPanel,
} from '@/components/thread-documents';
import type { HistoryPaging } from '@/lib/api/config';
import { friendlyMessageForCode } from '@/lib/api/errors';
import {
  type ThreadMessageItem,
  fetchThreadMessages,
} from '@/lib/api/thread-history';
import { activityLabel } from '@/lib/chat/activity';
import { placeFailedMessages } from '@/lib/chat/failed-placement';
import { useLingeringActivity } from '@/lib/chat/use-lingering-activity';
import type { RenderedMessage } from '@/lib/chat/rendered-message';
import {
  type RoomMessage,
  type TerminalStatus,
  isAnswerError,
  isForbidden,
  isNotice,
} from '@/lib/chat/room-state';
import {
  INVALID_ATTACHMENT_CODE,
  type UnsentMessage,
  useRoom,
} from '@/lib/chat/use-room';
import type { MessageAttachment } from '@/lib/transport/frames';
import {
  EMPTY_FAILED_MESSAGES,
  useChatSessionsHydrated,
  useChatSessionsStore,
} from '@/lib/store/chat-sessions';
import { generateUUID } from '@/lib/utils';
import type { CitationsState } from './citations-panel';
import { Messages } from './messages';
import { MultimodalInput } from './multimodal-input';

/** 서버가 읽을 수 없는 요청이라는 오류 코드. 빈 글을 보낸 때 등이라 그대로 다시 보내도 같다. */
const MALFORMED_REQUEST_CODE = 'MALFORMED_REQUEST';

const OFFLINE_MESSAGE = '연결이 끊겨 있어 메시지를 보내지 못했습니다.';
/** 권한을 잃은 방처럼 다시 연결돼도 보낼 수 없는 때. */
const NOT_SENT_MESSAGE = '메시지를 보내지 못했습니다.';

/** 이력을 읽을 수 없는 방. 404·403을 "잠깐 실패"와 가르려고 타입으로 구분한다. */
class RoomInaccessibleError extends Error {}

/** 잠깐 실패한 이력 조회. 문구를 고르려고 상태 코드를 들고 다닌다. */
class RoomHistoryError extends Error {
  constructor(readonly status: number) {
    super(`history status ${status}`);
  }
}

/**
 * 이력 조회 실패를 사용자에게 알릴 문구. 상태 코드를 BFF 에러 코드로 옮겨 기존 문구 표를
 * 그대로 쓴다 — 실패 응답의 봉투는 fetchThreadMessages가 이미 버린 뒤라 코드를 못 읽는다.
 */
function historyErrorMessage(): string {
  return friendlyMessageForCode(undefined);
}

/** 끝난 답변인지. 실패한 답변은 다시 물을 수 있어 뺀다. */
function isAnswered(message: RoomMessage): boolean {
  return (
    message.from === null &&
    !message.streaming &&
    message.terminalStatus !== 'failed'
  );
}

/** localStorage 복원 전엔 빈 스토어를 보고 매번 새 세션을 만들어버리므로, 복원이 끝날 때까지
 * 로딩 스피너만 보여주는 게이트. */
export function Chat({
  id,
  availableModels,
  selectedModelId,
  isNewDraft,
}: {
  id: string;
  availableModels: string[];
  selectedModelId: string;
  /** "/"에서 막 만든 방인지(true) URL의 기존 id로 들어온 것인지(false)(이슈 #162, §2.1) —
   * DIRECT WS bootstrap이 구독 없이 첫 발화를 보낼지, 곧바로 room.subscribe로 시작할지를 가른다. */
  isNewDraft: boolean;
}) {
  const hydrated = useChatSessionsHydrated();

  if (!hydrated) {
    return (
      <div className="flex flex-col min-w-0 h-dvh bg-background items-center justify-center">
        <div className="animate-spin text-muted-foreground">
          <LoaderIcon />
        </div>
      </div>
    );
  }

  return (
    <ChatSession
      id={id}
      availableModels={availableModels}
      selectedModelId={selectedModelId}
      isNewDraft={isNewDraft}
    />
  );
}

/** 방 상태를 화면 모양으로 옮기고 전송·모델 선택을 배선한다. Chat이 id별로 리마운트하므로
 * (page.tsx의 key={id}) 세션 전환 시 상태가 자연히 초기화된다. */
function ChatSession({
  id,
  availableModels,
  selectedModelId,
  isNewDraft,
}: {
  id: string;
  availableModels: string[];
  selectedModelId: string;
  isNewDraft: boolean;
}) {
  const [isInaccessible, setIsInaccessible] = useState(false);

  /**
   * 1:1 이력 조회를 useRoom의 계약(실패는 예외)에 맞춘다.
   *
   * 아직 만들어지지 않은 draft의 404는 정상이다 — 첫 발화가 방을 만든다(이슈 #162, §2.1).
   * 그때는 빈 이력으로 넘겨 화면이 열리게 한다.
   *
   * "접근 불가"로 올리는 것은 404·403뿐이다. 그 밖의 실패는 잠깐 실패한 것이지 못 들어갈 방이
   * 아니다 — 특히 429(레이트리밋)를 접근 불가로 읽으면, 방을 빠르게 오가기만 해도 멀쩡한 방에
   * "존재하지 않습니다"가 뜬다. 나머지는 예외로 올려 훅이 로그만 남기고 빈 흐름으로 가게 둔다.
   */
  const fetchHistory = useCallback(
    async (
      threadId: string,
      afterSeq?: number,
      paging?: HistoryPaging,
    ): Promise<ThreadMessageItem[]> => {
      const { status, messages } = await fetchThreadMessages(
        threadId,
        afterSeq,
        paging,
      );
      if (status === 404 || status === 403) {
        if (isNewDraft) return [];
        throw new RoomInaccessibleError(`history status ${status}`);
      }
      if (status >= 400) throw new RoomHistoryError(status);
      return messages;
    },
    [isNewDraft],
  );

  /**
   * 여기 닿았다면 authFetch의 재시도(429는 Retry-After 백오프로 2회)까지 소진한 뒤다.
   *
   * 조용히 넘기면 안 된다 — 과거 대화가 하나도 없는 빈 방이 뜨는데, 사용자에게는 대화가
   * 사라진 것처럼 보인다. 방 자체는 열려 있고 새 발화는 보낼 수 있으므로 화면을 막지는 않고
   * 토스트로만 알린다. 요청 한도(429)는 위쪽 배너가 같은 내용을 남은 시간과 함께 알리므로 토스트를 겹쳐 띄우지 않는다(이슈 #442).
   */
  const handleHistoryError = useCallback((error: unknown) => {
    if (error instanceof RoomInaccessibleError) {
      setIsInaccessible(true);
      return;
    }
    if (error instanceof RoomHistoryError && error.status === 429) return;
    toast.error(historyErrorMessage());
  }, []);

  const room = useRoom(id, {
    fetchHistory,
    startPromoted: !isNewDraft,
    onHistoryError: handleHistoryError,
  });
  const {
    send,
    unsent,
    resendUnsent,
    discardUnsent,
    cancel,
    cancellableTurnId,
    dismissError,
    dismissNotice,
  } = room;
  // 도구가 연달아 돌 때 그 사이 빈틈에 표시가 깜박이지 않게 지울 때만 잠깐 남긴다(이슈 #397).
  const activity = useLingeringActivity(room.state.activity);

  // 입퇴장 줄은 1:1에 오지 않지만 타입상 섞여 있어 한 번 걸러 둔다.
  const roomMessages = useMemo(
    () =>
      room.state.messages.filter(
        (entry): entry is RoomMessage => !isNotice(entry),
      ),
    [room.state.messages],
  );

  // EMPTY_FAILED_MESSAGES는 고정 참조 — 매번 새 배열을 반환하면 zustand가 값이 바뀐
  // 것으로 보고 무한 리렌더로 이어진다.
  const failedMessages = useChatSessionsStore(
    (state) =>
      state.sessions.find((session) => session.id === id)?.failedMessages ??
      EMPTY_FAILED_MESSAGES,
  );
  // 헤더에 보일 대화 제목. 사이드바 목록이 채운 세션 제목을 따르고, 아직 세션이 없는 새 대화는 기본 제목이다.
  const title = useChatSessionsStore(
    (state) =>
      state.sessions.find((session) => session.id === id)?.title ?? '새 대화',
  );
  // 서버에 방이 생긴(세션이 있는) 대화만 제목을 바꿀 수 있다.
  const hasSession = useChatSessionsStore((state) =>
    state.sessions.some((session) => session.id === id),
  );
  // 사이드바의 이름 바꾸기와 같은 경로다 — 화면을 먼저 바꾸고 서버에 저장하며, 실패하면 되돌리고 알린다(이슈 #509).
  const handleRenameTitle = useCallback(
    (nextTitle: string) => renameChatSession(id, nextTitle),
    [id],
  );
  // 서버에 아직 없는 draft에는 세션을 만들지 않되, 미전송 본문은 화면에서 재전송할 수 있게 보존한다.
  const [draftFailedMessages, setDraftFailedMessages] = useState<
    Array<{ id: string; content: string; afterSeq?: number }>
  >([]);
  const allFailedMessages = useMemo(
    () => [...failedMessages, ...draftFailedMessages],
    [failedMessages, draftFailedMessages],
  );
  /** 보낸 질문마다 보낸 자리와 첨부, 보낸 순서대로 — 보내지 못한 질문을 그 자리에 파일 이름과 함께 그린다(이슈 #564). */
  const sentPlacesRef = useRef(
    new Map<string, { afterSeq?: number; attachments: MessageAttachment[] }>(),
  );
  /**
   * 처음 받은 이력의 마지막 seq(대화가 없으면 0). 자리를 모르는 질문(이력을 받기 전에 보낸 것, 자리를 남기기 전의 옛 "미전송")을
   * 그 뒤에 둔다 — 늘 맨 아래에 두면 그 뒤의 질문과 답변이 위로 쌓인다(이슈 #564).
   */
  const historyEndRef = useRef<number | undefined>(undefined);
  if (
    historyEndRef.current === undefined &&
    !room.historyPending &&
    !room.historyFailed
  ) {
    historyEndRef.current = roomMessages.at(-1)?.seq ?? 0;
  }
  // 서버가 받지 못했거나 받아들이지 않은 질문도 "미전송"으로 보인다. 다시 보내는 중이면 버튼 없이 질문만 보인다.
  const unsentQuestions = useMemo(
    () => unsent.filter((message) => !message.shown),
    [unsent],
  );
  const failedMessageIds = useMemo(
    () => [
      ...allFailedMessages.map((failed) => failed.id),
      ...unsentQuestions
        .filter((message) => !message.sending)
        .map((message) => message.clientMsgId),
    ],
    [allFailedMessages, unsentQuestions],
  );

  // 연결이 끊겨 서버로 아예 못 나간 메시지도 이력에 남긴다(이슈 #226) — 서버가 받은 적이
  // 없어 msgId를 못 받으므로, roomMessages와 절대 안 겹치는 로컬 전용 id를 그대로 쓴다.
  // 재조정(reconciliation)이 없으니 예전 낙관적 렌더링이 만들던 중복 버그(#232)와는
  // 다르다 — 이 항목은 재전송해 성공하면 그 즉시 지워질 뿐, 나중에 다른 것으로 바뀌지 않는다.
  // 실패 항목은 보낸 자리(afterSeq)에 끼운다 — 맨 아래에 고정하면 그 뒤에 보낸 메시지·답변이
  // 위로 쌓여 순서가 어긋나고 사용자 말풍선이 두 개 붙어 보인다.
  const renderedMessages = useMemo<RenderedMessage[]>(() => {
    // 같은 자리에서는 보낸 순서를 지킨다. 전에 남겨 둔 것은 순서를 몰라 앞에 둔다.
    const order = [...sentPlacesRef.current.keys()];
    const failures = [
      ...allFailedMessages.map((failed) => ({
        ...failed,
        afterSeq: failed.afterSeq ?? historyEndRef.current,
        attachments: [],
      })),
      ...unsentQuestions.map(({ clientMsgId, content, attachmentIds }) => {
        const sent = sentPlacesRef.current.get(clientMsgId);
        return {
          id: clientMsgId,
          content,
          afterSeq: sent?.afterSeq ?? historyEndRef.current,
          attachments: (sent?.attachments ?? []).filter((attachment) =>
            attachmentIds.includes(attachment.id),
          ),
        };
      }),
    ].sort((left, right) => order.indexOf(left.id) - order.indexOf(right.id));
    return placeFailedMessages(roomMessages, failures).map(
      (entry): RenderedMessage =>
        entry.kind === 'message'
          ? {
              id: entry.message.id,
              role: entry.message.from === null ? 'assistant' : 'user',
              content: entry.message.content,
              attachments: entry.message.attachments,
              createdAt: entry.message.createdAt,
              webNotice: entry.message.webNotice,
            }
          : {
              id: entry.failed.id,
              role: 'user',
              content: entry.failed.content,
              attachments: entry.failed.attachments,
              unsent: true,
            },
    );
  }, [roomMessages, allFailedMessages, unsentQuestions]);

  /**
   * 보냈지만 아직 답변 말풍선이 생기지 않은 턴. 이것이 없으면 전송 직후부터 첫 조각이 도착할
   * 때까지 "생각 중" 표시가 비어 버린다 — 그 구간에는 흐르는 메시지가 아직 하나도 없다.
   *
   * interrupted는 보낸 뒤 연결이 끊긴 적이 있다는 뜻이다(이슈 #563). 그런 턴의 답변은 turnId가 없는 이력으로 올 수
   * 있고, 끊기는 순간 보낸 질문은 서버에 닿지 못했을 수도 있어 turnId만으로는 끝을 알 수 없다. 그래서 끊긴 사이의 이력을
   * 받은 뒤 대화의 마지막을 보고 푼다. clientMsgId는 그 질문이 "미전송"으로 돌아왔거나, 다시 보내고 보니 이미 답을 받은
   * 질문이었는지 가리는 데 쓴다(이슈 #564).
   */
  const [pendingTurns, setPendingTurns] = useState<
    Array<{ turnId: string; clientMsgId: string; interrupted: boolean }>
  >([]);

  useEffect(() => {
    if (room.connection === 'open') return;
    setPendingTurns((previous) =>
      previous.map((turn) => ({ ...turn, interrupted: true })),
    );
  }, [room.connection]);

  useEffect(() => {
    if (pendingTurns.length === 0) return;
    const settled = new Set(
      roomMessages
        .filter((message) => message.turnId !== null && !message.streaming)
        .map((message) => message.turnId as string),
    );
    // 1:1은 질문마다 바로 뒤에 답변이 온다 — 마지막이 질문이 아니면 기다릴 답변이 없다. 흐르는 답변은 아래 isLoading이 본다.
    const last = roomMessages.at(-1);
    const nothingToWaitFor =
      room.caughtUp && (last === undefined || last.from === null);
    const returned = (clientMsgId: string) =>
      unsentQuestions.some(
        (message) => message.clientMsgId === clientMsgId && !message.sending,
      );
    const answered = (clientMsgId: string) => {
      const asked = roomMessages.findLastIndex(
        (message) => message.clientMsgId === clientMsgId,
      );
      const answer = asked === -1 ? undefined : roomMessages[asked + 1];
      return answer !== undefined && isAnswered(answer);
    };
    // 위에서 단 interrupted를 덮어쓰지 않게 이전 값에서 거른다 — 답변이 끝나자마자 끊기면 두 갱신이 함께 온다.
    setPendingTurns((previous) => {
      const next = previous.filter(
        (turn) =>
          !settled.has(turn.turnId) &&
          !(turn.interrupted && nothingToWaitFor) &&
          !returned(turn.clientMsgId) &&
          !answered(turn.clientMsgId),
      );
      return next.length === previous.length ? previous : next;
    });
  }, [pendingTurns, roomMessages, unsentQuestions, room.caughtUp]);

  // 진행 표시(도구·"생각 중")가 있어도 답변 중이다 — 방에 들어와 보니 진행 중인 턴이 있으면 이 화면은 보낸 적이 없어
  // pendingTurns가 비어 있다(이슈 #413 결정 9). 질문한 화면과 같게 "생각 중…"과 입력창 답변 중 모양을 보인다.
  const isLoading =
    pendingTurns.length > 0 ||
    roomMessages.some((message) => message.streaming) ||
    room.state.activity !== null;

  /** 중지·거부는 그 AI 답변 자체에 표시한다(이슈 #162, §3.2). */
  const terminalStatusByMessageId = useMemo(() => {
    const byId: Record<string, TerminalStatus> = {};
    for (const message of roomMessages) {
      if (message.terminalStatus !== null)
        byId[message.id] = message.terminalStatus;
    }
    return byId;
  }, [roomMessages]);

  /**
   * 근거 인용은 AI 답변이 들고 오지만 패널은 그 답변을 부른 사람 메시지 아래에 붙는다 —
   * 그래서 직전 사람 메시지의 id로 옮겨 단다(이슈 #163). 답변 자신에게도 달아 보안 등급 표시(이슈 #544)에 쓴다.
   *
   * "검색 중" 표시는 두지 않는다. 검색은 LLM 호출 전에 끝나 스트리밍이 시작되는 시점에는
   * 이미 결과가 정해져 있으므로, 켤 이유가 없는 표시다 — PR #231이 없애려던 것이 바로
   * 이것이다. 그 PR은 useChat 어댑터가 이미 켜 둔 로딩을 백엔드의 빈 citation 신호
   * 프레임으로 껐지만(allowInitialEmptyCitationResult), 상태를 파생하는 지금 구조에서는
   * 켜지 않는 것이 같은 답이다. 그래서 그 신호 프레임은 applyFrame이 빈 패킷으로 버린다.
   *
   * 근거(citations)가 실려 오거나, 근거를 못 찾았거나 검색이 실패했다는 안내
   * (groundingNotice, 이슈 #353)가 와도 success로 건다 — 패널이 빈 상태를 "검색 중"으로
   * 오해하지 않게 한다.
   */
  const citationsByMessageId = useMemo(() => {
    const byId: Record<string, CitationsState> = {};
    roomMessages.forEach((message, index) => {
      if (message.from !== null) return;
      let askedBy: string | undefined;
      for (let cursor = index - 1; cursor >= 0; cursor -= 1) {
        if (roomMessages[cursor].from !== null) {
          askedBy = roomMessages[cursor].id;
          break;
        }
      }
      if (
        message.citations.length > 0 ||
        message.restrictedResultsOmitted ||
        message.groundingNotice !== null
      ) {
        const state: CitationsState = {
          status: 'success',
          citations: message.citations,
          restrictedResultsOmitted: message.restrictedResultsOmitted,
          groundingNotice: message.groundingNotice,
        };
        // 질문이 아직 불러오지 않은 이전 대화에 있으면 패널을 붙일 곳이 없다. 답변의 등급 표시는 그래도 붙인다.
        if (askedBy !== undefined) byId[askedBy] = state;
        byId[message.id] = state;
      }
    });
    return byId;
  }, [roomMessages]);

  // 전송에 쓰이는 모델의 정본. prop으로 받은 selectedModelId는 쿠키에서 온 서버 렌더 값이라
  // 초기값으로만 쓴다 — 쿠키만 갱신하면 서버 컴포넌트가 다시 렌더링되지 않아 라벨과 전송값이
  // 갈라졌다(이슈 #94). page.tsx가 key={id}로 리마운트하므로 세션을 옮기면 쿠키 값으로 초기화된다.
  const [modelId, setModelId] = useState(selectedModelId);

  // 전송 시점에 읽을 최신 값. 전송 경로의 클로저는 memo된 입력창에 붙잡혀 낡을 수 있는데,
  // 클로저가 낡아도 ref는 최신을 가리키므로 방금 고른 모델로 나간다.
  const modelIdRef = useRef(modelId);
  modelIdRef.current = modelId;

  // 정본을 갱신하고, 다음 방문에 복원할 수 있도록 쿠키에도 남긴다. ChatHeader가 memo라
  // 매 렌더 새 함수를 넘기면 memo가 무의미해지므로 useCallback으로 고정한다.
  const handleModelChange = useCallback((nextModelId: string) => {
    setModelId(nextModelId);
    // 쿠키 저장이 실패해도 이번 대화는 정상이고 다음 방문 복원만 안 된다 — 처리를 안 하면
    // unhandled rejection이 되므로 로그만 남긴다.
    saveModelId(nextModelId).catch((error: Error) => {
      console.error('[chat] saveModelId failed', error);
    });
  }, []);

  // 스토어에 없는 id(draft, "/" 새 진입)면 세션을 만들지 않고 활성 하이라이트만 해제한다 —
  // 여기서 무조건 생성하면 새로고침마다 빈 대화가 쌓인다(실제 생성은 handleSend).
  useEffect(() => {
    const { sessions, switchSession, clearCurrentSession } =
      useChatSessionsStore.getState();
    if (sessions.some((session) => session.id === id)) {
      switchSession(id);
    } else {
      clearCurrentSession();
    }
  }, [id]);

  // 직전에 보낸 발화의 {content, clientMsgId}(이슈 #233). 렌더된 메시지는 서버 msgId만
  // 달고 에코가 아예 오지 않은 발화는 렌더되지도 않으므로, retryLatestTurn이 재시도인지
  // 판단하려면 여기 따로 기억해 둬야 한다.
  const lastSentRef = useRef<{ content: string; clientMsgId: string } | null>(
    null,
  );
  // 새 대화의 첫 발화를 보냈지만 서버 에코를 아직 못 받아 로컬 세션을 만들지 않은 상태.
  const sessionPendingRef = useRef(false);
  // sendTurn이 실패 시점의 마지막 서버 메시지를 알려고 쓴다 — 의존성에 넣으면 메시지가 올 때마다 sendTurn이 바뀐다.
  const roomMessagesRef = useRef(roomMessages);
  roomMessagesRef.current = roomMessages;
  /** 지금 보내는 질문의 자리(PlacedFailure의 afterSeq). 이력을 받기 전이라 앞의 대화를 모르면 비운다. */
  const currentPlace = useCallback(
    () => roomMessagesRef.current.at(-1)?.seq ?? historyEndRef.current,
    [],
  );

  // 알림은 이 화면을 떠난 뒤에도 남아 있다. 떠났거나 권한을 잃어 구독이 닫혔으면 다시 연결돼도 보낼 수 없다.
  const mountedRef = useRef(true);
  const closedRef = useRef(false);
  closedRef.current = room.closed;
  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);
  const notifyNotSent = useCallback(
    () => toast.error(closedRef.current ? NOT_SENT_MESSAGE : OFFLINE_MESSAGE),
    [],
  );

  /**
   * 보내지 못한 질문의 글을 "미전송" 메시지로 이력에 남긴다(이슈 #226). 서버가 받은 적이 없어 재시도할 turnId·clientMsgId가
   * 없으므로 로컬 전용 id를 만든다. 재전송은 handleResendFailedMessage가 이 content로 sendTurn을 다시 부르는 것뿐이다.
   */
  const leaveUnsent = useCallback(
    (content: string) => {
      const failedId = `local-${generateUUID()}`;
      // 보낸 자리를 기억한다 — 이후 메시지가 와도 이 항목은 여기에 남는다.
      const afterSeq = currentPlace();
      sentPlacesRef.current.set(failedId, { afterSeq, attachments: [] });
      const store = useChatSessionsStore.getState();
      if (store.sessions.some((session) => session.id === id)) {
        store.markMessageFailed(id, failedId, content, afterSeq);
      } else {
        setDraftFailedMessages((previous) => [
          ...previous,
          { id: failedId, content, afterSeq },
        ]);
      }
    },
    [id, currentPlace],
  );

  /** 서버로 나간 질문을 적는다 — 답변을 기다리고, 실패하면 같은 clientMsgId로 다시 보낸다. */
  const trackSent = useCallback(
    (content: string, ids: { clientMsgId: string; turnId: string }) => {
      lastSentRef.current = { content, clientMsgId: ids.clientMsgId };
      setPendingTurns((previous) => [
        ...previous,
        { ...ids, interrupted: false },
      ]);
    },
    [],
  );

  const sendTurn = useCallback(
    (
      content: string,
      reuseClientMsgId?: string,
      attachments: MessageAttachment[] = [],
    ) => {
      const ids = send(
        content,
        modelIdRef.current,
        reuseClientMsgId,
        attachments.map((attachment) => attachment.id),
      );
      if (ids === null) {
        leaveUnsent(content);
        notifyNotSent();
        return;
      }
      sentPlacesRef.current.set(ids.clientMsgId, {
        afterSeq: currentPlace(),
        attachments,
      });
      trackSent(content, ids);
    },
    [send, trackSent, leaveUnsent, currentPlace, notifyNotSent],
  );

  /**
   * 서버가 받지 못했거나(이슈 #564) 받아들이지 않은(이슈 #561) 질문을 같은 clientMsgId로 다시 보낸다 — 실은 저장까지 됐더라도
   * 서버가 그 질문을 이어 쓴다. 끊겨 있어 못 보냈으면 질문을 남겨 두고 false. "미전송" 말풍선과 오류 알림이 함께 있어, 이미 다른
   * 쪽에서 보냈거나 지웠으면 아무것도 하지 않는다.
   */
  const resendQuestion = useCallback(
    ({ clientMsgId, content }: UnsentMessage) => {
      const sent = resendUnsent(clientMsgId, modelIdRef.current);
      if (sent === 'offline') return false;
      if (sent !== 'already') trackSent(content, sent);
      return true;
    },
    [resendUnsent, trackSent],
  );

  // 어느 메시지의 것인지 모르는 오류(답변 실패 등)에서만 불린다 — 서버가 받아들이지 않은 질문은 resendQuestion이 다시
  // 보낸다(이슈 #561). 답변 실패는 질문의 에코 뒤에 오므로 latestUser는 방금 보낸 그 메시지다. 그 content가
  // lastSentRef와 같으면 같은 clientMsgId로 재시도해 서버 idempotency(#233,
  // DirectChatTurnService)가 중복 HUMAN 메시지를 만들지 않게 한다 — 다르면(예: 그 사이
  // 다른 메시지를 보냄) 새 id로 보낸다. 서버 idempotency는 방어적 장치일 뿐이라 이
  // 매칭이 항상 맞을 필요는 없다.
  // 답변이 실패한 것이면(answerFailed) 방에 있는 질문에서 찾는다 — 그 뒤에 보내다 못 보낸 질문이 더 아래에 있을 수 있다(이슈 #564).
  const retryLatestTurn = useCallback(
    (answerFailed: boolean) => {
      const latestUser = [...renderedMessages]
        .reverse()
        .find(
          (message) =>
            message.role === 'user' && !(answerFailed && message.unsent),
        );
      if (!latestUser) {
        // 에코가 한 번도 오지 않아 렌더된 메시지가 없다 — 옛 서버가 어느 메시지인지 밝히지 않고 첫 발화를 거절한 때 등이다.
        // 보냈던 발화를 같은 clientMsgId로 다시 보낸다 — 서버 idempotency가 중복 생성을 막는다.
        // 첨부만 보낸 발화는 첨부를 다시 실을 수 없어 다시 보내지 않는다.
        const lastSent = lastSentRef.current;
        if (lastSent && lastSent.content.trim() !== '') {
          sessionPendingRef.current = true;
          sendTurn(lastSent.content, lastSent.clientMsgId);
        }
        return;
      }
      const waiting = unsent.find(
        (message) => message.clientMsgId === latestUser.id,
      );
      if (waiting !== undefined) {
        if (!resendQuestion(waiting)) notifyNotSent();
        return;
      }
      if (latestUser.content.trim() === '') {
        // 첨부만 보낸 메시지다 — 첨부를 다시 실을 수 없어 본문 없이 보내면 서버가 거절한다.
        toast.error('파일에 대해 물어볼 내용을 입력해 다시 보내 주세요.');
        return;
      }
      const reuseClientMsgId =
        lastSentRef.current?.content === latestUser.content
          ? lastSentRef.current.clientMsgId
          : undefined;
      // 첨부는 다시 싣지 않는다 — 이미 저장된 그 질문에 붙어 있고, 새 id로 보내면 서버가 거절한다.
      sendTurn(latestUser.content, reuseClientMsgId);
    },
    [renderedMessages, unsent, resendQuestion, notifyNotSent, sendTurn],
  );

  // 서버가 돌려준 오류는 방 상태에 쌓인다(room-state의 error). 토스트로 알리고 그 자리에서
  // 비운다 — 배너로 남기는 것은 system.notice(warning) 쪽이다.
  useEffect(() => {
    const error = room.state.error;
    if (error === null) return;
    console.error(`[chat] WS error traceId=${error.traceId}`);
    // 서버가 받아들이지 않은 질문이면 "다시 시도"가 그 질문을 그대로 다시 보낸다(이슈 #561). 방에 보인 적이 없어, 마지막으로 보인
    // 질문을 다시 보내면 엉뚱한 것을 묻게 된다. 알릴 때 정해 두므로 그 뒤에 다른 질문을 보내도 바뀌지 않는다.
    const refused = unsent.find(
      (entry) => entry.clientMsgId === error.clientMsgId,
    );
    // 쓸 수 없는 첨부는 빼고 되돌아온다. 남는 글이 없으면 보낼 것이 없어 되돌아오지 않는다.
    const withoutFiles =
      refused !== undefined && error.code === INVALID_ATTACHMENT_CODE;
    // 마지막 질문에 끝난 답변이 있으면 더 물을 것이 없다. 실패한 답변은 다시 물을 수 있다.
    const last = roomMessagesRef.current.at(-1);
    const answered = last !== undefined && isAnswered(last);
    // 다시 보낼 질문을 모르면 버튼을 달지 않는다 — 보낸 뒤 나갔다 온 화면은 거절된 질문을 모르고, 읽을 수 없는 요청과 권한 없음은
    // 다시 보내도 같고, 방 구독이 실패한 오류 등은 질문의 것이 아니다. 마지막으로 보인 질문을 보내면 답을 받은 것을 또 묻는다.
    const canRetry =
      refused !== undefined ||
      (!error.clientMsgId &&
        error.code !== MALFORMED_REQUEST_CODE &&
        !isForbidden(error) &&
        (isAnswerError(error.code) || !answered));
    const retry =
      refused === undefined
        ? () =>
            retryLatestTurn(
              isAnswerError(error.code) || last?.terminalStatus === 'failed',
            )
        : (event: React.MouseEvent) => {
            if (resendQuestion(refused)) return;
            if (!mountedRef.current || closedRef.current) {
              // 이 화면에서는 더 보낼 수 없다 — 나갔다 와도 남는 "미전송"으로 옮긴다.
              discardUnsent(refused.clientMsgId);
              // 첨부만 보낸 질문은 "미전송"에 남길 글이 없다 — 첨부는 거기 담기지 않는다.
              if (refused.content.trim() !== '') leaveUnsent(refused.content);
              toast.error(NOT_SENT_MESSAGE);
              return;
            }
            // 알림을 닫지 않는다 — 다시 연결된 뒤 이 버튼으로 보낼 수 있다.
            event.preventDefault();
            toast.error(
              '연결이 끊겨 보내지 못했습니다. 다시 연결되면 보내주세요.',
            );
          };
    // duration: Infinity — 기본 지속시간 후 토스트가 사라지면 "다시 시도" 버튼도 함께
    // 사라져 재시도할 방법이 없어진다. cancel(닫기)로 재시도 없이도 넘어갈 수 있게 한다.
    toast.error(error.message, {
      duration: Number.POSITIVE_INFINITY,
      action: canRetry
        ? {
            label: withoutFiles ? '파일 없이 보내기' : '다시 시도',
            onClick: retry,
          }
        : undefined,
      cancel: { label: '닫기', onClick: () => {} },
    });
    setPendingTurns([]);
    dismissError();
  }, [
    room.state.error,
    unsent,
    resendQuestion,
    discardUnsent,
    leaveUnsent,
    retryLatestTurn,
    dismissError,
  ]);

  const handleResendFailedMessage = useCallback(
    (messageId: string) => {
      const waiting = unsent.find((entry) => entry.clientMsgId === messageId);
      if (waiting !== undefined) {
        if (!resendQuestion(waiting)) notifyNotSent();
        return;
      }
      const failed = allFailedMessages.find((entry) => entry.id === messageId);
      setDraftFailedMessages((previous) =>
        previous.filter((entry) => entry.id !== messageId),
      );
      useChatSessionsStore.getState().clearMessageFailed(id, messageId);
      if (failed) sendTurn(failed.content);
    },
    [id, unsent, resendQuestion, notifyNotSent, allFailedMessages, sendTurn],
  );

  // 보내지 않고 그냥 지운다 — 내용은 어디에도 남지 않는다(서버가 받은 적 없는 메시지).
  const handleDiscardFailedMessage = useCallback(
    (messageId: string) => {
      discardUnsent(messageId);
      setDraftFailedMessages((previous) =>
        previous.filter((entry) => entry.id !== messageId),
      );
      useChatSessionsStore.getState().clearMessageFailed(id, messageId);
    },
    [id, discardUnsent],
  );

  // 입력창이 완성한 발화 하나를 받아 보낸다. 새 세션은 서버 에코 뒤에만 만든다.
  const handleSend = useCallback(
    (content: string, attachments: MessageAttachment[]) => {
      const { sessions, applyFirstMessageTitle } =
        useChatSessionsStore.getState();
      // 첨부만 보냈으면 서버와 같이 첫 파일 이름을 제목으로 쓴다.
      const title =
        content.trim() === '' && attachments.length > 0
          ? attachments[0].fileName
          : content;
      if (sessions.some((session) => session.id === id)) {
        applyFirstMessageTitle(id, title);
      } else {
        // 새 대화의 세션은 서버가 첫 발화를 받아 에코한 뒤에 만든다(아래 effect). 지금 만들면 첫 발화가
        // 거부됐을 때(권한·서버 설정) 서버에는 없는 방이 사이드바에 남는다.
        sessionPendingRef.current = true;
      }
      sendTurn(content, undefined, attachments);
    },
    [id, sendTurn],
  );

  // 새 대화의 로컬 세션은 첫 사람 발화의 에코가 온 뒤에 만든다. 서버도 첫 발화로 제목을 정하지만 사이드바는
  // 마운트당 한 번만 서버 목록을 읽으므로, 여기서 제목을 정해 두지 않으면 새로고침 전까지 "새 대화"로 남는다.
  useEffect(() => {
    if (!sessionPendingRef.current) return;
    const first = roomMessages.find((message) => message.from !== null);
    if (!first) return;
    sessionPendingRef.current = false;
    const { sessions, createSession, applyFirstMessageTitle } =
      useChatSessionsStore.getState();
    if (!sessions.some((session) => session.id === id)) {
      createSession({ id, modelId: modelIdRef.current });
    }
    // 거절된 질문을 나중에 다시 보내면 처음 보낸 질문과 방의 첫 질문이 다를 수 있다 — 서버처럼 방의 첫 질문으로 정한다.
    applyFirstMessageTitle(
      id,
      first.content.trim() === ''
        ? (first.attachments[0]?.fileName ?? '')
        : first.content,
    );
  }, [roomMessages, id]);

  const stop = useCallback(() => {
    if (cancellableTurnId !== null) cancel(cancellableTurnId);
  }, [cancel, cancellableTurnId]);

  return (
    <ThreadDocumentsProvider
      threadId={id}
      available={
        !isInaccessible &&
        (!isNewDraft || roomMessages.some((message) => message.from !== null))
      }
      attachmentCount={roomMessages.reduce(
        (count, message) => count + message.attachments.length,
        0,
      )}
    >
      <div className="flex h-dvh min-w-0 bg-background">
        <div className="flex min-h-0 min-w-0 flex-1 flex-col">
          <ChatHeader
            availableModels={availableModels}
            selectedModelId={modelId}
            onModelChange={handleModelChange}
            title={title}
            canRename={hasSession && !isInaccessible}
            onRename={handleRenameTitle}
            showDocuments={!isInaccessible}
          />

          <div className="flex min-h-0 min-w-0 flex-1 flex-col">
            {/* 같은 code는 한 건뿐이라(room-state의 upsertNotice) key가 겹치지 않는다. */}
            {room.state.notices.map((notice) => (
              <NoticeBanner
                key={notice.code}
                notice={notice}
                onDismiss={() => dismissNotice(notice.code)}
              />
            ))}

            <Messages
              chatId={id}
              isLoading={isLoading}
              messages={renderedMessages}
              citationsByMessageId={citationsByMessageId}
              terminalStatusByMessageId={terminalStatusByMessageId}
              failedMessageIds={failedMessageIds}
              onResendFailedMessage={handleResendFailedMessage}
              onDiscardFailedMessage={handleDiscardFailedMessage}
              onAppendTurn={sendTurn}
              historyFailed={room.historyFailed && !isInaccessible}
              historyPending={room.historyPending && !isNewDraft}
              activityLabel={
                activity ? activityLabel(activity.kind, activity.target) : null
              }
              olderHistory={{
                hasMore: room.state.hasMoreHistory,
                loading: room.loadingOlder,
                failed: room.olderFailed,
                onLoad: room.loadOlder,
              }}
            />

            {isInaccessible && (
              <div className="mx-auto w-full max-w-3xl px-4 pb-3 text-sm text-destructive">
                이 대화에 접근할 수 없거나 존재하지 않습니다.
              </div>
            )}

            <form className="flex w-full gap-2 border-t bg-background p-4">
              <MultimodalInput
                chatId={id}
                onSend={handleSend}
                isLoading={isLoading || isInaccessible}
                stop={stop}
              />
            </form>
          </div>
        </div>
        {!isInaccessible && <ThreadDocumentsPanel />}
      </div>
    </ThreadDocumentsProvider>
  );
}
