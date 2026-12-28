/********************************************************
 파일명 : thread-memories.ts (lib/api)
 설 명 : 협업방에서 AI가 저장한 기억을 취소하고, 답변에 쓰인 기억의 출처를 읽는 REST 클라이언트(이슈 #541). 저장은 AI 도구로만 하고,
 저장하거나 쓴 내용은 답변(WS·이력)에 실려 온다.
 *********************************************************/

import { bffUrl } from './config';
import { friendlyMessageForCode, parseErrorEnvelope } from './errors';
import { authFetch } from './http';

/** 기억이 나온 방. 볼 수 없는 방이면 제목과 id가 오지 않는다. */
export interface MemorySource {
  requester: string | null;
  roomState: 'VISIBLE' | 'HIDDEN' | 'DELETED';
  threadId: string | null;
  title: string | null;
}

/** 기억을 취소한다. requestId는 재시도에도 그대로 쓴다. 실패하면 사용자 문구를 담은 Error를 던진다. */
export async function cancelThreadMemory(
  threadId: string,
  memoryId: string,
  requestId: string,
): Promise<void> {
  await request(
    `${memoryPath(threadId, memoryId)}/cancel`,
    {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ requestId }),
    },
    '기억을 취소하지 못했어요. 잠시 후 다시 시도해 주세요.',
  );
}

/** 이 방의 답변에 쓰인 기억을 누가 어느 방에서 남겼는지 읽는다. 실패하면 사용자 문구를 담은 Error를 던진다. */
export async function fetchMemorySource(
  threadId: string,
  memoryId: string,
): Promise<MemorySource> {
  const response = await request(
    `${memoryPath(threadId, memoryId)}/source`,
    undefined,
    '누가 남겼는지 불러오지 못했어요.',
  );
  return response.json() as Promise<MemorySource>;
}

function memoryPath(threadId: string, memoryId: string): string {
  return `/api/threads/${encodeURIComponent(threadId)}/memories/${encodeURIComponent(memoryId)}`;
}

async function request(
  path: string,
  init: RequestInit | undefined,
  failed: string,
): Promise<Response> {
  let response: Response;
  try {
    response = await authFetch(bffUrl(path), init);
  } catch (cause) {
    if (cause instanceof TypeError)
      throw new Error('서버에 연결하지 못했어요. 잠시 후 다시 시도해 주세요.');
    throw cause;
  }
  if (response.ok) return response;
  const envelope = parseErrorEnvelope(await response.text().catch(() => ''));
  throw new Error(
    envelope?.code ? friendlyMessageForCode(envelope.code) : failed,
  );
}
