'use client';

/********************************************************
 파일명 : message.tsx
 설 명 : 메시지 한 건을 렌더링한다(보기/수정 모드 전환, 근거 인용 패널, 액션 버튼 포함).
 스트리밍 대기 중 보여주는 ThinkingMessage도 이 파일에서 함께 관리한다.
 *********************************************************/

import type { RenderedMessage } from '@/lib/chat/rendered-message';
import type { TerminalStatus } from '@/lib/chat/room-state';
import cx from 'classnames';
import equal from 'fast-deep-equal';
import { AnimatePresence, motion } from 'framer-motion';
import { memo, useState } from 'react';

import { cn } from '@/lib/utils';
import { MessageAttachments } from './attachments';
import { CitationsPanel, type CitationsState } from './citations-panel';
import { CollapsibleAnswer } from './collapsible-answer';
import { LoaderIcon, PencilEditIcon, SparklesIcon } from './icons';
import { Markdown } from './markdown';
import { MessageActions } from './message-actions';
import { MessageEditor } from './message-editor';
import { TerminalStatusNote } from './terminal-status-note';
import { Button } from './ui/button';
import { Tooltip, TooltipContent, TooltipTrigger } from './ui/tooltip';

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
  regenerateContent,
}: {
  chatId: string;
  message: RenderedMessage;
  isLoading: boolean;
  isLastMessage: boolean;
  citations?: CitationsState;
  /** 평범하게 끝나지 않은 사유(이슈 #162, §3.2·#413). 본문이 있으면 그 아래 덧붙고, 없으면(빈 채 중단·거부·실패) 빈
   * 말풍선 대신 이 안내가 유일한 표시가 된다. */
  terminalStatus?: TerminalStatus;
  failed?: boolean;
  onResend?: () => void;
  onDiscard?: () => void;
  onAppendTurn: (content: string) => void;
  regenerateContent?: string;
}) => {
  const [mode, setMode] = useState<'view' | 'edit'>('view');

  return (
    <AnimatePresence>
      <motion.div
        className="w-full mx-auto max-w-3xl px-4 group/message"
        initial={{ y: 5, opacity: 0 }}
        animate={{ y: 0, opacity: 1 }}
        data-role={message.role}
      >
        <div
          className={cn(
            'flex gap-4 w-full group-data-[role=user]/message:ml-auto group-data-[role=user]/message:max-w-2xl',
            {
              'w-full': mode === 'edit',
              'group-data-[role=user]/message:w-fit': mode !== 'edit',
            },
          )}
        >
          {message.role === 'assistant' && (
            <div className="size-8 flex items-center rounded-full justify-center ring-1 shrink-0 ring-border bg-background">
              <div className="translate-y-px">
                <SparklesIcon size={14} />
              </div>
            </div>
          )}

          <div className="flex flex-col gap-2 w-full">
            {message.role === 'user' && (
              <MessageAttachments
                attachments={message.attachments}
                className="justify-end"
              />
            )}

            {message.content && mode === 'view' && (
              <div
                className={cn(
                  'flex flex-row gap-2 items-start',
                  // 근거 패널을 펼치면 이 칸이 넓어진다 — 사용자 말풍선은 늘 오른쪽에 붙어 있게 한다(이슈 #443).
                  message.role === 'user' && 'justify-end',
                )}
              >
                {message.role === 'user' && (
                  <Tooltip>
                    <TooltipTrigger asChild>
                      <Button
                        variant="ghost"
                        className="px-2 h-fit rounded-full text-muted-foreground opacity-0 group-hover/message:opacity-100"
                        aria-label="메시지 수정"
                        onClick={() => {
                          setMode('edit');
                        }}
                      >
                        <PencilEditIcon />
                      </Button>
                    </TooltipTrigger>
                    <TooltipContent>Edit message</TooltipContent>
                  </Tooltip>
                )}

                <div
                  className={cn('flex flex-col gap-4', {
                    'bg-primary text-primary-foreground px-3 py-2 rounded-xl':
                      message.role === 'user',
                  })}
                >
                  {message.role === 'assistant' ? (
                    <CollapsibleAnswer streaming={isLoading && isLastMessage}>
                      <Markdown>{message.content}</Markdown>
                    </CollapsibleAnswer>
                  ) : (
                    <Markdown>{message.content}</Markdown>
                  )}
                </div>
              </div>
            )}

            {/* 중단 — 본문이 있으면 위에서 이미 그린 말풍선에 덧붙고, 본문이 없으면(위 블록은 message.content를
             * 요구해 아무것도 안 그린다) 빈 말풍선 대신 이 안내가 유일한 표시가 된다(이슈 #162, §3.2). 거부·실패는 본문
             * 없이 끝나 항상 이 안내로만 보인다(실패는 이슈 #413 결정 8). */}
            {message.role === 'assistant' && (
              <TerminalStatusNote status={terminalStatus} />
            )}

            {message.role === 'user' && citations && (
              <CitationsPanel state={citations} align="end" />
            )}

            {/* 재전송 중엔 숨긴다 — 다시 실패하면 onError가 failed를 재설정한다. 문구를
             * "로그인이 풀려서"로 단정하지 않는다 — 연결 끊김(이슈 #226)도 같은 표시를 쓴다. */}
            {message.role === 'user' && failed && !isLoading && (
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
              <div className="flex flex-row gap-2 items-start">
                <div className="size-8" />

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
              onRegenerate={() => {
                if (regenerateContent !== undefined) {
                  onAppendTurn(regenerateContent);
                }
              }}
            />
          </div>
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
      className="w-full mx-auto max-w-3xl px-4 group/message "
      initial={{ y: 5, opacity: 0 }}
      animate={{ y: 0, opacity: 1, transition: { delay: 1 } }}
      data-role={role}
    >
      <div
        className={cx(
          'flex gap-4 group-data-[role=user]/message:px-3 w-full group-data-[role=user]/message:w-fit group-data-[role=user]/message:ml-auto group-data-[role=user]/message:max-w-2xl group-data-[role=user]/message:py-2 rounded-xl',
          {
            'group-data-[role=user]/message:bg-muted': true,
          },
        )}
      >
        <div className="size-8 flex items-center rounded-full justify-center ring-1 shrink-0 ring-border">
          <SparklesIcon size={14} />
        </div>

        <div className="flex flex-col gap-2 w-full">
          {/* 도구가 돌면 그 문구를 스피너와 함께 보인다 — 답변 아래 진행 줄(ActivityLine)과 같은 모양. */}
          {label ? (
            <ActivityLine label={label} className="" />
          ) : (
            <div className="text-muted-foreground">생각 중…</div>
          )}
        </div>
      </div>
    </motion.div>
  );
};

/** 흐르는 AI 답변 아래에 붙는 도구 실행 중 한 줄(이슈 #397). */
export const ActivityLine = ({
  label,
  className = 'w-full mx-auto max-w-3xl px-4',
}: {
  label: string;
  /** 자리 잡기. 1:1 목록 폭이 기본이고, 협업방처럼 말풍선 안에 넣을 때는 비운다. */
  className?: string;
}) => (
  <div
    className={cn(
      className,
      'flex items-center gap-2 text-sm text-muted-foreground',
    )}
    role="status"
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
