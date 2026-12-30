import type { Citation } from '@/lib/api/chat';
import type { ThreadMessageItem } from '@/lib/api/thread-history';
import type {
  ChatAnswerFrame,
  MessageAttachment,
  PresenceParticipant,
  WsFrame,
} from '@/lib/transport/frames';
import { describe, expect, it } from 'vitest';
import {
  type RoomMessage,
  type RoomState,
  applyFrame,
  applyHistory,
  applyHistoryPage,
  applyOlderHistory,
  catchUpCursor,
  clearLiveProgress,
  clearRoomError,
  dismissNotice,
  historyCursor,
  initialRoomState,
  isApprovalNotice,
  isAskPending,
  isForbidden,
  isMembershipNotice,
  isNotice,
  markAsked,
} from './room-state';

const THREAD = 'thread-1';

/** subject를 받아 그 사람을 만든다. 표시 이름은 subject에서 파생시켜 둘이 섞이면 눈에 띄게 한다. */
function person(subject: string): PresenceParticipant {
  return { subject, displayName: `${subject} 님` };
}

function join(subject: string): WsFrame {
  return { type: 'presence.join', threadId: THREAD, ...person(subject) };
}

function leave(subject: string): WsFrame {
  return { type: 'presence.leave', threadId: THREAD, ...person(subject) };
}

function snapshot(...subjects: string[]): WsFrame {
  return {
    type: 'presence.snapshot',
    threadId: THREAD,
    participants: subjects.map(person),
  };
}

/** 프레임마다 새 msgId를 준다 — 서버가 메시지마다 다른 id를 싣는 것과 같다(이슈 #190). */
let frameCounter = 0;

function say(
  from: string,
  content: string,
  msgId?: string,
  seq?: number,
  attachments: MessageAttachment[] = [],
): WsFrame {
  frameCounter += 1;
  return {
    type: 'chat.message',
    threadId: THREAD,
    msgId: msgId ?? `msg-${frameCounter}`,
    clientMsgId: null,
    turnId: null,
    seq: seq ?? frameCounter,
    from,
    fromDisplayName: `${from} 님`,
    content,
    attachments,
  };
}

function notice(
  severity: 'warning' | 'info',
  code: string,
  message: string,
): WsFrame {
  return {
    type: 'system.notice',
    threadId: THREAD,
    severity,
    code,
    message,
    traceId: `trace-${code}`,
  };
}

function answer(
  delta: string,
  status: 'streaming' | 'done' | 'cancelled' | 'denied' | 'failed',
  metadata: {
    citations?: Citation[];
    restrictedResultsOmitted?: boolean;
    /** 같은 턴의 패킷은 같은 msgId를 단다. 턴을 나누고 싶을 때만 다른 값을 준다. */
    msgId?: string;
    groundingNotice?: ChatAnswerFrame['groundingNotice'];
    agent?: ChatAnswerFrame['agent'];
    turnId?: string | null;
  } = {},
): WsFrame {
  return {
    type: 'chat.answer',
    threadId: THREAD,
    msgId: metadata.msgId ?? 'agent-msg-1',
    turnId: metadata.turnId ?? null,
    model: 'm',
    seq: 1000,
    delta,
    citations: metadata.citations ?? [],
    restrictedResultsOmitted: metadata.restrictedResultsOmitted ?? false,
    status,
    groundingNotice: metadata.groundingNotice ?? null,
    agent: metadata.agent ?? null,
  };
}

/** 참가자가 되거나 빠진 변경. 서버는 이 변경마다 입퇴장 줄을 남기고 그 msgId·seq를 싣는다. */
function membershipChanged(
  action: 'INVITED' | 'REMOVED',
  subject: string,
  msgId: string,
  seq: number,
): WsFrame {
  return {
    type: 'participant.changed',
    threadId: THREAD,
    action,
    ...person(subject),
    msgId,
    seq,
  };
}

/** 승인 요청이 생기거나 처리된 사건. 서버는 사건마다 승인 줄을 남기고 그 msgId·seq를 싣는다. */
function approvalChanged(
  event: string,
  msgId: string | null,
  seq: number | null,
  originMsgId: string | null = 'orig-1',
  reason: string | null = null,
): WsFrame {
  return {
    type: 'approval.changed',
    threadId: THREAD,
    approvalId: 'apv-1',
    event,
    requesterSubject: 'sujin',
    requesterDisplayName: 'sujin 님',
    targetSubject: 'minho',
    targetDisplayName: 'minho 님',
    msgId,
    seq,
    originMsgId,
    reason,
  };
}

/** 입퇴장 시스템 라인을 뺀 사람·AI 메시지만. 대화 쪽을 보는 테스트가 쓴다. */
function chats(state: RoomState): RoomMessage[] {
  return state.messages.filter(
    (entry): entry is RoomMessage => !isNotice(entry),
  );
}

/** 프레임을 순서대로 접는다 — 테스트가 화면 없이 대화 한 판을 재현하는 방법이다. */
function fold(
  frames: WsFrame[],
  from: RoomState = initialRoomState,
): RoomState {
  return frames.reduce(applyFrame, from);
}

describe('applyFrame - presence.join', () => {
  it('입장 순서대로 참여자를 쌓는다', () => {
    const state = fold([join('sujin'), join('minho')]);
    expect(state.participants).toEqual([person('sujin'), person('minho')]);
  });

  it('같은 사람의 join이 두 번 와도 한 번만 센다', () => {
    const state = fold([join('sujin'), join('minho'), join('sujin')]);
    expect(state.participants).toEqual([person('sujin'), person('minho')]);
  });
});

describe('applyFrame - presence.snapshot', () => {
  it('붙는 순간 받은 명단으로 목록을 채운다 (본인 포함)', () => {
    // 서버가 보내는 명단에는 본인이 들어 있다 — 자기 입장은 자기가 받지 않기 때문이다.
    const state = fold([snapshot('sujin', 'minho')]);
    expect(state.participants).toEqual([person('sujin'), person('minho')]);
  });

  it('재연결로 다시 오면 그 사이 놓친 입퇴장까지 한 번에 맞춘다', () => {
    const state = fold([
      snapshot('sujin', 'minho'),
      snapshot('minho', 'jiwoo'),
    ]);
    expect(state.participants).toEqual([person('minho'), person('jiwoo')]);
  });

  it('명단에 이미 있는 사람의 join이 뒤이어 와도 한 번만 두고, 흐름에 줄을 남기지 않는다', () => {
    // 서버는 입장 통보를 받기 시작한 뒤에 명단을 뜨므로, 그 사이에 들어온 사람은 명단과 join 둘 다로 온다.
    const state = fold([snapshot('sujin', 'minho'), join('minho')]);
    expect(state.participants).toEqual([person('sujin'), person('minho')]);
    expect(state.messages).toEqual([]);
  });

  it('명단 뒤에 도착한 입퇴장을 이어서 반영한다', () => {
    const state = fold([
      snapshot('sujin', 'minho'),
      join('jiwoo'),
      leave('sujin'),
    ]);
    expect(state.participants).toEqual([person('minho'), person('jiwoo')]);
  });
});

describe('applyFrame - presence.leave', () => {
  it('나간 사람을 목록에서 지운다', () => {
    const state = fold([join('sujin'), join('minho'), leave('sujin')]);
    expect(state.participants).toEqual([person('minho')]);
  });

  it('목록에 없는 사람의 퇴장은 아무것도 바꾸지 않는다', () => {
    // 스냅샷을 못 받아 존재를 모르던 사람의 퇴장이 도착할 수 있다(#26 코멘트).
    const state = fold([join('sujin'), leave('minho')]);
    expect(state.participants).toEqual([person('sujin')]);
  });

  it('나갔다 다시 들어오면 맨 뒤에 붙는다', () => {
    const state = fold([
      join('sujin'),
      join('minho'),
      leave('sujin'),
      join('sujin'),
    ]);
    expect(state.participants).toEqual([person('minho'), person('sujin')]);
  });

  it('참여자만 건드리고 대화 메시지는 남긴다', () => {
    const state = fold([
      join('sujin'),
      say('sujin', '먼저 가볼게요'),
      leave('sujin'),
    ]);
    expect(state.participants).toEqual([]);
    expect(chats(state)).toHaveLength(1);
  });
});

describe('applyFrame - 입퇴장 줄', () => {
  it('접속·해제는 흐름에 줄을 남기지 않는다 — 방 목록과 방을 오가는 것은 입퇴장이 아니다', () => {
    const state = fold([
      join('sujin'),
      say('sujin', '안녕하세요'),
      leave('sujin'),
    ]);
    expect(state.messages).toHaveLength(1);
    expect(chats(state)).toHaveLength(1);
  });

  it('명단(스냅샷)은 줄을 만들지 않는다 — 상태이지 사건이 아니다', () => {
    const state = fold([snapshot('sujin', 'minho')]);
    expect(state.messages).toEqual([]);
    expect(state.participants).toEqual([person('sujin'), person('minho')]);
  });

  it('참가자가 되거나 빠지면 서버가 남긴 줄을 seq 자리에 넣는다', () => {
    const state = fold([
      say('sujin', '먼저', 'a', 1),
      say('sujin', '나중', 'c', 3),
      membershipChanged('INVITED', 'minho', 'j', 2),
      membershipChanged('REMOVED', 'minho', 'l', 4),
    ]);
    expect(state.messages.map((entry) => entry.id)).toEqual([
      'a',
      'j',
      'c',
      'l',
    ]);
    expect(state.messages[1]).toEqual({
      id: 'j',
      createdAt: null,
      seq: 2,
      event: 'join',
      participant: person('minho'),
    });
    expect(state.messages[3]).toEqual({
      id: 'l',
      createdAt: null,
      seq: 4,
      event: 'leave',
      participant: person('minho'),
    });
  });

  it('줄을 남기지 않은 변경(초대 대기 등)은 흐름을 건드리지 않는다', () => {
    const before = fold([say('sujin', '안녕하세요')]);
    const after = applyFrame(before, {
      type: 'participant.changed',
      threadId: THREAD,
      action: 'INVITE_PENDING',
      ...person('minho'),
      msgId: null,
      seq: null,
    });
    expect(after).toBe(before);
  });

  it('같은 줄이 이력과 실시간으로 겹쳐 와도 한 번만 남는다', () => {
    const live = fold([membershipChanged('INVITED', 'minho', 'j', 2)]);
    const state = applyFrame(
      live,
      membershipChanged('INVITED', 'minho', 'j', 2),
    );
    expect(state.messages).toHaveLength(1);
  });

  it('실시간 줄은 커서를 밀지 않는다 — 그보다 작은 seq의 대화가 아직 오는 중일 수 있다', () => {
    const state = fold([
      say('sujin', '먼저', 'a', 1),
      membershipChanged('INVITED', 'minho', 'j', 5),
    ]);
    expect(state.lastSeq).toBe(1);
  });

  it('입퇴장 줄이 흐르는 AI 답변을 끊지 않는다', () => {
    const state = fold([
      answer('요약을 ', 'streaming'),
      membershipChanged('INVITED', 'minho', 'j', 1001),
      answer('시작합니다', 'done'),
    ]);
    expect(chats(state)).toHaveLength(1);
    expect(chats(state)[0].content).toBe('요약을 시작합니다');
    expect(isMembershipNotice(state.messages[1])).toBe(true);
  });
});

