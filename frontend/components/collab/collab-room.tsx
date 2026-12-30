'use client';

/********************************************************
 파일명 : collab-room.tsx (components/collab)
 설 명 : 협업방 화면(이슈 #19) — 참여자·메시지 목록·입력창, 그리고 방에 들어가지 못했을 때의 처리.

 메시지 목록을 1:1 채팅의 messages.tsx로 그리지 않은 이유는 그쪽이 AI SDK Message(role만 있고
 보낸 사람이 없다)를 전제하기 때문이다. 협업방은 여러 사람의 메시지를 이름과 함께 보여줘야 한다.
 스크롤 붙임(use-scroll-to-bottom)과 마크다운 렌더는 그대로 재사용한다.

 입퇴장·승인 라인은 프레임이 실어 보낸 표시 이름을 그대로 쓴다(#26·#130·#407).
 subject는 화면에 그리지 않고 title로만 남긴다 — 같은 이름이 둘일 때 구분할 수단은 있어야 한다.

 대화 상대 목록(speaker-panel.tsx)은 부를 수 있는 에이전트와 참여자를 보인다. 접속 여부는 "지금 붙어 있는 사람"(#26,
 presence 프레임)이고, 명단은 방에 들어올 자격이 있는 참여자(#20)다. 둘을 subject로 합쳐 그린다. 명단은 승인 훅이
 방 입장 때 이미 읽는 결과를 재사용해 요청을 늘리지 않는다. 참여자 관리(초대·제거·나가기·위임, #23)도 이 목록에서 한다(use-participant-manager).

 답변 말풍선은 답한 에이전트(AI·SOL·FIN·LAW)를 색 배지와 왼쪽 띠로 구분한다(#357, lib/collab/agents.ts). 메시지 시각은
 기획 시안에 있으나 그리지 않는다 — 프레임 계약(#8)에 그 필드가 없다.

 승인 요청(#407)은 메시지에 붙는 "승인 요청" 버튼으로 시작하고, 처리할 요청은 헤더의 "승인 대기" 버튼과 토스트,
 그리고 대화 흐름의 승인 카드(#416)의 버튼으로 모달을 연다. 목록 조회와 토스트 판단은 use-thread-approvals.ts가
 맡고 이 파일은 모달을 여는 상태만 든다. 원글마다 지금의 승인 상태는 대화 흐름의 승인 줄에서 가린다.

 시스템 알림(#29)은 오류 배너와 자리는 같지만 성격이 다르다 — 오류는 방금 한 일이 실패했다는
 신호라 닫으면 끝이고, 알림은 배치가 사후에 알려주는 것이라 닫기 전까지 남는다. 색을 나눠 둔
 것도 그래서다. info 알림은 여기 오지 않는다(토스트, use-collab-room.ts).

 방 접근 거부는 구독에 대한 error 프레임(FORBIDDEN)으로 도착해 사유가 분명하다 — 핸드셰이크에는
 방이 없어(이슈 #161) 방 단위로 거부될 수 없다. 핸드셰이크 자체가 실패하면 브라우저가 이유를
 넘겨주지 않아(#4) 서버 장애와 구분되지 않으므로, 그쪽은 단정하지 않는 문구로 안내한다.
 *********************************************************/

import { useRouter } from 'next/navigation';
import {
  Fragment,
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
} from 'react';
import { toast } from 'sonner';

