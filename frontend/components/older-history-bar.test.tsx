// @vitest-environment jsdom

import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { createRef } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';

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
