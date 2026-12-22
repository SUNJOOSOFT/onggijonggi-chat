// @vitest-environment jsdom
/********************************************************
 파일명 : rate-limit-banner.test.tsx (components)
 설 명 : 요청 한도 안내가 걸린 쪽에 맞는 말을 하는지 본다(이슈 #442·#552).
 *********************************************************/

import { act, cleanup, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { notifyRateLimited, resetRateLimitForTest } from '@/lib/api/rate-limit';
import { RateLimitBanner } from './rate-limit-banner';

const refresh = vi.fn();
vi.mock('next/navigation', () => ({ useRouter: () => ({ refresh }) }));

beforeEach(() => vi.useFakeTimers());
afterEach(() => {
  cleanup();
  resetRateLimitForTest();
  refresh.mockClear();
  vi.useRealTimers();
});

describe('RateLimitBanner', () => {
  it('읽기가 막히면 비어 보이는 화면이 언제 돌아오는지 알리고, 풀리면 사라지며 다시 읽는다', () => {
    render(<RateLimitBanner />);
    expect(screen.queryByRole('status')).toBeNull();

    act(() => notifyRateLimited('30', 'read'));
    expect(screen.getByRole('status').textContent).toContain(
      '비어 보이는 화면은 31초 뒤 자동으로 다시 불러옵니다.',
    );

    act(() => vi.advanceTimersByTime(31_000));
    expect(screen.queryByRole('status')).toBeNull();
    expect(refresh).toHaveBeenCalledTimes(1);
  });

  it('바꾸는 요청만 막혔으면 화면이 비었다고 하지 않는다', () => {
    render(<RateLimitBanner />);
    act(() => notifyRateLimited('30', 'write'));
    const text = screen.getByRole('status').textContent;
    expect(text).toContain('31초 뒤에 다시 할 수 있습니다.');
    expect(text).not.toContain('비어 보이는');
  });
});
