/********************************************************
 파일명 : messages.tsx
 설 명 : 메시지 목록 스크롤 영역. 대화가 없으면 Overview를, 있으면 메시지들을, 응답 대기 중이면 ThinkingMessage를 렌더링한다.
 *********************************************************/

import { dayDividerLabel } from '@/lib/chat/message-time';
import type { RenderedMessage } from '@/lib/chat/rendered-message';
import type { TerminalStatus } from '@/lib/chat/room-state';
import equal from 'fast-deep-equal';
import { Fragment, memo, useEffect, useRef, useState } from 'react';

import type { CitationsState } from './citations-panel';
import { ActivityLine, PreviewMessage, ThinkingMessage } from './message';
import { DateDivider } from './collab/message-time';
import { Overview } from './overview';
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
  onAppendTurn: (content: string) => void;
  /** AI가 지금 실행 중인 도구의 문구(이슈 #397). 없으면 null. */
  activityLabel?: string | null;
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

/** 마지막 메시지가 user이고 아직 로딩 중이면 ThinkingMessage로 대기 상태를 보여준다. */
function PureMessages({
  chatId,
  isLoading,
  messages,
  citationsByMessageId,
  terminalStatusByMessageId,
  failedMessageIds,
  onResendFailedMessage,
  onAppendTurn,
  activityLabel = null,
}: MessagesProps) {
  const [messagesContainerRef, messagesEndRef] =
    useScrollToBottom<HTMLDivElement>();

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

  return (
    <div
      ref={messagesContainerRef}
      className="flex flex-col min-w-0 gap-6 flex-1 overflow-y-scroll pt-4"
    >
      <div
        role="status"
        aria-live="polite"
        aria-atomic="true"
        className="sr-only"
      >
        {statusMessage}
      </div>

      {messages.length === 0 && <Overview />}

      {messages.map((message, index) => (
        <Fragment key={message.id}>
          <DividerBefore messages={messages} index={index} />
          <PreviewMessage
            chatId={chatId}
            message={message}
            isLoading={isLoading && messages.length - 1 === index}
            isLastMessage={messages.length - 1 === index}
            citations={citationsByMessageId[message.id]}
            terminalStatus={terminalStatusByMessageId[message.id]}
            failed={
              index === messages.length - 1 &&
              failedMessageIds.includes(message.id)
            }
            onResend={() => onResendFailedMessage(message.id)}
            onAppendTurn={onAppendTurn}
            regenerateContent={
              message.role === 'assistant'
                ? messages
                    .slice(0, index)
                    .reverse()
                    .find((candidate) => candidate.role === 'user')?.content
                : undefined
            }
          />
        </Fragment>
      ))}

      {/* 답변이 아직 없으면 "생각 중" 자리에, 흐르는 답변이 있으면 그 아래에 도구 실행 중 문구를 보인다(이슈 #397). */}
      {isLoading &&
        messages.length > 0 &&
        messages[messages.length - 1].role === 'user' && (
          <ThinkingMessage label={activityLabel} />
        )}
      {activityLabel &&
        messages.length > 0 &&
        messages[messages.length - 1].role === 'assistant' && (
          <ActivityLine label={activityLabel} />
        )}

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
