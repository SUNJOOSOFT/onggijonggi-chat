import type { RoomMessage } from '@/lib/chat/room-state';
import { describe, expect, it } from 'vitest';
import { resolveReplyQuote } from './reply-quote';

const message = (over: Partial<RoomMessage>): RoomMessage =>
  ({
    id: 'x',
    seq: 1,
    from: { subject: 'kim', displayName: '김' },
    content: '',
    streaming: false,
    terminalStatus: null,
    turnId: null,
    mine: false,
    citations: [],
    restrictedResultsOmitted: false,
    groundingNotice: null,
    agent: null,
    attachments: [],
    createdAt: null,
    askedMsgId: null,
    ...over,
  }) as RoomMessage;

describe('resolveReplyQuote', () => {
  const question = message({ id: 'q', content: '@AI  첫   질문' });

  it('응한 메시지가 있으면 바로 아래에 붙은 답변에도 인용한다', () => {
    const answer = message({ id: 'a', from: null, askedMsgId: 'q' });

    expect(resolveReplyQuote(answer, new Map([['q', question]]))).toEqual({
      author: '김',
      text: '첫 질문',
    });
  });

  it('응한 메시지가 없거나 사람 메시지면 인용하지 않는다', () => {
    const noAsked = message({ id: 'a', from: null });
    const human = message({ id: 'h', askedMsgId: 'q' });

    expect(resolveReplyQuote(noAsked, new Map())).toBeUndefined();
    expect(resolveReplyQuote(human, new Map())).toBeUndefined();
  });

  it('원문이 불러온 범위 밖이면 null(대체 문구)이다', () => {
    const answer = message({ id: 'a', from: null, askedMsgId: 'old' });

    expect(resolveReplyQuote(answer, new Map())).toBeNull();
  });
});
