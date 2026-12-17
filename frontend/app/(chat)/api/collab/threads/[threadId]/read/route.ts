/********************************************************
 파일명 : route.ts (app/(chat)/api/collab/threads/[threadId]/read)
 설 명 : [MOCK] 읽음 표시 목업(이슈 #236). 목업엔 저장소가 없어 받기만 한다. 실 BFF 설정 시 우회된다.
 *********************************************************/

import { isMockMode } from '@/lib/api/config';

export async function PUT() {
  if (!isMockMode()) {
    return new Response('Mock disabled: real BFF is configured', {
      status: 404,
    });
  }

  return new Response(null, { status: 204 });
}
