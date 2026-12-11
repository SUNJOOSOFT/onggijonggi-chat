'use client';

/********************************************************
 파일명 : scroll-to-bottom-button.tsx
 설 명 : 위로 스크롤해 올라가 있을 때 떠서, 누르면 맨 아래(가장 최근 대화)로 한 번에 이동하는 버튼.
 스크롤 컨테이너 안, 목록 끝에 두면 sticky로 컨테이너 아래쪽에 붙는다. 올라가 있는 동안 새로 온 메시지 수를 알려 준다.
 *********************************************************/

import { useEffect, useRef } from 'react';
import { ChevronDownIcon } from './icons';

export function ScrollToBottomButton({
  visible,
  newCount,
  onClick,
}: {
  visible: boolean;
  /** 올라가 있는 동안 새로 온 메시지 수. 0이면 개수 없이 "최신 메시지"만 보인다. */
  newCount: number;
  onClick: () => void;
}) {
  if (!visible) return null;
  return (
    <div className="pointer-events-none sticky bottom-3 z-10 flex h-0 items-end justify-center overflow-visible">
      <button
        type="button"
        onClick={onClick}
        className="pointer-events-auto flex items-center gap-1.5 rounded-full bg-primary px-4 py-2 text-sm font-medium text-primary-foreground shadow-lg transition-opacity hover:opacity-90"
        aria-label="가장 최근 메시지로 이동"
      >
        {newCount > 0 ? `새 메시지 ${newCount}개` : '최신 메시지'}
        <ChevronDownIcon size={16} />
      </button>
    </div>
  );
}

/** 위로 올라가 있는 동안 늘어난 개수. 맨 아래에 있을 때의 개수를 기준으로 센다. */
export function useNewCountWhileAway(away: boolean, count: number): number {
  const seen = useRef(count);
  useEffect(() => {
    if (!away) seen.current = count;
  }, [away, count]);
  return away ? Math.max(0, count - seen.current) : 0;
}
