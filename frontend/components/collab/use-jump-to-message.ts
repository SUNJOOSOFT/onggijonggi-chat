import { useCallback, useEffect, useRef, useState } from 'react';

import { jumpToEntry } from './approval-card';

/** 원 메시지를 찾으려고 이전 대화를 이어 불러오는 최대 횟수. 한 번에 50건이라 1,000건 앞까지 본다. */
export const MAX_SEEK_PAGES = 20;

interface Options {
  /** 지금 불러온 목록에 이 메시지가 있는지. */
  has: (messageId: string) => boolean;
  /** 이전 대화가 더 남았는지. */
  hasMore: boolean;
  /** 이전 대화를 받는 중인지. */
  loading: boolean;
  /** 지금 불러온 가장 오래된 seq. 이어 받은 뒤 달라졌는지로 실패를 알아본다. */
  oldestSeq: number | null;
  loadOlder: () => void;
  /** 끝까지 찾지 못했을 때. more면 상한에 닿아 멈춘 것이라, 다시 누르면 더 앞에서 이어 찾는다. */
  onNotFound: (more: boolean) => void;
}

/**
 * 답변 위 인용을 눌렀을 때 원 메시지로 이동한다(이슈 #488). 이미 불러온 메시지면 바로 이동하고,
 * 아니면 찾을 때까지 이전 대화를 이어 불러온다. 더 없거나, 받기가 실패했거나, 상한에 닿으면 멈추고 알린다.
 */
export function useJumpToMessage({
  has,
  hasMore,
  loading,
  oldestSeq,
  loadOlder,
  onNotFound,
}: Options): { seekingId: string | null; jump: (messageId: string) => void } {
  const [seekingId, setSeekingId] = useState<string | null>(null);
  // 이어 받기를 부른 횟수와, 그때의 oldestSeq — 받기가 끝났는데도 그대로면 실패한 것이다.
  const progress = useRef<{ pages: number; seqAtCall: number | null } | null>(
    null,
  );

  const jump = useCallback(
    (messageId: string) => {
      if (has(messageId)) {
        // 다른 메시지를 찾던 중이면 그만둔다 — 두면 이동한 뒤에 앞서 누른 메시지로 끌려간다.
        progress.current = null;
        setSeekingId(null);
        jumpToEntry(messageId);
        return;
      }
      progress.current = { pages: 0, seqAtCall: null };
      setSeekingId(messageId);
    },
    [has],
  );

  useEffect(() => {
    if (seekingId === null || loading) return;
    const stop = () => {
      progress.current = null;
      setSeekingId(null);
    };
    if (has(seekingId)) {
      stop();
      // 새로 그려진 뒤에 이동해야 그 요소가 있다.
      window.requestAnimationFrame(() => jumpToEntry(seekingId));
      return;
    }
    const state = progress.current;
    if (state === null) return;
    // 한 번 받았는데 가장 오래된 seq가 그대로면 받기가 실패한 것이다.
    const failed = state.pages > 0 && state.seqAtCall === oldestSeq;
    if (!hasMore || failed || state.pages >= MAX_SEEK_PAGES) {
      stop();
      onNotFound(hasMore && !failed);
      return;
    }
    state.pages += 1;
    state.seqAtCall = oldestSeq;
    loadOlder();
  }, [seekingId, loading, has, hasMore, oldestSeq, loadOlder, onNotFound]);

  return { seekingId, jump };
}
