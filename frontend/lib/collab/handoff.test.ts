/********************************************************
 파일명 : handoff.test.ts (lib/collab)
 설 명 : 어떤 답변을 넘길 수 있는지와, 입력창에 글을 채울 때 쓰던 글과 앞서 채운 글을 어떻게 다루는지를 본다(이슈 #547).
 *********************************************************/

import { describe, expect, it } from 'vitest';
import type { RoomMessage } from '@/lib/chat/room-state';
import { handoffDraft, handoffRefOf, withHandoffDraft } from './handoff';

const finished: RoomMessage = {
  id: 'a1',
  seq: 1,
  from: null,
  content: '재무 의견',
  streaming: false,
  terminalStatus: null,
  turnId: null,
  mine: false,
  citations: [],
  restrictedResultsOmitted: false,
  groundingNotice: null,
  agent: 'fin',
  attachments: [],
  createdAt: null,
};

describe('handoffRefOf — 넘길 수 있는 답변', () => {
  it('끝난 전문가 답변이면 그 답변을 가리킨다', () => {
    expect(handoffRefOf(finished)).toEqual({ msgId: 'a1', agent: 'fin' });
  });

  it.each<[string, Partial<RoomMessage>]>([
    ['@AI 답변', { agent: null }],
    [
      '사람 메시지',
      { agent: null, from: { subject: 'kim', displayName: '김' } },
    ],
    ['쓰는 중인 답변', { streaming: true }],
    ['중지한 답변', { terminalStatus: 'cancelled' }],
    ['거부된 답변', { terminalStatus: 'denied' }],
    ['실패한 답변', { terminalStatus: 'failed' }],
    ['빈 답변', { content: '' }],
  ])('%s은 넘기지 않는다', (_name, change) => {
    expect(handoffRefOf({ ...finished, ...change })).toBeNull();
  });
});

describe('withHandoffDraft — 입력창에 채우는 글', () => {
  const toLaw = handoffDraft('fin', 'law');
  const toSol = handoffDraft('fin', 'sol');

  it('넘겨받는 전문가의 관점으로 쓴다', () => {
    expect(withHandoffDraft('', '', toLaw, '@LAW')).toBe(
      '@LAW 위 FIN 답변을 법률 관점에서 검토해 주세요',
    );
    expect(toSol).toBe('위 FIN 답변을 종합 관점에서 검토해 주세요');
    expect(handoffDraft('law', 'fin')).toBe(
      '위 LAW 답변을 재무 관점에서 검토해 주세요',
    );
  });

  it('쓰던 글은 아래 줄에 남기고, 거기 있던 멘션은 걷어 낸다 — 섞이면 서버가 거절한다', () => {
    expect(withHandoffDraft('@SOL 예산도 봐줘', '', toLaw, '@LAW')).toBe(
      `@LAW ${toLaw}\n예산도 봐줘`,
    );
  });

  it('앞서 채운 글이 그대로면 그것만 바꾼다 — 뒤에 덧붙인 글과, 사이에 바꾼 멘션은 상관없다', () => {
    expect(
      withHandoffDraft(`@LAW ${toLaw}. 특히 3조`, toLaw, toSol, '@SOL'),
    ).toBe(`@SOL ${toSol}. 특히 3조`);
    expect(withHandoffDraft(`@AI ${toLaw}`, toLaw, toSol, '@SOL')).toBe(
      `@SOL ${toSol}`,
    );
  });

  it('앞서 채운 글을 고쳤으면 쓰던 글로 보고 남긴다', () => {
    const edited = '위 FIN 답변을 노동법 관점에서 검토해 주세요';
    expect(withHandoffDraft(`@LAW ${edited}`, toLaw, toSol, '@SOL')).toBe(
      `@SOL ${toSol}\n${edited}`,
    );
  });
});
