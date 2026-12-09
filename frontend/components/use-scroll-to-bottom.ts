/********************************************************
 파일명 : use-scroll-to-bottom.ts
 설 명 : 메시지 목록 컨테이너의 DOM 변화를 MutationObserver로 감시해, 사용자가 바닥 근처에
 있을 때만 맨 아래로 자동 스크롤하는 훅.
 *********************************************************/

import { type RefObject, useEffect, useRef } from 'react';

// instant 스크롤의 서브픽셀 오차를 흡수하는 여유값 — 0px면 바닥에 있어도 오차로 "이탈"로
// 오판해 자동 스크롤이 간헐적으로 멈출 수 있다.
const BOTTOM_THRESHOLD_PX = 50;

/** 사용자가 바닥에서 BOTTOM_THRESHOLD_PX 이내에 있을 때만 endRef로 즉시 스크롤한다.
 * 위로 스크롤해 이탈한 상태라면 자동 스크롤하지 않는다. */
export function useScrollToBottom<T extends HTMLElement>(): [
  RefObject<T>,
  RefObject<T>,
] {
  const containerRef = useRef<T>(null);
  const endRef = useRef<T>(null);
  const isAtBottomRef = useRef(true);

  useEffect(() => {
    const container = containerRef.current;
    const end = endRef.current; // 바닥 표지. 이 요소가 있어야 감시를 시작한다

    if (container && end) {
      const handleScroll = () => {
        const distanceFromBottom =
          container.scrollHeight - container.scrollTop - container.clientHeight;
        isAtBottomRef.current = distanceFromBottom <= BOTTOM_THRESHOLD_PX;
      };

      const observer = new MutationObserver(() => {
        if (isAtBottomRef.current) {
          // scrollIntoView는 대화창뿐 아니라 브라우저 창까지 스크롤시킬 수 있다 — 근거 패널을 펼치는 높이 애니메이션처럼
          // 변화가 연달아 생기면 창 스크롤이 따라 움직여 오른쪽 끝에 스크롤바가 생긴다(이슈 #443). 대화창만 움직인다.
          container.scrollTop = container.scrollHeight;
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

  return [containerRef, endRef];
}
