/********************************************************
 파일명 : messages.tsx
 설 명 : 메시지 목록 스크롤 영역. 대화가 없으면 Overview를, 있으면 메시지들을, 응답 대기 중이면 ThinkingMessage를 렌더링한다.
 *********************************************************/

import { dayDividerLabel } from '@/lib/chat/message-time';
import type { RenderedMessage } from '@/lib/chat/rendered-message';
import type { TerminalStatus } from '@/lib/chat/room-state';
import equal from 'fast-deep-equal';
import { Fragment, memo, useEffect, useMemo, useRef, useState } from 'react';

import type { CitationsState } from './citations-panel';
import { DateDivider } from './collab/message-time';
import { ActivityLine, PreviewMessage, ThinkingMessage } from './message';
import { OlderHistoryBar } from './older-history-bar';
import { Overview } from './overview';
import {
  ScrollToBottomButton,
  useNewCountWhileAway,
} from './scroll-to-bottom-button';
import { useScrollToBottom } from './use-scroll-to-bottom';

interface MessagesProps {
  chatId: string;
  isLoading: boolean;
  messages: Array<RenderedMessage>;
  citationsByMessageId: Record<string, CitationsState>;
  /** 평범하게 끝나지 않은(중단·거부·실패) 답변의 message.id만 들어 있다(이슈 #162 §3.2·#413). */
  terminalStatusByMessageId: Record<string, TerminalStatus>;
  failedMessageIds: string[];
  onResendFailedMessage: (messageId: string) => void;
  /** 전송 실패한 메시지를 보내지 않고 지운다. */
  onDiscardFailedMessage: (messageId: string) => void;
  onAppendTurn: (content: string) => void;
  /** "답변 다시 생성"을 누른 답변의 id. 어느 질문을 어떻게 다시 물을지는 대화 전체를 아는 쪽이 정한다(이슈 #572). */
  onRegenerate: (answerId: string) => void;
  /** AI가 지금 실행 중인 도구의 문구(이슈 #397). 없으면 null. */
  activityLabel?: string | null;
  /** 진입 이력 조회가 실패해 화면이 비어 있는 상태(이슈 #442). 환영 문구 대신 불러오지 못했다고 알린다. */
  historyFailed?: boolean;
  /** 진입 이력 조회가 아직 끝나지 않았다(이슈 #442). 그동안은 환영 문구를 보이지 않는다 — 대화가 있는 방이 빈 새 대화처럼 보이지 않게. */
  historyPending?: boolean;
  /** 위로 스크롤해 이전 대화를 이어 받는 조건(이슈 #480). 생략하면 이어 받을 것이 없는 방이다. */
  olderHistory?: {
    hasMore: boolean;
    loading: boolean;
    failed?: boolean;
    onLoad: () => void;
  };
}

/** 앞쪽에서 시각을 아는 가장 가까운 메시지와 날짜가 다르면 날짜 구분선을 그린다(이슈 #417). */
function DividerBefore({
  messages,
  index,
}: { messages: Array<RenderedMessage>; index: number }) {
  const current = messages[index]?.createdAt ?? null;
  let previous: string | null = null;
  for (let at = index - 1; at >= 0; at--) {
    const candidate = messages[at]?.createdAt ?? null;
    if (candidate !== null) {
      previous = candidate;
      break;
    }
  }
  const label = dayDividerLabel(previous, current);
  return label === null ? null : <DateDivider label={label} />;
}

