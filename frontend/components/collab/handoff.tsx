/********************************************************
 파일명 : handoff.tsx (components/collab)
 설 명 : 전문가 답변 아래의 넘겨주기 버튼과, 넘겨받아 보낸 메시지 위의 연결 칩(이슈 #547). 버튼은 입력창에 글을 채울 뿐
 보내지 않는다 — 누가 불렀는지 방에 남고, 잘못 눌러도 지우면 된다.
 *********************************************************/

import { Button } from '@/components/ui/button';
import { type AgentKey, agentInfo } from '@/lib/collab/agents';
import { handoffLabel } from '@/lib/collab/handoff';
import type { HandoffRef } from '@/lib/transport/frames';
import { cn } from '@/lib/utils';
import { agentStyle } from './agent-style';

export function HandoffButtons({
  answer,
  disabled,
  onHandoff,
}: {
  answer: HandoffRef;
  /** 연결이 끊겨 입력창을 쓸 수 없는 동안. 감추면 줄이 밀리므로 잠그기만 한다. */
  disabled: boolean;
  onHandoff: (answer: HandoffRef, target: AgentKey) => void;
}) {
  const { label, handoff } = agentInfo(answer.agent);
  return (
    <div
      role="group"
      aria-label={`${label} 답변 넘겨주기`}
      className="mt-1 flex flex-wrap gap-1.5"
    >
      {handoff.map((target) => (
        <Button
          key={target}
          type="button"
          variant="outline"
          className="h-7 gap-1.5 px-2 text-xs"
          disabled={disabled}
          onClick={() => onHandoff(answer, target)}
        >
          <span
            aria-hidden="true"
            className={cn('size-2 rounded-full', agentStyle(target).dot)}
          />
          {`${agentInfo(target).label}에게도 물어보기`}
        </Button>
      ))}
    </div>
  );
}

/** 이 메시지가 잇는 앞 답변. 누르면 그 답변으로 이동한다 — 아직 불러오지 않았으면 이전 대화를 불러오며 찾는다. */
export function HandoffChip({
  answer,
  seeking,
  onJump,
}: {
  answer: HandoffRef;
  /** 앞 답변을 찾는 중이면 true — 문구를 바꾸고 다시 누르지 못하게 한다. */
  seeking: boolean;
  onJump: (messageId: string) => void;
}) {
  const { label } = agentInfo(answer.agent);
  return (
    <button
      type="button"
      className="flex w-fit items-center gap-1.5 rounded-full border bg-background px-2 py-0.5 text-xs font-medium text-foreground transition-colors enabled:hover:bg-muted disabled:cursor-wait"
      title={`${label} 답변으로 이동`}
      disabled={seeking}
      onClick={() => onJump(answer.msgId)}
    >
      <span
        aria-hidden="true"
        className={cn('size-2 rounded-full', agentStyle(answer.agent).dot)}
      />
      {seeking ? `${label} 답변을 찾는 중…` : handoffLabel(answer.agent)}
    </button>
  );
}
