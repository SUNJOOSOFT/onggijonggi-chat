import { describe, expect, it } from 'vitest';
import {
  SPEAKER_COLORS,
  extendSpeakerOrder,
  speakerColor,
} from './speaker-color';

const order = (...subjects: string[]) =>
  new Map(subjects.map((subject, index) => [subject, index]));

describe('speakerColor', () => {
  it('명단 순서대로 나눠 주어 여섯 명까지는 서로 다른 색이다', () => {
    const subjects = ['a', 'b', 'c', 'd', 'e', 'f'];
    const map = order(...subjects);

    const bubbles = subjects.map((s) => speakerColor(s, map).bubble);

    expect(new Set(bubbles).size).toBe(6);
  });

  it('명단 순서가 바뀌거나(위임·새 사람이 앞에 끼어듦) 누가 빠져도 이미 정한 색은 그대로다', () => {
    const first = extendSpeakerOrder(new Map(), ['a', 'b', 'c']);
    const before = ['a', 'b', 'c'].map((s) => speakerColor(s, first));

    // 새 사람 z가 명단 맨 앞에 오고 a가 빠졌다.
    const after = extendSpeakerOrder(first, ['z', 'b', 'c']);

    expect(['a', 'b', 'c'].map((s) => speakerColor(s, after))).toEqual(before);
    expect(after.get('z')).toBe(3);
  });

  it('새 사람이 없으면 같은 Map을 돌려준다', () => {
    const first = extendSpeakerOrder(new Map(), ['a', 'b']);
    expect(extendSpeakerOrder(first, ['b', 'a'])).toBe(first);
  });

  it('일곱 번째부터는 색을 다시 쓴다', () => {
    const map = order('a', 'b', 'c', 'd', 'e', 'f', 'g');

    expect(speakerColor('g', map)).toEqual(speakerColor('a', map));
  });

  it('명단에 없는 사람은 subject로 정해 늘 같은 색이다', () => {
    const empty = order();

    expect(speakerColor('stranger', empty)).toEqual(
      speakerColor('stranger', empty),
    );
    expect(SPEAKER_COLORS).toContainEqual(speakerColor('stranger', empty));
  });

  it('말풍선·아바타·이름이 한 사람 안에서 같은 색 계열이다', () => {
    for (const color of SPEAKER_COLORS) {
      const hue = /(blue|emerald|orange|purple|pink|cyan)/.exec(
        color.name,
      )?.[1];
      expect(color.avatar).toContain(hue);
      expect(color.bubble).toContain(hue);
    }
  });
});
