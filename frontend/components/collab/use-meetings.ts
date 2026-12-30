/********************************************************
 파일명 : use-meetings.ts (components/collab)
 설 명 : 방 화면이 쥐는 회의 기록(이슈 #620)의 상태 — 열린 창과, 답변마다 남긴 기록이 있는지.
 *********************************************************/

import { useCallback, useState } from 'react';

import type { MeetingRef } from '@/lib/api/thread-history';
import type { RoomMessage } from '@/lib/chat/room-state';

/** 회의록 답변에서 열거나, 이미 있는 기록을 연다. */
export type MeetingTarget = { answerId: string } | { meetingId: string };

export function useMeetings() {
  const [target, setTarget] = useState<MeetingTarget | null>(null);
  // 이력은 방에 들어올 때의 값이라, 그 뒤 이 화면에서 알게 된 것이 앞선다.
  const [refs, setRefs] = useState<Record<string, MeetingRef | null>>({});
  return {
    target,
    open: setTarget,
    close: useCallback(() => setTarget(null), []),
    refOf: ({ id, meeting }: Pick<RoomMessage, 'id' | 'meeting'>) =>
      id in refs ? refs[id] : (meeting ?? null),
    changed: useCallback(
      (answerId: string, ref: MeetingRef | null) =>
        setRefs((now) => ({ ...now, [answerId]: ref })),
      [],
    ),
  };
}
