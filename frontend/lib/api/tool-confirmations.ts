/********************************************************
 파일명 : tool-confirmations.ts (lib/api)
 설 명 : AI 도구 실행 전 확인에 답하는 REST 클라이언트(이슈 #435). 확인 요청은 tool.confirmation 프레임으로 오고,
 요청자는 여기서 실행할지(confirmed=true) 말지를 보낸다. 서버는 결과를 다시 tool.confirmation으로 방에 알린다.
 *********************************************************/

import { bffUrl } from './config';
import { friendlyMessageForCode, parseErrorEnvelope } from './errors';
import { authFetch } from './http';

/** message는 사용자 문구다. status는 이미 끝난 확인(404)과 일시 실패를 가르는 데 쓴다. */
export class ToolConfirmationError extends Error {
  constructor(
    message: string,
    readonly status?: number,
  ) {
    super(message);
  }
}

// 이 API의 403·404는 뜻이 정해져 있어 봉투의 일반 문구보다 먼저 고른다.
const STATUS_MESSAGES: Record<number, string> = {
  401: '세션이 만료되었어요. 다시 로그인해 주세요.',
  403: '이 요청을 확인할 수 있는 사람은 AI를 부른 사람뿐이에요.',
  404: '이미 끝났거나 시간이 지난 확인 요청이에요.',
};

export async function decideToolConfirmation(
  threadId: string,
  confirmationId: string,
  confirmed: boolean,
): Promise<void> {
  let response: Response;
  try {
    response = await authFetch(
      bffUrl(
        `/api/threads/${encodeURIComponent(threadId)}/tool-confirmations/${encodeURIComponent(confirmationId)}`,
      ),
      {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ confirmed }),
      },
    );
  } catch (cause) {
    if (cause instanceof TypeError)
      throw new ToolConfirmationError(
        '서버에 연결하지 못했어요. 잠시 후 다시 시도해 주세요.',
      );
    throw cause;
  }
  if (response.ok) return;
  const known = STATUS_MESSAGES[response.status];
  if (known) throw new ToolConfirmationError(known, response.status);
  const envelope = parseErrorEnvelope(await response.text().catch(() => ''));
  throw new ToolConfirmationError(
    envelope?.code
      ? friendlyMessageForCode(envelope.code)
      : '확인 요청을 처리하지 못했어요.',
    response.status,
  );
}
