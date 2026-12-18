/********************************************************
 파일명 : rename-session.ts (lib/chat)
 설 명 : 1:1 대화의 이름 바꾸기(이슈 #509). 사이드바와 대화 머리글이 같은 경로를 쓴다.
 화면(스토어)을 먼저 바꿔 바로 보이게 하고 서버에 저장한다. 저장이 실패하면 이전 이름으로 되돌린다 —
 직접 바꾼 제목은 서버 목록이 덮어쓰지 않아서(titleCustomized), 되돌리지 않으면 서버와 계속 어긋난다.
 *********************************************************/

import { toast } from 'sonner';

import { renameSessionOnServer } from '@/lib/api/chat';
import { resolveChatError } from '@/lib/api/errors';
import { useChatSessionsStore } from '@/lib/store/chat-sessions';

export function renameChatSession(id: string, title: string): void {
  const before = useChatSessionsStore
    .getState()
    .sessions.find((session) => session.id === id);
  if (!before) return;
  useChatSessionsStore.getState().renameSession(id, title);
  const after = useChatSessionsStore
    .getState()
    .sessions.find((session) => session.id === id);
  // 빈 제목은 스토어가 무시한다 — 바뀐 게 없으면 서버에도 보내지 않는다.
  if (
    !after ||
    (after.title === before.title &&
      after.titleCustomized === before.titleCustomized)
  ) {
    return;
  }
  renameSessionOnServer(id, after.title).catch((cause: Error) => {
    // 서버에 없는 대화(첫 메시지가 전송 실패로만 남은 새 대화)는 로컬 이름이 전부라 그대로 둔다.
    if (resolveChatError(cause).code === 'NOT_FOUND') return;
    useChatSessionsStore.getState().revertRename(id, after.title, {
      title: before.title,
      titleCustomized: before.titleCustomized,
    });
    toast.error(
      '이름을 저장하지 못해 이전 이름으로 되돌렸어요. 다시 시도해 주세요.',
    );
  });
}
