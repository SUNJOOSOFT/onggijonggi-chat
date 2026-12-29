'use client';

/********************************************************
 파일명 : message.tsx
 설 명 : 메시지 한 건을 렌더링한다(보기/수정 모드 전환, 근거 인용 패널, 액션 버튼 포함).
 스트리밍 대기 중 보여주는 ThinkingMessage도 이 파일에서 함께 관리한다.
 *********************************************************/

import type { RenderedMessage } from '@/lib/chat/rendered-message';
import type { TerminalStatus } from '@/lib/chat/room-state';
import equal from 'fast-deep-equal';
import { AnimatePresence, motion } from 'framer-motion';
import { memo, useState } from 'react';

import { cn } from '@/lib/utils';
import { MessageAttachments } from './attachments';
import { CitationsPanel, type CitationsState } from './citations-panel';
import { MessageTime } from './collab/message-time';
import { CollapsibleAnswer } from './collapsible-answer';
import { AnswerGradeNote } from './grade-chip';
import { LoaderIcon, PencilEditIcon } from './icons';
import { Markdown } from './markdown';
import { MessageActions } from './message-actions';
import { MessageEditor } from './message-editor';
import { TerminalStatusNote } from './terminal-status-note';
import { Button } from './ui/button';
import { Tooltip, TooltipContent, TooltipTrigger } from './ui/tooltip';
import { WebNoticeNote } from './web-notice-note';

/** user/assistant 메시지를 아바타·본문·근거 인용 패널·액션 버튼과 함께 렌더링한다.
 * mode가 'edit'이면 본문 대신 MessageEditor를 보여준다. */