import { MessageAttachments } from '@/components/attachments';
import { CitationsPanel } from '@/components/citations-panel';
import { AnswerGradeNote } from '@/components/grade-chip';
import { CollapsibleAnswer } from '@/components/collapsible-answer';
import { Markdown } from '@/components/markdown';
import { ActivityLine } from '@/components/message';
import { NoticeBanner } from '@/components/notice-banner';
import { OlderHistoryBar } from '@/components/older-history-bar';
import { SidebarToggle } from '@/components/sidebar-toggle';
import { ThemeToggle } from '@/components/theme-toggle';
import { TerminalStatusNote } from '@/components/terminal-status-note';
import { WebNoticeNote } from '@/components/web-notice-note';
import {
  ScrollToBottomButton,
  useNewCountWhileAway,
} from '@/components/scroll-to-bottom-button';
import { useScrollToBottom } from '@/components/use-scroll-to-bottom';
import { Button } from '@/components/ui/button';
import { fetchCollabThreads } from '@/lib/api/collab';
import { useRateLimitRecovery } from '@/lib/api/rate-limit';
import type { ThreadApproval } from '@/lib/api/thread-approvals';
import { WAITING_LABEL, collabActivityLabel } from '@/lib/chat/activity';
import type { RoomMembershipNotice, RoomMessage } from '@/lib/chat/room-state';
import {
  THINKING_ACTIVITY,
  isApprovalNotice,
  isAskPending,
  isForbidden,
  isMembershipNotice,
  isNotice,
} from '@/lib/chat/room-state';
import { useLingeringActivity } from '@/lib/chat/use-lingering-activity';
import { typingLabel } from '@/lib/chat/typing';
import {
  type OriginApproval,
  latestApprovalByOrigin,
} from '@/lib/collab/approval-status';
import { useCallableAgents } from '@/lib/collab/agent-roles';
import { type AgentKey, agentInfo } from '@/lib/collab/agents';
import { preparingText, waitingText } from '@/lib/collab/answer-progress';
import { handoffRefOf } from '@/lib/collab/handoff';
import { meetingsShown } from '@/lib/collab/meetings-shown';
import { agentStyle } from './agent-style';
import { useMarkRead } from '@/lib/collab/use-mark-read';
import { useThreadApprovals } from '@/lib/collab/use-thread-approvals';
import { cn } from '@/lib/utils';
import {
  type RoomConnection,
  useCollabRoom,
} from '@/lib/collab/use-collab-room';
import type { HandoffRef } from '@/lib/transport/frames';
import {
  ApprovalCard,
  OriginStatusButton,
  jumpToEntry,
  entryAnchorId,
} from './approval-card';
import { ApprovalDialog } from './approval-dialog';
import { ApprovalRequestDialog } from './approval-request-dialog';
import { CollabInput, type CollabInputHandle } from './collab-input';
import { HandoffButtons, HandoffChip } from './handoff';
import { MeetingButton, MeetingDialog } from './meeting-dialog';
import { MeetingRecordsButton } from './meeting-records';
import {
  DateDivider,
  MessageTime,
  dateLabelBefore,
  showsTime,
} from './message-time';
import { ParticipantActionDialog } from './participant-action-dialog';
import { PresenceAvatars } from './presence-avatars';
import { RoomMemoriesButton } from './room-memories';
import { MemoryChoices } from './memory-choice';
import { SavedMemories } from './saved-memories';
import { SkillDraftNote } from './skill-draft-note';
import { extendSpeakerOrder, speakerColor } from './speaker-color';
import { SpeakerColumn, SpeakerDrawer } from './speaker-panel';
import { useMeetings } from './use-meetings';
import { useParticipantManager } from './use-participant-manager';
import {
  type ReplyQuote,
  ReplyQuoteLine,
  resolveReplyQuote,
} from './reply-quote';
import { UnsentMessages } from './unsent-messages';
import { useJumpToMessage } from './use-jump-to-message';
import {
  ThreadDocumentsButton,
  ThreadDocumentsPanel,
  ThreadDocumentsProvider,
} from '@/components/thread-documents';

const CONNECTION_LABEL: Record<RoomConnection, string> = {
  connecting: '연결 중…',
  open: '연결됨',
  reconnecting: '다시 연결하는 중…',
  stalled: '연결하지 못했습니다',
};

/** 참가자가 되거나 빠진 입퇴장 줄. 말풍선도 작성자 머리글도 없이 흐름 가운데에 옅게 남긴다 —
 * 사람이 한 말이 아니기 때문이다. */
function MembershipRow({ notice }: { notice: RoomMembershipNotice }) {
  return (
    <p
      id={entryAnchorId(notice.id)}
      title={notice.participant.subject}
      className="px-3 py-1 text-center text-xs text-muted-foreground"
    >
      {notice.participant.displayName}님이{' '}
      {notice.event === 'join' ? '입장했습니다' : '퇴장했습니다'}
      <MessageTime iso={notice.createdAt ?? null} />
    </p>
  );
}

/** 답한 에이전트의 이름 배지. `@AI`면 "AI", `@SOL`·`@FIN`·`@LAW`면 그 이름과 색이다(이슈 #357). */
function AgentBadge({ agent }: { agent: RoomMessage['agent'] }) {
  const info = agentInfo(agent);
  const role = useCallableAgents().find(({ key }) => key === info.key)?.role;
  return (
    <span
      className={`inline-flex w-fit items-center rounded px-1.5 py-0.5 text-xs font-semibold ${agentStyle(info.key).badge}`}
      title={role}
    >
      {info.label}
    </span>
  );
}

/** 아직 글자가 나오지 않은 답변의 자리(이슈 #397·#551). 답변 말풍선과 같은 모양에 상태만 적는다. */
function PendingAnswerRow({
  agent,
  children,
}: { agent: RoomMessage['agent']; children: React.ReactNode }) {
  return (
    <div
      className={`flex flex-col gap-1 rounded-lg border-l-4 bg-muted/60 px-3 py-2 ${agentStyle(agentInfo(agent).key).bar}`}
    >
      <AgentBadge agent={agent} />
      {children}
    </div>
  );
}

/** 사람 메시지는 보낸 사람 이름을, AI 답변은 "AI" 또는 역할별 에이전트 이름을 머리에 달고
 * 배경으로 구분한다(이슈 #357). */
