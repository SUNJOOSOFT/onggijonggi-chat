// @vitest-environment jsdom

import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
} from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { toast } from 'sonner';

import { CodeBlock } from './code-block';

vi.mock('sonner', () => ({ toast: { error: vi.fn() } }));

const writeText = vi.fn();

beforeEach(() => {
  writeText.mockReset();
  writeText.mockResolvedValue(undefined);
  Object.defineProperty(navigator, 'clipboard', {
    configurable: true,
    value: { writeText },
  });
});

afterEach(() => {
  cleanup();
  vi.useRealTimers();
});

describe('CodeBlock', () => {
  it('인라인 코드에는 복사 버튼이 없다', () => {
    render(<CodeBlock inline>npm run dev</CodeBlock>);
    expect(screen.queryByRole('button')).toBeNull();
  });

  it('블록 코드의 복사 버튼은 그 블록의 코드만 복사한다(끝 줄바꿈 제외)', async () => {
    render(
      <CodeBlock inline={false} className="language-sh">
        {'echo one\necho two\n'}
      </CodeBlock>,
    );
    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: '코드 복사' }));
    });
    expect(writeText).toHaveBeenCalledWith('echo one\necho two');
  });

  it('복사하면 잠깐 "복사됨"으로 바뀌었다가 돌아온다', async () => {
    vi.useFakeTimers();
    render(<CodeBlock inline={false}>{'x = 1'}</CodeBlock>);
    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: '코드 복사' }));
    });
    expect(screen.getByRole('button', { name: '복사됨' })).toBeTruthy();
    await act(async () => {
      vi.advanceTimersByTime(2000);
    });
    expect(screen.getByRole('button', { name: '코드 복사' })).toBeTruthy();
  });

  it('클립보드를 쓸 수 없으면 복사됨으로 바꾸지 않고 알린다', async () => {
    vi.mocked(toast.error).mockClear();
    writeText.mockRejectedValue(new Error('denied'));
    render(<CodeBlock inline={false}>{'x = 1'}</CodeBlock>);
    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: '코드 복사' }));
    });
    expect(screen.getByRole('button', { name: '코드 복사' })).toBeTruthy();
    expect(toast.error).toHaveBeenCalledTimes(1);
  });
});
