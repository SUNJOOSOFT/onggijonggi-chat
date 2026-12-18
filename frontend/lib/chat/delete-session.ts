/********************************************************
 파일명 : delete-session.ts (lib/chat)
 설 명 : 1:1 대화 삭제(이슈 #509). 서버가 지운 뒤에 로컬 목록에서 뺀다 — 먼저 빼면 서버 삭제가 실패했을 때
 서버에 남은 대화가 목록에서만 사라졌다가 다음에 목록을 읽을 때 되살아난다. 삭제는 바로 보여야 하는 동작이
 아니라 기다리는 쪽을 골랐다.
 *********************************************************/

import { toast } from 'sonner';

import { deleteSessionOnServer } from '@/lib/api/chat';
import { resolveChatError } from '@/lib/api/errors';
import { useChatSessionsStore } from '@/lib/store/chat-sessions';

export type DeleteChatSessionResult =
  | { ok: false }
  /** wasCurrent면 지운 대화를 보고 있었다 — nextId(없으면 새 대화 화면)로 옮겨야 한다. */
  | { ok: true; wasCurrent: boolean; nextId: string | null };

export async function deleteChatSession(
  id: string,
): Promise<DeleteChatSessionResult> {
  try {
    await deleteSessionOnServer(id);
  } catch (cause) {
    // 서버에 없는 대화(이미 지워졌거나, 첫 메시지가 전송 실패로만 남은 새 대화)는 지워진 것으로 본다.
    if (resolveChatError(cause as Error).code !== 'NOT_FOUND') {
      toast.error('대화를 삭제하지 못했어요. 다시 시도해 주세요.');
      return { ok: false };
    }
  }
  // 지우는 사이 다른 대화로 옮겼으면 그대로 둔다 — 지금 보고 있는지는 지운 뒤에 판단한다.
  const store = useChatSessionsStore.getState();
  const wasCurrent = store.currentSessionId === id;
  store.deleteSession(id);
  return {
    ok: true,
    wasCurrent,
    nextId: useChatSessionsStore.getState().currentSessionId,
  };
}
