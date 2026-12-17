'use client';

/********************************************************
 파일명 : older-history-bar.tsx
 설 명 : 메시지 목록 맨 위에서 이전 대화를 이어 받게 한다(이슈 #480). 일반 대화방과 협업방이 같이 쓴다.
 - 맨 위가 보이면 자동으로 이어 받고, 같은 일을 하는 "이전 대화 불러오기" 버튼도 둔다(자동이 놓쳤을 때). 실패한 뒤에는
   자동으로 다시 받지 않고 버튼으로만 다시 시도한다.
 - 위에 붙여도 보던 자리가 밀리지 않게 스크롤 위치를 바로잡는다. 브라우저의 스크롤 앵커링은 끈다 — 브라우저마다 달라서,
   우리가 계산한 보정과 겹치면 두 번 밀린다(목록 컨테이너에 `[overflow-anchor:none]`을 준다).
 - 처음까지 다 받았으면(짧은 방은 처음부터) "대화의 처음입니다"를 보인다. 이력이 하나도 없는 방에서는 아무것도 그리지 않는다.
 *********************************************************/

import {
  type RefObject,
  useCallback,
  useEffect,
  useLayoutEffect,
  useRef,
} from 'react';

/** 맨 위에 닿기 전에 미리 받기 시작하는 거리. */
const PRELOAD_MARGIN_PX = 200;

export function OlderHistoryBar({
  containerRef,
  firstEntryId,
  hasMore,
  loading,
  failed = false,
  onLoad,
}: {
  /** 이 막대가 들어 있는 스크롤 컨테이너. */
  containerRef: RefObject<HTMLElement | null>;
  /** 목록의 맨 앞 줄 id. 이게 바뀌면 이전 분이 위에 붙은 것이다. */
  firstEntryId: string | null;
  hasMore: boolean;
  loading: boolean;
  /** 마지막 이어 받기가 실패했다. 이때는 자동으로 다시 받지 않고 버튼으로만 다시 받는다. */
  failed?: boolean;
  onLoad: () => void;
}) {
  const barRef = useRef<HTMLDivElement>(null);
  /** 이어 받기 직전의 높이·위치. 붙은 뒤 늘어난 높이만큼 내려 보던 자리를 지킨다. */
  const anchorRef = useRef<{ height: number; top: number } | null>(null);

  const load = useCallback(() => {
    const container = containerRef.current;
    if (container !== null) {
      anchorRef.current = {
        height: container.scrollHeight,
        top: container.scrollTop,
      };
    }
    onLoad();
  }, [containerRef, onLoad]);

  // 이전 분이 붙은 렌더에서, 그려지기 전에 스크롤을 바로잡는다.
  // biome-ignore lint/correctness/useExhaustiveDependencies: firstEntryId가 바뀐 것이 "위에 붙었다"는 신호다.
  useLayoutEffect(() => {
    const container = containerRef.current;
    const anchor = anchorRef.current;
    if (container === null || anchor === null) return;
    container.scrollTop = anchor.top + (container.scrollHeight - anchor.height);
    anchorRef.current = null;
  }, [firstEntryId]);

  // 받기가 끝났는데 붙은 줄이 없었거나(그릴 줄이 없는 분)·실패했으면 보정할 것이 없다.
  useEffect(() => {
    if (!loading) anchorRef.current = null;
  }, [loading]);

  // 맨 위가 보이면 이어 받는다. 받는 중·다 받은 뒤에는 지켜보지 않고, 받기가 끝나면 다시 지켜본다 — 새로 붙은 분이 화면을
  // 못 채워 맨 위가 아직 보이면 그 자리에서 곧바로 이어서 받는다. 실패한 뒤에는 지켜보지 않는다 — 다시 지켜보면 관찰을
  // 시작할 때의 첫 알림이 곧바로 또 받기를 불러, 서버가 계속 실패하는 동안 요청이 끝없이 되풀이된다.
  useEffect(() => {
    const bar = barRef.current;
    if (!hasMore || loading || failed || bar === null) return;
    if (typeof IntersectionObserver === 'undefined') return;
    const observer = new IntersectionObserver(
      (entries) => {
        if (entries.some((entry) => entry.isIntersecting)) load();
      },
      {
        root: containerRef.current,
        rootMargin: `${PRELOAD_MARGIN_PX}px 0px 0px 0px`,
      },
    );
    observer.observe(bar);
    return () => observer.disconnect();
  }, [hasMore, loading, failed, load, containerRef]);

  // 이력이 하나도 없는 방(맨 앞 줄이 없음)에는 "처음"이라고 알릴 것이 없다.
  if (!hasMore && firstEntryId === null) return null;
  return (
    <div
      ref={barRef}
      className="flex shrink-0 justify-center py-2 text-sm text-muted-foreground"
    >
      {hasMore ? (
        <button
          type="button"
          className="hover:text-foreground hover:underline disabled:no-underline"
          disabled={loading}
          onClick={load}
        >
          {loading
            ? '이전 대화를 불러오는 중…'
            : failed
              ? '이전 대화를 불러오지 못했습니다. 다시 시도'
              : '이전 대화 불러오기'}
        </button>
      ) : (
        <span>대화의 처음입니다</span>
      )}
    </div>
  );
}
