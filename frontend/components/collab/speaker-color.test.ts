import { describe, expect, it } from 'vitest';
import { SPEAKER_COLORS, speakerColor } from './speaker-color';

const order = (...subjects: string[]) =>
  new Map(subjects.map((subject, index) => [subject, index]));

describe('speakerColor', () => {
  it('명단 순서대로 나눠 주어 여섯 명까지는 서로 다른 색이다', () => {
    const subjects = ['a', 'b', 'c', 'd', 'e', 'f'];
    const map = order(...subjects);

    const bubbles = subjects.map((s) => speakerColor(s, map).bubble);

    expect(new Set(bubbles).size).toBe(6);
  });

  it('새로 들어온 사람이 명단 뒤에 붙어도 이미 있던 사람의 색은 그대로다', () => {
    const before = speakerColor('b', order('a', 'b'));
    const after = speakerColor('b', order('a', 'b', 'c'));

    expect(after).toEqual(before);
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
