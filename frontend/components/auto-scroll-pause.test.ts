import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { isAutoScrollPaused, pauseAutoScroll } from './auto-scroll-pause';

describe('auto-scroll-pause', () => {
  beforeEach(() => vi.useFakeTimers());
  afterEach(() => vi.useRealTimers());

  it('지정한 시간 동안만 멈춘 상태로 본다', () => {
    expect(isAutoScrollPaused()).toBe(false);
    pauseAutoScroll(1000);
    expect(isAutoScrollPaused()).toBe(true);
    vi.advanceTimersByTime(1001);
    expect(isAutoScrollPaused()).toBe(false);
  });
});
