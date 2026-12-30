/********************************************************
 파일명 : use-meetings.ts (components/collab)
 설 명 : 방 화면이 쥐는 회의 기록(이슈 #620)의 상태 — 열린 창과 목록, 답변마다 남긴 기록이 있는지.
 *********************************************************/

import { useCallback, useState } from 'react';

import type { Meeting } from '@/lib/api/meetings';
import type { MeetingRef } from '@/lib/api/thread-history';
import type { RoomMessage } from '@/lib/chat/room-state';

/** 회의록 답변에서 열거나, 이미 있는 기록을 연다. */
export type MeetingTarget = { answerId: string } | { meetingId: string };

export function useMeetings() {
  const [target, setTarget] = useState<MeetingTarget | null>(null);
  const [records, setRecords] = useState<{ focus: string | null } | null>(null);
  const [revision, setRevision] = useState(0);
  // 이력은 방에 들어올 때의 값이라, 그 뒤 이 화면에서 알게 된 것이 앞선다.
  const [refs, setRefs] = useState<Record<string, MeetingRef | null>>({});
  const [deleted, setDeleted] = useState<ReadonlySet<string>>(new Set());
  return {
    target,
    open: setTarget,
    close: useCallback(() => setTarget(null), []),
    /** 열린 목록. focus는 찾아갈 기록이다. */
    records,
    showRecords: (focus: string | null = null) => setRecords({ focus }),
    hideRecords: () => setRecords(null),
    /** 창에서 기록이 바뀐 것을 알 때마다 는다. 목록이 다시 읽는다. */
    revision,
    refOf: ({
      id,
      meeting,
    }: Pick<RoomMessage, 'id' | 'meeting'>): MeetingRef | null => {
      const ref = id in refs ? refs[id] : meeting;
      return ref && !deleted.has(ref.id) ? ref : null;
    },
    changed: useCallback((answerId: string, ref: MeetingRef | null) => {
      setRefs((now) => ({ ...now, [answerId]: ref }));
      setRevision((now) => now + 1);
    }, []),
    /** 읽은 목록으로 답변의 표시를 맞춘다. 줄이 남지 않은 기록은 목록에 없을 수 있어, 없다고 지우지 않는다. */
    listed: useCallback((meetings: Meeting[]) => {
      const saved = meetings.filter(({ status }) => status === 'SAVED');
      setRefs((now) => ({
        ...now,
        ...Object.fromEntries(
          saved.map(({ id, answerId, status }) => [answerId, { id, status }]),
        ),
      }));
      setDeleted(
        new Set(
          meetings
            .filter(({ status }) => status === 'DELETED')
            .map(({ id }) => id),
        ),
      );
    }, []),
  };
}
