// @vitest-environment jsdom
/********************************************************
 파일명 : use-lingering-activity.test.ts (lib/chat)
 설 명 : 도구 진행 표시가 지워질 때만 잠깐 남고, 그 사이 다음 도구가 시작하면 바로 바뀌는지(이슈 #397).
 *********************************************************/

import { act, renderHook } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import type { RoomActivity } from './room-state';
import {
  ACTIVITY_LINGER_MS,
  useLingeringActivity,
} from './use-lingering-activity';

const search: RoomActivity = {
  msgId: 'm1',
  kind: 'WEB_SEARCH',
  target: '서울 날씨',
  agent: null,
};
const fetchPage: RoomActivity = {
  msgId: 'm1',
  kind: 'WEB_FETCH',
  target: 'https://example.org',
  agent: null,
};

const thinking: RoomActivity = {
  msgId: 'm1',
  kind: 'THINKING',
  target: null,
  agent: null,
};

describe('useLingeringActivity', () => {
  beforeEach(() => vi.useFakeTimers());
  afterEach(() => vi.useRealTimers());

  it('지워지면 잠깐 남았다가 사라진다', () => {
    const { result, rerender } = renderHook(
      ({ activity }) => useLingeringActivity(activity),
      { initialProps: { activity: search as RoomActivity | null } },
    );
    rerender({ activity: null });
    expect(result.current).toBe(search);
    act(() => vi.advanceTimersByTime(ACTIVITY_LINGER_MS));
    expect(result.current).toBeNull();
  });

  it('남아 있는 사이 다음 도구가 시작하면 바로 그 문구로 바뀐다', () => {
    const { result, rerender } = renderHook(
      ({ activity }) => useLingeringActivity(activity),
      { initialProps: { activity: search as RoomActivity | null } },
    );
    rerender({ activity: null });
    act(() => vi.advanceTimersByTime(ACTIVITY_LINGER_MS / 2));
    rerender({ activity: fetchPage });
    expect(result.current).toBe(fetchPage);
    act(() => vi.advanceTimersByTime(ACTIVITY_LINGER_MS));
    expect(result.current).toBe(fetchPage);
  });

  it('도구가 끝나 다시 "준비 중"이 와도 잠깐 미루고, 그 사이 다음 도구가 시작하면 문구가 번쩍이지 않는다(이슈 #551)', () => {
    const { result, rerender } = renderHook(
      ({ activity }) => useLingeringActivity(activity),
      { initialProps: { activity: search as RoomActivity | null } },
    );
    rerender({ activity: null });
    rerender({ activity: thinking });
    expect(result.current).toBe(search);
    rerender({ activity: fetchPage });
    expect(result.current).toBe(fetchPage);

    rerender({ activity: thinking });
    act(() => vi.advanceTimersByTime(ACTIVITY_LINGER_MS));
    expect(result.current).toBe(thinking);
  });

  it('다른 답변의 "준비 중"은 미루지 않는다(이슈 #551)', () => {
    const { result, rerender } = renderHook(
      ({ activity }) => useLingeringActivity(activity),
      { initialProps: { activity: search as RoomActivity | null } },
    );
    const next = { ...thinking, msgId: 'm2' };
    rerender({ activity: next });
    expect(result.current).toBe(next);
  });
});
