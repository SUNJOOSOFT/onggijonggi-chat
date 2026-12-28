'use client';

/********************************************************
 파일명 : tab-list.tsx (components/permissions)
 설 명 : 관리 화면의 탭 줄. 전문가 지식 관리(이슈 #538)와 지식 감사(이슈 #546)가 함께 쓴다. 좌우 화살표로 탭을 옮긴다(WAI-ARIA 탭 패턴).
 *********************************************************/

import type { KeyboardEvent } from 'react';

import { cn } from '@/lib/utils';

/** 탭에 딸린 칸의 속성. */
export const tabPanel = (id: string, selected: string) => ({
  role: 'tabpanel',
  id: `${id}-tabpanel`,
  'aria-labelledby': `${id}-tab-${selected}`,
});

export function TabList<Key extends string>({
  id,
  label,
  tabs,
  selected,
  onOpen,
}: {
  /** 이 화면의 탭을 가리키는 이름. tabPanel과 같은 값이다. */
  id: string;
  label: string;
  tabs: readonly { key: Key; label: string }[];
  selected: Key;
  /** 열지 않았으면 false를 돌려준다(초점을 옮기지 않는다). */
  onOpen: (key: Key) => boolean;
}) {
  function move(event: KeyboardEvent<HTMLDivElement>) {
    const step = { ArrowRight: 1, ArrowLeft: -1 }[event.key];
    if (!step) return;
    event.preventDefault();
    const index = tabs.findIndex(({ key }) => key === selected);
    const next = tabs[(index + step + tabs.length) % tabs.length].key;
    if (onOpen(next)) document.getElementById(`${id}-tab-${next}`)?.focus();
  }
  return (
    <div
      role="tablist"
      aria-label={label}
      className="flex shrink-0 gap-1 border-b"
      onKeyDown={move}
    >
      {tabs.map(({ key, label: name }) => (
        <button
          key={key}
          type="button"
          role="tab"
          id={`${id}-tab-${key}`}
          aria-selected={key === selected}
          aria-controls={`${id}-tabpanel`}
          tabIndex={key === selected ? 0 : -1}
          onClick={() => onOpen(key)}
          className={cn(
            '-mb-px border-b-2 px-3 py-2 text-sm font-medium transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring',
            key === selected
              ? 'border-primary text-foreground'
              : 'border-transparent text-muted-foreground hover:text-foreground',
          )}
        >
          {name}
        </button>
      ))}
    </div>
  );
}
