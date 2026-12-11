import { describe, expect, it } from 'vitest';

import {
  collabThreadMessagesPath,
  historyQuery,
  threadMessagesPath,
} from './config';

describe('이력 조회 경로(이슈 #190·#480)', () => {
  it('조건이 없으면 쿼리 없이 전부 받는 경로다', () => {
    expect(historyQuery()).toBe('');
    expect(threadMessagesPath('t1')).toBe('/api/threads/t1/messages');
  });

  it('afterSeq는 따라잡기, limit·beforeSeq는 나눠 받기다', () => {
    expect(historyQuery(5)).toBe('?afterSeq=5');
    expect(historyQuery(undefined, { limit: 50 })).toBe('?limit=50');
    expect(historyQuery(undefined, { beforeSeq: 40, limit: 50 })).toBe(
      '?beforeSeq=40&limit=50',
    );
  });

  it('두 방 종류의 경로가 같은 쿼리를 쓴다', () => {
    expect(
      threadMessagesPath('t1', undefined, { beforeSeq: 9, limit: 20 }),
    ).toBe('/api/threads/t1/messages?beforeSeq=9&limit=20');
    expect(
      collabThreadMessagesPath('t1', undefined, { beforeSeq: 9, limit: 20 }),
    ).toBe('/api/collab/threads/t1/messages?beforeSeq=9&limit=20');
  });
});