/** 아직 로딩 중이고 마지막 메시지가 흐르는 답변이 아니면 ThinkingMessage로 대기 상태를 보여준다. */
function PureMessages({
  chatId,
  isLoading,
  messages,
  citationsByMessageId,
  terminalStatusByMessageId,
  failedMessageIds,
  onResendFailedMessage,
  onDiscardFailedMessage,
  onAppendTurn,
  onRegenerate,
  activityLabel = null,
  historyFailed = false,
  historyPending = false,
  olderHistory,
}: MessagesProps) {
  const [messagesContainerRef, messagesEndRef, scroll] =
    useScrollToBottom<HTMLDivElement>();
  const away = scroll?.away ?? false;
  const newCount = useNewCountWhileAway(
    away,
    useMemo(() => messages.map((message) => message.id), [messages]),
  );

  // 스크린리더가 스트리밍 중 문자 단위로 바뀌는 DOM을 그대로 읽으면 끼어들어 못 알아듣는다
  // — 응답 생성 시작·완료 두 시점에만 상태 텍스트를 갱신한다.
  const [statusMessage, setStatusMessage] = useState('');
  const prevIsLoadingRef = useRef(isLoading);

  useEffect(() => {
    if (isLoading && !prevIsLoadingRef.current) {
      setStatusMessage('답변을 생성하는 중입니다');
    } else if (!isLoading && prevIsLoadingRef.current) {
      setStatusMessage('답변이 도착했습니다');
    }
    prevIsLoadingRef.current = isLoading;
  }, [isLoading]);

  const last = messages.at(-1);
  // 다시 물은 질문(이슈 #572)은 새 답변이 오기 전까지 마지막 줄이 이미 끝난 답변이다 — 앞의 실패한 답변이나, 그 뒤에 물은 질문의 답변.
  const awaitingAnswer = isLoading && last !== undefined && !last.streaming;

  return (
    <div
      ref={messagesContainerRef}
      onMouseEnter={(e) => {
        e.currentTarget.dataset.hover = 'true';
      }}
      onMouseLeave={(e) => {
        e.currentTarget.dataset.hover = 'false';
      }}
      className="flex flex-col min-w-0 gap-2 flex-1 overflow-y-scroll scrollbar-hover pt-4 [overflow-anchor:none]"
    >
      <div
        role="status"
        aria-live="polite"
        aria-atomic="true"
        className="sr-only"
      >
        {statusMessage}
      </div>

      {olderHistory && (
        <OlderHistoryBar
          containerRef={messagesContainerRef}
          firstEntryId={messages[0]?.id ?? null}
          hasMore={olderHistory.hasMore}
          loading={olderHistory.loading}
          failed={olderHistory.failed}
          onLoad={olderHistory.onLoad}
        />
      )}

      {messages.length === 0 && !historyFailed && !historyPending && (
        <Overview />
      )}
      {messages.length === 0 && historyFailed && (
        <p className="mx-auto max-w-3xl px-4 text-sm text-muted-foreground">
          대화를 불러오지 못했어요. 비어 있는 대화가 아닙니다. 요청이 많아서
          막힌 것이라면 잠시 뒤 자동으로 다시 불러옵니다.
        </p>
      )}

      {messages.map((message, index) => (
        <Fragment key={message.id}>
          <DividerBefore messages={messages} index={index} />
          <PreviewMessage
            chatId={chatId}
            message={message}
            // 끝난 답변은 아래에서 새 답변을 기다려도 흐르는 중으로 그리지 않는다 — 접어 둔 답변이 펼쳐지고 버튼이 사라진다.
            isLoading={
              isLoading &&
              message === last &&
              (message.role === 'user' || message.streaming === true)
            }
            isLastMessage={message === last && !awaitingAnswer}
            citations={citationsByMessageId[message.id]}
            terminalStatus={terminalStatusByMessageId[message.id]}
            failed={failedMessageIds.includes(message.id)}
            onResend={() => onResendFailedMessage(message.id)}
            onDiscard={() => onDiscardFailedMessage(message.id)}
            onAppendTurn={onAppendTurn}
            onRegenerate={() => onRegenerate(message.id)}
          />
        </Fragment>
      ))}

      {/* 답변이 아직 없으면 "생각 중" 자리에, 흐르는 답변이 있으면 그 아래에 도구 실행 중 문구를 보인다(이슈 #397). */}
      {awaitingAnswer && <ThinkingMessage label={activityLabel} />}
      {activityLabel && last?.streaming && (
        <ActivityLine label={activityLabel} className="px-7" />
      )}

      <ScrollToBottomButton
        visible={away}
        newCount={newCount}
        onClick={() => scroll?.jump()}
      />

      <div
        ref={messagesEndRef}
        className="shrink-0 min-w-[24px] min-h-[24px]"
      />
    </div>
  );
}

export const Messages = memo(PureMessages, (prevProps, nextProps) => {
  if (prevProps.isLoading !== nextProps.isLoading) return false;
  if (prevProps.activityLabel !== nextProps.activityLabel) return false;
  if (prevProps.historyFailed !== nextProps.historyFailed) return false;
  if (prevProps.historyPending !== nextProps.historyPending) return false;
  if (prevProps.olderHistory?.hasMore !== nextProps.olderHistory?.hasMore)
    return false;
  if (prevProps.olderHistory?.loading !== nextProps.olderHistory?.loading)
    return false;
  if (prevProps.olderHistory?.failed !== nextProps.olderHistory?.failed)
    return false;
  if (prevProps.isLoading && nextProps.isLoading) return false;
  if (prevProps.messages.length !== nextProps.messages.length) return false;
  if (!equal(prevProps.messages, nextProps.messages)) return false;
  if (!equal(prevProps.citationsByMessageId, nextProps.citationsByMessageId))
    return false;
  if (
    !equal(
      prevProps.terminalStatusByMessageId,
      nextProps.terminalStatusByMessageId,
    )
  )
    return false;
  if (!equal(prevProps.failedMessageIds, nextProps.failedMessageIds))
    return false;

  return true;
});
