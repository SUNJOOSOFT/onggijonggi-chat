// @vitest-environment jsdom

import { act, cleanup, render } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { type ScrollAway, useScrollToBottom } from './use-scroll-to-bottom';

/** 높이·위치를 손으로 정하는 스크롤 영역. jsdom에는 레이아웃이 없어 이 값들이 늘 0이다. */
let layout = { scrollHeight: 1000, clientHeight: 500, scrollTop: 500 };
let latest: ScrollAway | null = null;
const scrollIntoView = vi.fn();

function List() {
  const [containerRef, endRef, scroll] = useScrollToBottom<HTMLDivElement>();
  latest = scroll;
  return (
    <div data-testid="list" ref={containerRef}>
      <div ref={endRef} />
    </div>
  );
}

function container(): HTMLElement {
  const element = document.querySelector('[data-testid="list"]');
  if (!(element instanceof HTMLElement)) throw new Error('목록이 없다');
  return element;
}

/** 사용자가 바닥에서 distance만큼 올라가 있게 하고 scroll 이벤트를 보낸다. */
async function scrollTo(distance: number) {
  layout.scrollTop = layout.scrollHeight - layout.clientHeight - distance;
  await act(async () => {
    container().dispatchEvent(new Event('scroll'));
  });
}

/** 내용이 height만큼 늘어난다(새 메시지·답변 조각). 스크롤 위치는 그대로다. */
async function grow(height: number) {
  layout.scrollHeight += height;
  await act(async () => {
    container().prepend(document.createElement('p'));
    await Promise.resolve();
  });
}

beforeEach(() => {
  layout = { scrollHeight: 1000, clientHeight: 500, scrollTop: 500 };
  latest = null;
  scrollIntoView.mockClear();
  Element.prototype.scrollIntoView = scrollIntoView;
  for (const key of ['scrollHeight', 'clientHeight', 'scrollTop'] as const) {
    Object.defineProperty(HTMLElement.prototype, key, {
      configurable: true,
      get: () => layout[key],
      set: (value: number) => {
        layout[key] = value;
      },
    });
  }
});
afterEach(() => {
  cleanup();
  for (const key of ['scrollHeight', 'clientHeight', 'scrollTop'] as const) {
    // íì¤í¸ì©ì¼ë¡ ë®ì´ì´ ìì±ì ê±·ì´ ìë(Elementì ê²)ëë¡ ëë¦°ë¤.
    Reflect.deleteProperty(HTMLElement.prototype, key);
  }
});

describe('useScrollToBottom', () => {
  it('조금 올려 읽는 동안 새 내용이 쌓여 멀어지면, 스크롤하지 않아도 맨 아래로 버튼을 띄운다', async () => {
    render(<List />);
    await scrollTo(120);
    expect(latest?.away).toBe(false);

    await grow(200);

    expect(latest?.away).toBe(true);
    expect(scrollIntoView).not.toHaveBeenCalled();
  });

  it('맨 아래로 이동하는 중에 내용이 늘어도 늘어난 끝까지 가고, 그 뒤 자동 스크롤이 이어진다', async () => {
    render(<List />);
    await scrollTo(1000);
    expect(latest?.away).toBe(true);

    act(() => latest?.jump());
    expect(scrollIntoView).toHaveBeenLastCalledWith({
      behavior: 'smooth',
      block: 'end',
    });
    // 부드럽게 내려가는 도중의 위치 — 아직 바닥이 아니다.
    await scrollTo(600);
    scrollIntoView.mockClear();

    await grow(300);
    expect(scrollIntoView).toHaveBeenLastCalledWith({
      behavior: 'smooth',
      block: 'end',
    });

    // 맨 아래에 닿은 뒤 새 내용이 오면 평소처럼 자동 스크롤한다.
    await scrollTo(0);
    scrollIntoView.mockClear();
    await grow(100);
    expect(scrollIntoView).toHaveBeenLastCalledWith({
      behavior: 'instant',
      block: 'end',
    });
  });

  it('이동 중에 사용자가 직접 스크롤하면 이동을 멈추고 그 위치를 따른다', async () => {
    render(<List />);
    await scrollTo(1000);
    act(() => latest?.jump());

    await act(async () => {
      container().dispatchEvent(new Event('wheel'));
    });
    await scrollTo(800);
    scrollIntoView.mockClear();
    await grow(100);

    expect(scrollIntoView).not.toHaveBeenCalled();
  });

  it('스크롤바 hover 표시만 바뀐 것은 새 내용으로 보지 않는다', async () => {
    render(<List />);
    await scrollTo(0);
    scrollIntoView.mockClear();

    await act(async () => {
      container().dataset.hover = 'true';
      await Promise.resolve();
    });

    expect(scrollIntoView).not.toHaveBeenCalled();
  });
});