function MessageRow({
  threadId,
  message,
  approval,
  onRequestApproval,
  onAsk,
  asked = false,
  onJumpToAnswer,
  quote,
  onJumpToOriginal,
  seekingOriginal = false,
  seekingMessageId = null,
  onHandoff,
  handoffDisabled = false,
  onMeeting,
  meetingSaved = false,
  activity = null,
  mine = false,
  speakerOrder,
  timeVisible = true,
}: {
  threadId: string;
  message: RoomMessage;
  /** 이 메시지에 대한 지금의 승인 상태. 승인 흐름에 없으면 null이다(이슈 #416). */
  approval: OriginApproval | null;
  onRequestApproval: (messageId: string) => void;
  /** "AI에게 묻기"를 눌렀을 때. 생략하면 버튼을 보이지 않는다(이슈 #486). */
  onAsk?: (messageId: string) => void;
  /** 이 메시지에 AI가 답했는지(이슈 #486). true면 메시지 아래에 "AI 질의됨" 칩을 보인다. */
  asked?: boolean;
  /** "AI 질의됨" 칩을 눌러 그 답변으로 이동한다(이슈 #488). 생략하면 칩은 눌러지지 않는다. */
  onJumpToAnswer?: () => void;
  /** AI 답변이 응한 원 메시지의 한 줄 인용(이슈 #488). undefined면 보이지 않고, null이면 원문을 불러오지 않은 것이다. */
  quote?: ReplyQuote | undefined;
  /** 인용을 눌렀을 때 원 메시지로 이동한다(이슈 #488). */
  onJumpToOriginal?: (messageId: string) => void;
  /** 이 답변의 원 메시지를 찾는 중인지. */
  seekingOriginal?: boolean;
  /** 이전 대화를 이어 불러오며 찾고 있는 메시지 — 이 답변의 방 대화 출처(이슈 #531)나 이 메시지의 연결 칩(이슈 #547)을 눌렀으면
   * 그 항목에 표시한다. */
  seekingMessageId?: string | null;
  /** 이 답변을 다른 전문가에게 넘긴다(이슈 #547). 생략하면 버튼을 보이지 않는다. */
  onHandoff?: (answer: HandoffRef, target: AgentKey) => void;
  /** 연결이 끊겨 넘겨주기 버튼을 잠글지. */
  handoffDisabled?: boolean;
  /** 이 회의록 답변의 회의 기록을 연다(이슈 #620). 생략하면 버튼을 보이지 않는다. */
  onMeeting?: () => void;
  /** 이 답변의 회의 기록이 이미 남아 있는지. */
  meetingSaved?: boolean;
  /** 이 답변의 턴이 지금 실행 중인 도구의 문구(이슈 #397). */
  activity?: string | null;
  /** 내가 쓴 메시지인지. 이름 옆에 "(나)"를 단다. 배경은 사람마다 다른 색이다(speaker-color.ts). */
  mine?: boolean;
  /** 참여자 명단에서의 순서(subject → 위치). 사람마다 서로 다른 색을 나눠 주는 데 쓴다. */
  speakerOrder: ReadonlyMap<string, number>;
  /** 보낸 시각을 보일지. 같은 사람이 같은 분에 이어 말한 앞쪽 메시지는 숨긴다(이슈 #417). */
  timeVisible?: boolean;
}) {
  const isAi = message.from === null;
  const speaker = message.from
    ? speakerColor(message.from.subject, speakerOrder)
    : null;
  // 쓰는 중인 답변은 서버가 승인 대상에서 제외하고, 본문 없는 메시지는 보여 줄 내용이 없어 요청하지 않는다.
  // 대기 중이거나 이미 승인된 글에는 요청을 또 보내지 않고, 반려된 글만 다시 요청할 수 있다.
  const canRequestApproval =
    !message.streaming &&
    message.content !== '' &&
    (approval === null || approval.status === 'rejected');
  // 내가 AI 멘션 없이 올렸고 아직 묻지 않은 메시지(서버가 askable로 알린다). 누르면 서버가 한 번 더 확인한다(이슈 #486).
  const canAsk = onAsk !== undefined && message.askable === true && !isAi;
  const answer = onHandoff === undefined ? null : handoffRefOf(message);
  return (
    <div
      id={entryAnchorId(message.id)}
      className={`group flex gap-3 transition-shadow ${
        isAi
          ? `rounded-lg border-l-4 bg-muted/60 px-3 py-2 ${agentStyle(agentInfo(message.agent).key).bar}`
          : `rounded-lg px-3 py-2 ${speaker?.bubble}`
      }`}
    >
      {!isAi && (
        <span
          aria-hidden="true"
          className={`flex size-8 shrink-0 items-center justify-center rounded-full text-sm font-semibold ${speaker?.avatar} ${speaker?.name}`}
        >
          {(message.from?.displayName ?? '?').slice(0, 1)}
        </span>
      )}
      <div className="flex min-w-0 flex-1 flex-col gap-1">
        <span
          className={`text-sm font-semibold ${isAi ? 'text-muted-foreground' : speaker?.name}`}
          title={message.from?.subject}
        >
          {isAi ? (
            <AgentBadge agent={message.agent} />
          ) : (
            message.from?.displayName
          )}
          {mine && (
            <span className="ml-1.5 text-xs font-normal text-muted-foreground">
              (나)
            </span>
          )}
          {timeVisible && <MessageTime iso={message.createdAt} />}
        </span>
        {isAi ? (
          <>
            {quote !== undefined && (
              <ReplyQuoteLine
                quote={quote}
                seeking={seekingOriginal}
                onJump={
                  message.askedMsgId && onJumpToOriginal
                    ? () => onJumpToOriginal(message.askedMsgId as string)
                    : undefined
                }
              />
            )}
            {message.content !== '' && (
              <CollapsibleAnswer streaming={message.streaming}>
                <Markdown>{message.content}</Markdown>
              </CollapsibleAnswer>
            )}
            <AnswerGradeNote
              citations={message.citations}
              stoppedSecret={message.stoppedSecret}
            />
            {(message.citations.length > 0 ||
              message.restrictedResultsOmitted ||
              message.groundingNotice !== null) && (
              <CitationsPanel
                threadId={threadId}
                state={{
                  status: 'success',
                  citations: message.citations,
                  restrictedResultsOmitted: message.restrictedResultsOmitted,
                  groundingNotice: message.groundingNotice,
                }}
                onJumpToMessage={onJumpToOriginal}
                seekingMessageId={seekingMessageId}
              />
            )}
            {activity && <ActivityLine label={activity} className="" />}
            <TerminalStatusNote status={message.terminalStatus} />
            {message.memories !== undefined && message.memories.length > 0 && (
              <SavedMemories threadId={threadId} memories={message.memories} />
            )}
            {message.memoryChoices !== undefined &&
              message.memoryChoices.length > 0 && (
                <MemoryChoices
                  threadId={threadId}
                  messageId={message.id}
                  choices={message.memoryChoices}
                />
              )}
            {message.nothingSaved &&
              !message.memories?.length &&
              !message.memoryChoices?.length && (
                <p className="mt-1 text-xs text-muted-foreground">
                  이 답변에서 저장한 기억은 없어요.
                </p>
              )}
            {message.skillDraft && (
              <SkillDraftNote draft={message.skillDraft} />
            )}
            {message.nothingDrafted && !message.skillDraft && (
              <p className="mt-1 text-xs text-muted-foreground">
                이 답변에서 만든 스킬 초안은 없어요.
              </p>
            )}
            <WebNoticeNote notice={message.webNotice} />
            {onMeeting && (
              <MeetingButton saved={meetingSaved} onOpen={onMeeting} />
            )}
          </>
        ) : (
          <>
            {message.handoff && onJumpToOriginal && (
              <HandoffChip
                answer={message.handoff}
                seeking={seekingMessageId === message.handoff.msgId}
                onJump={onJumpToOriginal}
              />
            )}
            <MessageAttachments attachments={message.attachments} />
            {message.content !== '' && (
              <p className="whitespace-pre-wrap text-sm">{message.content}</p>
            )}
          </>
        )}
        {approval !== null && (
          <OriginStatusButton
            status={approval.status}
            approverName={approval.notice.target.displayName}
            noticeId={approval.notice.id}
          />
        )}
        {answer !== null && onHandoff !== undefined && (
          <HandoffButtons
            answer={answer}
            disabled={handoffDisabled}
            onHandoff={onHandoff}
          />
        )}
        {asked && (
          <button
            type="button"
            className="w-fit rounded-full bg-violet-100 px-2 py-0.5 text-xs font-medium text-violet-900 transition-colors enabled:hover:bg-violet-200 dark:bg-violet-500/20 dark:text-violet-200 dark:enabled:hover:bg-violet-500/30"
            title="AI 답변으로 이동"
            disabled={onJumpToAnswer === undefined}
            onClick={onJumpToAnswer}
          >
            AI 질의됨
          </button>
        )}
        {canAsk && (
          <Button
            variant="ghost"
            className="h-auto w-fit self-start px-1 py-0 text-xs text-muted-foreground opacity-0 transition-opacity focus-visible:opacity-100 group-hover:opacity-100"
            onClick={() => onAsk?.(message.id)}
          >
            AI에게 묻기
          </Button>
        )}
        {canRequestApproval && (
          <Button
            variant="ghost"
            className="h-auto w-fit self-start px-1 py-0 text-xs text-muted-foreground opacity-0 transition-opacity focus-visible:opacity-100 group-hover:opacity-100"
            onClick={() => onRequestApproval(message.id)}
          >
            {approval === null ? '승인 요청' : '다시 요청'}
          </Button>
        )}
      </div>
    </div>
  );
}

