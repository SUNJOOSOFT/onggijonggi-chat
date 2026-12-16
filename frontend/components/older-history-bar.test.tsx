// @vitest-environment jsdom

import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { createRef } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { OlderHistoryBar } from './older-history-bar';

afterEach(cleanup);

function bar(props: Partial<Parameters<typeof OlderHistoryBar>[0]> = {}) {
  const onLoad = vi.fn();
  const element = (
    <OlderHistoryBar
      containerRef={createRef<HTMLElement>()}
      firstEntryId="m1"
      hasMore
      loading={false}
      onLoad={onLoad}
      {...props}
    />
  );
  return { onLoad, element };
}

describe('OlderHistoryBar', () => {
  it('이력이 하나도 없으면 아무것도 그리지 않는다', () => {
    const { element } = bar({ hasMore: false, firstEntryId: null });
    const { container } = render(element);
    expect(container.textContent).toBe('');
  });

  it('짧은 방도 더 받을 것이 없으면 "대화의 처음입니다"를 보인다', () => {
    const { element } = bar({ hasMore: false });
    render(element);
    expect(screen.getByText('대화의 처음입니다')).toBeTruthy();
  });

  it('더 받을 것이 있으면 버튼을 보이고, 누르면 이어 받는다', () => {
    const { element, onLoad } = bar();
    render(element);
    fireEvent.click(screen.getByRole('button', { name: '이전 대화 불러오기' }));
    expect(onLoad).toHaveBeenCalledTimes(1);
  });

  it('받는 중에는 버튼이 눌리지 않는다', () => {
    const { element } = bar({ loading: true });
    render(element);
    const button = screen.getByRole('button', {
      name: '이전 대화를 불러오는 중…',
    }) as HTMLButtonElement;
    expect(button.disabled).toBe(true);
  });

  it('이어 받은 뒤 처음까지 다 받으면 "대화의 처음입니다"를 보인다', () => {
    const { element, onLoad } = bar();
    const { rerender } = render(element);
    fireEvent.click(screen.getByRole('button', { name: '이전 대화 불러오기' }));

    rerender(
      <OlderHistoryBar
        containerRef={createRef<HTMLElement>()}
        firstEntryId="m0"
        hasMore={false}
        loading={false}
        onLoad={onLoad}
      />,
    );
    expect(screen.getByText('대화의 처음입니다')).toBeTruthy();
  });
});

describe('OlderHistoryBar 자동 이어 받기', () => {
  /** 관찰을 시작하면 곧바로 "보인다"고 알리는 IntersectionObserver — 맨 위 막대가 화면에 보이는 상황이다. */
  beforeEach(() => {
    vi.stubGlobal(
      'IntersectionObserver',
      class {
        constructor(
          private readonly callback: (
            entries: Array<{ isIntersecting: boolean }>,
          ) => void,
        ) {}
        observe() {
          this.callback([{ isIntersecting: true }]);
        }
        disconnect() {}
      },
    );
  });
  afterEach(() => vi.unstubAllGlobals());

  it('막대가 보이면 이어 받는다', () => {
    const { element, onLoad } = bar();
    render(element);
    expect(onLoad).toHaveBeenCalledTimes(1);
  });

  it('실패한 뒤에는 막대가 보여도 자동으로 다시 받지 않고, 버튼으로만 다시 받는다', () => {
    const { element, onLoad } = bar({ loading: true });
    const { rerender } = render(element);
    expect(onLoad).not.toHaveBeenCalled();

    // 받기가 실패로 끝났다 — 막대는 그대로 보인다.
    rerender(
      <OlderHistoryBar
        containerRef={createRef<HTMLElement>()}
        firstEntryId="m1"
        hasMore
        loading={false}
        failed
        onLoad={onLoad}
      />,
    );
    expect(onLoad).not.toHaveBeenCalled();

    fireEvent.click(
      screen.getByRole('button', {
        name: '이전 대화를 불러오지 못했습니다. 다시 시도',
      }),
    );
    expect(onLoad).toHaveBeenCalledTimes(1);
  });
});