describe('applyFrame - approval.changed', () => {
  it('서버가 남긴 승인 줄을 seq 자리에 넣는다', () => {
    const state = fold([
      say('sujin', '먼저', 'a', 1),
      say('sujin', '나중', 'c', 3),
      approvalChanged('REQUESTED', 'r', 2),
    ]);
    expect(state.messages.map((entry) => entry.id)).toEqual(['a', 'r', 'c']);
    expect(state.messages[1]).toEqual({
      id: 'r',
      createdAt: null,
      seq: 2,
      approvalId: 'apv-1',
      event: 'requested',
      requester: person('sujin'),
      target: person('minho'),
      originMsgId: 'orig-1',
      reason: null,
    });
    expect(isApprovalNotice(state.messages[1])).toBe(true);
    expect(isMembershipNotice(state.messages[1])).toBe(false);
  });

  it('원글 id와 반려 사유를 줄에 싣는다', () => {
    const state = fold([
      approvalChanged('REJECTED', 'q', 3, 'orig-2', '3번 항목 근거가 없다'),
    ]);
    expect(state.messages[0]).toMatchObject({
      event: 'rejected',
      originMsgId: 'orig-2',
      reason: '3번 항목 근거가 없다',
    });
  });

  it('승인·반려 줄은 각각 approved·rejected가 된다', () => {
    const state = fold([
      approvalChanged('APPROVED', 'p', 2),
      approvalChanged('REJECTED', 'q', 3),
    ]);
    expect(
      state.messages.map((entry) => 'event' in entry && entry.event),
    ).toEqual(['approved', 'rejected']);
  });

  it('줄을 남기지 못했거나 모르는 사건이면 흐름을 건드리지 않는다', () => {
    const before = fold([say('sujin', '안녕하세요')]);
    expect(applyFrame(before, approvalChanged('REQUESTED', null, null))).toBe(
      before,
    );
    expect(applyFrame(before, approvalChanged('EXPIRED', 'x', 9))).toBe(before);
  });

  it('같은 줄이 이력과 실시간으로 겹쳐 와도 한 번만 남고 커서는 밀지 않는다', () => {
    const state = fold([
      say('sujin', '먼저', 'a', 1),
      approvalChanged('REQUESTED', 'r', 5),
      approvalChanged('REQUESTED', 'r', 5),
    ]);
    expect(state.messages).toHaveLength(2);
    expect(state.lastSeq).toBe(1);
  });

  it('승인 줄이 흐르는 AI 답변을 끊지 않는다', () => {
    const state = fold([
      answer('요약을 ', 'streaming'),
      approvalChanged('REQUESTED', 'r', 1001),
      answer('시작합니다', 'done'),
    ]);
    expect(chats(state)).toHaveLength(1);
    expect(chats(state)[0].content).toBe('요약을 시작합니다');
  });
});

describe('applyFrame - chat.message', () => {
  it('보낸 사람을 함께 남긴다', () => {
    const state = fold([
      say('sujin', '이 계약서 확인 부탁해요', 'msg-sujin-1'),
    ]);
    expect(state.messages).toEqual([
      {
        id: 'msg-sujin-1',
        clientMsgId: null,
        seq: expect.any(Number),
        from: person('sujin'),
        content: '이 계약서 확인 부탁해요',
        streaming: false,
        terminalStatus: null,
        turnId: null,
        mine: false,
        citations: [],
        restrictedResultsOmitted: false,
        groundingNotice: null,
        agent: null,
        attachments: [],
        askable: false,
        handoff: null,
        createdAt: null,
      },
    ]);
  });

  it('다시 보내 돌려받은 처음의 에코는, 그 뒤에 온 대화 앞에 둔다(이슈 #564)', () => {
    const state = fold([
      say('minho', '먼저 한 말', 'm1', 1),
      say('minho', '나중에 한 말', 'm3', 3),
      say('sujin', '에코를 놓친 말', 'm2', 2),
    ]);
    expect(state.messages.map((entry) => entry.id)).toEqual(['m1', 'm2', 'm3']);
    expect(state.lastSeq).toBe(3);
  });

  it('프레임이 실은 생성 시각을 남긴다(이슈 #417)', () => {
    const frame = {
      ...say('sujin', '안녕하세요', 'msg-t'),
      createdAt: '2026-10-16T05:41:07Z',
    } as WsFrame;
    expect(fold([frame]).messages[0]).toMatchObject({
      createdAt: '2026-10-16T05:41:07Z',
    });
  });
});

describe('applyFrame - chat.answer', () => {
  it('여러 패킷을 말풍선 하나로 잇고 done에서 멈춘다', () => {
    const state = fold([
      answer('제12조에 ', 'streaming'),
      answer('따르면 ', 'streaming'),
      answer('상한은 10%입니다.', 'done'),
    ]);

    expect(state.messages).toHaveLength(1);
    expect(state.messages[0]).toMatchObject({
      from: null,
      content: '제12조에 따르면 상한은 10%입니다.',
      streaming: false,
      terminalStatus: null,
    });
  });

  it('다른 턴의 답변은 새 말풍선이 된다', () => {
    // 예전에는 "앞 답변이 끝났는지"로 갈랐다. 이제 프레임이 턴 식별자(msgId)를 들고 오므로
    // 그 값으로 가른다(이슈 #190) — 턴이 겹쳐 도착해도 섞이지 않는다.
    const state = fold([
      answer('첫 답변', 'done'),
      answer('두 번째 답변', 'done', { msgId: 'agent-msg-2' }),
    ]);
    expect(chats(state).map((m) => m.content)).toEqual([
      '첫 답변',
      '두 번째 답변',
    ]);
  });

  it('내용이 없는 패킷으로 빈 말풍선을 만들지 않는다', () => {
    // delta 없이 status만 알리는 패킷도 계약상 유효하다(frames.ts).
    expect(fold([answer('', 'streaming')]).messages).toEqual([]);
  });

  it('답변이 흐르는 중에 다른 사람이 말해도 한 말풍선으로 잇는다', () => {
    // 협업방에서는 흔한 순서다. 맨 끝만 보고 이어붙이면 답변이 둘로 갈린다(PR #80 리뷰).
    const state = fold([
      answer('제12조에 ', 'streaming'),
      say('minho', '저도 그거 궁금했어요', undefined, 1001),
      answer('따르면 10%입니다.', 'done'),
    ]);

    expect(chats(state).map((m) => m.from)).toEqual([null, person('minho')]);
    expect(state.messages[0]).toMatchObject({
      content: '제12조에 따르면 10%입니다.',
      streaming: false,
      terminalStatus: null,
    });
  });

  it('사람 메시지 뒤에 오면 그 메시지에 섞이지 않는다', () => {
    const state = fold([say('sujin', '@AI 요약해줘'), answer('요약', 'done')]);
    expect(chats(state).map((m) => m.from)).toEqual([person('sujin'), null]);
  });

  it('토큰보다 먼저 온 citations를 답변에 누적하고 docId 중복은 최신 값으로 바꾼다', () => {
    const first = {
      docId: 'd1',
      title: '초안',
      snippet: '첫 발췌',
      score: 0.5,
    };
    const updated = {
      docId: 'd1',
      title: '최종',
      snippet: '갱신 발췌',
      score: 0.9,
    };
    const second = {
      docId: 'd2',
      title: '추가',
      snippet: '둘째 발췌',
      score: 0.7,
    };

    const state = fold([
      answer('', 'streaming', { citations: [first] }),
      answer('답변', 'streaming', {
        citations: [updated, second],
        restrictedResultsOmitted: true,
      }),
      answer('', 'done'),
    ]);

    expect(state.messages).toHaveLength(1);
    expect(state.messages[0]).toMatchObject({
      content: '답변',
      streaming: false,
      terminalStatus: null,
      citations: [updated, second],
      restrictedResultsOmitted: true,
    });
  });
});

describe('applyFrame - chat.answer 근거 합치기(이슈 #401)', () => {
  it('같은 문서의 청크 여러 개를 모두 남긴다', () => {
    const chunk = (chunkId: string): Citation => ({
      docId: 'd1',
      title: '규정.pdf',
      snippet: chunkId,
      score: 0.8,
      chunkId,
    });

    const state = fold([
      answer('답', 'streaming'),
      answer('', 'done', { citations: [chunk('d1:1:0'), chunk('d1:2:0')] }),
    ]);

    expect(chats(state)[0].citations.map((c) => c.chunkId)).toEqual([
      'd1:1:0',
      'd1:2:0',
    ]);
  });

  it('docId가 없는 웹 출처는 주소로 가린다', () => {
    const web = (url: string): Citation => ({
      kind: 'WEB',
      docId: null,
      title: url,
      snippet: '',
      score: 0,
      url,
    });

    const state = fold([
      answer('답', 'streaming'),
      answer('', 'done', {
        citations: [web('https://a.com/'), web('https://b.com/')],
      }),
    ]);

    expect(chats(state)[0].citations.map((c) => c.url)).toEqual([
      'https://a.com/',
      'https://b.com/',
    ]);
  });

  it('방 대화 출처는 메시지마다 하나씩 남고, 끝 프레임이 다시 와도 겹치지 않는다(이슈 #531)', () => {
    const said = (msgId: string): Citation => ({
      kind: 'CONVERSATION',
      docId: null,
      title: '12/24 09:00 황정민 대리',
      snippet: msgId,
      score: 0,
      msgId,
    });
    const done = answer('', 'done', { citations: [said('m1'), said('m2')] });

    const state = fold([answer('답', 'streaming'), done, done]);

    expect(chats(state)[0].citations.map((c) => c.msgId)).toEqual(['m1', 'm2']);
  });
});

describe('applyFrame - chat.answer의 중지·거부(이슈 #162, §3.2)', () => {
  it('취소는 흐름을 끝내고 사유를 남긴다', () => {
    const state = fold([
      answer('쓰다 만 답', 'streaming'),
      answer('', 'cancelled'),
    ]);
    expect(chats(state)[0]).toMatchObject({
      content: '쓰다 만 답',
      streaming: false,
      terminalStatus: 'cancelled',
    });
  });

  it('거부도 같은 자리에 남는다', () => {
    const state = fold([answer('', 'streaming', { citations: [] })]);
    // streaming 빈 패킷은 말풍선을 만들지 않으므로 아직 아무것도 없다.
    expect(chats(state)).toHaveLength(0);
    expect(chats(fold([answer('', 'denied')]))[0]).toMatchObject({
      streaming: false,
      terminalStatus: 'denied',
    });
  });

  it('본문이 비어도 말풍선을 만든다 — 없으면 중지된 사실이 사라진다', () => {
    // DENIED는 언제나 본문이 비고, 즉시 취소도 조각이 하나도 오지 않는다. 빈 패킷 필터가
    // 이것까지 걸러 버리면 화면에는 아무 일도 없었던 것처럼 보인다.
    const state = fold([answer('', 'cancelled')]);
    expect(chats(state)).toHaveLength(1);
    expect(chats(state)[0].content).toBe('');
  });

  it('평범하게 끝난 답변은 사유를 남기지 않는다', () => {
    const state = fold([answer('다 썼다', 'done')]);
    expect(chats(state)[0]).toMatchObject({
      streaming: false,
      terminalStatus: null,
    });
  });
});

describe('applyFrame - chat.answer의 groundingNotice(이슈 #353)', () => {
  it('근거를 못 찾았다는 안내가 delta 없이 와도 빈 말풍선을 버리지 않는다', () => {
    const state = fold([
      answer('', 'streaming', { groundingNotice: 'no_evidence' }),
    ]);
    expect(chats(state)[0]).toMatchObject({ groundingNotice: 'no_evidence' });
  });

  it('검색 실패 안내는 근거 없음 안내와 구분된다', () => {
    const state = fold([
      answer('일반 지식으로 답합니다', 'done', {
        groundingNotice: 'unavailable',
      }),
    ]);
    expect(chats(state)[0]).toMatchObject({ groundingNotice: 'unavailable' });
  });

  // 방 문서에서 못 찾은 뒤 서류철에서 찾는 일이 있다(이슈 #537). 서버는 프레임마다 지금의 안내를 싣는다.
  it('안내는 나중에 온 프레임의 것을 따른다', () => {
    const looking = answer('서류철도 찾아볼게요. ', 'streaming', {
      groundingNotice: 'no_evidence',
    });
    expect(
      chats(fold([looking, answer('기준은 500만 원이다', 'done')]))[0],
    ).toMatchObject({ groundingNotice: null });
    expect(
      chats(
        fold([looking, answer('', 'done', { groundingNotice: 'unavailable' })]),
      )[0],
    ).toMatchObject({ groundingNotice: 'unavailable' });
  });

  it('근거를 찾은 답변은 안내가 없다', () => {
    const state = fold([answer('근거 있음', 'done')]);
    expect(chats(state)[0]).toMatchObject({ groundingNotice: null });
  });
});

