'use client';

/********************************************************
 파일명 : message-time.tsx (components/collab)
 설 명 : 협업방 메시지의 보낸 시각과 날짜 구분선(이슈 #417). 시각 변환은 lib/chat/message-time.ts가 한다.
 시각을 모르는 메시지(옛 서버·1:1)에는 아무것도 그리지 않는다.
 *********************************************************/

import { dayDividerLabel, formatClockTime } from '@/lib/chat/message-time';
import { type RoomEntry, isNotice } from '@/lib/chat/room-state';

/** 이름 옆에 작고 옅게 붙는 보낸 시각. */
export function MessageTime({
  iso,
  className = 'ml-2',
}: { iso: string | null; className?: string }) {
  const label = formatClockTime(iso);
  if (label === null) return null;
  return (
    <time
      className={`${className} text-xs font-normal text-muted-foreground`}
      dateTime={iso ?? undefined}
    >
      {label}
    </time>
  );
}

/** 날짜가 바뀌는 지점의 구분선. */
export function DateDivider({ label }: { label: string }) {
  return (
    <div className="my-2 flex items-center gap-3 text-xs text-muted-foreground">
      <div className="h-px flex-1 bg-border" />
      <span>{label}</span>
      <div className="h-px flex-1 bg-border" />
    </div>
  );
}

/** entries[index] 앞에 넣을 날짜 구분선 문구. 앞쪽에서 시각을 아는 가장 가까운 메시지와 날짜를 비교한다. */
export function dateLabelBefore(
  entries: RoomEntry[],
  index: number,
): string | null {
  const current = entries[index];
  if (current === undefined || isNotice(current)) return null;
  let previous: string | null = null;
  for (let at = index - 1; at >= 0; at--) {
    const entry = entries[at];
    if (entry !== undefined && !isNotice(entry) && entry.createdAt !== null) {
      previous = entry.createdAt;
      break;
    }
  }
  return dayDividerLabel(previous, current.createdAt);
}
