/********************************************************
 파일명 : route.ts (app/(chat)/api/collab/threads/unread)
 설 명 : [MOCK] 안 읽은 메시지 수 목업(이슈 #236). 배지를 눈으로 보려고 늘 같은 수를 돌려준다. 실 BFF 설정 시 우회된다.
 *********************************************************/

import { isMockMode } from '@/lib/api/config';
import { ERROR_BEFORE_THREAD_ID, ERROR_MID_THREAD_ID } from '@/mocks/rooms';

export async function GET() {
  if (!isMockMode()) {
    return new Response('Mock disabled: real BFF is configured', {
      status: 404,
    });
  }

  return Response.json([
    { threadId: ERROR_BEFORE_THREAD_ID, count: 3 },
    { threadId: ERROR_MID_THREAD_ID, count: 120 },
  ]);
}