describe('applyFrame - error', () => {
  it('FORBIDDEN은 방 접근 거부로 읽는다', () => {
    const state = fold([
      {
        type: 'error',
        threadId: THREAD,
        code: 'FORBIDDEN',
        message: '이 방에 접근할 수 없습니다.',
        traceId: 'trace-1',
      },
    ]);
    expect(isForbidden(state.error)).toBe(true);
    expect(state.error?.message).toBe('이 작업을 수행할 권한이 없어요.');
    expect(state.error?.traceId).toBe('trace-1');
  });

  it('그 밖의 오류는 접근 거부가 아니다', () => {
    const state = fold([
      {
        type: 'error',
        threadId: null,
        code: 'RATE_LIMITED',
        message: '요청이 많습니다.',
        traceId: 'trace-2',
      },
    ]);
    expect(isForbidden(state.error)).toBe(false);
    expect(state.error?.code).toBe('RATE_LIMITED');
  });

  it.each([
    ['AI_MENTION_MIXED', '@AI는 다른 전문가와 함께 부를 수 없어요.'],
    ['TOO_MANY_AGENTS', '한 메시지에 부를 수 있는 전문가 수를 넘었어요.'],
  ])(
    '거절된 멘션(%s)은 이유를 알리고, 흐르고 있는 답변은 그대로 둔다(이슈 #548)',
    (code, message) => {
      const state = fold([
        answer('부분 답변', 'streaming'),
        { type: 'error', threadId: THREAD, code, message: 'm', traceId: 't' },
      ]);
      expect(state.error?.message).toBe(message);
      expect(state.messages.at(-1)).toMatchObject({ streaming: true });
    },
  );

  it('AI 종결 오류만 오면(실패 프레임을 모르는 옛 서버) 흐름만 끝낸다 — msgId가 없어 실패로 단정하지 않는다', () => {
    const state = fold([
      answer('부분 답변', 'streaming'),
      {
        type: 'error',
        threadId: THREAD,
        code: 'MODEL_UNAVAILABLE',
        message: '모델 오류',
        traceId: 'trace-ai',
      },
    ]);

    expect(state.messages[0]).toMatchObject({
      content: '부분 답변',
      streaming: false,
      terminalStatus: null,
    });
  });

  it('턴 시간 제한 초과도 종결 오류다 — 흐름을 끝내고 시간 초과 문구를 띄운다(이슈 #389)', () => {
    const state = fold([
      answer('부분 답변', 'streaming'),
      {
        type: 'error',
        threadId: THREAD,
        code: 'AI_TURN_TIMEOUT',
        message: '응답 시간 제한을 넘었습니다.',
        traceId: 'trace-ai',
      },
    ]);

    expect(state.messages[0]).toMatchObject({
      content: '부분 답변',
      streaming: false,
      terminalStatus: null,
    });
    expect(state.error?.message).toBe(
      '답변이 시간 제한을 넘겨 중단됐어요. 질문을 나눠서 다시 요청해 주세요.',
    );
  });

  it('도구를 실행하지 못한 호출문 답변도 종결 오류다 — 흐름을 끝내고 다시 보내라는 문구를 띄운다(이슈 #441)', () => {
    const state = fold([
      answer('부분 답변', 'streaming'),
      {
        type: 'error',
        threadId: THREAD,
        code: 'AI_TOOL_CALL_NOT_EXECUTED',
        message: 'AI가 도구를 실행하지 못하고 호출문만 답했습니다.',
        traceId: 'trace-ai',
      },
    ]);

    expect(state.messages[0]).toMatchObject({ streaming: false });
    expect(state.error?.message).toBe(
      '모델이 도구를 실행하지 못하고 호출문만 답했어요. 같은 질문을 다시 보내 주세요.',
    );
  });

  it('비종결 오류는 진행 중 AI 답변을 끝내지 않고 알림만 닫을 수 있다', () => {
    const state = fold([
      answer('진행 중', 'streaming'),
      {
        type: 'error',
        threadId: THREAD,
        code: 'MESSAGE_DELIVERY_FAILED',
        message: '전달 실패',
        traceId: 'trace-local',
      },
    ]);

    expect(chats(state)[0].streaming).toBe(true);
    expect(state.error?.message).toBe(
      'AI 요청이 취소됐어요. 잠시 후 다시 요청해 주세요. 대화에 보이지 않는 메시지도 다시 보내 주세요.',
    );
    expect(clearRoomError(state).error).toBeNull();
  });
});

describe('applyFrame', () => {
  it('받은 상태를 바꾸지 않는다', () => {
    const before = fold([join('sujin')]);
    const snapshot = structuredClone(before);
    applyFrame(before, say('sujin', '안녕하세요'));
    expect(before).toEqual(snapshot);
  });
});

describe('system.notice(#29)', () => {
  it('warning 알림은 방 위에 남는다', () => {
    const state = fold([
      notice('warning', 'RISKY_CONTENT', '검토가 필요합니다.'),
    ]);
    expect(state.notices).toEqual([
      {
        code: 'RISKY_CONTENT',
        message: '검토가 필요합니다.',
        traceId: 'trace-RISKY_CONTENT',
      },
    ]);
  });

  // 배치가 30초마다 도는 계약(#27)이라 같은 사유가 되풀이해 온다 — 쌓이면 방을 덮는다.
  it('같은 code가 또 오면 쌓이지 않고 그 자리에서 갈아끼운다', () => {
    const state = fold([
      notice('warning', 'RISKY_CONTENT', '첫 번째'),
      notice('warning', 'OTHER', '다른 사유'),
      notice('warning', 'RISKY_CONTENT', '두 번째'),
    ]);
    expect(state.notices.map((item) => item.message)).toEqual([
      '두 번째',
      '다른 사유',
    ]);
  });

  // 토스트로 지나가는 안내라 훅이 띄운다 — 배너 자리를 차지하면 안 된다.
  it('info 알림은 상태에 남지 않는다', () => {
    const state = fold([
      notice('info', 'TOKEN_BUDGET_LOW', '한도가 가깝습니다.'),
    ]);
    expect(state.notices).toEqual([]);
  });

  it('알림을 닫으면 그 code만 사라진다', () => {
    const state = fold([
      notice('warning', 'RISKY_CONTENT', '검토가 필요합니다.'),
      notice('warning', 'OTHER', '다른 사유'),
    ]);
    expect(dismissNotice(state, 'RISKY_CONTENT').notices).toEqual([
      { code: 'OTHER', message: '다른 사유', traceId: 'trace-OTHER' },
    ]);
  });

  it('없는 code를 닫으면 상태를 그대로 둔다', () => {
    const state = fold([
      notice('warning', 'RISKY_CONTENT', '검토가 필요합니다.'),
    ]);
    expect(dismissNotice(state, 'NONE')).toBe(state);
  });

  it('문구가 비어 오면 빈 배너 대신 대체 문구를 남긴다', () => {
    const state = fold([notice('warning', 'RISKY_CONTENT', '')]);
    expect(state.notices[0].message).toBe('확인이 필요한 알림이 도착했습니다.');
  });

  it('알림은 메시지 흐름을 건드리지 않는다', () => {
    const state = fold([
      say('sujin', '안녕하세요'),
      notice('warning', 'RISKY_CONTENT', '검토가 필요합니다.'),
    ]);
    expect(state.messages).toHaveLength(1);
  });
  it('participant.changed는 접속자 상태를 건드리지 않는다', () => {
    // 명단(REST)과 접속자(presence)는 다른 목록이다 — 이 프레임은 시트 재조회 신호일 뿐이다.
    const before = applyFrame(initialRoomState, {
      type: 'presence.snapshot',
      threadId: 'room-1',
      participants: [{ subject: 'sub-1', displayName: '나' }],
    });

    const after = applyFrame(before, {
      type: 'participant.changed',
      threadId: 'room-1',
      action: 'INVITE_PENDING',
      subject: 'sub-2',
      displayName: '초대된 사람',
      msgId: null,
      seq: null,
    });

    expect(after).toBe(before);
  });
});
describe('applyHistory - 방 진입 시 과거 대화(#190)', () => {
  const historyItem = (
    id: string,
    seq: number,
    content: string,
    overrides: Partial<ThreadMessageItem> = {},
  ): ThreadMessageItem => ({
    id,
    seq,
    athKind: 'HUMAN',
    status: 'COMPLETE',
    content,
    authorSubject: 'sujin',
    authorDisplayName: 'sujin 님',
    createdAt: '2026-09-10T01:00:00Z',
    completedAt: '2026-09-10T01:00:00Z',
    attachments: [],
    ...overrides,
  });

  it('seq 순서로 흐름 앞에 붙인다', () => {
    const state = applyHistory(initialRoomState, [
      historyItem('b', 5, '나중'),
      historyItem('a', 1, '먼저'),
    ]);
    expect(chats(state).map((m) => m.content)).toEqual(['먼저', '나중']);
  });

  it('중지·거부된 답변은 사유까지 복원한다 — 방을 다시 열어도 표시가 남아야 한다', () => {
    const state = applyHistory(initialRoomState, [
      historyItem('a', 1, '쓰다 만 답', {
        athKind: 'AGENT',
        status: 'CANCELLED',
      }),
      historyItem('b', 2, '', { athKind: 'AGENT', status: 'DENIED' }),
    ]);
    expect(chats(state).map((m) => m.terminalStatus)).toEqual([
      'cancelled',
      'denied',
    ]);
  });

  it('저장된 근거(방 문서·웹 출처)를 복원하고, 없으면 빈 배열이다(이슈 #401)', () => {
    const document: Citation = {
      kind: 'DOCUMENT',
      docId: 'd1',
      title: '규정.pdf',
      snippet: '발췌',
      score: 0.9,
      chunkId: 'd1:1:0',
    };
    const web: Citation = {
      kind: 'WEB',
      docId: null,
      title: 'Guides',
      snippet: '요약',
      score: 0,
      url: 'https://spring.io/guides',
      query: '스프링',
      read: true,
    };
    const state = applyHistory(initialRoomState, [
      historyItem('a', 1, '답', {
        athKind: 'AGENT',
        citations: [document, web],
      }),
      historyItem('b', 2, '질문'),
    ]);
    expect(chats(state).map((m) => m.citations)).toEqual([[document, web], []]);
  });

  it('FAILED는 빈 본문이어도 실패로 남긴다 — 자리를 비운 사이 실패한 답을 돌아와 알 수 있게(이슈 #413 결정 8)', () => {
    const state = applyHistory(initialRoomState, [
      historyItem('a', 1, '', { athKind: 'AGENT', status: 'FAILED' }),
    ]);
    expect(chats(state)).toHaveLength(1);
    expect(chats(state)[0].terminalStatus).toBe('failed');
  });

  it('seq가 띄엄띄엄해도 그대로 받는다 — 블록 예약이 남긴 구멍이다', () => {
    const state = applyHistory(initialRoomState, [
      historyItem('a', 0, '하나'),
      historyItem('b', 97, '둘'),
    ]);
    expect(chats(state).map((m) => m.seq)).toEqual([0, 97]);
  });

  it('이미 WS로 받은 메시지는 msgId로 걸러 두 번 그리지 않는다', () => {
    const live = fold([say('sujin', '실시간으로 먼저 왔다', 'dup-1')]);
    const state = applyHistory(live, [
      historyItem('dup-1', 3, '실시간으로 먼저 왔다'),
    ]);
    expect(chats(state)).toHaveLength(1);
  });

  it('이력이 실시간보다 앞에 온다', () => {
    const live = fold([say('sujin', '방금 말', 'live-1')]);
    const state = applyHistory(live, [historyItem('old-1', 0, '예전 말')]);
    expect(chats(state).map((m) => m.content)).toEqual(['예전 말', '방금 말']);
  });

  it('AGENT는 보낸 사람 없이 AI 답변으로 남는다', () => {
    const state = applyHistory(initialRoomState, [
      historyItem('a', 0, '답변입니다', {
        athKind: 'AGENT',
        authorSubject: null,
        authorDisplayName: null,
      }),
    ]);
    expect(chats(state)[0].from).toBeNull();
  });

  it('아직 안 채워진 빈 예약 행(PENDING)은 빈 말풍선을 만들지 않는다', () => {
    const state = applyHistory(initialRoomState, [
      historyItem('a', 0, '', { athKind: 'AGENT', status: 'PENDING' }),
    ]);
    expect(state.messages).toEqual([]);
  });

  it('SYSTEM은 그리지 않는다 — 사람도 AI도 아닌 줄을 이 화면이 표현하지 못한다', () => {
    const state = applyHistory(initialRoomState, [
      historyItem('a', 0, '위험 표현이 감지되었습니다', { athKind: 'SYSTEM' }),
    ]);
    expect(state.messages).toEqual([]);
  });

  it('SYSTEM이어도 입퇴장 줄은 seq 자리에 그린다', () => {
    const state = applyHistory(initialRoomState, [
      historyItem('b', 2, '나중 말'),
      historyItem('j', 1, '', {
        athKind: 'SYSTEM',
        authorSubject: null,
        authorDisplayName: null,
        membership: {
          event: 'JOINED',
          subject: 'minho',
          displayName: 'minho 님',
        },
      }),
      historyItem('a', 0, '예전 말'),
    ]);
    expect(state.messages.map((entry) => entry.id)).toEqual(['a', 'j', 'b']);
    expect(state.messages[1]).toEqual({
      id: 'j',
      createdAt: '2026-09-10T01:00:00Z',
      seq: 1,
      event: 'join',
      participant: person('minho'),
    });
  });

  it('SYSTEM이어도 승인 줄은 seq 자리에 그린다', () => {
    const approval = (
      id: string,
      seq: number,
      event: string,
    ): ThreadMessageItem =>
      historyItem(id, seq, '', {
        athKind: 'SYSTEM',
        authorSubject: null,
        authorDisplayName: null,
        approval: {
          event,
          approvalId: 'apv-1',
          requesterSubject: 'sujin',
          requesterDisplayName: 'sujin 님',
          targetSubject: 'minho',
          targetDisplayName: 'minho 님',
          originMsgId: 'orig-1',
          reason: null,
        },
      });
    const state = applyHistory(initialRoomState, [
      historyItem('b', 3, '나중 말'),
      approval('r', 1, 'REQUESTED'),
      approval('x', 2, 'EXPIRED'),
      historyItem('a', 0, '예전 말'),
    ]);
    // 모르는 사건(EXPIRED)은 그리지 않는다.
    expect(state.messages.map((entry) => entry.id)).toEqual(['a', 'r', 'b']);
    expect(state.messages[1]).toEqual({
      id: 'r',
      createdAt: '2026-09-10T01:00:00Z',
      seq: 1,
      approvalId: 'apv-1',
      event: 'requested',
      requester: person('sujin'),
      target: person('minho'),
      originMsgId: 'orig-1',
      reason: null,
    });
    // 건너뛴 줄도 커서는 지나친다.
    expect(state.lastSeq).toBe(3);
  });

  it('원글 id·반려 사유가 생기기 전에 저장된 승인 줄은 둘 다 null로 읽는다', () => {
    const state = applyHistory(initialRoomState, [
      historyItem('r', 1, '', {
        athKind: 'SYSTEM',
        authorSubject: null,
        authorDisplayName: null,
        approval: {
          event: 'REQUESTED',
          approvalId: 'apv-1',
          requesterSubject: 'sujin',
          requesterDisplayName: 'sujin 님',
          targetSubject: 'minho',
          targetDisplayName: 'minho 님',
        },
      }),
    ]);
    expect(state.messages[0]).toMatchObject({
      event: 'requested',
      originMsgId: null,
      reason: null,
    });
  });

  it('첨부만 보낸 메시지는 본문이 비어도 첨부와 함께 남는다', () => {
    const attachment = { id: 'f1', fileName: '규정.pdf' };
    const state = applyHistory(initialRoomState, [
      historyItem('a', 0, '', { attachments: [attachment] }),
    ]);
    expect(chats(state).map((m) => m.attachments)).toEqual([[attachment]]);
  });
});