/** 방을 그릴 수 없을 때 화면 전체를 대신한다. */
function RoomBlocked({ title, detail }: { title: string; detail: string }) {
  return (
    <div className="flex h-dvh flex-col items-center justify-center gap-2 p-8 text-center">
      <h1 className="text-lg font-semibold">{title}</h1>
      <p className="max-w-md text-sm text-muted-foreground">{detail}</p>
      <a className="mt-2 text-sm underline" href="/collab">
        협업 채널 목록으로
      </a>
    </div>
  );
}

/**
 * 방 제목과, 메시지를 받는 방인지(이슈 #547). 목록을 다시 불러 얻는다 — 단건 조회 경로가 아직 없어서다(#14·#16).
 *
 * writable은 받지 않는다고 확인됐을 때만 false다. 목록을 못 읽었거나 상태를 싣지 않는 옛 서버면 true로 둔다 — 서버가 다시 막고,
 * 보낸 글은 되돌아온다.
 */
function useThreadSummary(
  threadId: string,
  connection: RoomConnection,
  errorCode: string | undefined,
): { title: string; writable: boolean } {
  const [title, setTitle] = useState('협업 채널');
  const [active, setActive] = useState(true);
  // 잠겼다는 거절은 따로 기억한다 — 배너를 닫아도 잠긴 방이고, 목록은 잠기기 직전 것을 잠깐 다시 줄 수 있다(lib/api/collab.ts).
  // 잠금을 푸는 길은 서버에 없어, 방에 다시 들어오기 전에는 되돌리지 않는다.
  const [refused, setRefused] = useState(false);
  useEffect(() => {
    if (errorCode === 'THREAD_LOCKED') setRefused(true);
  }, [errorCode]);
  // 한도(429)로 못 읽었으면 풀린 뒤 다시 읽는다(이슈 #442).
  const rateLimitRecovery = useRateLimitRecovery();
  // 방이 잠겨도 알림이 오지 않으므로, 끊겼다 다시 연결되면 한 번 더 읽는다(이슈 #547).
  const reconnecting = connection === 'reconnecting';

  // biome-ignore lint/correctness/useExhaustiveDependencies: 한도가 풀릴 때(눈금)도 다시 읽는다
  useEffect(() => {
    if (reconnecting) return;
    let alive = true;
    fetchCollabThreads()
      .then((threads) => {
        if (!alive) return;
        const found = threads.find((thread) => thread.id === threadId);
        if (found) setTitle(found.title);
        // 보관된 방은 목록에 없다.
        setActive(
          found !== undefined && (found.status ?? 'ACTIVE') === 'ACTIVE',
        );
      })
      // 제목과 상태는 부가 정보다 — 못 얻었다고 방을 못 열 이유는 없다.
      .catch(() => undefined);
    return () => {
      alive = false;
    };
  }, [threadId, rateLimitRecovery, reconnecting]);

  return { title, writable: active && !refused };
}

