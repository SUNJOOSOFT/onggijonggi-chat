'use client';

/********************************************************
 파일명 : collab-input.tsx (components/collab)
 설 명 : 협업방 입력창과 `@AI`·`@SOL`·`@FIN`·`@LAW` 안내(이슈 #19 완료 기준 ③, #357). 부를 에이전트를 버튼으로
 고르면 전문가는 이미 쓴 멘션 뒤에 더하고(이슈 #548 — 쓴 순서대로 답한다), `@AI`는 멘션을 그것 하나로 바꾼다(서버는 `@AI`가
 전문가와 섞이면 거절한다). 대화 상대 목록처럼 바깥에서도 같은 일을 할 수 있게 ref로 insertMention을 연다. 답변 아래 넘겨주기
 버튼은 startHandoff로 글과 연결 칩을 채운다(이슈 #547).

 협업방은 1:1 채팅과 달리 "보냈는데 AI가 답하지 않는" 것이 정상 동작이라, 지금 쓰는 문장이
 AI를 부르는지 아닌지를 보내기 전에 보여주는 것이 이 화면의 핵심 안내다. 판정은 어디까지나
 서버 몫이므로(#17) 여기 표시는 도움말이지 보장이 아니다 — mention.ts 주석 참고.

 1:1의 multimodal-input.tsx와 따로 두는 이유는 두 가지다. 그쪽은 localStorage 초안 보관을 함께
 지고, 이쪽은 보내지 못했을 때(끊김) 그 자리에서 알려야 한다. 전송 계약 자체는 이제 양쪽 다
 "완성된 발화 하나"라 합칠 여지가 생겼지만 이번 범위는 아니다.
 *********************************************************/

import {
  type Ref,
  useEffect,
  useImperativeHandle,
  useRef,
  useState,
} from 'react';
import { toast } from 'sonner';

import { AttachButton, PendingAttachments } from '@/components/attachments';
import { ArrowUpIcon, CrossSmallIcon, StopIcon } from '@/components/icons';
import { Button } from '@/components/ui/button';
import { Textarea } from '@/components/ui/textarea';
import { TYPING_RESEND_MS } from '@/lib/chat/typing';
import { useAttachments } from '@/lib/chat/use-attachments';
import { useCallableAgents } from '@/lib/collab/agent-roles';
import { type AgentKey, agentInfo, callableInfo } from '@/lib/collab/agents';
import {
  handoffDraft,
  handoffLabel,
  withHandoffDraft,
} from '@/lib/collab/handoff';
import {
  AI_MENTION,
  addMention,
  mentionedKinds,
  withMention,
} from '@/lib/collab/mention';
import type { HandoffRef } from '@/lib/transport/frames';
import { cn } from '@/lib/utils';
import { agentStyle } from './agent-style';

/** 바깥(대화 상대 목록·답변 말풍선)이 입력창에 시키는 일. */
export interface CollabInputHandle {
  /** 전문가면 멘션을 마지막 차례로 더하고 `@AI`면 이것 하나로 바꾼 뒤, 입력창에 포커스를 준다. */
  insertMention: (mention: string) => void;
  /** 앞 답변을 target에게 넘기는 글과 연결 칩을 채우고 입력창에 포커스를 준다. 보내지는 않는다. */
  startHandoff: (answer: HandoffRef, target: AgentKey) => void;
  /** 입력창에 포커스를 준다. */
  focus: () => void;
}

