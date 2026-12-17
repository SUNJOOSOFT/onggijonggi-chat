/********************************************************
 파일명 : thread-read.ts (lib/api)
 설 명 : 협업방의 안 읽은 메시지 수 조회와 읽음 표시(이슈 #236). 무엇을 안 읽음으로 셀지는 서버가 정한다.
 *********************************************************/

import { COLLAB_THREADS_PATH, bffUrl } from './config';
import { authFetch } from './http';

interface UnreadCount {
  threadId: string;
  count: number;
}

/** 보내는 중인 읽음 표시. 방을 나오며 보낸 표시가 반영된 뒤에 수를 세게 하려고 들고 있다. */
const pendingReads = new Set<Promise<unknown>>();

/** 안 읽은 메시지가 있는 방만 담은 표(방 id → 수). 실패하면 예외를 던진다. */
export async function fetchUnreadCounts(): Promise<Map<string, number>> {
  await Promise.allSettled([...pendingReads]);
  const res = await authFetch(bffUrl(`${COLLAB_THREADS_PATH}/unread`));
  if (!res.ok) throw new Error(await res.text());
  const items = (await res.json()) as UnreadCount[];
  return new Map(items.map((item) => [item.threadId, item.count]));
}

/** 이 방을 seq까지 읽었다고 알린다. 실패하면 예외를 던진다. */
export function markThreadRead(threadId: string, seq: number): Promise<void> {
  const request = authFetch(
    bffUrl(`${COLLAB_THREADS_PATH}/${encodeURIComponent(threadId)}/read`),
    {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ seq }),
    },
  ).then(async (res) => {
    if (!res.ok) throw new Error(await res.text());
  });
  pendingReads.add(request);
  const done = () => pendingReads.delete(request);
  request.then(done, done);
  return request;
}