export function CollabRoom({ threadId }: { threadId: string }) {
  const {
    state,
    connection,
    caughtUp,
    historyFailed,
    historyPending,
    send,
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
  } = useCollabRoom(threadId);
  const meetings = useMeetings();
  useMarkRead(threadId, state.messages);
  // 서버가 알려 준 "AI 답변이 응한 메시지 → 그 답변" — 새로고침·다른 참여자 화면에서도 표식이 남는 근거이고, 칩을 누르면 그 답변으로 간다(이슈 #488).
  const askedMessageIds = useMemo(() => {
    const ids = new Map<string, string>();
    for (const entry of state.messages) {
      if (!isNotice(entry) && entry.askedMsgId) {
        ids.set(entry.askedMsgId, entry.id);
      }
    }
    return ids;
  }, [state.messages]);
  const messageById = useMemo(() => {
    const byId = new Map<string, RoomMessage>();
    for (const entry of state.messages) {
      if (!isNotice(entry)) byId.set(entry.id, entry);
    }
    return byId;
  }, [state.messages]);
  // 답변 위 인용을 누르면 원 메시지로 이동한다 — 아직 불러오지 않은 과거면 이전 대화를 이어 불러오며 찾는다(이슈 #488).
  const hasMessage = useCallback(
    (messageId: string) => messageById.has(messageId),
    [messageById],
  );
  const notifyOriginalNotFound = useCallback(
    (more: boolean) =>
      toast.error(
        more
          ? '더 오래된 메시지예요. 다시 누르면 이어서 찾아요'
          : '원 메시지를 찾지 못했어요',
      ),
    [],
  );
  const { seekingId, jump: jumpToOriginal } = useJumpToMessage({
    has: hasMessage,
    hasMore: state.hasMoreHistory,
    loading: loadingOlder,
    oldestSeq: state.oldestSeq,
    loadOlder,
    onNotFound: notifyOriginalNotFound,
  });
  const [requestingMessageId, setRequestingMessageId] = useState<string | null>(
    null,
  );
  // rejecting은 승인 카드의 "반려"로 열었을 때 반려 사유 입력부터 보이게 한다.
  const [reviewing, setReviewing] = useState<{
    approval: ThreadApproval;
    rejecting: boolean;
  } | null>(null);
  const router = useRouter();
  const leavingRef = useRef(false);
  const {
    decidable,
    nameOf,
    self,
    reload,
    participants: roster,
    rosterStatus,
    rosterError,
    reloadRoster,
  } = useThreadApprovals(threadId, {
    onRosterGone: () => {
      // 더 이상 이 방의 참가자가 아니다 — 남이 나를 제거했다. 내가 방금 나간 것이면 이미 방 목록으로 가는 중이라 알리지 않는다.
      if (leavingRef.current) return;
      toast.error('더 이상 이 방의 참가자가 아니에요.');
      router.push('/collab');
    },
    revision: approvalsRevision,
    open: connection === 'open',
    participantsRevision,
    onOpenRequest: (approval) => setReviewing({ approval, rejecting: false }),
  });
  const manager = useParticipantManager(threadId, roster, () => {
    leavingRef.current = true;
  });
  // 사람마다의 색 순번. 한 번 정한 순번은 이 화면에 있는 동안 바꾸지 않는다 — 서버 명단은 들어온 순서가 아니라(초대 대기·역할·subject 순)
  // 명단 순서를 그대로 쓰면 누가 들어오거나 위임할 때 이미 말한 사람의 색이 바뀐다. 새 사람은 다음 순번을 받는다.
  const speakerOrderRef = useRef<ReadonlyMap<string, number>>(new Map());
  const speakerOrder = useMemo(() => {
    speakerOrderRef.current = extendSpeakerOrder(
      speakerOrderRef.current,
      roster.map((person) => person.subject),
    );
    return speakerOrderRef.current;
  }, [roster]);
  const inputRef = useRef<CollabInputHandle>(null);
  const [containerRef, endRef, scroll] = useScrollToBottom<HTMLDivElement>();
  const away = scroll?.away ?? false;
  const newCount = useNewCountWhileAway(
    away,
    useMemo(() => state.messages.map((entry) => entry.id), [state.messages]),
  );
  // 도구가 연달아 돌 때 그 사이 빈틈에 표시가 깜박이지 않게 지울 때만 잠깐 남긴다(이슈 #397).
  const activity = useLingeringActivity(state.activity);
  // 답변 말풍선이 아직 없으면 그 자리를 따로 그린다. 말풍선이 있으면 도구 문구만 그 아래에 붙인다.
  const preparing =
    activity !== null &&
    !state.messages.some((entry) => entry.id === activity.msgId)
      ? activity
      : null;
  const { title, writable } = useThreadSummary(
    threadId,
    connection,
    state.error?.code,
  );
  // 방 문서 패널의 첨부에 보낸 사람 이름을 붙인다. 첨부는 메시지에 실려 오므로 작성자에서 찾는다.
  const senderNames = useMemo(() => {
    const names = new Map<string, string>();
    for (const entry of state.messages) {
      if (!isNotice(entry) && entry.from) {
        names.set(entry.from.subject, entry.from.displayName);
      }
    }
    return names;
  }, [state.messages]);

  const reviewingContent = useMemo(() => {
    if (reviewing === null) return null;
    const found = state.messages.find(
      (entry) => !isNotice(entry) && entry.id === reviewing.approval.messageId,
    );
    return found && !isNotice(found) ? found.content : null;
  }, [reviewing, state.messages]);

  // 원글마다 지금의 승인 상태와, 승인 카드가 앞부분을 보여 줄 원글을 미리 찾아 둔다(이슈 #416).
  const approvalByOrigin = useMemo(
    () => latestApprovalByOrigin(state.messages),
    [state.messages],
  );
  // 요청 모달을 열어 둔 원글의 지금 승인 상태. 열린 사이 다른 사람이 요청했으면 모달이 그 사실을 알린다.
  const requestingPending =
    requestingMessageId === null
      ? null
      : (approvalByOrigin.get(requestingMessageId) ?? null);
  const originById = useMemo(() => {
    const origins = new Map<
      string,
      { id: string; label: string; content: string }
    >();
    for (const entry of state.messages) {
      if (isNotice(entry) || entry.content === '') continue;
      origins.set(entry.id, {
        id: entry.id,
        label:
          entry.from === null
            ? agentInfo(entry.agent).label
            : entry.from.displayName,
        content: entry.content,
      });
    }
    return origins;
  }, [state.messages]);

  if (isForbidden(state.error)) {
    return (
      <RoomBlocked
        title="이 방에 들어갈 수 없습니다"
        detail={state.error?.message ?? '접근 권한이 없습니다.'}
      />
    );
  }

  // 회의 기록 창이 열려 있으면 화면을 바꾸지 않는다. 쓰던 글이 창과 함께 사라진다(이슈 #620).
  if (connection === 'stalled' && meetings.target === null) {
    return (
      <RoomBlocked
        title="방에 연결하지 못했습니다"
        detail="접근 권한이 없거나 서버에 닿지 못하고 있습니다. 브라우저는 이 둘을 구분할 수 없어 계속 다시 시도하는 중입니다."
      />
    );
  }

  /** 회의록 답변의 버튼이 할 일. 잠긴 방에서는 새로 만들 수 없어 남긴 기록만 연다. */
  function meetingAction(message: RoomMessage): (() => void) | undefined {
    if (!meetingsShown() || !message.minutes) return undefined;
    const ref = meetings.refOf(message);
    if (ref?.status === 'SAVED') return () => meetings.showRecords(ref.id);
    return writable ? () => meetings.open({ answerId: message.id }) : undefined;
  }

  return (
    <ThreadDocumentsProvider
      threadId={threadId}
      attachmentCount={state.messages.reduce(
        (count, entry) =>
          isNotice(entry) ? count : count + entry.attachments.length,
        0,
      )}
      senderNames={senderNames}
    >
      <div className="flex h-dvh flex-col">
        {/* 패딩·정렬을 chat-header.tsx와 같은 값으로 둔다 — 1:1 채팅과 오갈 때 사이드바 토글이
          같은 자리에 있어야 한다. */}
        <header className="flex sticky top-0 items-center gap-2 border-b bg-background px-2 py-1.5 h-[49px]">
          <SidebarToggle />
          <ThemeToggle />
          <h1 className="min-w-0 truncate text-sm font-semibold" title={title}>
            {title}
          </h1>
          <div className="ml-auto flex items-center gap-2">
            {decidable.length > 0 && (
              <Button
                variant="outline"
                className="h-7 px-2 text-xs"
                onClick={() =>
                  setReviewing({ approval: decidable[0], rejecting: false })
                }
              >
                승인 대기 {decidable.length}건
              </Button>
            )}
            {/* 넓은 화면에서는 대화 상대 목록 열이 접속자를 보이므로 헤더 표시는 감춘다. */}
            <div className="min-[1440px]:hidden">
              <PresenceAvatars participants={state.participants} />
            </div>
            {/* 좁은 화면에서는 헤더가 넘치지 않게, 잘 연결됐을 때의 글을 감춘다(이슈 #620). */}
            <span
              className={cn(
                'whitespace-nowrap pr-2 text-xs text-muted-foreground',
                connection === 'open' && 'hidden sm:inline',
              )}
            >
              {CONNECTION_LABEL[connection]}
            </span>
          </div>
          <SpeakerDrawer
            roster={roster}
            rosterStatus={rosterStatus}
            rosterError={rosterError}
            onReloadRoster={reloadRoster}
            manager={manager}
            presence={state.participants}
            onCall={(mention) => inputRef.current?.insertMention(mention)}
            canCall={connection === 'open'}
            onAfterClose={() => inputRef.current?.focus()}
          />
          <RoomMemoriesButton threadId={threadId} />
          {meetingsShown() && (
            <MeetingRecordsButton
              threadId={threadId}
              writable={writable}
              meetings={meetings}
            />
          )}
          <ThreadDocumentsButton className="md:hidden" />
        </header>

        <div className="flex min-h-0 flex-1">
          <SpeakerColumn
            roster={roster}
            rosterStatus={rosterStatus}
            rosterError={rosterError}
            onReloadRoster={reloadRoster}
            manager={manager}
            presence={state.participants}
            onCall={(mention) => inputRef.current?.insertMention(mention)}
            canCall={connection === 'open'}
          />
          {/* min-w-0이 없으면 줄을 바꾸지 않는 인용(reply-quote.tsx)의 글 길이만큼 칸이 넓어져 화면이 옆으로 넘친다. */}
          <main className="flex min-h-0 min-w-0 flex-1 flex-col">
            {/* 접근 거부가 아닌 오류는 방을 닫을 이유가 아니라 위에 얹어 알린다. */}
            {state.error && !isForbidden(state.error) && (
              <div
                role="alert"
                className="flex items-center gap-3 border-b bg-muted px-4 py-2 text-xs"
              >
                <span className="flex-1">{state.error.message}</span>
                <button
                  type="button"
                  className="shrink-0 underline underline-offset-2"
                  onClick={dismissError}
                >
                  닫기
                </button>
              </div>
            )}

            {/* 같은 code는 한 건뿐이라(room-state.ts) key가 겹치지 않는다. */}
            {state.notices.map((notice) => (
              <NoticeBanner
                key={notice.code}
                notice={notice}
                onDismiss={() => dismissNotice(notice.code)}
              />
            ))}

            <div
              ref={containerRef}
              onMouseEnter={(e) => {
                e.currentTarget.dataset.hover = 'true';
              }}
              onMouseLeave={(e) => {
                e.currentTarget.dataset.hover = 'false';
              }}
              className="flex min-h-0 flex-1 flex-col gap-2 overflow-y-scroll scrollbar-hover px-4 pt-4 [overflow-anchor:none]"
            >
              {/* 문구가 처음부터 든 채로 생긴 줄은 읽히지 않을 수 있어, 늘 있는 자리의 글을 바꿔 알린다(이슈 #551).
               * 둘로 나눈 것은, 한 자리에 두면 앞 답변의 도구가 바뀔 때마다 그대로인 대기 문구까지 다시 읽히기 때문이다. */}
              <div role="status" className="sr-only">
                {preparingText(preparing)}
              </div>
              <div role="status" className="sr-only">
                {waitingText(state.waiting)}
              </div>
              <div role="status" className="sr-only">
                {seekingId === null ? '' : '메시지를 찾는 중…'}
              </div>
              <OlderHistoryBar
                containerRef={containerRef}
                firstEntryId={state.messages[0]?.id ?? null}
                hasMore={state.hasMoreHistory}
                loading={loadingOlder}
                failed={olderFailed}
                onLoad={loadOlder}
              />
              {state.messages.length === 0 &&
                !historyFailed &&
                !historyPending && (
                  <p className="text-sm text-muted-foreground">
                    아직 메시지가 없습니다.
                  </p>
                )}
              {state.messages.length === 0 && historyFailed && (
                <p className="text-sm text-muted-foreground">
                  대화를 불러오지 못했어요. 비어 있는 방이 아닙니다. 요청이
                  많아서 막힌 것이라면 잠시 뒤 자동으로 다시 불러옵니다.
                </p>
              )}
              {state.messages.map((entry, index) => (
                <Fragment key={entry.id}>
                  {/* 날짜가 바뀌는 지점에만 구분선이 들어간다(이슈 #417). */}
                  {(() => {
                    const label = dateLabelBefore(state.messages, index);
                    return label === null ? null : (
                      <DateDivider label={label} />
                    );
                  })()}
                  {isMembershipNotice(entry) ? (
                    <MembershipRow notice={entry} />
                  ) : isApprovalNotice(entry) ? (
                    <ApprovalCard
                      notice={entry}
                      origin={
                        entry.originMsgId === null
                          ? null
                          : (originById.get(entry.originMsgId) ?? null)
                      }
                      decidable={
                        entry.event === 'requested'
                          ? (decidable.find(
                              (approval) => approval.id === entry.approvalId,
                            ) ?? null)
                          : null
                      }
                      onReview={(approval, rejecting) =>
                        setReviewing({ approval, rejecting })
                      }
                    />
                  ) : (
                    <MessageRow
                      threadId={threadId}
                      timeVisible={showsTime(state.messages, index)}
                      message={entry}
                      mine={self !== null && entry.from?.subject === self}
                      speakerOrder={speakerOrder}
                      approval={approvalByOrigin.get(entry.id) ?? null}
                      onRequestApproval={setRequestingMessageId}
                      asked={askedMessageIds.has(entry.id)}
                      onJumpToAnswer={
                        askedMessageIds.has(entry.id)
                          ? () =>
                              jumpToEntry(
                                askedMessageIds.get(entry.id) as string,
                              )
                          : undefined
                      }
                      onJumpToOriginal={jumpToOriginal}
                      seekingOriginal={
                        seekingId !== null && entry.askedMsgId === seekingId
                      }
                      seekingMessageId={seekingId}
                      onHandoff={
                        writable
                          ? (answer, target) =>
                              inputRef.current?.startHandoff(answer, target)
                          : undefined
                      }
                      handoffDisabled={connection !== 'open'}
                      onMeeting={meetingAction(entry)}
                      meetingSaved={meetings.refOf(entry)?.status === 'SAVED'}
                      quote={resolveReplyQuote(entry, messageById)}
                      onAsk={
                        connection === 'open' &&
                        !isAskPending(state, entry.id, caughtUp) &&
                        !askedMessageIds.has(entry.id)
                          ? ask
                          : undefined
                      }
                      activity={
                        // 말풍선이 생겼으면 더 기다리는 중이 아니다 — 잠깐 남겨 둔 "준비 중"을 그 아래에 붙이지 않는다(이슈 #551).
                        activity?.msgId === entry.id &&
                        activity.kind !== THINKING_ACTIVITY
                          ? collabActivityLabel(activity.kind, activity.target)
                          : null
                      }
                    />
                  )}
                </Fragment>
              ))}
              {/* 답변 말풍선이 생기기 전의 자리(이슈 #397·#551) — 준비 중이거나 도구를 쓰는 답변 하나와, 앞 답변이 끝나기를
               * 기다리는 요청들. 서버가 알린 것만 그린다. 자리는 목록 끝이라, 기다리는 사이 오간 말이 있으면 답변은 그 위에 생긴다. */}
              {preparing && (
                <PendingAnswerRow agent={preparing.agent}>
                  <ActivityLine
                    className=""
                    announce={false}
                    label={collabActivityLabel(
                      preparing.kind,
                      preparing.target,
                    )}
                  />
                </PendingAnswerRow>
              )}
              {state.waiting.map((entry) => (
                <PendingAnswerRow key={entry.turnId} agent={entry.agent}>
                  <p className="text-sm text-muted-foreground">
                    {WAITING_LABEL}
                  </p>
                </PendingAnswerRow>
              ))}
              <ScrollToBottomButton
                visible={away}
                newCount={newCount}
                onClick={() => scroll?.jump()}
              />
              <div ref={endRef} className="min-h-6 shrink-0" />
            </div>

            <div className="border-t p-4">
              {/* 대화를 위로 올려 읽는 중에도 보이게 목록 끝이 아니라 입력창 위에 둔다(이슈 #557). */}
              <UnsentMessages
                messages={unsent.filter((message) => !message.shown)}
                canSend={connection === 'open'}
                onResend={(clientMsgId) =>
                  resendUnsent(clientMsgId) !== 'offline'
                }
                onDiscard={discardUnsent}
              />
              <CollabInput
                handleRef={inputRef}
                canSend={connection === 'open'}
                onSend={(content, attachmentIds, handoffMsgId) =>
                  send(
                    content,
                    undefined,
                    undefined,
                    attachmentIds,
                    handoffMsgId,
                  ) !== null
                }
                typingLabel={typingLabel(typing)}
                onTyping={setTyping}
                onCancel={
                  cancellableTurnId === null
                    ? undefined
                    : () => cancel(cancellableTurnId)
                }
              />
            </div>
          </main>

          <ThreadDocumentsPanel />
        </div>
      </div>

      <ApprovalRequestDialog
        threadId={threadId}
        messageId={requestingMessageId}
        preview={
          requestingMessageId === null
            ? null
            : (originById.get(requestingMessageId) ?? null)
        }
        pendingTargetSubject={
          requestingPending?.status === 'pending'
            ? requestingPending.notice.target.subject
            : null
        }
        onRequested={reload}
        onClose={() => setRequestingMessageId(null)}
      />
      <ParticipantActionDialog manager={manager} />
      {meetings.target && (
        <MeetingDialog
          key={JSON.stringify(meetings.target)}
          threadId={threadId}
          target={meetings.target}
          onChanged={meetings.changed}
          onClose={meetings.close}
        />
      )}
      <ApprovalDialog
        threadId={threadId}
        approval={reviewing?.approval ?? null}
        initialRejecting={reviewing?.rejecting ?? false}
        queue={decidable}
        onNavigate={(approval) => setReviewing({ approval, rejecting: false })}
        messageContent={reviewingContent}
        requesterName={
          reviewing ? nameOf(reviewing.approval.requesterSubject) : ''
        }
        onDecided={reload}
        onClose={() => setReviewing(null)}
      />
    </ThreadDocumentsProvider>
  );
}
