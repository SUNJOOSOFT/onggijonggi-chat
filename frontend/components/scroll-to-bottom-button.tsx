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
  const text = newCount > 0 ? `새 메시지 ${newCount}개` : '최신 메시지';
  return (
    <div className="pointer-events-none sticky bottom-3 z-10 flex h-0 items-end justify-center overflow-visible">
      <button
        type="button"
        onClick={onClick}
        className="pointer-events-auto flex items-center gap-1.5 rounded-full bg-primary px-4 py-2 text-sm font-medium text-primary-foreground shadow-lg transition-opacity hover:opacity-90"
        // 보이는 글자를 이름 앞에 그대로 두어 스크린리더도 새 메시지 수를 듣고, 음성 명령으로도 부를 수 있게 한다.
        aria-label={`${text}, 맨 아래로 이동`}
      >
        {text}
        <ChevronDownIcon size={16} />
      </button>
    </div>
  );
}

/**
 * 위로 올라가 있는 동안 맨 끝에 새로 붙은 줄의 개수. 맨 아래에 있을 때의 마지막 줄을 기준으로, 그 뒤에 쌓인 것만 센다.
 *
 * 줄 수의 증가분이 아니라 끝을 기준으로 세는 이유: 위로 올려 이전 대화를 이어 받으면(이슈 #480) 줄 수는 늘지만 그것은
 * 새 메시지가 아니라 앞에 붙은 과거다.
 */
export function useNewCountWhileAway(
  away: boolean,
  ids: readonly string[],
): number {
  const seenLastId = useRef<string | null>(ids.at(-1) ?? null);
  useEffect(() => {
    if (!away) seenLastId.current = ids.at(-1) ?? null;
  }, [away, ids]);
  if (!away) return 0;
  const seen = seenLastId.current;
  // 기준 줄이 없었다면(빈 방) 지금 있는 줄이 모두 새것이다. 기준 줄이 사라졌다면(드문 경우) 셀 수 없어 0이다.
  if (seen === null) return ids.length;
  const index = ids.lastIndexOf(seen);
  return index === -1 ? 0 : ids.length - 1 - index;
}