describe('applyFrame - 첨부', () => {
  it('chat.message의 첨부를 메시지에 남긴다', () => {
    const attachment = { id: 'f1', fileName: '규정.pdf' };
    const state = fold([say('sujin', '요약해줘', 'm1', 1, [attachment])]);
    expect(chats(state)[0].attachments).toEqual([attachment]);
  });
});

describe('재접속 따라잡기 커서(#190)', () => {
  const item = (
    id: string,
    seq: number,
    content: string,
    overrides: Partial<ThreadMessageItem> = {},
  ): ThreadMessageItem => ({
    id,
    seq,
    athKind: 'HUMAN',
    status: 'COMPLETE',
    content,
    authorSubject: 'sujin',
    authorDisplayName: 'sujin 님',
    createdAt: '2026-09-10T01:00:00Z',
    completedAt: '2026-09-10T01:00:00Z',
    attachments: [],
    ...overrides,
  });

  it('아직 아무것도 못 받았으면 커서가 없다', () => {
    expect(initialRoomState.lastSeq).toBeNull();
  });

  it('실시간으로 받은 메시지가 커서를 민다', () => {
    const state = fold([say('sujin', '안녕', 'live-1', 42)]);
    expect(state.lastSeq).toBe(42);
  });

  it('이력을 받아도 커서가 가장 큰 seq로 간다', () => {
    const state = applyHistory(initialRoomState, [
      item('a', 3, '먼저'),
      item('b', 11, '나중'),
    ]);
    expect(state.lastSeq).toBe(11);
  });

  it('그리지 않은 줄(SYSTEM)도 커서는 지나친다 — 다음 따라잡기가 또 받으면 안 된다', () => {
    const state = applyHistory(initialRoomState, [
      item('sys', 7, '위험 감지', { athKind: 'SYSTEM' }),
    ]);
    expect(state.messages).toEqual([]);
    expect(state.lastSeq).toBe(7);
  });

  it('커서는 뒤로 가지 않는다', () => {
    const ahead = applyHistory(initialRoomState, [item('a', 20, '먼 미래')]);
    const behind = applyHistory(ahead, [item('b', 5, '과거')]);
    expect(behind.lastSeq).toBe(20);
  });

  it('따라잡은 메시지는 흐름 끝에 붙는다 — 이력보다 새것이다', () => {
    const entered = applyHistory(initialRoomState, [item('old', 0, '예전 말')]);
    const caughtUp = applyHistory(entered, [item('gap', 9, '끊긴 동안의 말')]);
    expect(chats(caughtUp).map((m) => m.content)).toEqual([
      '예전 말',
      '끊긴 동안의 말',
    ]);
  });

  it('따라잡기가 이미 받은 것과 겹쳐도 한 번만 남는다', () => {
    const live = fold([say('sujin', '이미 받은 말', 'dup-9', 9)]);
    const caughtUp = applyHistory(live, [
      item('dup-9', 9, '이미 받은 말'),
      item('new-10', 10, '못 받았던 말'),
    ]);
    expect(chats(caughtUp).map((m) => m.content)).toEqual([
      '이미 받은 말',
      '못 받았던 말',
    ]);
  });

  it('seq가 띄엄띄엄해도 따라잡기가 멈추지 않는다 — 구멍은 기다리지 않는다', () => {
    const entered = applyHistory(initialRoomState, [item('a', 0, '하나')]);
    const caughtUp = applyHistory(entered, [item('b', 97, '둘')]);
    expect(chats(caughtUp).map((m) => m.seq)).toEqual([0, 97]);
    expect(caughtUp.lastSeq).toBe(97);
  });
});

describe('applyFrame - chat.activity(이슈 #397)', () => {
  function activity(
    active: boolean,
    kind = 'WEB_SEARCH',
    target: string | null = '서울 날씨',
    msgId = 'agent-msg-1',
    agent: 'sol' | 'fin' | 'law' | null = null,
  ): WsFrame {
    return {
      type: 'chat.activity',
      threadId: THREAD,
      msgId,
      turnId: null,
      kind,
      target,
      active,
      agent,
    };
  }

  it('역할 에이전트를 함께 들어, 협업방 AI 자리에 그 이름을 쓸 수 있다', () => {
    const state = fold([
      activity(true, 'WEB_SEARCH', '환율', 'agent-msg-1', 'fin'),
    ]);
    expect(state.activity?.agent).toBe('fin');
  });

  it('같은 턴의 다음 도구 시작은 흐르는 답변이 있어도 표시를 바꾼다', () => {
    const state = fold([
      answer('먼저 찾아볼게요', 'streaming'),
      activity(true, 'WEB_FETCH', 'https://example.org'),
    ]);
    expect(state.activity?.kind).toBe('WEB_FETCH');
  });

  it('시작하면 들고, 끝나면 지운다', () => {
    const started = fold([activity(true)]);
    expect(started.activity).toEqual({
      msgId: 'agent-msg-1',
      kind: 'WEB_SEARCH',
      target: '서울 날씨',
      agent: null,
    });
    expect(fold([activity(false)], started).activity).toBeNull();
  });

  it('다음 도구가 시작하면 그 도구로 바뀐다 — 지금 도는 것만 둔다', () => {
    const state = fold([
      activity(true, 'DOCUMENT_SEARCH', '연장근로'),
      activity(false, 'DOCUMENT_SEARCH', '연장근로'),
      activity(true, 'DOCUMENT_REVISE', '규정.docx'),
    ]);
    expect(state.activity?.kind).toBe('DOCUMENT_REVISE');
    expect(state.activity?.target).toBe('규정.docx');
  });

  it('다른 턴의 끝 알림은 무시한다', () => {
    const state = fold([
      activity(true),
      activity(false, 'WEB_SEARCH', null, 'agent-msg-2'),
    ]);
    expect(state.activity?.msgId).toBe('agent-msg-1');
  });

  it('그 턴의 답변이 끝나면(완료·중지) 함께 지운다', () => {
    expect(
      fold([activity(true), answer('답', 'streaming')]).activity,
    ).not.toBeNull();
    expect(fold([activity(true), answer('', 'done')]).activity).toBeNull();
    expect(fold([activity(true), answer('', 'cancelled')]).activity).toBeNull();
  });

  it('종결 오류는 답변 말풍선이 없어도 지운다', () => {
    const state = fold([
      activity(true),
      {
        type: 'error',
        threadId: THREAD,
        code: 'MODEL_UNAVAILABLE',
        message: 'm',
        traceId: 't',
      },
    ]);
    expect(state.activity).toBeNull();
  });

  it('내 요청 하나가 실패했다는 오류는 남이 부른 답변의 진행 표시와 말풍선을 끝내지 않는다', () => {
    const failed: WsFrame = {
      type: 'error',
      threadId: THREAD,
      code: 'INTERNAL_ERROR',
      message: 'm',
      traceId: 't',
    };
    const preparing = fold([activity(true), failed]);
    expect(preparing.activity).not.toBeNull();
    expect(preparing.error?.code).toBe('INTERNAL_ERROR');
    expect(
      chats(fold([answer('흐르는 답', 'streaming'), failed]))[0].streaming,
    ).toBe(true);
  });

  it('다른 턴의 답변 종료는 지금 표시를 지우지 않는다', () => {
    expect(
      fold([activity(true), answer('', 'done', { msgId: 'agent-msg-2' })])
        .activity?.msgId,
    ).toBe('agent-msg-1');
    expect(
      fold([activity(true), answer('', 'cancelled', { msgId: 'agent-msg-2' })])
        .activity?.msgId,
    ).toBe('agent-msg-1');
  });

  it('거부로 끝나도 지운다', () => {
    expect(fold([activity(true), answer('', 'denied')]).activity).toBeNull();
  });

  it('종결이 아닌 오류는 표시를 그대로 둔다', () => {
    const state = fold([
      activity(true),
      {
        type: 'error',
        threadId: THREAD,
        code: 'RATE_LIMITED',
        message: 'm',
        traceId: 't',
      },
    ]);
    expect(state.activity?.msgId).toBe('agent-msg-1');
  });

  it('이미 끝난 답변의 늦은 시작은 받지 않는다', () => {
    const state = fold([
      answer('답', 'streaming'),
      answer('', 'done'),
      activity(true),
    ]);
    expect(state.activity).toBeNull();
  });

  it('말풍선 없이 시작한 표시는 첫 조각에도 남고, 그 턴이 끝나면 지워진다', () => {
    const streaming = fold([activity(true), answer('첫 조각', 'streaming')]);
    expect(streaming.activity?.msgId).toBe('agent-msg-1');
    expect(fold([answer('', 'done')], streaming).activity).toBeNull();
  });

  it('입장·명단 프레임은 표시를 건드리지 않는다', () => {
    const state = fold([
      activity(true),
      {
        type: 'presence.snapshot',
        threadId: THREAD,
        participants: [],
      },
    ]);
    expect(state.activity?.msgId).toBe('agent-msg-1');
  });

  it('연결이 끊기면 clearLiveProgress로 지운다', () => {
    expect(clearLiveProgress(fold([activity(true)])).activity).toBeNull();
    expect(clearLiveProgress(initialRoomState)).toBe(initialRoomState);
  });
});

