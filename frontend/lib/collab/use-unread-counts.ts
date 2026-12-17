/********************************************************
 파일명 : use-unread-counts.ts (lib/collab)
 설 명 : 사이드바가 보여 줄 방별 안 읽은 메시지 수(이슈 #236). 실시간 프레임은 지금 보는 방의 것만 오므로, 다른 방의
 새 글은 주기적으로 물어서 안다. 화면을 옮기거나 탭으로 돌아오면 바로 다시 묻고, 숨은 탭에서는 묻지 않는다.
 *********************************************************/

import { useEffect, useState } from 'react';

import { fetchUnreadCounts } from '@/lib/api/thread-read';

/** 다시 묻는 간격. 사용자마다 요청 한도(분당 40)가 있어 더 짧게 두지 않는다. */
export const UNREAD_POLL_MS = 30_000;

/** 못 읽으면 마지막 값을 그대로 둔다 — 배지는 부가 정보라 오류를 알리지 않는다. */
export function useUnreadCounts(pathname: string): ReadonlyMap<string, number> {
  const [counts, setCounts] = useState<ReadonlyMap<string, number>>(new Map());

  // biome-ignore lint/correctness/useExhaustiveDependencies: 화면을 옮길 때마다 다시 묻는다
  useEffect(() => {
    let alive = true;
    const load = () => {
      if (document.visibilityState === 'hidden') return;
      fetchUnreadCounts()
        .then((next) => {
          if (alive) setCounts(next);
        })
        .catch(() => undefined);
    };
    load();
    const timer = setInterval(load, UNREAD_POLL_MS);
    document.addEventListener('visibilitychange', load);
    return () => {
      alive = false;
      clearInterval(timer);
      document.removeEventListener('visibilitychange', load);
    };
  }, [pathname]);

  return counts;
}
