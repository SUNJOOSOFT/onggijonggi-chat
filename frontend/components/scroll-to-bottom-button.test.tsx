// @vitest-environment jsdom

import { renderHook } from '@testing-library/react';
import { describe, expect, it } from 'vitest';

import { useNewCountWhileAway } from './scroll-to-bottom-button';

function count(away: boolean, ids: string[]) {
  return { away, ids };
}

describe('useNewCountWhileAway', () => {
  it('맨 아래에 있으면 항상 0이다', () => {
    const { result } = renderHook(
      (props) => useNewCountWhileAway(props.away, props.ids),
      {
        initialProps: count(false, ['a', 'b']),
      },
    );
    expect(result.current).toBe(0);
  });

  it('위로 올라가 있는 동안 끝에 붙은 줄만 센다', () => {
    const { result, rerender } = renderHook(
      (props) => useNewCountWhileAway(props.away, props.ids),
      { initialProps: count(false, ['a', 'b']) },
    );
    rerender(count(true, ['a', 'b']));
    rerender(count(true, ['a', 'b', 'c', 'd']));
    expect(result.current).toBe(2);
  });

  it('위로 올려 이전 대화가 앞에 붙어도 새 메시지로 세지 않는다(이슈 #480)', () => {
    const { result, rerender } = renderHook(
      (props) => useNewCountWhileAway(props.away, props.ids),
      { initialProps: count(false, ['c', 'd']) },
    );
    rerender(count(true, ['c', 'd']));
    rerender(count(true, ['a', 'b', 'c', 'd']));
    expect(result.current).toBe(0);
    rerender(count(true, ['a', 'b', 'c', 'd', 'e']));
    expect(result.current).toBe(1);
  });

  it('다시 맨 아래로 오면 기준이 새로 잡힌다', () => {
    const { result, rerender } = renderHook(
      (props) => useNewCountWhileAway(props.away, props.ids),
      { initialProps: count(false, ['a']) },
    );
    rerender(count(true, ['a', 'b']));
    expect(result.current).toBe(1);
    rerender(count(false, ['a', 'b']));
    expect(result.current).toBe(0);
    rerender(count(true, ['a', 'b']));
    expect(result.current).toBe(0);
  });
});