describe('applyFrame - 앞 답변을 기다리는 요청(이슈 #551)', () => {
  function queued(
    turnId: string | null,
    status: 'queued' | 'cancelled' = 'queued',
    agent: 'sol' | 'fin' | 'law' | null = null,
  ): WsFrame {
    return {
      type: 'chat.queued',
      threadId: THREAD,
      turnId,
      status,
      agent,
      askedMsgId: null,
    };
  }

  function thinking(msgId: string, turnId: string | null): WsFrame {
    return {
      type: 'chat.activity',
      threadId: THREAD,
      msgId,
      turnId,
      kind: 'THINKING',
      target: null,
      active: true,
      agent: null,
    };
  }

  function error(code: string): WsFrame {
    return {
      type: 'error',
      threadId: THREAD,
      code,
      message: 'm',
      traceId: 't',
    };
  }

  const waitingTurns = (state: RoomState) =>
    state.waiting.map((entry) => entry.turnId);

  it('요청마다 온 순서대로 따로 두고, 같은 요청이 또 와도 하나다', () => {
    const state = fold([
      thinking('a1', 't1'),
      queued('t2', 'queued', 'fin'),
      queued('t3', 'queued', 'law'),
      queued('t2', 'queued', 'fin'),
    ]);
    expect(state.waiting).toEqual([
      { turnId: 't2', agent: 'fin' },
      { turnId: 't3', agent: 'law' },
    ]);
    expect(state.activity?.msgId).toBe('a1');
  });

  it('차례가 되면(THINKING) 그 요청만 빠지고 준비 중으로 바뀐다', () => {
    const state = fold([
      thinking('a1', 't1'),
      queued('t2'),
      queued('t3'),
      answer('', 'done', { msgId: 'a1', turnId: 't1' }),
      thinking('a2', 't2'),
    ]);
    expect(waitingTurns(state)).toEqual(['t3']);
    expect(state.activity?.msgId).toBe('a2');
  });

  it('시작 알림을 못 받았어도 그 턴의 답변이 오면 빠진다', () => {
    expect(
      waitingTurns(
        fold([
          queued('t2'),
          answer('답', 'streaming', { msgId: 'a2', turnId: 't2' }),
        ]),
      ),
    ).toEqual([]);
    // 글자 없이 끝난 답도 같다 — 빈 조각은 말풍선을 만들지 않지만 대기는 끝났다.
    expect(
      waitingTurns(
        fold([
          queued('t2'),
          answer('', 'streaming', { msgId: 'a2', turnId: 't2' }),
        ]),
      ),
    ).toEqual([]);
  });

  it('시작 전에 취소되면 그 요청만 빠진다', () => {
    expect(
      waitingTurns(
        fold([queued('t2'), queued('t3'), queued('t2', 'cancelled')]),
      ),
    ).toEqual(['t3']);
  });

  it('앞 답변이 실패해도(끝 프레임·종결 오류) 기다리는 요청은 남는다', () => {
    const state = fold([
      thinking('a1', 't1'),
      queued('t2'),
      queued('t3'),
      answer('', 'failed', { msgId: 'a1', turnId: 't1' }),
      error('MODEL_UNAVAILABLE'),
    ]);
    expect(waitingTurns(state)).toEqual(['t2', 't3']);
    expect(state.activity).toBeNull();
  });

  it('방의 AI 작업이 통째로 닫혔다는 오류에서는 모두 지우고, 같은 코드의 알림에서는 지우지 않는다', () => {
    expect(
      waitingTurns(
        fold([queued('t2'), queued('t3'), error('MESSAGE_DELIVERY_FAILED')]),
      ),
    ).toEqual([]);
    expect(
      waitingTurns(
        fold([
          queued('t2'),
          {
            type: 'system.notice',
            threadId: THREAD,
            severity: 'warning',
            code: 'MESSAGE_DELIVERY_FAILED',
            message: '메시지를 저장하지 못했습니다.',
            traceId: 't',
          },
        ]),
      ),
    ).toEqual(['t2']);
  });

  it('이미 시작했거나 취소된 요청의 늦은 "기다리는 중"은 받지 않는다 — 방에 들어올 때 받는 모습은 다른 길로 온다', () => {
    expect(
      waitingTurns(fold([queued('t2', 'cancelled'), queued('t2')])),
    ).toEqual([]);
    expect(waitingTurns(fold([thinking('a2', 't2'), queued('t2')]))).toEqual(
      [],
    );
    expect(
      waitingTurns(
        fold([
          answer('답', 'streaming', { msgId: 'a2', turnId: 't2' }),
          answer('', 'done', { msgId: 'a2', turnId: 't2' }),
          queued('t2'),
        ]),
      ),
    ).toEqual([]);
  });

  describe('"AI에게 묻기"로 보냈다는 표시(이슈 #556)', () => {
    const askedAbout = (state: RoomState) => [...state.asked.keys()];
    const twoAsked = markAsked(
      markAsked(initialRoomState, 'm1', 't1'),
      'm2',
      't2',
    );

    it('취소되면 그 턴으로 물은 메시지만 풀고, 차례를 기다리거나 시작한 것은 그대로 둔다', () => {
      expect(
        askedAbout(
          fold([queued('t1'), thinking('a1', 't1'), queued('t2')], twoAsked),
        ),
      ).toEqual(['m1', 'm2']);
      expect(askedAbout(fold([queued('t1', 'cancelled')], twoAsked))).toEqual([
        'm2',
      ]);
      // 다른 사람의 취소나 누구의 것인지 모르는 취소로는 풀지 않는다.
      expect(
        fold([queued('t9', 'cancelled'), queued(null, 'cancelled')], twoAsked)
          .asked,
      ).toBe(twoAsked.asked);
    });

    it('방이 닫혔다는 오류만으로는 풀지 않는다 — 취소된 것은 하나씩 알려 오고, 그 뒤 새로 물은 것은 살아 있다', () => {
      expect(
        askedAbout(
          fold(
            [queued('t1', 'cancelled'), error('MESSAGE_DELIVERY_FAILED')],
            twoAsked,
          ),
        ),
      ).toEqual(['m2']);
    });

    const refused = (code: string, traceId: string): WsFrame => ({
      type: 'error',
      threadId: THREAD,
      code,
      message: '',
      traceId,
    });

    it.each(['RATE_LIMITED', 'THREAD_LOCKED', 'NOT_FOUND', 'INTERNAL_ERROR'])(
      '거절되면(%s) 그 턴으로 물은 메시지만 푼다(이슈 #558)',
      (code) => {
        expect(askedAbout(fold([refused(code, 't1')], twoAsked))).toEqual([
          'm2',
        ]);
        expect(fold([refused(code, '다른 일')], twoAsked).asked).toBe(
          twoAsked.asked,
        );
      },
    );

    it('시작한 뒤의 오류로는 풀지 않는다 — 실패한 답변도 물은 것으로 친다(이슈 #558)', () => {
      expect(
        askedAbout(
          fold(
            [thinking('a1', 't1'), refused('MODEL_UNAVAILABLE', 't1')],
            twoAsked,
          ),
        ),
      ).toEqual(['m1', 'm2']);
    });

    it('이미 물은 메시지라서 거절됐으면 풀지 않는다(이슈 #558)', () => {
      expect(
        askedAbout(fold([refused('ALREADY_ASKED', 't1')], twoAsked)),
      ).toEqual(['m1', 'm2']);
    });

    describe('물은 뒤 신호가 끊기면(이슈 #558)', () => {
      const dropped = clearLiveProgress(twoAsked);
      const hidden = (state: RoomState, caughtUp: boolean) =>
        ['m1', 'm2'].filter((id) => isAskPending(state, id, caughtUp));

      it('끊긴 사이의 이력을 받기 전에는 감추고, 받은 뒤에도 서버가 말하지 않으면 푼다', () => {
        expect(hidden(twoAsked, true)).toEqual(['m1', 'm2']);
        expect(hidden(dropped, false)).toEqual(['m1', 'm2']);
        expect(hidden(dropped, true)).toEqual([]);
      });

      it('아직 차례를 기다리거나 답변을 만들고 있으면 감춘다 — 도구가 끝나고 글자가 나오기 전에도', () => {
        const waiting = fold([queued('t1')], dropped);
        expect(hidden(waiting, true)).toEqual(['m1']);

        const started = fold([thinking('a1', 't1')], waiting);
        expect(hidden(started, true)).toEqual(['m1']);
        const search = (active: boolean): WsFrame => ({
          type: 'chat.activity',
          threadId: THREAD,
          msgId: 'a1',
          turnId: 't1',
          kind: 'WEB_SEARCH',
          target: null,
          active,
          agent: null,
        });
        const toolEnded = fold([search(true), search(false)], started);
        expect(toolEnded.activity).toBeNull();
        expect(hidden(toolEnded, true)).toEqual(['m1']);
        expect(hidden(clearLiveProgress(toolEnded), true)).toEqual(['m1']);
      });

      it('기다린다고 들은 뒤 또 끊겨도 다시 확인한다', () => {
        const again = clearLiveProgress(fold([queued('t1')], dropped));
        expect(hidden(again, true)).toEqual([]);
        expect(hidden(fold([queued('t1')], again), true)).toEqual(['m1']);
      });

      it('다시 연결된 뒤 물은 것은 그대로 감춘다', () => {
        expect(hidden(markAsked(dropped, 'm1', 't3'), true)).toEqual(['m1']);
      });
    });

    it('다시 물은 뒤에 온 앞 턴의 늦은 취소로는 풀지 않는다', () => {
      const askedAgain = markAsked(twoAsked, 'm1', 't3');
      expect(askedAbout(fold([queued('t1', 'cancelled')], askedAgain))).toEqual(
        ['m1', 'm2'],
      );
      expect(askedAbout(fold([queued('t3', 'cancelled')], askedAgain))).toEqual(
        ['m2'],
      );
    });
  });

  it('누구의 것인지 알 수 없는 요청(turnId 없음)은 두지 않는다 — 지울 신호를 맞춰 볼 수 없다', () => {
    expect(fold([queued(null)]).waiting).toEqual([]);
  });

  it('옛 서버의 프레임(agent 없음)도 기본 AI로 둔다', () => {
    const state = fold([
      { type: 'chat.queued', threadId: THREAD, turnId: 't2', status: 'queued' },
    ]);
    expect(state.waiting).toEqual([{ turnId: 't2', agent: null }]);
  });

  it('연결이 끊기면 모두 지우고, 다시 받은 모습으로 채운다', () => {
    const cleared = clearLiveProgress(
      fold([thinking('a1', 't1'), queued('t2'), queued('t3')]),
    );
    expect(cleared.waiting).toEqual([]);
    expect(cleared.activity).toBeNull();
    // 끊긴 사이 t2가 시작됐다면 서버는 t3만 다시 보낸다.
    const back = fold([thinking('a2', 't2'), queued('t3')], cleared);
    expect(waitingTurns(back)).toEqual(['t3']);
    expect(back.activity?.msgId).toBe('a2');
  });

  it('답변 조각이 이어질 때는 대기 상태를 새로 만들지 않는다', () => {
    const first = fold([
      queued('t3'),
      answer('답', 'streaming', { msgId: 'a2', turnId: 't2' }),
    ]);
    const next = fold(
      [answer('변', 'streaming', { msgId: 'a2', turnId: 't2' })],
      first,
    );
    expect(next.waiting).toBe(first.waiting);
    expect(next.leftQueue).toBe(first.leftQueue);
  });
});

/**
 * AI 턴이 연결과 떨어진 뒤(이슈 #413) 답변을 이어 받는 규칙 — 조각 위치(offset)·전체 내용(content)·받는 사람별 mine,
 * 실패 표시, 끊긴 사이 끝난 답의 마무리, 따라잡기 커서.
 */
