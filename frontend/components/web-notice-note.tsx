/********************************************************
 파일명 : web-notice-note.tsx (components)
 설 명 : 웹에서 찾아 달라고 부탁한 답변이 실제로는 찾지 못했다고 답변 아래에 알리는 한 줄. 모델이 찾지 않고도 찾았다고
 말할 때가 있어, 서버가 아는 사실을 보인다. 부탁하지 않은 답변에는 서버가 값을 싣지 않는다. 1:1(message.tsx)과
 협업방(collab-room.tsx)이 같은 문구를 쓴다.
 *********************************************************/

import type { ChatAnswerFrame } from '@/lib/transport/frames';

const NOTE: Record<string, string> = {
  failed: '웹 검색을 하지 못했어요.',
  not_searched: '이 답변에서는 웹 검색을 하지 않았어요.',
};

/** 없거나 모르는 값이면 그리지 않는다. */
export function WebNoticeNote({
  notice,
}: { notice: ChatAnswerFrame['webNotice'] }) {
  const text = notice ? NOTE[notice] : undefined;
  if (text === undefined) return null;
  return <p className="mt-1 text-xs text-muted-foreground">{text}</p>;
}
