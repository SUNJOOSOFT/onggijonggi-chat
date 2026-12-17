/********************************************************
 파일명 : rate-limit.test.ts (lib/api)
 설 명 : 요청 한도(429)에 재시도까지 걸렸을 때의 신호와 회복 눈금을 본다(이슈 #442).
 *********************************************************/

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { authFetchWithRetry } from './http';
import {
  getRateLimitSnapshot,
  notifyRateLimited,
  resetRateLimitForTest,
  waitMsFromHeader,
} from './rate-limit';

beforeEach(() => {
  vi.useFakeTimers();
  resetRateLimitForTest();
});
afterEach(() => {
  resetRateLimitForTest();
  vi.useRealTimers();
});

describe('rate-limit 저장소', () => {
  it('Retry-After만큼 뒤에 눈금이 하나 오르고 걸림이 풀린다', () => {
    notifyRateLimited('30');
    expect(getRateLimitSnapshot().limitedUntil).not.toBeNull();
    expect(getRateLimitSnapshot().recoveredTick).toBe(0);

    vi.advanceTimersByTime(29_000);
    expect(getRateLimitSnapshot().recoveredTick).toBe(0);
    vi.advanceTimersByTime(2_000);
    expect(getRateLimitSnapshot()).toEqual({
      limitedUntil: null,
      recoveredTick: 1,
    });
  });

  it('이미 걸려 있을 때 더 짧은 요청은 풀리는 시각을 앞당기지 않는다', () => {
    notifyRateLimited('30');
    const until = getRateLimitSnapshot().limitedUntil;
    notifyRateLimited('5');
    expect(getRateLimitSnapshot().limitedUntil).toBe(until);
  });

  it('더 늦게 풀리는 요청은 풀리는 시각을 미룬다', () => {
    notifyRateLimited('5');
    notifyRateLimited('30');
    vi.advanceTimersByTime(10_000);
    expect(getRateLimitSnapshot().recoveredTick).toBe(0);
    vi.advanceTimersByTime(25_000);
    expect(getRateLimitSnapshot().recoveredTick).toBe(1);
  });

  it('헤더가 없거나 숫자가 아니면 기본 대기를, 너무 크면 상한을 쓴다', () => {
    expect(waitMsFromHeader(null)).toBe(10_500);
    expect(waitMsFromHeader('abc')).toBe(10_500);
    expect(waitMsFromHeader('9999')).toBe(120_500);
  });
});

describe('authFetchWithRetry의 429', () => {
  const deps = (responses: Response[]) => ({
    fetch: vi.fn(async () => responses.shift() as Response),
    getSession: vi.fn(async () => ({ accessToken: 't' })) as never,
    signIn: vi.fn() as never,
    sleep: vi.fn(async () => undefined),
  });
  const limited = () =>
    new Response(null, { status: 429, headers: { 'Retry-After': '20' } });

  it('재시도까지 429이면 한도에 걸렸다고 알리고 429를 그대로 돌려준다', async () => {
    const response = await authFetchWithRetry(
      '/x',
      undefined,
      deps([limited(), limited(), limited()]),
    );

    expect(response.status).toBe(429);
    expect(getRateLimitSnapshot().limitedUntil).not.toBeNull();
  });

  it('429를 받으면 다시 시도하기 전에 바로 알린다 — 재시도 대기 동안 화면이 이유 없이 비어 보이지 않게', async () => {
    const injected = deps([limited(), new Response('{}', { status: 200 })]);
    let notifiedBeforeRetry = false;
    injected.sleep.mockImplementation(async () => {
      notifiedBeforeRetry = getRateLimitSnapshot().limitedUntil !== null;
    });

    const response = await authFetchWithRetry('/x', undefined, injected);

    expect(response.status).toBe(200);
    expect(notifiedBeforeRetry).toBe(true);
  });
});