describe('#413 답변 이어 받기', () => {
  const at = (
    delta: string,
    offset: number | null,
    extra: Partial<ChatAnswerFrame> = {},
  ): WsFrame => ({
    ...(answer(delta, 'streaming') as ChatAnswerFrame),
    offset,
    ...extra,
  });
  const content = (frame: RoomState) =>
    (chats(frame)[0] as RoomMessage).content;
  const historyRow = (
    id: string,
    seq: number,
    body: string,
    overrides: Partial<ThreadMessageItem> = {},
  ): ThreadMessageItem => ({
    id,
    seq,
    athKind: 'AGENT',
    status: 'COMPLETE',
    content: body,
    authorSubject: null,
    authorDisplayName: null,
    createdAt: '2026-10-19T01:00:00Z',
    completedAt: '2026-10-19T01:00:00Z',
    attachments: [],
    ...overrides,
  });

  it('들어올 때 받은 지금까지 내용(content)과 겹치는 조각은 위치로 잘라 붙인다 — 글자가 중복되지 않는다', () => {
    const state = fold([
      at('', null, { content: '안녕하세' }),
      at('하세', 2),
      at('세요', 3),
      at('!', 5),
    ]);
    expect(content(state)).toBe('안녕하세요!');
  });

  it('빈틈 뒤 조각을 먼저 받아도 들고 있다가, 늦게 온 지금까지 내용이 앞을 채우면 이어 붙인다 — 그 뒤 조각도 계속 흐른다', () => {
    // 들어올 때 받는 지금까지 내용('안녕', 길이 2)보다 그 뒤 방 프레임이 먼저 왔다.
    const state = fold([
      at('하', 2),
      at('세요', 3),
      at('', null, { content: '안녕' }),
      at('!', 5),
    ]);
    expect(content(state)).toBe('안녕하세요!');
    expect(chats(state)[0].heldChunks).toBeUndefined();
  });

  it('이미 가진 범위의 조각은 버리고, 빈틈이 메워지지 않으면 끝 프레임의 전체 내용이 메운다', () => {
    const gap = fold([at('안녕', 0), at('요', 4)]);
    expect(content(gap)).toBe('안녕');
    const old = fold([at('안녕', 0), at('녕', 1)]);
    expect(content(old)).toBe('안녕');
    const done = applyFrame(gap, {
      ...(answer('', 'done') as ChatAnswerFrame),
      content: '안녕하세요',
    });
    expect(content(done)).toBe('안녕하세요');
    expect(chats(done)[0].streaming).toBe(false);
  });

  it('위치가 없는 조각(옛 서버)은 예전처럼 이어 붙이고, 지금 것보다 짧은 content는 늦게 온 것이라 무시한다', () => {
    const state = fold([
      at('안녕', null),
      at('하세요', null),
      at('', null, { content: '안' }),
    ]);
    expect(content(state)).toBe('안녕하세요');
  });

  it('끝난 말풍선은 늦게 온 streaming 프레임이 다시 열지 않는다 — 들어올 때 내용과 방 프레임은 순서가 섞여 온다', () => {
    const state = fold([
      at('안녕', 0),
      { ...(answer('', 'done') as ChatAnswerFrame), content: '안녕하세요' },
      at('', null, { content: '안녕하' }),
    ]);
    expect(chats(state)[0]).toMatchObject({
      content: '안녕하세요',
      streaming: false,
    });
  });

  it('협업방 중지도 cancelled다 — 받은 내용과 "중지됨"이 남는다', () => {
    const state = fold([
      at('부분', 0),
      { ...(answer('', 'cancelled') as ChatAnswerFrame), content: '부분' },
    ]);
    expect(chats(state)[0]).toMatchObject({
      content: '부분',
      terminalStatus: 'cancelled',
      streaming: false,
    });
  });

  it('실패는 그 msgId의 failed 끝 프레임으로 온다 — 받은 조각을 비우고 실패로 끝내며, 뒤따른 오류 프레임은 배너만 띄운다', () => {
    const state = fold([
      at('부분', 0, { msgId: 'mine-turn' }),
      {
        ...(answer('', 'failed', { msgId: 'mine-turn' }) as ChatAnswerFrame),
        content: '',
      },
      {
        type: 'error',
        threadId: THREAD,
        code: 'MODEL_UNAVAILABLE',
        message: '모델 오류',
        traceId: 'trace-ai',
      },
    ]);
    expect(chats(state)[0]).toMatchObject({
      content: '',
      streaming: false,
      terminalStatus: 'failed',
    });
    expect(state.error?.code).toBe('MODEL_UNAVAILABLE');
    // 첫 글자 전에 실패해도 말풍선이 생겨 실패가 보인다.
    const early = fold([
      { ...(answer('', 'failed') as ChatAnswerFrame), content: '' },
    ]);
    expect(chats(early)[0].terminalStatus).toBe('failed');
  });

  it('끝난 말풍선의 상태는 늦게 온 끝 프레임이 바꾸지 않는다 — 더 긴 최종 내용만 받는다', () => {
    const cancelled = fold([
      at('부분', 0),
      { ...(answer('', 'cancelled') as ChatAnswerFrame), content: '부분' },
      { ...(answer('', 'done') as ChatAnswerFrame), content: '부분과 더' },
    ]);
    expect(chats(cancelled)[0]).toMatchObject({
      content: '부분과 더',
      terminalStatus: 'cancelled',
    });
    const failed = fold([
      { ...(answer('', 'failed') as ChatAnswerFrame), content: '' },
      { ...(answer('', 'done') as ChatAnswerFrame), content: '되살아난 글' },
    ]);
    expect(chats(failed)[0]).toMatchObject({
      content: '',
      terminalStatus: 'failed',
    });
  });

  it('mine은 서버가 받는 사람마다 채운 값이고, 한 번 내 것이면 남는다', () => {
    const state = fold([
      at('', null, { content: '안녕', mine: true }),
      at('하세요', 2, { mine: null }),
    ]);
    expect(chats(state)[0].mine).toBe(true);
    expect(chats(fold([at('남의 답', 0, { mine: false })]))[0].mine).toBe(
      false,
    );
  });

  it('들어올 때 받은 답 말풍선은 이력으로 먼저 그린 뒤의 대기 질문보다 앞(seq 자리)에 놓인다', () => {
    const base = applyHistory(initialRoomState, [
      historyRow('q1', 1, '첫 질문', {
        athKind: 'HUMAN',
        authorSubject: 'sujin',
      }),
      historyRow('a1', 2, '', { status: 'PENDING', completedAt: null }),
      historyRow('q2', 3, '둘째 질문', {
        athKind: 'HUMAN',
        authorSubject: 'sujin',
      }),
    ]);
    const state = applyFrame(base, {
      ...(answer('', 'streaming', { msgId: 'a1' }) as ChatAnswerFrame),
      seq: 2,
      content: '지금까지',
    });
    expect(chats(state).map((message) => message.id)).toEqual([
      'q1',
      'a1',
      'q2',
    ]);
  });

  it('첫 글자가 오면 "생각 중"(THINKING) 표시를 지우고, 도구 표시는 남긴다', () => {
    const thinking: WsFrame = {
      type: 'chat.activity',
      threadId: THREAD,
      msgId: 'agent-msg-1',
      turnId: null,
      kind: 'THINKING',
      target: null,
      active: true,
      agent: null,
    };
    expect(fold([thinking]).activity?.kind).toBe('THINKING');
    expect(fold([thinking, at('안녕', 0)]).activity).toBeNull();
    // 들어올 때 받은 "생각 중"이 첫 조각보다 늦게 와도 남지 않는다.
    expect(fold([at('안녕', 0), thinking]).activity).toBeNull();
    const tool: WsFrame = { ...thinking, kind: 'WEB_SEARCH', target: '날씨' };
    expect(fold([tool, at('안녕', 0)]).activity?.kind).toBe('WEB_SEARCH');
  });

  it('화면에서 흐르는 중인 답이 이력에서 끝나 있으면 이력의 내용·상태·근거로 마무리하고 진행 표시를 지운다', () => {
    const citation: Citation = {
      kind: 'WEB',
      title: '출처',
      snippet: '',
      score: 0,
      url: 'https://a.example/',
    };
    const streaming = fold([
      at('부분', 0),
      {
        type: 'chat.activity',
        threadId: THREAD,
        msgId: 'agent-msg-1',
        turnId: null,
        kind: 'WEB_SEARCH',
        target: null,
        active: true,
        agent: null,
      },
    ]);
    const done = applyHistory(streaming, [
      historyRow('agent-msg-1', 1000, '완성된 답', { citations: [citation] }),
    ]);
    expect(chats(done)[0]).toMatchObject({
      content: '완성된 답',
      streaming: false,
      terminalStatus: null,
      citations: [citation],
    });
    expect(done.activity).toBeNull();
    const failed = applyHistory(streaming, [
      historyRow('agent-msg-1', 1000, '', { status: 'FAILED' }),
    ]);
    expect(chats(failed)[0]).toMatchObject({
      content: '',
      streaming: false,
      terminalStatus: 'failed',
    });
    const stillRunning = applyHistory(streaming, [
      historyRow('agent-msg-1', 1000, '', {
        status: 'PENDING',
        completedAt: null,
      }),
    ]);
    expect(chats(stillRunning)[0]).toMatchObject({
      content: '부분',
      streaming: true,
    });
  });

  it('따라잡기 커서는 흐르는 AI 답변과 이력에서 PENDING이던 답변 앞에서 멈춘다 — 끊긴 사이 끝난 답을 다시 가져온다', () => {
    const streaming = fold([say('sujin', '질문', 'q'), at('부분', 0)]);
    expect(streaming.lastSeq).toBe(1000);
    expect(catchUpCursor(streaming)).toBe(999);

    const loaded = applyHistory(initialRoomState, [
      historyRow('q1', 10, '질문', {
        athKind: 'HUMAN',
        authorSubject: 'sujin',
      }),
      historyRow('a1', 11, '', { status: 'PENDING', completedAt: null }),
      historyRow('q2', 12, '다음 질문', {
        athKind: 'HUMAN',
        authorSubject: 'sujin',
      }),
    ]);
    expect(loaded.lastSeq).toBe(12);
    expect(catchUpCursor(loaded)).toBe(10);
    expect(
      historyCursor(null, [
        historyRow('a1', 11, '', { status: 'PENDING', completedAt: null }),
        historyRow('q2', 12, '다음', { athKind: 'HUMAN' }),
      ]),
    ).toBe(10);

    // 실시간으로 말풍선이 생기면 이력의 PENDING으로는 더 멈추지 않는다(흐르는 말풍선으로 멈춘다).
    const live = applyFrame(loaded, {
      ...(answer('', 'streaming', { msgId: 'a1' }) as ChatAnswerFrame),
      seq: 11,
      content: '지금까지',
    });
    expect(live.pendingAnswers).toEqual({});
    expect(catchUpCursor(live)).toBe(10);

    // 다시 가져온 행이 끝나 있으면 그 답을 그리고 더는 멈추지 않는다.
    const caughtUp = applyHistory(loaded, [historyRow('a1', 11, '완성')]);
    expect(chats(caughtUp).map((message) => message.id)).toEqual([
      'q1',
      'a1',
      'q2',
    ]);
    expect(catchUpCursor(caughtUp)).toBe(12);
  });

  it('옛 화면 방식(delta만 이어 붙이기)으로 새 서버 프레임을 받아도 글자가 두 번 보이지 않는다 — 전체 내용이 content에만 실린다(이슈 #413 결정 12)', () => {
    const frames: ChatAnswerFrame[] = [
      {
        ...(answer('', 'streaming') as ChatAnswerFrame),
        content: '지금까지',
        offset: null,
      },
      { ...(answer('더', 'streaming') as ChatAnswerFrame), offset: 4 },
      { ...(answer('', 'done') as ChatAnswerFrame), content: '지금까지더' },
    ];
    const oldScreen = frames.reduce((text, frame) => text + frame.delta, '');
    expect(oldScreen).toBe('더');
    expect(oldScreen).not.toContain('지금까지지금까지');
    expect(content(fold(frames))).toBe('지금까지더');
  });
});

