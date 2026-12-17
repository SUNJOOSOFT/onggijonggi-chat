/********************************************************
 파일명 : use-mark-read.ts (lib/collab)
 설 명 : 협업방을 보고 있는 동안 어디까지 읽었는지 서버에 알린다(이슈 #236). 탭이 보일 때만 읽은 것으로 친다.
 대화가 빠르게 오가도 요청 한도를 쓰지 않게 MARK_INTERVAL_MS에 한 번만 보내고, 방을 떠나거나 탭을 숨길 때 남은 것을 보낸다.
 *********************************************************/

import { useEffect, useRef } from 'react';

import { markThreadRead } from '@/lib/api/thread-read';
import { type RoomEntry, isNotice } from '@/lib/chat/room-state';

export const MARK_INTERVAL_MS = 10_000;

/** 화면에 다 나온 마지막 사람·AI 메시지의 seq. 쓰는 중인 답변은 아직 읽은 것이 아니고, 시스템 줄은 세지 않으므로 뺀다. */
export function lastReadableSeq(entries: RoomEntry[]): number | null {
  let last: number | null = null;
  for (const entry of entries) {
    if (isNotice(entry) || entry.streaming) continue;
    if (last === null || entry.seq > last) last = entry.seq;
  }
  return last;
}

export function useMarkRead(threadId: string, entries: RoomEntry[]) {
  const seq = lastReadableSeq(entries);
  /** 화면에 보였지만 아직 보내지 않은 것까지 포함한 마지막 seq. */
  const seenRef = useRef<number | null>(null);
  const noticeRef = useRef<() => void>(() => undefined);

  useEffect(() => {
    seenRef.current = null;
    let sent: number | null = null;
    let sentAt = 0;
    let timer: ReturnType<typeof setTimeout> | null = null;

    const flush = () => {
      if (timer !== null) clearTimeout(timer);
      timer = null;
      const seen = seenRef.current;
      if (seen === null || (sent !== null && seen <= sent)) return;
      const previous = sent;
      sent = seen;
      sentAt = Date.now();
      markThreadRead(threadId, seen).catch(() => {
        // 실패했으면 다음 메시지나 방을 떠날 때 다시 보낸다.
        if (sent === seen) sent = previous;
      });
    };
    noticeRef.current = () => {
      const wait = sentAt + MARK_INTERVAL_MS - Date.now();
      if (wait <= 0) flush();
      else if (timer === null) timer = setTimeout(flush, wait);
    };
    const onHide = () => {
      if (document.visibilityState === 'hidden') flush();
    };
    document.addEventListener('visibilitychange', onHide);
    return () => {
      document.removeEventListener('visibilitychange', onHide);
      noticeRef.current = () => undefined;
      flush();
    };
  }, [threadId]);

  // biome-ignore lint/correctness/useExhaustiveDependencies: 방이 바뀌면 seq가 같아도 다시 본다
  useEffect(() => {
    if (seq === null) return;
    const see = () => {
      if (document.visibilityState === 'hidden') return;
      seenRef.current = seq;
      noticeRef.current();
    };
    see();
    // 숨은 탭에 온 메시지는 탭으로 돌아왔을 때 읽은 것이 된다.
    document.addEventListener('visibilitychange', see);
    return () => document.removeEventListener('visibilitychange', see);
  }, [seq, threadId]);
}