const PurePreviewMessage = ({
  chatId,
  message,
  isLoading,
  isLastMessage,
  citations,
  terminalStatus,
  failed,
  onResend,
  onDiscard,
  onAppendTurn,
  onRegenerate,
}: {
  chatId: string;
  message: RenderedMessage;
  isLoading: boolean;
  isLastMessage: boolean;
  /** 근거 패널은 내 발화 아래에 붙고, AI 답변에는 같은 근거의 보안 등급(이슈 #544)만 붙는다. */
  citations?: CitationsState;
  /** 평범하게 끝나지 않은 사유(이슈 #162, §3.2·#413). 본문이 있으면 그 아래 덧붙고, 없으면(빈 채 중단·거부·실패) 빈
   * 말풍선 대신 이 안내가 유일한 표시가 된다. */
  terminalStatus?: TerminalStatus;
  failed?: boolean;
  onResend?: () => void;
  onDiscard?: () => void;
  onAppendTurn: (content: string) => void;
  onRegenerate?: () => void;
}) => {
  const [mode, setMode] = useState<'view' | 'edit'>('view');

  const isUser = message.role === 'user';
  // 풍선(AI는 폭 전체 영역)은 그릴 것이 있을 때만 그린다 — 내 발화는 본문이나 첨부, AI 답변은 본문이나 끝 안내(중단·거부·실패).
  // 본문 없이 끝난 AI 답변도 안내를 영역 안에 두어, 어느 답변의 안내인지 다른 답변과 구분되게 한다.
  const hasBubble =
    mode === 'view' &&
    (message.content !== '' ||
      (isUser ? message.attachments.length > 0 : Boolean(terminalStatus)));

  return (
    <AnimatePresence>
      <motion.div
        className="w-full px-4 group/message"
        initial={{ y: 5, opacity: 0 }}
        animate={{ y: 0, opacity: 1 }}
        data-role={message.role}
      >
        {/* 말풍선 모양이다 — 내 발화는 오른쪽, AI 답변은 왼쪽에 내용 너비만큼만 붙고 최대 너비를 넘으면 줄바꿈한다. */}
        <div
          className={cn(
            'flex w-full flex-col gap-1',
            isUser ? 'items-end' : 'items-start',
          )}
        >
          {/* AI 답변은 협업방처럼 폭 전체 영역 안에 라벨을 둔다. 라벨은 풍선·영역 밖 위에 두는 것은 내 발화뿐이다. */}
          {(isUser || !hasBubble) && (
            <span className="px-1 text-xs font-medium text-muted-foreground">
              {isUser ? '나' : 'AI'}
            </span>
          )}

          {hasBubble && (
            <div
              className={cn(
                'flex min-w-0 flex-col gap-2',
                isUser
                  ? 'w-fit max-w-[85%] items-end rounded-2xl bg-blue-50 px-4 py-2.5 dark:bg-blue-500/10'
                  : 'w-full rounded-lg bg-muted/60 px-3 py-2',
              )}
            >
              {!isUser && (
                <span className="text-xs font-medium text-muted-foreground">
                  AI
                </span>
              )}

              {isUser && (
                <MessageAttachments
                  attachments={message.attachments}
                  className="justify-end"
                />
              )}

              {message.content && (
                <div
                  className={cn(
                    'flex min-w-0 flex-row items-start gap-2',
                    // 근거 패널을 펼치면 이 칸이 넓어진다 — 내 발화는 늘 오른쪽에 붙어 있게 한다(이슈 #443).
                    isUser && 'justify-end',
                  )}
                >
                  <div
                    className={cn(
                      'flex min-w-0 flex-col gap-4',
                      !isUser && 'w-full',
                    )}
                  >
                    {isUser ? (
                      <Markdown>{message.content}</Markdown>
                    ) : (
                      <CollapsibleAnswer streaming={isLoading && isLastMessage}>
                        <Markdown>{message.content}</Markdown>
                      </CollapsibleAnswer>
                    )}
                  </div>
                </div>
              )}

              {/* 중단 — 본문이 있으면 그 아래에 덧붙고, 본문이 없으면 이 안내가 영역의 유일한 내용이 된다(이슈 #162, §3.2).
               * 거부·실패는 본문 없이 끝나 항상 이 안내로만 보인다(실패는 이슈 #413 결정 8). */}
              {!isUser && <TerminalStatusNote status={terminalStatus} />}
              {!isUser && <WebNoticeNote notice={message.webNotice} />}

              {!isUser && (
                <AnswerGradeNote
                  citations={citations?.citations ?? []}
                  stoppedSecret={message.stoppedSecret}
                />
              )}
            </div>
          )}

          {/* 수정 버튼은 풍선 밖, 보낸 시각 옆에 둔다 — 풍선 안에 숨겨 두면 보이지 않을 때도 자리를 차지해 본문 앞에 늘 빈칸이 생겼다.
           * 넓은 화면에서는 메시지에 마우스를 올리거나 키보드로 들어왔을 때만, 마우스를 올릴 수 없는 좁은(터치) 화면에서는 늘 보인다(사이드바와 같은 방식). */}
          {message.content &&
            mode === 'view' &&
            (isUser ? (
              <div className="flex items-center gap-1 px-1">
                <Tooltip>
                  <TooltipTrigger asChild>
                    <Button
                      variant="ghost"
                      className="size-5 rounded-full p-0 text-muted-foreground [&_svg]:size-3.5 group-focus-within/message:opacity-100 group-hover/message:opacity-100 md:opacity-0"
                      aria-label="메시지 수정"
                      onClick={() => {
                        setMode('edit');
                      }}
                    >
                      <PencilEditIcon />
                    </Button>
                  </TooltipTrigger>
                  <TooltipContent>메시지 수정</TooltipContent>
                </Tooltip>
                <MessageTime iso={message.createdAt ?? null} className="" />
              </div>
            ) : (
              <MessageTime iso={message.createdAt ?? null} className="px-1" />
            ))}

          {isUser && citations && (
            <CitationsPanel state={citations} align="end" />
          )}

          {/* 재전송 중엔 숨긴다 — 다시 실패하면 onError가 failed를 재설정한다. 문구를
           * "로그인이 풀려서"로 단정하지 않는다 — 연결 끊김(이슈 #226)도 같은 표시를 쓴다. */}
          {isUser && failed && !isLoading && (
            <div className="flex flex-row gap-2 items-center text-sm text-destructive">
              <span>메시지가 전송되지 않았습니다.</span>
              <Button
                variant="outline"
                className="h-fit py-1 px-2"
                onClick={() => onResend?.()}
              >
                재전송
              </Button>
              <Button
                variant="ghost"
                className="h-fit py-1 px-2"
                onClick={() => onDiscard?.()}
              >
                삭제
              </Button>
            </div>
          )}

          {message.content && mode === 'edit' && (
            <div className="flex w-full flex-row items-start gap-2 text-left">
              <MessageEditor
                key={message.id}
                message={message}
                setMode={setMode}
                onAppendTurn={onAppendTurn}
              />
            </div>
          )}

          <MessageActions
            key={`action-${message.id}`}
            chatId={chatId}
            message={message}
            isLoading={isLoading}
            isLastMessage={isLastMessage}
            onRegenerate={() => onRegenerate?.()}
          />
        </div>
      </motion.div>
    </AnimatePresence>
  );
};

