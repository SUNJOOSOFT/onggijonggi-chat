/********************************************************
 파일명 : use-scroll-to-bottom.ts
 설 명 : 메시지 목록 컨테이너의 DOM 변화를 MutationObserver로 감시해, 사용자가 바닥 근처에
 있을 때만 맨 아래로 자동 스크롤하는 훅. 위로 올라가 있는지(away)와 맨 아래로 한 번에 가는 함수(jump)도 돌려줘
 "맨 아래로" 버튼을 그릴 수 있게 한다.
 *********************************************************/

import {
  useCallback,
  useEffect,
  useRef,
  useState,
  type RefObject,
} from 'react';

import { isAutoScrollPaused } from './auto-scroll-pause';

// instant 스크롤의 서브픽셀 오차를 흡수하는 여유값 — 0px면 바닥에 있어도 오차로 "이탈"로
// 오판해 자동 스크롤이 간헐적으로 멈출 수 있다.
const BOTTOM_THRESHOLD_PX = 50;
// 이만큼 이상 위로 올라가야 "맨 아래로" 버튼을 보인다. 자동 스크롤 여유값보다 커서, 바닥 근처에서 버튼이 깜박이지 않는다.
const AWAY_THRESHOLD_PX = 200;

export interface ScrollAway {
  /** 맨 아래에서 충분히 멀리 올라가 있는지. */
  away: boolean;
  /** 맨 아래로 한 번에 이동한다. 이동하면 다시 자동 스크롤이 이어진다. */
  jump: () => void;
}

/** 사용자가 바닥에서 BOTTOM_THRESHOLD_PX 이내에 있을 때만 endRef로 즉시 스크롤한다.
 * 위로 스크롤해 이탈한 상태라면 자동 스크롤하지 않는다. */
export function useScrollToBottom<T extends HTMLElement>(): [
  RefObject<T>,
  RefObject<T>,
  ScrollAway,
] {
  const containerRef = useRef<T>(null);
  const endRef = useRef<T>(null);
  const isAtBottomRef = useRef(true);
  const [away, setAway] = useState(false);

  useEffect(() => {
    const container = containerRef.current;
    const end = endRef.current;

    if (container && end) {
      const handleScroll = () => {
        const distanceFromBottom =
          container.scrollHeight - container.scrollTop - container.clientHeight;
        isAtBottomRef.current = distanceFromBottom <= BOTTOM_THRESHOLD_PX;
        setAway(distanceFromBottom > AWAY_THRESHOLD_PX);
      };

      const observer = new MutationObserver((mutations) => {
        // 스크롤바 hover 표시용 data-hover 토글은 내용 변화가 아니다 — 이걸로 바닥 스크롤이 일어나면 마우스를 뺄 때 화면이 튄다.
        const onlyHoverToggle = mutations.every(
          (mutation) =>
            mutation.type === 'attributes' &&
            mutation.attributeName === 'data-hover',
        );
        if (onlyHoverToggle) return;
        if (isAtBottomRef.current && !isAutoScrollPaused()) {
          end.scrollIntoView({ behavior: 'instant', block: 'end' });
        }
      });

      container.addEventListener('scroll', handleScroll);
      observer.observe(container, {
        childList: true,
        subtree: true,
        attributes: true,
        characterData: true,
      });

      return () => {
        container.removeEventListener('scroll', handleScroll);
        observer.disconnect();
      };
    }
  }, []);

  const jump = useCallback(() => {
    isAtBottomRef.current = true;
    endRef.current?.scrollIntoView({ behavior: 'smooth', block: 'end' });
  }, []);

  return [containerRef, endRef, { away, jump }];
}