export function CollabInput({
  canSend,
  onSend,
  onCancel,
  typingLabel,
  onTyping,
  handleRef,
}: {
  /** 연결이 열려 있는지. 닫혀 있으면 보내기를 막는다. */
  canSend: boolean;
  /** 실제 전송. 끊겨 있어 못 보냈으면 false를 돌려준다(큐잉하지 않는다). attachmentIds는 다 올라간 첨부이고, handoffMsgId는
   * 연결 칩이 붙어 있을 때 그 앞 답변이다. */
  onSend: (
    content: string,
    attachmentIds: string[],
    handoffMsgId?: string,
  ) => boolean;
  /** 내가 부른 AI 답변이 흐르는 동안만 주어진다. 있으면 보내기 대신 중지를 그린다. */
  onCancel?: () => void;
  /** 다른 사람이 입력 중이면 그 문구(lib/chat/typing.ts의 typingLabel). 안내 줄 자리에 대신 보인다. */
  typingLabel?: string | null;
  /** 입력창에 글자가 있는지 바뀔 때마다(키를 누를 때마다) 부른다. 첨부가 올라가는 동안에도 부른다.
   * 얼마나 자주 알릴지는 받는 쪽이 정한다. */
  onTyping?: (active: boolean) => void;
  /** insertMention·startHandoff·focus를 받는 ref. */
  handleRef?: Ref<CollabInputHandle>;
}) {
  const [input, setInput] = useState('');
  const [handoff, setHandoff] = useState<HandoffRef | null>(null);
  // 넘겨주기로 마지막에 채운 글. 다른 버튼을 이어 누르면 이것만 바꾼다.
  const filledRef = useRef('');
  const textareaRef = useRef<HTMLTextAreaElement>(null);
  const agents = useCallableAgents();
  const attachments = useAttachments();
  const kinds = mentionedKinds(input);
  const callsAi = kinds.length > 0;
  const mixedWithAi = kinds.length > 1 && kinds.includes('ai');
  // 첨부만 있어도 보낼 수 있다(AI는 부르지 않는다 — 나중에 @AI로 물으면 문맥으로 읽는다).
  // 올라가는 중인 첨부가 있으면 기다린다 — 지금 보내면 그 파일이 빠진다.
  const hasContent = input.trim() !== '' || attachments.uploaded.length > 0;
  const canSubmit = hasContent && !attachments.uploading;

  // 첨부가 올라가는 동안은 키를 누르지 않아도 입력 중으로 알린다. 받는 쪽에는 파일 이름도, 올리는
  // 중이라는 것도 드러내지 않는다 — 보내지 않은 첨부는 아직 초안이다.
  const onTypingRef = useRef(onTyping);
  onTypingRef.current = onTyping;
  const uploading = attachments.uploading;
  useEffect(() => {
    if (!uploading) return;
    const notify = () => onTypingRef.current?.(true);
    notify();
    const timer = setInterval(notify, TYPING_RESEND_MS);
    return () => clearInterval(timer);
  }, [uploading]);

  const submit = () => {
    // 공백뿐인 입력만 막고, 정상 content의 앞뒤 공백은 지우지 않고 원문 그대로 보낸다 —
    // 방에는 원문을 그대로 방송해야(#17 프로토콜) 내가 보낸 것과 남이 보는 것이 정확히
    // 같아진다. trim()은 여기 빈 값 판정에만 쓰고 보내는 값에는 적용하지 않는다.
    if (!canSubmit) return;

    if (
      !onSend(
        input,
        attachments.uploaded.map((attachment) => attachment.id),
        handoff?.msgId,
      )
    ) {
      // 재연결될 때까지 쌓아 두지 않는다 — 뒤늦게 나가면 대화 순서가 어긋난다(ws-connection.ts).
      toast.error('연결이 끊겨 보내지 못했습니다. 다시 연결되면 보내주세요.');
      return;
    }
    setInput('');
    setHandoff(null);
    attachments.clear();
  };

  /** 입력창에 멘션을 넣어준다 — 표기를 외우지 않아도 에이전트를 부를 수 있게 하는 안내의 일부다. */
  const insertMention = (mention: string) => {
    setInput((current) =>
      mention === AI_MENTION
        ? withMention(current, mention)
        : addMention(current, mention),
    );
    textareaRef.current?.focus();
  };
  const startHandoff = (answer: HandoffRef, target: AgentKey) => {
    const previous = filledRef.current;
    const draft = handoffDraft(answer.agent, target);
    filledRef.current = draft;
    setInput((current) =>
      withHandoffDraft(current, previous, draft, agentInfo(target).mention),
    );
    setHandoff(answer);
    textareaRef.current?.focus();
  };
  useImperativeHandle(handleRef, () => ({
    insertMention,
    startHandoff,
    focus: () => textareaRef.current?.focus(),
  }));

  return (
    <div className="flex w-full flex-col gap-2">
      <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
        {/* 다른 사람의 입력 중 표시는 따로 줄을 두지 않고 이 안내 자리를 빌린다. 내가 AI를 부르는 중이면
            그 안내를 지우지 않고 옆에 붙인다 — 보내기 전에 알아야 하는 것이라 줄이지도 않고, 폭이 모자라면
            입력 중 문구가 말줄임된다. */}
        <span className="flex min-w-0 items-center gap-1.5 text-muted-foreground">
          {callsAi && (
            <span
              className={cn(
                'shrink-0',
                mixedWithAi ? 'text-destructive' : 'text-foreground',
              )}
            >
              {mixedWithAi
                ? '@AI는 다른 전문가와 함께 부를 수 없어요.'
                : kinds.length > 1
                  ? `${kinds.map((kind) => callableInfo(kind).label).join(' → ')} 차례로 답합니다.`
                  : kinds[0] === 'ai'
                    ? 'AI가 이 메시지에 답합니다.'
                    : `${callableInfo(kinds[0]).label} 에이전트가 이 메시지에 답합니다.`}
            </span>
          )}
          {typingLabel ? (
            <span
              aria-live="polite"
              className="flex min-w-0 items-center gap-1.5"
            >
              {callsAi && <span aria-hidden="true">·</span>}
              <TypingDots />
              <span className="truncate">{typingLabel}</span>
            </span>
          ) : (
            !callsAi && (
              <span>
                참여자에게만 보입니다. 에이전트를 멘션하면 그 역할로 답합니다.
              </span>
            )
          )}
        </span>
        <div className="flex shrink-0 items-center gap-0.5">
          {agents.map((agent) => (
            <Button
              key={agent.key}
              type="button"
              variant="ghost"
              className="h-7 gap-1 px-1.5 text-xs"
              title={`${agent.mention} — ${agent.role}`}
              aria-label={`${agent.label} 부르기 — ${agent.role}`}
              onClick={() => insertMention(agent.mention)}
              disabled={!canSend}
            >
              <span
                aria-hidden="true"
                className={cn('size-2 rounded-full', agentStyle(agent.key).dot)}
              />
              {agent.mention}
            </Button>
          ))}
        </div>
      </div>

      {/* 문구가 처음부터 든 채로 생긴 줄은 읽히지 않을 수 있어, 늘 있는 자리의 글을 바꿔 알린다(이슈 #551과 같다). */}
      <div role="status" className="sr-only">
        {handoff &&
          `${agentInfo(handoff.agent).label} 답변을 이어서 묻도록 연결했습니다.`}
      </div>
      {handoff && (
        <div className="flex w-fit items-center gap-1.5 rounded-md border bg-background py-1 pl-2 pr-1 text-xs">
          <span
            aria-hidden="true"
            className={cn('size-2 rounded-full', agentStyle(handoff.agent).dot)}
          />
          {handoffLabel(handoff.agent)}
          <button
            type="button"
            className="shrink-0 rounded p-0.5 text-muted-foreground hover:bg-muted"
            aria-label={`${agentInfo(handoff.agent).label} 답변 연결 지우기`}
            onClick={() => {
              setHandoff(null);
              // 누른 버튼이 사라지므로 포커스를 이어 쓸 자리로 옮긴다.
              textareaRef.current?.focus();
            }}
          >
            <CrossSmallIcon size={12} />
          </button>
        </div>
      )}
      <PendingAttachments
        items={attachments.items}
        onRemove={attachments.remove}
      />
      {/* 보낸 첨부는 방 문서 패널에서 다른 참여자도 원본을 내려받는다. 보내기 전에 알린다. */}
      {attachments.items.length > 0 && (
        <p className="px-1 text-xs text-muted-foreground">
          보내면 이 방 참여자가 원본을 내려받을 수 있습니다.
        </p>
      )}

      <div className="relative w-full">
        <Textarea
          ref={textareaRef}
          aria-label="협업방 메시지 입력"
          placeholder={
            canSend ? '메시지를 입력하세요' : '연결되면 보낼 수 있습니다'
          }
          value={input}
          onChange={(event) => {
            setInput(event.target.value);
            onTyping?.(event.target.value.trim() !== '' || uploading);
          }}
          className="max-h-[40dvh] min-h-[80px] resize-none overflow-auto rounded-2xl bg-muted pb-10 !text-base dark:border-zinc-700"
          rows={2}
          disabled={!canSend}
          onKeyDown={(event) => {
            // 한글 IME 조합 중의 Enter는 글자를 확정하는 키다 — 여기서 가로채면 마지막 글자를
            // 잃는다(이슈 #66에서 1:1 입력창이 겪은 것과 같은 함정).
            if (
              event.key === 'Enter' &&
              !event.shiftKey &&
              !event.nativeEvent.isComposing
            ) {
              event.preventDefault();
              submit();
            }
          }}
        />

        <div className="absolute bottom-0 left-0 flex w-fit flex-row justify-start p-2">
          <AttachButton onPick={attachments.add} disabled={!canSend} />
        </div>

        <div className="absolute bottom-0 right-0 flex w-fit flex-row justify-end p-2">
          {/* 답변이 흐르는 동안에는 보내기 자리를 중지가 대신한다. 아이콘·모양은 1:1 입력창의
              StopButton/SendButton과 같은 값을 쓴다 — 두 화면을 오갈 때 같은 자리에 같은 것이
              있어야 한다. 그쪽 컴포넌트를 그대로 가져오지 않은 것은 setMessages·submitForm 등
              1:1 전용 props와 memo 비교자(이슈 #94)에 묶여 있어서다.

              자리를 나란히 두지 않은 것은, 답변 도중에 다시 보내면 턴이 대기열에 쌓여 중지가
              무슨 턴을 멈추는지 흐려져서다. */}
          {onCancel ? (
            <Button
              type="button"
              className="h-fit rounded-full border p-1.5 dark:border-zinc-600"
              aria-label="AI 응답 생성 중지"
              onClick={onCancel}
              disabled={!canSend}
            >
              <StopIcon size={14} />
            </Button>
          ) : (
            <Button
              type="button"
              className="h-fit rounded-full border p-1.5 dark:border-zinc-600"
              aria-label="메시지 보내기"
              onClick={submit}
              disabled={!canSend || !canSubmit}
            >
              <ArrowUpIcon size={14} />
            </Button>
          )}
        </div>
      </div>
    </div>
  );
}

/** 입력 중 표시 앞의 점 세 개. 움직임을 줄이도록 설정한 사용자에게는 멈춰 보인다. */
function TypingDots() {
  return (
    <span aria-hidden="true" className="flex shrink-0 items-end gap-0.5">
      {['0ms', '150ms', '300ms'].map((delay) => (
        <span
          key={delay}
          className="size-1 animate-bounce rounded-full bg-current motion-reduce:animate-none"
          style={{ animationDelay: delay }}
        />
      ))}
    </span>
  );
}