export const PreviewMessage = memo(
  PurePreviewMessage,
  (prevProps, nextProps) => {
    if (prevProps.isLoading !== nextProps.isLoading) return false;
    if (prevProps.isLastMessage !== nextProps.isLastMessage) return false;
    if (prevProps.message.content !== nextProps.message.content) return false;
    if (prevProps.message.webNotice !== nextProps.message.webNotice)
      return false;
    if (prevProps.message.stoppedSecret !== nextProps.message.stoppedSecret)
      return false;
    if (!equal(prevProps.citations, nextProps.citations)) return false;
    if (prevProps.terminalStatus !== nextProps.terminalStatus) return false;
    if (prevProps.failed !== nextProps.failed) return false;

    return true;
  },
);

/** 답변 첫 조각을 기다리는 동안의 자리. AI가 도구를 실행 중이면 그 문구를 대신 보인다(이슈 #397). */
export const ThinkingMessage = ({ label }: { label?: string | null }) => {
  const role = 'assistant';

  return (
    <motion.div
      className="w-full px-4 group/message"
      initial={{ y: 5, opacity: 0 }}
      animate={{ y: 0, opacity: 1, transition: { delay: 1 } }}
      data-role={role}
    >
      <div className="flex w-full flex-col gap-1 rounded-lg bg-muted/60 px-3 py-2">
        <span className="text-xs font-medium text-muted-foreground">AI</span>
        {/* 도구가 돌면 그 문구를 스피너와 함께 보인다 — 답변 아래 진행 줄(ActivityLine)과 같은 모양. */}
        {label ? (
          <ActivityLine label={label} className="" />
        ) : (
          <div className="text-sm text-muted-foreground">생각 중…</div>
        )}
      </div>
    </motion.div>
  );
};

/** 흐르는 AI 답변 아래에 붙는 도구 실행 중 한 줄(이슈 #397). */
export const ActivityLine = ({
  label,
  className = 'w-full mx-auto max-w-3xl px-4',
  announce = true,
}: {
  label: string;
  /** 자리 잡기. 1:1 목록 폭이 기본이고, 협업방처럼 말풍선 안에 넣을 때는 비운다. */
  className?: string;
  /** 화면 읽기 프로그램에 바뀜을 알릴지. 다른 자리가 같은 내용을 이미 알리면 끈다 — 두 번 읽힌다. */
  announce?: boolean;
}) => (
  <div
    className={cn(
      className,
      'flex items-center gap-2 text-sm text-muted-foreground',
    )}
    role={announce ? 'status' : undefined}
  >
    <span
      className="shrink-0 animate-spin motion-reduce:animate-none"
      aria-hidden="true"
    >
      <LoaderIcon size={14} />
    </span>
    {/* 대상은 공백 없는 긴 주소·파일 이름일 수 있다 — 줄을 넘기지 않으면 좁은 화면에서 말풍선이 옆으로 넘친다. */}
    <span className="min-w-0 break-words">{label}</span>
  </div>
);
