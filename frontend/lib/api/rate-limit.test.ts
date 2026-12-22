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
  subscribeRateLimit,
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
    notifyRateLimited('30', 'read');
    expect(getRateLimitSnapshot().limitedUntil).not.toBeNull();
    expect(getRateLimitSnapshot().recoveredTick).toBe(0);

    vi.advanceTimersByTime(29_000);
    expect(getRateLimitSnapshot().recoveredTick).toBe(0);
    vi.advanceTimersByTime(2_000);
    expect(getRateLimitSnapshot()).toEqual({
      limitedUntil: null,
      readsLimited: false,
      writesLimited: false,
      recoveredTick: 1,
    });
  });

  it('이미 걸려 있을 때 더 짧은 요청은 풀리는 시각을 앞당기지 않는다', () => {
    notifyRateLimited('30', 'read');
    const until = getRateLimitSnapshot().limitedUntil;
    notifyRateLimited('5', 'read');
    expect(getRateLimitSnapshot().limitedUntil).toBe(until);
  });

  it('더 늦게 풀리는 요청은 풀리는 시각을 미룬다', () => {
    notifyRateLimited('5', 'read');
    notifyRateLimited('30', 'read');
    vi.advanceTimersByTime(10_000);
    expect(getRateLimitSnapshot().recoveredTick).toBe(0);
    vi.advanceTimersByTime(25_000);
    expect(getRateLimitSnapshot().recoveredTick).toBe(1);
  });

  it('어느 한도에 걸렸는지 나눠 두고, 둘 다 걸리면 풀릴 때 함께 푼다(이슈 #552)', () => {
    notifyRateLimited('30', 'read');
    expect(getRateLimitSnapshot()).toMatchObject({
      readsLimited: true,
      writesLimited: false,
    });
    const until = getRateLimitSnapshot().limitedUntil;

    // 풀리는 시각은 그대로여도 새로 걸린 종류는 알려야 한다.
    const listener = vi.fn();
    subscribeRateLimit(listener);
    notifyRateLimited('20', 'write');
    expect(getRateLimitSnapshot()).toMatchObject({
      limitedUntil: until,
      readsLimited: true,
      writesLimited: true,
    });
    expect(listener).toHaveBeenCalledTimes(1);

    vi.advanceTimersByTime(31_000);
    expect(getRateLimitSnapshot()).toMatchObject({
      limitedUntil: null,
      readsLimited: false,
      writesLimited: false,
      recoveredTick: 1,
    });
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
  // 서버 한도는 고정 창이다. 20초 남았으면 백오프 상한(10초) 안에 풀리지 않는다.
  const limited = () =>
    new Response(null, { status: 429, headers: { 'Retry-After': '20' } });
  const shortLimited = () =>
    new Response(null, { status: 429, headers: { 'Retry-After': '3' } });

  it('재시도까지 429이면 한도에 걸렸다고 알리고 429를 그대로 돌려준다', async () => {
    const response = await authFetchWithRetry(
      '/x',
      undefined,
      deps([limited(), limited(), limited()]),
    );

    expect(response.status).toBe(429);
    expect(getRateLimitSnapshot().limitedUntil).not.toBeNull();
  });

  it.each([
    [undefined, 'read'],
    ['GET', 'read'],
    ['get', 'read'],
    ['HEAD', 'read'],
    ['POST', 'write'],
    ['PUT', 'write'],
    ['PATCH', 'write'],
    ['DELETE', 'write'],
  ])(
    '서버와 같은 기준으로 %s 요청을 %s 한도로 적는다(이슈 #552)',
    async (method, kind) => {
      await authFetchWithRetry(
        '/x',
        method ? { method } : undefined,
        deps([limited()]),
      );
      expect(getRateLimitSnapshot()).toMatchObject({
        readsLimited: kind === 'read',
        writesLimited: kind === 'write',
      });
    },
  );

  it('429를 받으면 다시 시도하기 전에 바로 알린다 — 재시도 대기 동안 화면이 이유 없이 비어 보이지 않게', async () => {
    const injected = deps([
      shortLimited(),
      new Response('{}', { status: 200 }),
    ]);
    let notifiedBeforeRetry = false;
    injected.sleep.mockImplementation(async () => {
      notifiedBeforeRetry = getRateLimitSnapshot().limitedUntil !== null;
    });

    const response = await authFetchWithRetry('/x', undefined, injected);

    expect(response.status).toBe(200);
    expect(notifiedBeforeRetry).toBe(true);
  });

  it('Retry-After가 백오프 상한보다 길면 다시 보내지 않고 바로 429를 돌려준다 — 고정 창 안의 재시도는 실패 표시만 늦춘다', async () => {
    const injected = deps([limited(), new Response('{}', { status: 200 })]);

    const response = await authFetchWithRetry('/x', undefined, injected);

    expect(response.status).toBe(429);
    expect(injected.fetch).toHaveBeenCalledTimes(1);
    expect(injected.sleep).not.toHaveBeenCalled();
  });

  it('Retry-After가 상한 안이면 그만큼 기다렸다 다시 보낸다', async () => {
    const injected = deps([
      shortLimited(),
      new Response('{}', { status: 200 }),
    ]);

    const response = await authFetchWithRetry('/x', undefined, injected);

    expect(response.status).toBe(200);
    expect(injected.sleep).toHaveBeenCalledWith(3000);
  });

  it('Retry-After가 없으면 지수 백오프로 다시 확인해 본다', async () => {
    const injected = deps([
      new Response(null, { status: 429 }),
      new Response('{}', { status: 200 }),
    ]);

    const response = await authFetchWithRetry('/x', undefined, injected);

    expect(response.status).toBe(200);
    expect(injected.fetch).toHaveBeenCalledTimes(2);
  });
});
