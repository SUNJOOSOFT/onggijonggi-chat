/********************************************************
 파일명 : rate-limit-banner.tsx (components)
 설 명 : 요청 한도(429)에 걸렸을 때 화면 위쪽에 안내를 보이고, 한도가 풀리면 서버가 그린 목록(사이드바 등)을 다시 읽는다(이슈 #442).
 진입 조회가 한도에 걸리면 화면은 빈 데이터를 그리므로 "비어 있다"로 오해하지 않게 한다. 방 안의 조회(이력·승인·참여자)는
 각 훅이 같은 신호(useRateLimitRecovery)를 보고 스스로 다시 읽는다.
 *********************************************************/

'use client';

import { useRouter } from 'next/navigation';
import { useEffect, useRef, useState } from 'react';

import { friendlyMessageForCode } from '@/lib/api/errors';
import { useRateLimit } from '@/lib/api/rate-limit';

export function RateLimitBanner() {
  const { limitedUntil, readsLimited, recoveredTick } = useRateLimit();
  const router = useRouter();
  const [now, setNow] = useState(() => Date.now());
  const handledTick = useRef(recoveredTick);

  // 풀린 순간 서버 컴포넌트가 그린 목록도 다시 읽는다.
  useEffect(() => {
    if (recoveredTick === handledTick.current) return;
    handledTick.current = recoveredTick;
    router.refresh();
  }, [recoveredTick, router]);

  useEffect(() => {
    if (limitedUntil === null) return;
    setNow(Date.now());
    const id = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(id);
  }, [limitedUntil]);

  if (limitedUntil === null) return null;
  const seconds = Math.max(1, Math.ceil((limitedUntil - now) / 1000));
  return (
    <div
      role="status"
      className="border-b bg-amber-50 px-4 py-2 text-sm text-amber-900 dark:bg-amber-950 dark:text-amber-100"
    >
      {friendlyMessageForCode('RATE_LIMITED')}{' '}
      {/* 바꾸는 요청만 막혔으면 비어 보이는 화면은 없다(이슈 #552). */}
      {readsLimited
        ? `비어 보이는 화면은 ${seconds}초 뒤 자동으로 다시 불러옵니다.`
        : `${seconds}초 뒤에 다시 할 수 있습니다.`}
    </div>
  );
}
