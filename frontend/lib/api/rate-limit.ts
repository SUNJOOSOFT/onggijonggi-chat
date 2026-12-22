/********************************************************
 파일명 : rate-limit.ts (lib/api)
 설 명 : 요청 한도(429)에 걸렸다는 사실과 "한도가 풀렸다"는 신호를 화면 전체가 같이 보는 작은 저장소(이슈 #442).
 authFetch가 429를 받을 때마다(재시도 전에도) 알린다. 한도 창이 끝나는 시각에 recoveredTick이 하나 오른다 —
 진입 때 조회가 한도에 걸려 비어 있던 화면이 이 눈금을 보고 다시 읽는다. 한도 자체는 서버의 보호 장치라 건드리지 않는다.
 서버가 읽기와 바꾸기를 따로 세므로(이슈 #552) 어느 쪽이 걸렸는지도 나눠 둔다 — 읽기만 걸렸는데 바꾸는 버튼까지 잠그지 않는다.
 *********************************************************/

import { useSyncExternalStore } from 'react';

/** 어느 한도에 걸렸는지. 서버와 같은 기준으로 GET·HEAD가 읽기이고 나머지는 바꾸기다. */
export type RateLimitKind = 'read' | 'write';

export interface RateLimitSnapshot {
  /** 한도가 풀리는 시각(epoch ms). 걸려 있지 않으면 null. 두 한도는 서버에서 같은 창을 써 함께 풀린다. */
  limitedUntil: number | null;
  /** 읽는 요청이 막혀 있는지. */
  readsLimited: boolean;
  /** 바꾸는 요청(만들기·수정·삭제)이 막혀 있는지. */
  writesLimited: boolean;
  /** 한도가 풀릴 때마다 하나씩 오른다. 처음 값은 0이다. */
  recoveredTick: number;
}

/** Retry-After가 없거나 숫자가 아닐 때 기다리는 시간. 서버의 한도 창(60초)보다 짧게 잡아 한 번 더 확인한다. */
const FALLBACK_WAIT_MS = 10_000;
/** 한도 창이 끝난 직후의 시각 오차로 또 429를 맞지 않게 두는 여유. */
const MARGIN_MS = 500;
/** 서버가 준 값이 터무니없이 커도 이보다 오래 기다리지 않는다. */
const MAX_WAIT_MS = 120_000;

const NOT_LIMITED: RateLimitSnapshot = {
  limitedUntil: null,
  readsLimited: false,
  writesLimited: false,
  recoveredTick: 0,
};

let snapshot: RateLimitSnapshot = NOT_LIMITED;
let timer: ReturnType<typeof setTimeout> | null = null;
const listeners = new Set<() => void>();

function publish(next: RateLimitSnapshot) {
  snapshot = next;
  for (const listener of [...listeners]) listener();
}

/** Retry-After(초) 헤더를 기다릴 ms로 바꾼다. 없거나 숫자가 아니면 FALLBACK을 쓴다. */
export function waitMsFromHeader(header: string | null): number {
  const seconds = header ? Number.parseInt(header, 10) : Number.NaN;
  const base =
    Number.isFinite(seconds) && seconds >= 0
      ? seconds * 1000
      : FALLBACK_WAIT_MS;
  return Math.min(base, MAX_WAIT_MS) + MARGIN_MS;
}

/**
 * 429를 받았다. 한도가 풀리는 시각에 recoveredTick을 올린다. 이미 걸려 있으면 더 늦은 쪽을 따르고, 처음 걸린 종류는 그때도
 * 더해 적는다.
 */
export function notifyRateLimited(
  retryAfterHeader: string | null,
  kind: RateLimitKind,
) {
  const until = Date.now() + waitMsFromHeader(retryAfterHeader);
  const limited = {
    ...snapshot,
    readsLimited: snapshot.readsLimited || kind === 'read',
    writesLimited: snapshot.writesLimited || kind === 'write',
  };
  if (snapshot.limitedUntil !== null && snapshot.limitedUntil >= until) {
    if (
      limited.readsLimited !== snapshot.readsLimited ||
      limited.writesLimited !== snapshot.writesLimited
    ) {
      publish(limited);
    }
    return;
  }
  if (timer) clearTimeout(timer);
  timer = setTimeout(
    () => {
      timer = null;
      publish({ ...NOT_LIMITED, recoveredTick: snapshot.recoveredTick + 1 });
    },
    Math.max(0, until - Date.now()),
  );
  publish({ ...limited, limitedUntil: until });
}

export function subscribeRateLimit(listener: () => void) {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

export function getRateLimitSnapshot(): RateLimitSnapshot {
  return snapshot;
}

/** 화면용. 한도에 걸려 있는지와, 풀릴 때마다 오르는 눈금을 돌려준다. */
export function useRateLimit(): RateLimitSnapshot {
  return useSyncExternalStore(
    subscribeRateLimit,
    getRateLimitSnapshot,
    () => NOT_LIMITED,
  );
}

/** 한도가 풀릴 때마다 오르는 눈금만 필요한 곳(재조회 이펙트의 의존값)용. */
export function useRateLimitRecovery(): number {
  return useRateLimit().recoveredTick;
}

/** 테스트용: 저장소를 처음 상태로 되돌린다. */
export function resetRateLimitForTest() {
  if (timer) clearTimeout(timer);
  timer = null;
  snapshot = NOT_LIMITED;
  listeners.clear();
}
