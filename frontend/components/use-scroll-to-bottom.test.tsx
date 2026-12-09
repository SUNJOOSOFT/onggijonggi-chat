// @vitest-environment jsdom

// 바닥에 있을 때만 대화창을 맨 아래로 내리고, 브라우저 창은 건드리지 않는다(이슈 #443).
import { act, cleanup, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { useScrollToBottom } from './use-scroll-to-bottom';

afterEach(cleanup);

function Harness() {
  const [containerRef, endRef] = useScrollToBottom<HTMLDivElement>();
  return (
    <div ref={containerRef} data-testid="container">
      <div data-testid="content" />
      <div ref={endRef} />
    </div>
  );
}

function setup() {
  const scrollIntoView = vi.fn();
  window.HTMLElement.prototype.scrollIntoView = scrollIntoView;
  render(<Harness />);
  const container = screen.getByTestId('container');
  Object.defineProperty(container, 'scrollHeight', {
    configurable: true,
    value: 900,
  });
  Object.defineProperty(container, 'clientHeight', {
    configurable: true,
    value: 400,
  });
  return { container, scrollIntoView };
}

describe('useScrollToBottom', () => {
  it('바닥에 있을 때 내용이 바뀌면 대화창의 scrollTop만 맨 아래로 내린다 — scrollIntoView로 창을 움직이지 않는다', async () => {
    const { container, scrollIntoView } = setup();

    act(() => {
      screen.getByTestId('content').setAttribute('style', 'height: 40px');
    });

    await waitFor(() => expect(container.scrollTop).toBe(900));
    expect(scrollIntoView).not.toHaveBeenCalled();
  });

  it('위로 올라가 있으면 내용이 바뀌어도 내리지 않는다', async () => {
    const { container } = setup();
    container.scrollTop = 100; // 바닥에서 400px 위
    act(() => {
      container.dispatchEvent(new Event('scroll'));
    });

    act(() => {
      screen.getByTestId('content').setAttribute('style', 'height: 40px');
    });
    await new Promise((resolve) => setTimeout(resolve, 20));

    expect(container.scrollTop).toBe(100);
  });
});