describe('askedMsgId — 이 답변이 응한 사람 메시지(이슈 #486)', () => {
  it('chat.answer의 askedMsgId를 답변 메시지에 남긴다', () => {
    const frame = {
      type: 'chat.answer' as const,
      threadId: THREAD,
      msgId: 'a1',
      turnId: 't1',
      model: 'm',
      seq: 2,
      delta: '답',
      citations: [],
      restrictedResultsOmitted: false,
      status: 'streaming' as const,
      groundingNotice: null,
      agent: null,
      askedMsgId: 'm1',
    };
    const state = applyFrame(initialRoomState, frame);
    expect(chats(state)[0].askedMsgId).toBe('m1');
  });
});

describe('askable — 나중에 그대로 AI에게 물을 수 있는 내 메시지(이슈 #486)', () => {
  it('chat.message가 askable을 실어 오면 메시지에 남기고, 없으면 false다', () => {
    const asked = { ...say('sujin', '이거 요약', 'm1', 1), askable: true };
    const plain = say('sujin', '그냥 말', 'm2', 2);
    const state = applyFrame(applyFrame(initialRoomState, asked), plain);
    expect(chats(state).map((message) => message.askable)).toEqual([
      true,
      false,
    ]);
  });

  it('이력의 askable을 복원하고, 옛 서버 응답(필드 없음)은 false로 본다', () => {
    const human = (id: string, seq: number): ThreadMessageItem => ({
      id,
      seq,
      athKind: 'HUMAN',
      status: 'COMPLETE',
      content: '말',
      authorSubject: 'sujin',
      authorDisplayName: 'sujin 님',
      createdAt: '2026-09-10T01:00:00Z',
      completedAt: '2026-09-10T01:00:00Z',
      attachments: [],
    });
    const state = applyHistory(initialRoomState, [
      { ...human('a', 1), askable: true },
      human('b', 2),
    ]);
    expect(chats(state).map((message) => message.askable)).toEqual([
      true,
      false,
    ]);
  });
});

describe('handoff — 이어서 묻는 앞 답변(이슈 #547)', () => {
  const handoff = { msgId: 'a1', agent: 'fin' as const };
  const live = { ...say('sujin', '@LAW 검토', 'm1', 1), handoff };
  const stored: ThreadMessageItem = {
    id: 'm1',
    seq: 1,
    athKind: 'HUMAN',
    status: 'COMPLETE',
    content: '@LAW 검토',
    authorSubject: 'sujin',
    authorDisplayName: 'sujin 님',
    createdAt: '2026-09-10T01:00:00Z',
    completedAt: '2026-09-10T01:00:00Z',
    attachments: [],
    handoff,
  };
  const handoffs = (state: RoomState) =>
    chats(state).map((message) => message.handoff);

  it('실시간과 이력 어느 쪽이 먼저 와도 한 번만 보이고 참조가 남는다', () => {
    expect(
      handoffs(applyHistory(applyFrame(initialRoomState, live), [stored])),
    ).toEqual([handoff]);
    expect(
      handoffs(applyFrame(applyHistory(initialRoomState, [stored]), live)),
    ).toEqual([handoff]);
  });

  it('싣지 않는 옛 서버의 프레임과 이력은 null이다', () => {
    const { handoff: _omitted, ...oldItem } = stored;
    const state = applyFrame(
      applyHistory(initialRoomState, [oldItem]),
      say('sujin', '그냥 말', 'm2', 2),
    );
    expect(handoffs(state)).toEqual([null, null]);
  });
});

describe('이력 나눠 받기(이슈 #480)', () => {
  const row = (
    id: string,
    seq: number,
    overrides: Partial<ThreadMessageItem> = {},
  ): ThreadMessageItem => ({
    id,
    seq,
    athKind: 'HUMAN',
    status: 'COMPLETE',
    content: `내용 ${id}`,
    authorSubject: 'sujin',
    authorDisplayName: 'sujin 님',
    createdAt: '2026-09-10T01:00:00Z',
    completedAt: '2026-09-10T01:00:00Z',
    attachments: [],
    ...overrides,
  });

  it('요청한 건수를 꽉 채워 받았으면 더 있다고 기록하고, 가장 작은 seq를 커서로 남긴다', () => {
    const state = applyHistoryPage(
      initialRoomState,
      [row('c', 7), row('d', 8)],
      2,
    );
    expect(state.hasMoreHistory).toBe(true);
    expect(state.oldestSeq).toBe(7);
    expect(state.lastSeq).toBe(8);
  });

  it('건수를 못 채웠으면 더 없다고 본다', () => {
    const state = applyHistoryPage(initialRoomState, [row('a', 0)], 50);
    expect(state.hasMoreHistory).toBe(false);
    expect(state.oldestSeq).toBe(0);
  });

  it('그리지 않는 줄만 온 분도 커서는 지나간다 — 화면 줄 수가 아니라 서버가 준 행 수로 센다', () => {
    const state = applyHistoryPage(
      initialRoomState,
      [
        row('s1', 3, { athKind: 'SYSTEM', content: '' }),
        row('p1', 4, { athKind: 'AGENT', status: 'PENDING', content: '' }),
      ],
      2,
    );
    expect(state.messages).toEqual([]);
    expect(state.oldestSeq).toBe(3);
    expect(state.hasMoreHistory).toBe(true);
  });

  it('이전 분은 흐름 앞에 시간순으로 끼운다', () => {
    const first = applyHistoryPage(
      initialRoomState,
      [row('c', 7), row('d', 8)],
      2,
    );
    const next = applyOlderHistory(first, [row('a', 5), row('b', 6)], 2);
    expect(chats(next).map((m) => m.id)).toEqual(['a', 'b', 'c', 'd']);
    expect(next.oldestSeq).toBe(5);
    expect(next.hasMoreHistory).toBe(true);
  });

  it('이전 분이 건수보다 적으면 처음에 닿은 것이다', () => {
    const first = applyHistoryPage(initialRoomState, [row('c', 7)], 1);
    const next = applyOlderHistory(first, [row('a', 5)], 2);
    expect(next.hasMoreHistory).toBe(false);
  });

  it('이전 분은 따라잡기 커서와 만드는 중인 답변을 건드리지 않는다', () => {
    const first = applyHistoryPage(
      initialRoomState,
      [row('c', 7), row('d', 8)],
      2,
    );
    const next = applyOlderHistory(
      first,
      [row('p', 2, { athKind: 'AGENT', status: 'PENDING', content: '' })],
      2,
    );
    expect(next.lastSeq).toBe(first.lastSeq);
    expect(next.pendingAnswers).toEqual(first.pendingAnswers);
    expect(catchUpCursor(next)).toBe(catchUpCursor(first));
  });

  it('이미 흐름에 있는 줄은 다시 끼우지 않는다', () => {
    const first = applyHistoryPage(initialRoomState, [row('c', 7)], 1);
    const next = applyOlderHistory(first, [row('c', 7), row('b', 6)], 2);
    expect(chats(next).map((m) => m.id)).toEqual(['b', 'c']);
  });
});

describe('생성 시각(이슈 #417)', () => {
  const withTime = (frame: WsFrame, createdAt: string | null): WsFrame =>
    ({ ...frame, createdAt }) as WsFrame;

  it('AI 답변은 첫 프레임의 시각을 지키고 이후 프레임이 시각 없이 와도 지우지 않는다', () => {
    const state = fold([
      withTime(answer('제12조에 ', 'streaming'), '2026-10-16T05:41:07Z'),
      withTime(answer('따르면', 'streaming'), null),
      answer(' 그렇습니다', 'done'),
    ]);
    expect(chats(state)).toHaveLength(1);
    expect(chats(state)[0].createdAt).toBe('2026-10-16T05:41:07Z');
  });

  it('시각 없이 시작한 답변은 뒤에 온 프레임의 시각을 받는다', () => {
    const state = fold([
      answer('제12조에 ', 'streaming'),
      withTime(answer('따르면', 'streaming'), '2026-10-16T05:41:09Z'),
    ]);
    expect(chats(state)[0].createdAt).toBe('2026-10-16T05:41:09Z');
  });

  it('이력은 저장된 시각을 싣는다', () => {
    const state = applyHistory(initialRoomState, [
      {
        id: 'a',
        seq: 1,
        athKind: 'HUMAN',
        status: 'COMPLETE',
        content: '안녕',
        authorSubject: 'sujin',
        authorDisplayName: 'sujin 님',
        createdAt: '2026-10-16T05:41:07Z',
        completedAt: '2026-10-16T05:41:07Z',
        attachments: [],
      },
    ]);
    expect(chats(state)[0].createdAt).toBe('2026-10-16T05:41:07Z');
  });

  it('이미 실시간으로 받은 메시지는 이력이 오면 저장된 시각으로 맞춘다', () => {
    // 실시간 프레임의 시각은 저장 행을 만드는 때와 어긋날 수 있다 — 같은 메시지가 다른 분으로 보이면 안 된다.
    const live = fold([
      withTime(say('sujin', '안녕', 'msg-same'), '2026-10-16T05:41:59Z'),
    ]);
    const state = applyHistory(live, [
      {
        id: 'msg-same',
        seq: 1,
        athKind: 'HUMAN',
        status: 'COMPLETE',
        content: '안녕',
        authorSubject: 'sujin',
        authorDisplayName: 'sujin 님',
        createdAt: '2026-10-16T05:42:00Z',
        completedAt: '2026-10-16T05:42:00Z',
        attachments: [],
      },
    ]);
    expect(chats(state)).toHaveLength(1);
    expect(chats(state)[0].createdAt).toBe('2026-10-16T05:42:00Z');
  });
});

describe('입퇴장·승인 줄의 시각(이슈 #417)', () => {
  const STORED = '2026-10-16T05:41:07Z';

  it('프레임이 싣은 시각을 줄에 담는다', () => {
    const state = fold([
      { ...membershipChanged('INVITED', 'minho', 'j', 1), createdAt: STORED },
      { ...approvalChanged('REQUESTED', 'r', 2), createdAt: STORED },
    ] as WsFrame[]);
    expect(state.messages.map((entry) => entry.createdAt)).toEqual([
      STORED,
      STORED,
    ]);
  });

  it('이력을 불러오면 이미 있는 줄의 시각을 저장값으로 맞춘다', () => {
    const live = fold([
      { ...membershipChanged('INVITED', 'minho', 'j', 1), createdAt: null },
    ] as WsFrame[]);
    const aligned = applyHistory(live, [
      {
        id: 'j',
        seq: 1,
        athKind: 'SYSTEM',
        status: 'COMPLETE',
        content: '',
        authorSubject: null,
        authorDisplayName: null,
        createdAt: STORED,
        completedAt: STORED,
        attachments: [],
        membership: {
          event: 'JOINED',
          subject: 'minho',
          displayName: 'minho 님',
        },
      },
    ]);
    expect(aligned.messages[0].createdAt).toBe(STORED);
  });
});

