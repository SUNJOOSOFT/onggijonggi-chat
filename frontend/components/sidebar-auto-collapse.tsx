/********************************************************
 파일명 : sidebar-auto-collapse.tsx
 설 명 : 화면 폭이 좁아지면 왼쪽 사이드바를 자동으로 접고, 다시 넓어지면 "자동으로 접은 경우에만"
 원래대로 편다. 사용자가 직접 접어 둔 사이드바는 넓어져도 그대로 두고, 접힌 동안 사용자가 직접
 펴거나 접으면 그 선택을 우선해 자동 복원하지 않는다. 모바일 드로어(768px 미만)는 원래 닫혀 있어 건드리지 않는다.
 *********************************************************/

'use client';

import { useEffect, useRef } from 'react';

import { useSidebar } from '@/components/ui/sidebar';

/** 사이드바(256px)·본문·방 문서 패널(320px)이 함께 들어가기 어려워지는 폭. */
const COLLAPSE_BELOW_PX = 1100;

export function SidebarAutoCollapse() {
  const { open, setOpen } = useSidebar();
  const openRef = useRef(open);
  openRef.current = open;
  // 우리가 폭 때문에 접은 상태인지. 넓어질 때 이것이 true일 때만 편다.
  const autoCollapsedRef = useRef(false);
  // 우리가 바꾼 open 변화와 사용자가 바꾼 변화를 가른다(아래 open 효과에서 소비한다).
  const selfChangeRef = useRef(false);

  useEffect(() => {
    if (selfChangeRef.current) {
      selfChangeRef.current = false;
      return;
    }
    // 사용자가 직접 펴거나 접었다 — 이후 폭이 바뀌어도 그 선택을 뒤집지 않는다.
    autoCollapsedRef.current = false;
  }, [open]);

  // biome-ignore lint/correctness/useExhaustiveDependencies: setOpen은 open이 바뀔 때마다 새로 만들어져, 넣으면 펼칠 때마다 다시 접힌다.
  useEffect(() => {
    const mql = window.matchMedia(`(max-width: ${COLLAPSE_BELOW_PX - 1}px)`);
    const apply = (narrow: boolean) => {
      if (narrow) {
        if (openRef.current) {
          autoCollapsedRef.current = true;
          selfChangeRef.current = true;
          setOpen(false);
        }
      } else if (autoCollapsedRef.current) {
        autoCollapsedRef.current = false;
        if (!openRef.current) {
          selfChangeRef.current = true;
          setOpen(true);
        }
      }
    };
    apply(mql.matches);
    const onChange = (event: MediaQueryListEvent) => apply(event.matches);
    mql.addEventListener('change', onChange);
    return () => mql.removeEventListener('change', onChange);
  }, []);

  return null;
}
