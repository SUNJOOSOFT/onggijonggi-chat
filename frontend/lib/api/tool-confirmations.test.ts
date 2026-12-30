/********************************************************
 파일명 : tool-confirmations.test.ts (lib/api)
 설 명 : AI 도구 실행 전 확인 REST 클라이언트가 서버 계약대로 요청을 만들고, 실패를 사용자 문구로 바꾸는지 본다(이슈 #435).
 *********************************************************/

import { beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('./http', () => ({ authFetch: vi.fn() }));

import { authFetch } from './http';
import {
  ToolConfirmationError,
  decideToolConfirmation,
} from './tool-confirmations';

const fetcher = vi.mocked(authFetch);
const THREAD = 'room-1';
const CONFIRMATION = 'cf-1';

/** authFetch에 마지막으로 넘어간 요청의 URL·메서드·헤더·본문. */
function lastCall() {
  const [url, init] = fetcher.mock.calls.at(-1) ?? [];
  const body = init?.body;
  return {
    url,
    method: init?.method,
    headers: init?.headers,
    body: typeof body === 'string' ? JSON.parse(body) : undefined,
  };
}

/** 거부된 이유를 꺼낸다. 성공하면 테스트를 실패시킨다. */
async function failureOf(promise: Promise<unknown>): Promise<unknown> {
  return promise.then(
    () => {
      throw new Error('실패해야 하는데 성공했어요');
    },
    (cause: unknown) => cause,
  );
}

function envelope(code: string, status: number): Response {
  return Response.json(
    { error: { code, message: 'internal detail', traceId: 't' } },
    { status },
  );
}

// 중괄호를 뺀 화살표 함수는 mockReset()이 돌려준 가짜 함수를 vitest의 정리 함수로 넘겨, 테스트가 끝난 뒤 한 번 더 부른다.
beforeEach(() => {
  fetcher.mockReset();
});

describe('decideToolConfirmation 요청', () => {
  it.each([
    ['만들기', true],
    ['만들지 않기', false],
  ])('%s는 confirmed=%s를 JSON으로 PUT한다', async (_label, confirmed) => {
    fetcher.mockResolvedValue(new Response(null, { status: 204 }));

    await expect(
      decideToolConfirmation(THREAD, CONFIRMATION, confirmed),
    ).resolves.toBeUndefined();

    expect(fetcher).toHaveBeenCalledTimes(1);
    expect(lastCall()).toEqual({
      url: `/api/threads/${THREAD}/tool-confirmations/${CONFIRMATION}`,
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: { confirmed },
    });
  });

  it('방 id와 확인 id는 경로를 깨지 않게 인코딩한다', async () => {
    fetcher.mockResolvedValue(new Response(null, { status: 204 }));

    await decideToolConfirmation('room/1?x', 'cf 1#2', true);

    expect(lastCall().url).toBe(
      '/api/threads/room%2F1%3Fx/tool-confirmations/cf%201%232',
    );
  });
});

describe('decideToolConfirmation 실패', () => {
  it.each([
    [401, 'UNAUTHENTICATED', '세션이 만료되었어요. 다시 로그인해 주세요.'],
    [
      403,
      'FORBIDDEN',
      '이 요청을 확인할 수 있는 사람은 AI를 부른 사람뿐이에요.',
    ],
    [404, 'NOT_FOUND', '이미 끝났거나 시간이 지난 확인 요청이에요.'],
  ])(
    '%s는 봉투의 일반 문구(%s)보다 이 API의 정해진 문구를 쓴다',
    async (status, code, message) => {
      fetcher.mockResolvedValue(envelope(code, status));

      const error = await failureOf(
        decideToolConfirmation(THREAD, CONFIRMATION, true),
      );

      expect(error).toBeInstanceOf(ToolConfirmationError);
      expect((error as ToolConfirmationError).status).toBe(status);
      expect((error as ToolConfirmationError).message).toBe(message);
    },
  );

  it('정해진 문구가 없는 상태는 봉투의 code로 문구를 고른다', async () => {
    fetcher.mockResolvedValue(envelope('RATE_LIMITED', 429));

    const error = await failureOf(
      decideToolConfirmation(THREAD, CONFIRMATION, true),
    );

    expect(error).toBeInstanceOf(ToolConfirmationError);
    expect((error as ToolConfirmationError).status).toBe(429);
    expect((error as ToolConfirmationError).message).toBe(
      '요청이 너무 많아요. 잠시 후 다시 시도해 주세요.',
    );
    // 서버 message는 내부 상세라 보이지 않는다.
    expect((error as ToolConfirmationError).message).not.toContain(
      'internal detail',
    );
  });

  it.each([
    ['봉투가 없으면', () => new Response(null, { status: 500 })],
    ['본문이 JSON이 아니면', () => new Response('<html>', { status: 502 })],
    [
      '본문을 읽다 실패해도',
      () =>
        ({
          ok: false,
          status: 500,
          text: () => Promise.reject(new Error('stream closed')),
        }) as unknown as Response,
    ],
  ])('%s 확인 요청을 처리하지 못했다고 알린다', async (_label, make) => {
    const response = make();
    fetcher.mockResolvedValue(response);

    const error = await failureOf(
      decideToolConfirmation(THREAD, CONFIRMATION, false),
    );

    expect(error).toBeInstanceOf(ToolConfirmationError);
    expect((error as ToolConfirmationError).status).toBe(response.status);
    expect((error as ToolConfirmationError).message).toBe(
      '확인 요청을 처리하지 못했어요.',
    );
  });

  it('서버에 닿지 못하면(TypeError) 상태 없이 연결 실패를 알린다', async () => {
    fetcher.mockRejectedValue(new TypeError('Failed to fetch'));

    const error = await failureOf(
      decideToolConfirmation(THREAD, CONFIRMATION, true),
    );

    expect(error).toBeInstanceOf(ToolConfirmationError);
    expect((error as ToolConfirmationError).status).toBeUndefined();
    expect((error as ToolConfirmationError).message).toBe(
      '서버에 연결하지 못했어요. 잠시 후 다시 시도해 주세요.',
    );
  });

  it('연결 실패가 아닌 예외는 바꾸지 않고 그대로 던진다', async () => {
    const cause = new DOMException('aborted', 'AbortError');
    fetcher.mockRejectedValue(cause);

    await expect(
      decideToolConfirmation(THREAD, CONFIRMATION, true),
    ).rejects.toBe(cause);
  });
});