describe('skillDraft — 답변이 만든 스킬 초안(이슈 #540)', () => {
  const draft = {
    id: 'skill-1',
    tenantKey: 'beta',
    label: '품의 확인',
    waiting: true,
  };
  const reviewed = { ...draft, waiting: false };
  const frame = (status: 'streaming' | 'done' | 'failed'): WsFrame => ({
    ...(answer('', status) as ChatAnswerFrame),
    skillDraft: draft,
  });
  const history = (skillDraft: ThreadMessageItem['skillDraft']) => ({
    id: 'agent-msg-1',
    seq: 1000,
    athKind: 'AGENT' as const,
    status: 'COMPLETE' as const,
    content: '답',
    authorSubject: null,
    authorDisplayName: null,
    createdAt: '2026-12-28T01:00:00Z',
    completedAt: '2026-12-28T01:00:00Z',
    attachments: [],
    skillDraft,
  });

  it('끝 프레임의 초안을 남기고, 글자 없이 끝나거나 들어올 때 받은 것도 보인다', () => {
    for (const status of ['done', 'failed'] as const) {
      const streamed = fold([answer('답', 'streaming'), frame(status)]);
      expect(chats(streamed)[0].skillDraft).toEqual(draft);
    }
    expect(chats(fold([frame('streaming')]))[0].skillDraft).toEqual(draft);
    // 뒤따르는 조각에는 실리지 않는다.
    const continued = fold([frame('streaming'), answer('답', 'streaming')]);
    expect(chats(continued)[0].skillDraft).toEqual(draft);
  });

  it('이력에서도 읽고, 끝 프레임을 놓친 답변은 이력으로 채운다', () => {
    const missedEnd = applyHistory(fold([answer('답', 'streaming')]), [
      history(draft),
    ]);
    expect(chats(missedEnd)[0].skillDraft).toEqual(draft);
  });

  it('부탁받고 만든 것이 없다는 값을 끝 프레임과 이력에서 똑같이 읽는다', () => {
    const ended = { ...frame('done'), skillDraft: null, nothingDrafted: true };
    const streamed = fold([answer('만들었습니다', 'streaming'), ended]);
    expect(chats(streamed)[0].nothingDrafted).toBe(true);

    const item = { ...history(null), nothingDrafted: true };
    const opened = applyHistory(initialRoomState, [item]);
    expect(chats(opened)[0].nothingDrafted).toBe(true);
    expect(chats(applyFrame(opened, frame('done')))[0].nothingDrafted).toBe(
      true,
    );
    const missedEnd = applyHistory(fold([answer('답', 'streaming')]), [item]);
    expect(chats(missedEnd)[0].nothingDrafted).toBe(true);
  });

  it('부탁받은 웹 검색을 하지 않았다는 값을 끝 프레임과 이력에서 똑같이 읽는다', () => {
    const ended = { ...frame('done'), webNotice: 'not_searched' as const };
    const streamed = fold([answer('웹에서 찾았습니다', 'streaming'), ended]);
    expect(chats(streamed)[0].webNotice).toBe('not_searched');

    const item = { ...history(null), webNotice: 'failed' as const };
    const opened = applyHistory(initialRoomState, [item]);
    expect(chats(opened)[0].webNotice).toBe('failed');
    expect(chats(applyFrame(opened, frame('done')))[0].webNotice).toBe(
      'failed',
    );
    const missedEnd = applyHistory(fold([answer('답', 'streaming')]), [item]);
    expect(chats(missedEnd)[0].webNotice).toBe('failed');
  });

  it('회의록 답변이라는 값을 끝 프레임과 이력에서 똑같이 읽는다', () => {
    const ended = { ...frame('done'), minutes: true };
    const streamed = fold([answer('일시: 12/29', 'streaming'), ended]);
    expect(chats(streamed)[0].minutes).toBe(true);

    const item = { ...history(null), minutes: true };
    const opened = applyHistory(initialRoomState, [item]);
    expect(chats(opened)[0].minutes).toBe(true);
    expect(chats(applyFrame(opened, frame('done')))[0].minutes).toBe(true);
    const missedEnd = applyHistory(fold([answer('답', 'streaming')]), [item]);
    expect(chats(missedEnd)[0].minutes).toBe(true);
    // 이력이 옛 서버의 것이어도 늦게 온 끝 프레임이 채운다.
    const old = applyHistory(initialRoomState, [history(null)]);
    expect(chats(applyFrame(old, ended))[0].minutes).toBe(true);
  });

  it('이력의 회의 기록 상태를 읽고 늦은 끝 프레임이 지우지 않는다', () => {
    const meeting = { id: 'm1', status: 'SAVED' as const };
    const item = { ...history(null), minutes: true, meeting };
    const opened = applyHistory(initialRoomState, [item]);
    expect(chats(opened)[0].meeting).toEqual(meeting);
    expect(chats(applyFrame(opened, frame('done')))[0].meeting).toEqual(
      meeting,
    );
    const missedEnd = applyHistory(fold([answer('답', 'streaming')]), [item]);
    expect(chats(missedEnd)[0].meeting).toEqual(meeting);
  });

  it('이력이 담은 검토 결과를 늦게 온 끝 프레임이 되돌리지 않는다', () => {
    const opened = applyHistory(initialRoomState, [history(reviewed)]);
    expect(chats(applyFrame(opened, frame('done')))[0].skillDraft).toEqual(
      reviewed,
    );
  });
});

describe('stoppedSecret — 멈춘 답변에 저장된 등급이 기밀(이슈 #544)', () => {
  const stopped = (stoppedSecret?: boolean): WsFrame => ({
    ...(answer('', 'cancelled') as ChatAnswerFrame),
    ...(stoppedSecret === undefined ? {} : { stoppedSecret }),
  });
  const history = (content: string, stoppedSecret?: boolean) => ({
    id: 'agent-msg-1',
    seq: 1000,
    athKind: 'AGENT' as const,
    status: 'CANCELLED' as const,
    content,
    authorSubject: null,
    authorDisplayName: null,
    createdAt: '2026-12-29T01:00:00Z',
    completedAt: '2026-12-29T01:00:00Z',
    attachments: [],
    ...(stoppedSecret === undefined ? {} : { stoppedSecret }),
  });

  it('멈춘 직후와 새로고침한 뒤가 같다. 첫 글자 전에 멈춰도 같다', () => {
    for (const content of ['쓰던 답', '']) {
      for (const secret of [true, false]) {
        const before = content === '' ? [] : [answer(content, 'streaming')];
        const live = chats(fold([...before, stopped(secret)]));
        const reloaded = chats(
          applyHistory(initialRoomState, [history(content, secret)]),
        );
        for (const [message] of [live, reloaded]) {
          expect(message).toMatchObject({
            content,
            terminalStatus: 'cancelled',
            citations: [],
            stoppedSecret: secret,
          });
        }
      }
    }
  });

  it('끝 프레임을 놓쳤으면 이력으로 채우고, 늦게 온 끝 프레임이 지우지 않는다', () => {
    const item = history('쓰던 답', true);
    const missedEnd = applyHistory(fold([answer('쓰던', 'streaming')]), [item]);
    expect(chats(missedEnd)[0].stoppedSecret).toBe(true);
    expect(chats(applyFrame(missedEnd, stopped()))[0].stoppedSecret).toBe(true);
    const old = applyHistory(initialRoomState, [history('쓰던 답')]);
    expect(chats(applyFrame(old, stopped(true)))[0].stoppedSecret).toBe(true);
  });

  it('값을 싣지 않는 옛 서버에서는 표시할 것이 없다', () => {
    expect(chats(fold([stopped()]))[0].stoppedSecret).toBeFalsy();
    const opened = applyHistory(initialRoomState, [history('쓰던 답')]);
    expect(chats(opened)[0].stoppedSecret).toBeFalsy();
  });
});

describe('memories — 답변이 저장한 기억(이슈 #541)', () => {
  const saved = {
    id: 'mem-1',
    agent: 'fin',
    nodeName: '재무팀',
    fact: '품의 기준은 500만 원이다',
    status: 'CONFIRMED',
    cancellable: true,
  };
  const cancelled = { ...saved, status: 'CANCELLED', cancellable: false };
  const end = (status: 'done' | 'failed' | 'cancelled'): WsFrame => ({
    ...(answer('', status) as ChatAnswerFrame),
    memories: [saved],
  });
  const history = (memories: ThreadMessageItem['memories']) => ({
    id: 'agent-msg-1',
    seq: 1000,
    athKind: 'AGENT' as const,
    status: 'COMPLETE' as const,
    content: '답',
    authorSubject: null,
    authorDisplayName: null,
    createdAt: '2026-12-28T01:00:00Z',
    completedAt: '2026-12-28T01:00:00Z',
    attachments: [],
    memories,
  });

  it('어떻게 끝났든 끝 프레임의 기억을 답변에 남긴다', () => {
    for (const status of ['done', 'failed', 'cancelled'] as const) {
      const streamed = fold([answer('답', 'streaming'), end(status)]);
      expect(chats(streamed)[0].memories).toEqual([saved]);
      // 글자 없이 끝난 답이어도 저장한 것은 보인다.
      expect(chats(fold([end(status)]))[0].memories).toEqual([saved]);
    }
  });

  it('이력에서도 읽고, 끝 프레임을 놓친 답변은 이력으로 채운다', () => {
    const opened = applyHistory(initialRoomState, [history([cancelled])]);
    expect(chats(opened)[0].memories).toEqual([cancelled]);

    const missedEnd = applyHistory(fold([answer('답', 'streaming')]), [
      history([saved]),
    ]);
    expect(chats(missedEnd)[0].memories).toEqual([saved]);
  });

  it('저장을 부탁받고 저장한 것이 없다는 값을 끝 프레임과 이력에서 똑같이 읽는다', () => {
    const ended = { ...end('done'), memories: [], nothingSaved: true };
    const streamed = fold([answer('저장했습니다', 'streaming'), ended]);
    expect(chats(streamed)[0].nothingSaved).toBe(true);

    const item = { ...history([]), nothingSaved: true };
    const opened = applyHistory(initialRoomState, [item]);
    expect(chats(opened)[0].nothingSaved).toBe(true);
    const missedEnd = applyHistory(fold([answer('답', 'streaming')]), [item]);
    expect(chats(missedEnd)[0].nothingSaved).toBe(true);
  });

  it('이력이 이미 담은 취소를 늦게 온 끝 프레임이 되돌리지 않는다', () => {
    const opened = applyHistory(initialRoomState, [history([cancelled])]);
    expect(chats(applyFrame(opened, end('done')))[0].memories).toEqual([
      cancelled,
    ]);
  });
});

describe('applyFrame - tool.confirmation(이슈 #435)', () => {
  function confirmation(
    status: string,
    confirmationId = 'confirm-1',
    mine: boolean | null = true,
    expiresInMs = status === 'PENDING' ? 120_000 : 0,
  ): WsFrame {
    return {
      type: 'tool.confirmation',
      threadId: THREAD,
      msgId: 'agent-msg-1',
      turnId: null,
      confirmationId,
      kind: 'DOCUMENT_CREATE',
      target: '회의록',
      status,
      expiresAt: '2026-01-02T03:04:05Z',
      expiresInMs,
      agent: null,
      mine,
    };
  }

  it('기다리는 확인을 들고, 받는 사람이 요청자인지와 남은 시간을 함께 둔다', () => {
    expect(fold([confirmation('PENDING')]).confirmation).toEqual({
      confirmationId: 'confirm-1',
      msgId: 'agent-msg-1',
      kind: 'DOCUMENT_CREATE',
      target: '회의록',
      expiresInMs: 120_000,
      mine: true,
    });
    expect(fold([confirmation('PENDING', 'c', null)]).confirmation?.mine).toBe(
      false,
    );
  });

  // 방에 다시 들어오면 서버가 같은 확인을 그때 남은 시간으로 다시 보낸다 — 확인창이 그 값부터 다시 센다.
  it('같은 확인을 다시 받으면 새로 받은 남은 시간으로 바꾼다', () => {
    const state = fold([
      confirmation('PENDING'),
      confirmation('PENDING', 'confirm-1', true, 20_000),
    ]);
    expect(state.confirmation?.confirmationId).toBe('confirm-1');
    expect(state.confirmation?.expiresInMs).toBe(20_000);
  });

  it.each(['CONFIRMED', 'REJECTED', 'EXPIRED', 'CANCELLED'])(
    '%s가 오면 같은 확인을 지운다',
    (status) => {
      expect(
        fold([confirmation('PENDING'), confirmation(status)]).confirmation,
      ).toBeNull();
    },
  );

  it('다른 확인의 끝은 지금 기다리는 확인을 지우지 않는다', () => {
    const state = fold([
      confirmation('PENDING', 'confirm-2'),
      confirmation('EXPIRED', 'confirm-1'),
    ]);
    expect(state.confirmation?.confirmationId).toBe('confirm-2');
  });

  it('이미 끝난 답변의 늦은 확인은 띄우지 않는다', () => {
    const state = fold([
      answer('끝', 'done', { msgId: 'agent-msg-1' }),
      confirmation('PENDING'),
    ]);
    expect(state.confirmation).toBeNull();
  });

  it('그 턴의 답변이 끝나면 확인도 지운다', () => {
    const state = fold([
      confirmation('PENDING'),
      answer('', 'cancelled', { msgId: 'agent-msg-1' }),
    ]);
    expect(state.confirmation).toBeNull();
  });

  it('연결이 끊기면 확인도 함께 지운다', () => {
    expect(
      clearLiveProgress(fold([confirmation('PENDING')])).confirmation,
    ).toBeNull();
  });
});
