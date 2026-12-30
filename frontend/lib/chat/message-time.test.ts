import { describe, expect, it } from 'vitest';
import {
  dayDividerLabel,
  formatClockTime,
  formatDayLabel,
  formatShortDay,
  isSameMinute,
} from './message-time';

const KST = 'Asia/Seoul';

describe('formatClockTime', () => {
  it('오전·오후 12시간제로 보인다', () => {
    expect(formatClockTime('2026-10-16T05:41:07Z', KST)).toBe('오후 2:41');
    expect(formatClockTime('2026-10-16T00:05:00Z', KST)).toBe('오전 9:05');
  });

  it('시각을 모르거나 읽을 수 없으면 null이다', () => {
    expect(formatClockTime(null, KST)).toBeNull();
    expect(formatClockTime(undefined, KST)).toBeNull();
    expect(formatClockTime('어제', KST)).toBeNull();
  });

  it('보는 사람의 시간대로 바꾼다', () => {
    expect(formatClockTime('2026-10-16T05:41:07Z', 'UTC')).toBe('오전 5:41');
  });
});

describe('isSameMinute', () => {
  it('초가 달라도 같은 분이면 참이다', () => {
    expect(isSameMinute('2026-10-16T05:41:00Z', '2026-10-16T05:41:59Z')).toBe(
      true,
    );
  });

  it('몇 초 차이라도 분이 바뀌거나, 시각만 같고 날짜가 다르면 거짓이다', () => {
    expect(isSameMinute('2026-10-16T05:41:59Z', '2026-10-16T05:42:00Z')).toBe(
      false,
    );
    expect(isSameMinute('2026-10-15T05:41:00Z', '2026-10-16T05:41:00Z')).toBe(
      false,
    );
  });

  it('하나라도 시각을 모르면 거짓이다', () => {
    expect(isSameMinute(null, '2026-10-16T05:41:00Z')).toBe(false);
    expect(isSameMinute(null, null)).toBe(false);
    expect(isSameMinute('어제', '어제')).toBe(false);
  });
});

describe('formatDayLabel', () => {
  it('연·월·일·요일로 보인다', () => {
    expect(formatDayLabel('2026-10-16T05:41:07Z', KST)).toBe(
      '2026년 10월 16일 금요일',
    );
  });
});

describe('formatShortDay', () => {
  it('보는 사람의 날짜로 달과 날만 보인다', () => {
    expect(formatShortDay('2026-12-29T16:00:00Z', KST)).toBe('12-30');
    expect(formatShortDay('어제', KST)).toBeNull();
  });
});

describe('dayDividerLabel', () => {
  it('앞 시각이 없으면 첫 메시지 앞에 넣는다', () => {
    expect(dayDividerLabel(null, '2026-10-16T05:41:07Z', KST)).toBe(
      '2026년 10월 16일 금요일',
    );
  });

  it('같은 날이면 넣지 않는다', () => {
    expect(
      dayDividerLabel('2026-10-16T01:00:00Z', '2026-10-16T05:41:07Z', KST),
    ).toBeNull();
  });

  it('날짜가 바뀌면 넣는다 — 날짜는 보는 사람의 시간대로 가른다', () => {
    // UTC로는 같은 15일이지만 한국 시간으로는 15일 밤 11시와 16일 새벽 1시다.
    expect(
      dayDividerLabel('2026-10-15T14:00:00Z', '2026-10-15T16:00:00Z', KST),
    ).toBe('2026년 10월 16일 금요일');
    expect(
      dayDividerLabel('2026-10-15T14:00:00Z', '2026-10-15T16:00:00Z', 'UTC'),
    ).toBeNull();
  });

  it('이 메시지의 시각을 모르면 넣지 않는다', () => {
    expect(dayDividerLabel('2026-10-16T01:00:00Z', null, KST)).toBeNull();
  });
});
