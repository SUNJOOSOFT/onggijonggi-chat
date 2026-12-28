/********************************************************
 파일명 : thread-memories.ts (lib/api)
 설 명 : 협업방에서 AI가 저장한 기억을 취소하는 REST 클라이언트(이슈 #541). 저장은 AI 도구로만 하고, 저장한 내용은 답변(WS·이력)에
 실려 온다.
 *********************************************************/

import { bffUrl } from './config';
import { friendlyMessageForCode, parseErrorEnvelope } from './errors';
import { authFetch } from './http';

/** 기억을 취소한다. requestId는 재시도에도 그대로 쓴다. 실패하면 사용자 문구를 담은 Error를 던진다. */
export async function cancelThreadMemory(
  threadId: string,
  memoryId: string,
  requestId: string,
): Promise<void> {
  let response: Response;
  try {
    response = await authFetch(
      bffUrl(
        `/api/threads/${encodeURIComponent(threadId)}/memories/${encodeURIComponent(memoryId)}/cancel`,
      ),
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ requestId }),
      },
    );
  } catch (cause) {
    if (cause instanceof TypeError)
      throw new Error('서버에 연결하지 못했어요. 잠시 후 다시 시도해 주세요.');
    throw cause;
  }
  if (response.ok) return;
  const envelope = parseErrorEnvelope(await response.text().catch(() => ''));
  throw new Error(
    envelope?.code
      ? friendlyMessageForCode(envelope.code)
      : '기억을 취소하지 못했어요. 잠시 후 다시 시도해 주세요.',
  );
}
