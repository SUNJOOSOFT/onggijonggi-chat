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
// "맨 아래로" 이동이 맨 아래에 닿지 못해도 이만큼 지나면 이동 중 표시를 푼다 — 그 뒤로는 평소처럼 사용자의 스크롤을 따른다.
const JUMP_TIMEOUT_MS = 1500;

export interface ScrollAway {
  /** 맨 아래에서 충분히 멀리 올라가 있는지. */
  away: boolean;
  /** 맨 아래로 한 번에 이동한다. 이동 중에 내용이 늘어도 늘어난 끝까지 가고, 그 뒤 자동 스크롤이 이어진다. */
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
  // "맨 아래로" 버튼으로 부드럽게 내려가는 중이다. 이동하는 동안의 중간 위치는 사용자가 올라가 있는 것이 아니다.
  const jumpingRef = useRef(false);
  const jumpTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const [away, setAway] = useState(false);

  // 이동이 끝났다(맨 아래에 닿았거나, 사용자가 손을 댔거나, 시간이 지났다). 그 뒤로는 스크롤 위치로 자동 스크롤 여부를 정한다.
  const endJump = useCallback(() => {
    jumpingRef.current = false;
    if (jumpTimerRef.current !== null) {
      clearTimeout(jumpTimerRef.current);
      jumpTimerRef.current = null;
    }
  }, []);

  useEffect(() => {
    const container = containerRef.current;
    const end = endRef.current;

    if (container && end) {
      const distanceFromBottom = () =>
        container.scrollHeight - container.scrollTop - container.clientHeight;

      const handleScroll = () => {
        const distance = distanceFromBottom();
        if (jumpingRef.current) {
          // 이동 중의 중간 위치로 자동 스크롤을 끄지 않는다. 맨 아래에 닿으면 이동이 끝난다.
          if (distance <= BOTTOM_THRESHOLD_PX) endJump();
        } else {
          isAtBottomRef.current = distance <= BOTTOM_THRESHOLD_PX;
        }
        setAway(distance > AWAY_THRESHOLD_PX);
      };

      // 사용자가 직접 스크롤하면 이동을 멈추고 그 손을 따른다.
      const handleUserScroll = () => {
        if (jumpingRef.current) endJump();
      };

      const observer = new MutationObserver((mutations) => {
        // 스크롤바 hover 표시용 data-hover 토글은 내용 변화가 아니다 — 이걸로 바닥 스크롤이 일어나면 마우스를 뺄 때 화면이 튄다.
        const onlyHoverToggle = mutations.every(
          (mutation) =>
            mutation.type === 'attributes' &&
            mutation.attributeName === 'data-hover',
        );
        if (onlyHoverToggle) return;
        if (jumpingRef.current) {
          // 내려가는 중에 내용이 늘었다(답변이 나오는 중 등) — 늘어난 끝까지 이어서 내려간다.
          end.scrollIntoView({ behavior: 'smooth', block: 'end' });
        } else if (isAtBottomRef.current && !isAutoScrollPaused()) {
          end.scrollIntoView({ behavior: 'instant', block: 'end' });
        }
        // 스크롤하지 않아도 내용이 늘면 맨 아래에서 멀어진다 — 조금 올려 읽는 동안 쌓인 메시지로도 버튼이 뜨게 다시 잰다.
        setAway(distanceFromBottom() > AWAY_THRESHOLD_PX);
      });

      container.addEventListener('scroll', handleScroll);
      container.addEventListener('wheel', handleUserScroll, { passive: true });
      container.addEventListener('touchstart', handleUserScroll, {
        passive: true,
      });
      observer.observe(container, {
        childList: true,
        subtree: true,
        attributes: true,
        characterData: true,
      });

      return () => {
        container.removeEventListener('scroll', handleScroll);
        container.removeEventListener('wheel', handleUserScroll);
        container.removeEventListener('touchstart', handleUserScroll);
        observer.disconnect();
        endJump();
      };
    }
  }, [endJump]);

  const jump = useCallback(() => {
    isAtBottomRef.current = true;
    jumpingRef.current = true;
    if (jumpTimerRef.current !== null) clearTimeout(jumpTimerRef.current);
    jumpTimerRef.current = setTimeout(endJump, JUMP_TIMEOUT_MS);
    endRef.current?.scrollIntoView({ behavior: 'smooth', block: 'end' });
  }, [endJump]);

  return [containerRef, endRef, { away, jump }];
}
