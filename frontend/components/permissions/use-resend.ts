/********************************************************
 파일명 : use-resend.ts (components/permissions)
 설 명 : 응답을 못 받은 변경의 재전송(이슈 #535·#538). 전문가 지식 관리 화면의 저장이 함께 쓴다.
 *********************************************************/

import { useRef } from 'react';

import { RbacApiError } from '@/lib/api/rbac-management';
import { generateUUID } from '@/lib/utils';

/**
 * 응답을 못 받은 변경(통신 실패·5xx)을 같은 내용으로 다시 누르면 requestId까지 그대로 다시 보낸다 — 서버에는 이미 저장됐을 수
 * 있다. 내용이 바뀌었거나 서버가 거절했으면(4xx) 새 요청이다. what에는 보낼 값뿐 아니라 무엇을 보고 고쳤는지도 넣는다. 빼면
 * 그사이 다른 관리자가 바꾼 뒤에도 옛 요청을 다시 보내, 서버는 앞 결과로 답하고 바뀌지 않았는데 저장했다고 보인다. 로그인이나
 * 요청 한도에 막힌 것은 저장을 시도하기 전이라 앞 요청이 어떻게 됐는지 여전히 모른다. 그대로 다시 보낸다.
 */
export function useResend() {
  const last = useRef<{ what: string; requestId: string } | null>(null);
  return async <T>(
    what: string,
    request: (requestId: string) => Promise<T>,
  ): Promise<T> => {
    if (last.current?.what !== what)
      last.current = { what, requestId: generateUUID() };
    try {
      const result = await request(last.current.requestId);
      last.current = null;
      return result;
    } catch (reason) {
      if (
        reason instanceof RbacApiError &&
        reason.status < 500 &&
        ![401, 429].includes(reason.status)
      )
        last.current = null;
      throw reason;
    }
  };
}
