/********************************************************
 파일명 : saved-memories.tsx (components/collab)
 설 명 : 답변이 저장한 기억의 확인 문구와 [취소](이슈 #541). 모델이 쓴 글이 아니라 서버가 저장한 값으로 그린다. 취소할 수 있는지는
 서버가 정해 준다.
 *********************************************************/

import { marksOf, ownerOf } from '@/components/memory-citations';
import { useResend } from '@/components/permissions/use-resend';
import { Button } from '@/components/ui/button';
import { cancelThreadMemory } from '@/lib/api/thread-memories';
import { withoutDisguising } from '@/lib/chat/visible-text';
import type { SavedMemory } from '@/lib/transport/frames';
import { useState } from 'react';
import { toast } from 'sonner';

/** 저장한 뒤 상태가 바뀐 기억의 문구. 모르는 상태면 저장했다고 말하지 않는다. */
const ENDED_LABEL: Record<string, string> = {
  CANCELLED: '취소한 기억이에요',
  REPLACED: '다른 기억으로 바뀌었어요',
  REJECTED: '관리자가 승인하지 않은 기억이에요',
  EXPIRED: '승인 기간이 지난 기억이에요',
};

/** 함께 쓰기의 문구(이슈 #617). marks는 더할 전문가다. 서버는 거둔 요청과 승인된 뒤 끝난 것을 모두 CANCELLED로 보낸다. */
export function shareLabel(marks: readonly string[], status: string): string {
  const who = marks.includes('common') ? '공통으로' : `${ownerOf(marks)}도`;
  switch (status) {
    case 'CONFIRMED':
      return `${who} 함께 쓰기로 했어요`;
    case 'CANDIDATE':
      return `${who} 함께 쓰게 해 달라고 요청했어요. 관리자 확인이 필요해요`;
    case 'REJECTED':
      return '함께 쓰기가 승인되지 않았어요';
    case 'EXPIRED':
      return '함께 쓰기 승인 기간이 지났어요';
    default:
      return '지금은 함께 쓰지 않아요';
  }
}

function labelOf(memory: SavedMemory, status: string): string {
  if (memory.share) return shareLabel(marksOf(memory), status);
  if (status === 'CONFIRMED')
    return `📝 ${ownerOf(marksOf(memory))} 기억 · ${memory.nodeName} 범위로 저장했어요`;
  if (status === 'CANDIDATE')
    return memory.secret
      ? '기밀 근거가 쓰인 대화라 관리자 확인이 필요해요. 요청을 남겼어요'
      : '관리자 확인이 필요해요. 요청을 남겼어요';
  return ENDED_LABEL[status] ?? '지금은 쓰지 않는 기억이에요';
}

export function SavedMemories({
  threadId,
  memories,
}: {
  threadId: string;
  memories: readonly SavedMemory[];
}) {
  return (
    <ul aria-label="저장한 기억" className="mt-1 flex flex-col gap-1">
      {memories.map((memory) => (
        <SavedMemoryLine key={memory.id} threadId={threadId} memory={memory} />
      ))}
    </ul>
  );
}

function SavedMemoryLine({
  threadId,
  memory,
}: {
  threadId: string;
  memory: SavedMemory;
}) {
  const [cancelled, setCancelled] = useState(false);
  const [busy, setBusy] = useState(false);
  const send = useResend();

  const fact = withoutDisguising(memory.fact);
  const label = !cancelled
    ? labelOf(memory, memory.status)
    : memory.share
      ? '함께 쓰기 요청을 거두었어요'
      : ENDED_LABEL.CANCELLED;

  const cancel = async () => {
    setBusy(true);
    try {
      await send(memory.status, (requestId) =>
        cancelThreadMemory(threadId, memory.id, requestId, memory.status),
      );
      setCancelled(true);
    } catch (error) {
      toast.error(
        error instanceof Error ? error.message : '기억을 취소하지 못했어요.',
      );
    } finally {
      setBusy(false);
    }
  };

  return (
    <li className="flex flex-wrap items-center gap-x-2 text-xs text-muted-foreground">
      <span className="min-w-0 break-words">{`${label}: '${fact}'`}</span>
      {memory.cancellable && !cancelled && (
        <Button
          type="button"
          variant="outline"
          className="h-6 px-2 text-xs"
          aria-label={`${memory.share ? '함께 쓰기 요청' : '기억'} 취소: ${fact}`}
          disabled={busy}
          onClick={() => void cancel()}
        >
          취소
        </Button>
      )}
    </li>
  );
}
