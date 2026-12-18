/********************************************************
 파일명 : delete-session.ts (lib/chat)
 설 명 : 1:1 대화 삭제(이슈 #509). 서버가 지운 뒤에 로컬 목록에서 뺀다 — 먼저 빼면 서버 삭제가 실패했을 때
 서버에 남은 대화가 목록에서만 사라졌다가 다음에 목록을 읽을 때 되살아난다. 삭제는 바로 보여야 하는 동작이
 아니라 기다리는 쪽을 골랐다. 보고 있던 대화를 지우면 화면은 확정할 때 바로 옮긴다(app-sidebar) — 기다리는 동안
 그 대화에 보내거나 이름을 바꾸지 않게 하고, 끝난 뒤에 옮기면 그사이 다른 화면으로 간 사람을 끌고 오게 된다.
 *********************************************************/

import { toast } from 'sonner';

import { deleteSessionOnServer } from '@/lib/api/chat';
import { resolveChatError } from '@/lib/api/errors';
import {
  type ChatSession,
  pickNextSessionId,
  useChatSessionsStore,
} from '@/lib/store/chat-sessions';

/** 지웠으면 true. 실패하면 목록에 두고 알린 뒤 false다. */
export async function deleteChatSession(id: string): Promise<boolean> {
  try {
    await deleteSessionOnServer(id);
  } catch (cause) {
    // 서버에 없는 대화(이미 지워졌거나, 첫 메시지가 전송 실패로만 남은 새 대화)는 지워진 것으로 본다.
    if (resolveChatError(cause as Error).code !== 'NOT_FOUND') {
      toast.error('대화를 삭제하지 못했어요. 다시 시도해 주세요.');
      return false;
    }
  }
  useChatSessionsStore.getState().deleteSession(id);
  return true;
}

/**
 * 지우려는 대화를 지금 보고 있으면 옮겨 갈 경로, 아니면 null. 보고 있는지는 실제 경로로 판단한다 —
 * currentSessionId는 협업방·관리 화면으로 가도 마지막 1:1 대화를 가리킨 채 남는다.
 */
export function pathAfterDeleting(
  pathname: string,
  id: string,
  sessions: readonly ChatSession[],
): string | null {
  if (pathname !== `/chat/${id}`) return null;
  const nextId = pickNextSessionId([...sessions], id, id);
  return nextId ? `/chat/${nextId}` : '/';
}
