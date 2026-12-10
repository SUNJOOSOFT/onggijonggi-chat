/********************************************************
 파일명 : sidebar-auto-collapse.tsx
 설 명 : 화면 폭이 좁아지면 왼쪽 사이드바를 자동으로 접는다. 접은 뒤 사용자가 다시 펼치는 건 막지 않는다
 (폭이 기준선을 넘나드는 순간에만 접으므로). 모바일 드로어(768px 미만)는 원래 닫혀 있어 건드리지 않는다.
 *********************************************************/

'use client';

import { useEffect } from 'react';

import { useSidebar } from '@/components/ui/sidebar';

/** 사이드바(256px)·본문·방 문서 패널(320px)이 함께 들어가기 어려워지는 폭. */
const COLLAPSE_BELOW_PX = 1100;

export function SidebarAutoCollapse() {
  const { setOpen } = useSidebar();

  // biome-ignore lint/correctness/useExhaustiveDependencies: setOpen은 open이 바뀔 때마다 새로 만들어져, 넣으면 펼칠 때마다 다시 접힌다.
  useEffect(() => {
    const mql = window.matchMedia(`(max-width: ${COLLAPSE_BELOW_PX - 1}px)`);
    if (mql.matches) setOpen(false);
    const onChange = (event: MediaQueryListEvent) => {
      if (event.matches) setOpen(false);
    };
    mql.addEventListener('change', onChange);
    return () => mql.removeEventListener('change', onChange);
  }, []);

  return null;
}
