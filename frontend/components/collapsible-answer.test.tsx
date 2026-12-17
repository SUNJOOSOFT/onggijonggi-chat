// @vitest-environment jsdom

import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';

import { CollapsibleAnswer } from './collapsible-answer';

/** jsdom은 레이아웃이 없어 scrollHeight가 항상 0이다 — 잰 높이를 테스트가 정한다. */
function withContentHeight(height: number) {
  Object.defineProperty(HTMLElement.prototype, 'scrollHeight', {
    configurable: true,
    get: () => height,
  });
}

afterEach(() => {
  cleanup();
  Reflect.deleteProperty(HTMLElement.prototype, 'scrollHeight');
});

describe('CollapsibleAnswer', () => {
  it('짧은 답변은 접지 않고 버튼도 그리지 않는다', () => {
    withContentHeight(200);
    render(<CollapsibleAnswer>짧은 답</CollapsibleAnswer>);
    expect(screen.queryByRole('button')).toBeNull();
    expect(screen.getByText('짧은 답').dataset.collapsed).toBe(undefined);
  });

  it('기준을 조금만 넘는 답변은 접지 않는다', () => {
    withContentHeight(400);
    render(<CollapsibleAnswer>조금 긴 답</CollapsibleAnswer>);
    expect(screen.queryByRole('button')).toBeNull();
  });

  it('긴 답변은 접고, 더 보기·접기로 오간다', () => {
    withContentHeight(2000);
    render(<CollapsibleAnswer>긴 답</CollapsibleAnswer>);
    const body = screen.getByText('긴 답');
    expect(body?.dataset.collapsed).toBe('true');

    fireEvent.click(screen.getByRole('button', { name: '더 보기' }));
    expect(body?.dataset.collapsed).toBe(undefined);

    fireEvent.click(screen.getByRole('button', { name: '접기' }));
    expect(body?.dataset.collapsed).toBe('true');
  });

  it('스트리밍 중에는 길어도 접지 않다가, 끝나면 접는다', () => {
    withContentHeight(2000);
    const { rerender } = render(
      <CollapsibleAnswer streaming>흐르는 답</CollapsibleAnswer>,
    );
    expect(screen.queryByRole('button')).toBeNull();
    expect(screen.getByText('흐르는 답').dataset.collapsed).toBe(undefined);

    rerender(
      <CollapsibleAnswer streaming={false}>흐르는 답</CollapsibleAnswer>,
    );
    expect(screen.getByText('흐르는 답').dataset.collapsed).toBe('true');
  });
});
