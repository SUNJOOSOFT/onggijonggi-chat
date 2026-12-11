import { describe, expect, it } from 'vitest';

import { placeFailedMessages } from './failed-placement';

const m = (seq: number) => ({ seq, id: `m${seq}` });
const f = (id: string, afterSeq?: number) => ({ id, afterSeq });
const order = (
  placed: ReturnType<
    typeof placeFailedMessages<
      { seq: number; id: string },
      { id: string; afterSeq?: number }
    >
  >,
) => placed.map((p) => (p.kind === 'message' ? p.message.id : p.failed.id));

describe('placeFailedMessages', () => {
  it('실패 항목은 실패한 시점의 마지막 서버 메시지 바로 뒤에 놓이고 그 뒤 메시지는 아래로 이어진다', () => {
    const placed = placeFailedMessages([m(1), m(2), m(3), m(4)], [f('x', 2)]);
    expect(order(placed)).toEqual(['m1', 'm2', 'x', 'm3', 'm4']);
  });

  it('서버 메시지가 하나도 없을 때 실패한 항목(afterSeq 0)은 맨 앞에 놓인다', () => {
    expect(order(placeFailedMessages([m(1)], [f('x', 0)]))).toEqual([
      'x',
      'm1',
    ]);
  });

  it('자리표가 없는 옛 항목은 맨 아래에 둔다', () => {
    expect(order(placeFailedMessages([m(1), m(2)], [f('old')]))).toEqual([
      'm1',
      'm2',
      'old',
    ]);
  });

  it('같은 자리의 실패 항목은 생긴 순서를 지키고, 서로 다른 자리는 각자 자리에 놓인다', () => {
    const placed = placeFailedMessages(
      [m(1), m(2), m(3)],
      [f('a', 1), f('b', 1), f('c', 2)],
    );
    expect(order(placed)).toEqual(['m1', 'a', 'b', 'm2', 'c', 'm3']);
  });

  it('마지막 서버 메시지 뒤에서 실패했으면 맨 아래에 남는다', () => {
    expect(order(placeFailedMessages([m(1), m(2)], [f('x', 2)]))).toEqual([
      'm1',
      'm2',
      'x',
    ]);
  });
});
