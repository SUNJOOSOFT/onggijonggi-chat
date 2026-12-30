/********************************************************
 파일명 : frames.ts (lib/transport)
 설 명 : 서버 WsFrame(backend WsFrame.java, 이슈 #9) 계약을 그대로 미러링한 판별 유니온.
 type 태그는 Jackson @JsonTypeInfo(property = "type")가 쓰는 이름과 정확히 같아야 한다.
 필드명도 Java record 컴포넌트명을 그대로 따른다(커스텀 네이밍 전략 없음 → camelCase 그대로 직렬화).

 threadId는 프레임이 속한 방이고, null이면 커넥션 전체에 대한 것이다. 이슈 #160 전에는
 sessionId였다(WsFrame.java 주석 참고).
 *********************************************************/

import type { Citation } from '@/lib/api/chat';

/**
 * 답변 스트리밍 패킷 — chat.token/chat.done/(제안했던)chat.citation 세 개를 흡수한 통합 타입
 * (이슈 #10 코멘트, bsjSunjoo 확정 스펙). 백엔드가 같은 이름·필드로 별도 이슈에서 구현 예정.
 *
 * delta·citations는 패킷마다 필요한 것만 채워서 온다 — 둘 다 비어 있는 패킷도 유효하다(예:
 * status만 알리는 하트비트성 패킷). citations를 delta보다 먼저(빈 delta + status:'streaming'
 * 조합으로) 보낼 수 있어, 답변이 다 끝나기 전에 근거 패널이 먼저 채워지는 지금의 UX
 * (CitationsPanel의 loading 상태)를 유지할 수 있다 — 이게 chat.done에 얹지 않고 별도 필드로
 * 분리해서 얻은 것이다.
 *
 * status:'done'인 패킷도 delta·citations를 함께 실어 보낼 수 있는지는 스펙에 명시돼 있지 않다
 * — 그래서 이 어댑터는 status와 무관하게 매 패킷마다 delta·citations를 항상 처리하고,
 * status:'done'만 별도로 "스트림 종료" 신호로 취급한다(frame-stream-fetch.ts 참고).
 *
 * restrictedResultsOmitted: 기존 REST CitationsResponse(lib/api/chat.ts)에 있던 필드를 그대로
 * 옮겼다 — citations-panel.tsx가 true일 때 "일부 문서는 접근 권한이 없어 결과에서
 * 제외되었습니다" RBAC 안내를 렌더링하는 데 쓴다(PR #50 리뷰, bsjSunjoo). citations가 빈
 * 배열이어도 이 값이 true일 수 있다(전부 걸러진 경우) — 그래서 두 필드는 서로 독립이다.
 */
export interface ChatAnswerFrame {
  type: 'chat.answer';
  threadId: string;
  /** 이 턴의 AGENT 메시지 id. 같은 턴의 delta·done 패킷이 모두 같은 값을 단다(이슈 #190).
   * 한 턴이 저장되는 msg 행 하나와 1:1이라 턴 식별자 역할을 겸한다. */
  msgId: string;
  /** 이 턴을 부른 발화에 클라이언트가 실어 보낸 턴 식별자(이슈 #160). 협업방에는 남이 부른 턴도
   * 흐르므로, 요청한 화면은 이 값으로 "내 질문의 답"을 고르고 취소할 때도 이 값을 쓴다. 발화에
   * 없었으면 null이다. 전문가를 여럿 부른 발화(이슈 #548)의 둘째 답부터는 서버가 만든 값이고, 발화와는 askedMsgId로 잇는다. */
  turnId: string | null;
  /** 이 턴에 실제로 쓴 게이트웨이 모델 별칭. 발화가 지정했으면 그 값, 비웠으면 서버 기본값이다. */
  model: string;
  /** 방 안에서의 순서. 턴이 시작되는 순간 정해져, 스트리밍 도중 도착한 사람 메시지가
   * 이 답변 앞으로 끼어들지 않는다. */
  seq: number;
  delta: string;
  citations: Citation[];
  restrictedResultsOmitted: boolean;
  /** 협업방 중지도 cancelled다(이슈 #413) — 예전엔 done이었다. denied는 1:1 전용이다(이슈 #162). failed는 실패한
   * 답이다(이슈 #413) — 받은 내용은 버려져 비고, 같은 실패의 오류 프레임(error)이 배너 문구를 따로 싣는다. */
  status: 'streaming' | 'done' | 'cancelled' | 'denied' | 'failed';
  /** 방 문서 검색(#344)이 FOUND가 아니었을 때만 채워진다(이슈 #353). 재접속 복원 대상이
   * 아니라 그 턴에만 실려 오는 일시적 안내다. */
  groundingNotice: 'no_evidence' | 'unavailable' | null;
  /** 협업방에서 `@SOL`·`@FIN`·`@LAW`로 멘션해 역할별 페르소나로 답했을 때만 채워진다(이슈
   * #357). `@AI`로 답했거나 1:1 방이면 null이다. groundingNotice와 달리 메시지에 저장돼
   * 재접속 후에도 복원된다. */
  agent: 'sol' | 'fin' | 'law' | null;
  /** streaming 조각의 delta가 답변의 몇 번째 글자(UTF-16 단위 — JS string.length와 같다)부터인지(이슈 #413). 화면은
   * 이미 가진 범위를 버려 들어올 때 받은 내용과 겹쳐도 글자가 중복되지 않는다. 없으면(옛 서버) 이어 붙인다. */
  offset?: number | null;
  /** 답변 처음부터 그 시점까지 전체(이슈 #413) — 끝 프레임의 최종 내용, 방에 들어올 때의 지금까지 내용, 1:1 재전송.
   * delta가 아니라 여기 싣는 것은 옛 화면이 delta를 이어 붙여 글자가 두 번 보이기 때문이다. */
  content?: string | null;
  /** 받는 사람이 이 턴을 요청한 사람인지(이슈 #413). 돌아온 요청자에게 중지 버튼을 띄운다. 모르면 null이다. */
  mine?: boolean | null;
  /** 이 답변이 응한 사람 메시지의 id(이슈 #486). 화면이 그 메시지에 "AI 질의됨" 칩을 단다. 멘션을 붙여 보낸 메시지와
   * 나중에 그대로 물은 메시지가 같다. 1:1 화면은 이 값으로 답변의 질문을 찾는다(이슈 #572). 옛 서버나 응한 메시지를 모르는
   * 답변은 null·생략이다. */
  askedMsgId?: string | null;
  /** 이 답변 메시지의 생성 시각(ISO-8601, 이슈 #417). 같은 턴의 프레임은 모두 같은 값을 달고, 이력(MsgItem.createdAt)과 같은
   * 시각이다. 1:1·재전송 메아리처럼 서버가 모르는 프레임과 옛 서버는 보내지 않는다. */
  createdAt?: string | null;
  /** 이 턴에 저장한 기억(이슈 #541). 끝 프레임과 방에 들어올 때 받는 지금까지 내용에만 실리고, 나머지는 빈 배열이다. 옛 서버는 보내지 않는다. */
  memories?: SavedMemory[];
  /** 기억을 저장해 달라는 부탁에 답했는데 저장한 것이 없다(이슈 #541). 끝 프레임에만 true다. 옛 서버는 보내지 않는다. */
  nothingSaved?: boolean;
  /** 이 턴에 만든 스킬 초안(이슈 #540). memories와 같은 프레임에만 실리고, 없으면 null이다. 옛 서버는 보내지 않는다. */
  skillDraft?: SkillDraft | null;
  /** 스킬을 만들어 달라는 부탁에 답했는데 만든 초안이 없다(이슈 #540). 끝 프레임에만 true다. 옛 서버는 보내지 않는다. */
  nothingDrafted?: boolean;
  /** 웹에서 찾아 달라는 부탁에 답했는데 찾지 못했거나(failed) 찾지 않았다(not_searched). 끝 프레임에만 실리고, 없으면 null이다. 옛 서버는
   * 보내지 않는다. */
  webNotice?: 'failed' | 'not_searched' | null;
  /** 멈춘 답변에 저장된 등급이 기밀이다(이슈 #544). 멈춘 답변은 근거가 오지 않아 화면이 등급을 알 수 없다. cancelled 끝 프레임에만 true다. 옛
   * 서버는 보내지 않는다. */
  stoppedSecret?: boolean;
  /** 회의록 답변이고 그 답이 본 대화의 범위가 서버에 남아 있다(이슈 #619). done 끝 프레임에만 true다. 옛 서버는 보내지 않는다. */
  minutes?: boolean;
  /** 비슷한 기억이 있어 아직 저장하지 않은 것(이슈 #617). 끝 프레임에만 실린다. 옛 서버는 보내지 않는다. */
  memoryChoices?: MemoryChoice[];
}

/** 답변이 만든 스킬 초안(백엔드 SkillDraftView, 이슈 #540). 이력(MsgItem.skillDraft)과 모양이 같다. */
export interface SkillDraft {
  id: string;
  /** 초안이 붙은 회사. */
  tenantKey: string;
  /** 만들 때의 이름. 관리자가 승인하면서 고친 이름은 방에 오지 않는다. */
  label: string;
  /** 아직 승인을 기다리는지. 승인했거나 반려했으면 false다. */
  waiting: boolean;
}

/** 답변이 저장한 기억 한 건(백엔드 MemoryView, 이슈 #541). 이력(MsgItem.memories)과 모양이 같다. */
export interface SavedMemory {
  id: string;
  /** 전문가 표시. 'common'이거나 전문가 키(sol·fin·law)다. 여럿이면 첫 사람이다. */
  agent: string;
  /** 이 기억을 쓰는 전문가 표시 모두(이슈 #617). 옛 서버는 보내지 않는다. */
  agents?: string[];
  /** 기억이 붙은 조직 이름. */
  nodeName: string;
  fact: string;
  /** CONFIRMED·CANDIDATE·CANCELLED·REPLACED·REJECTED·EXPIRED. 서버가 상태를 더해도 깨지지 않게 string으로 받는다. */
  status: string;
  /** 보안 등급이 기밀이다(이슈 #545). 옛 서버는 보내지 않는다. */
  secret?: boolean;
  /** 받는 사람이 지금 취소할 수 있는지. 취소할 때 서버가 다시 확인한다. */
  cancellable: boolean;
  /** 있던 기억을 함께 쓰게 해 달라는 요청이다(이슈 #617). agents는 더할 전문가이고 fact는 있던 기억의 문장이다. 옛 서버는 보내지 않는다. */
  share?: boolean;
}

/** 비슷한 기억이 있어 저장하지 않고 답변 아래에서 고르게 하는 것(백엔드 MemoryChoiceView, 이슈 #617). 이력(MsgItem.memoryChoices)과 모양이 같다. */
export interface MemoryChoice {
  /** 이 답변에서 몇 번째 문장인지. 고른 것을 보낼 때 함께 보낸다. */
  ordinal: number;
  /** 남기려는 말. */
  fact: string;
  /** 남기려는 전문가 표시. */
  marks: string[];
  /** 부탁한 사람이 말한 적용 시작일. 말하지 않았으면 null이다. */
  startsOn: string | null;
  /** 비슷한 기억. startsOn은 아직 시작하지 않은 것의 시작일이다. together는 함께 쓰거나 바꾸면 쓸 전문가다. shared면 비어 있다. */
  memories: {
    id: string;
    fact: string;
    agents: string[];
    savedOn: string;
    startsOn: string | null;
    together: string[];
  }[];
  /** 이미 함께 쓰기로 했다. */
  shared: boolean;
  /** 받는 사람이 고를 수 있는지. 저장을 부탁한 사람뿐이다. */
  choosable: boolean;
}

/**
 * 발화에 실린 첨부 파일 하나(백엔드 MsgFileView). 화면에는 이름만 보인다 — 서버가 뽑은 텍스트는
 * AI 문맥에만 쓰이고 내려오지 않는다. 업로드 응답·chat.message·이력이 같은 모양이다.
 */
export interface MessageAttachment {
  id: string;
  fileName: string;
}

/** 넘겨받아 이어서 묻는 앞 답변(이슈 #547). agent는 그 답변을 쓴 전문가라, 답변을 불러오지 않았어도 이름을 보일 수 있다. */
export interface HandoffRef {
  msgId: string;
  agent: NonNullable<ChatAnswerFrame['agent']>;
}

/** 참여자 간 일반 대화 메시지. AI 호출 라우팅 정책은 이슈 #13에서 결정 중. */
export interface ChatMessageFrame {
  type: 'chat.message';
  threadId: string;
  /** 서버가 저장하는 msg 행의 id와 같은 값이다(이슈 #190). REST 이력(MsgItem.id)과 이 값으로
   * 같은 메시지를 알아본다. */
  msgId: string;
  /** 보낸 사람이 발화에 실은 임시 메시지 id를 서버가 그대로 돌려준 것(이슈 #160). 보낸 화면은 먼저
   * 그려둔 말풍선을 이 값으로 찾아 서버 msgId로 바꾼다. 메시지와 함께 저장해 REST 이력에도 싣는다(이슈 #564). */
  clientMsgId: string | null;
  /** 보낸 사람이 발화에 실은 턴 식별자(이슈 #160). 방의 모든 화면이 이 값으로 이 발화와 그 턴의
   * chat.answer·chat.queued를 잇는다. 없었으면 null이다. 전문가를 여럿 불렀으면 첫 턴만 이 값을 쓴다(이슈 #548). */
  turnId: string | null;
  /** 방 안에서의 순서이자 따라잡기 커서(이슈 #190). 방송 순서와 일치한다. 다만 블록 예약이
   * 쓰지 않은 번호를 남기므로 연속성은 가정하지 않는다 — 빠진 번호를 기다리면 안 된다. */
  seq: number;
  /** 작성자의 Keycloak subject. 참여자 관리 API가 쓰는 값과 같다(이슈 #130). */
  from: string;
  /** 작성자의 표시 이름. 서버가 발신 시점의 JWT claim에서 읽어 실어 보낸다. */
  fromDisplayName: string;
  content: string;
  /** 이 발화에 실린 첨부. 없으면 빈 배열이다. 첨부가 있으면 content가 비어 있을 수 있다. */
  attachments: MessageAttachment[];
  /** 받는 사람이 이 메시지를 나중에 그대로 AI에게 물을 수 있으면 true(이슈 #486) — 내가 AI 멘션 없이 협업방에 올린 메시지다. 서버가
   * 받는 사람마다 채우므로 남의 메시지는 false다. 이 필드가 없던 옛 서버는 보내지 않아 optional이다. */
  askable?: boolean;
  /** 이 발화의 생성 시각(ISO-8601, 이슈 #417). 이력(MsgItem.createdAt)과 짝이다. 저장 행을 만드는 시각과 수 밀리초~수 초 어긋날
   * 수 있고, 1:1이나 옛 서버는 보내지 않는다. */
  createdAt?: string | null;
  /** 이 발화가 이어서 묻는 앞 답변(이슈 #547). 서버가 같은 방의 끝난 SOL·FIN·LAW 답변인지 확인한 것만 싣고, 없으면 null이다.
   * 옛 서버는 보내지 않는다. */
  handoff?: HandoffRef | null;
}

/**
 * presence 프레임이 사람 한 명을 가리키는 방식(이슈 #130). 식별은 subject로, 화면 표시는
 * displayName으로 한다 — 내부 app_user.id는 더 이상 클라이언트로 내려오지 않는다.
 */
export interface PresenceParticipant {
  subject: string;
  displayName: string;
}

/** 참여자 입장 이벤트. */
export interface PresenceJoinFrame {
  type: 'presence.join';
  threadId: string;
  subject: string;
  displayName: string;
}

/**
 * 참여자 퇴장 이벤트(이슈 #25). join과 필드가 같아 한 타입으로 합치고 싶어지지만, 판별 유니온의
 * 태그가 곧 계약이라 서버 record와 1:1로 둔다.
 *
 * 같은 사용자의 다른 연결이 남아 있으면 서버가 보내지 않는다 — 탭을 하나 더 열었다 닫은 것은
 * 퇴장이 아니기 때문이다(RoomSessionRegistry.Departure). 방의 마지막 사람이 나갈 때도 받을
 * 상대가 없어 나가지 않는다.
 */
export interface PresenceLeaveFrame {
  type: 'presence.leave';
  threadId: string;
  subject: string;
  displayName: string;
}

/**
 * 연결이 붙는 순간 그 연결에만 오는 참여자 명단(이슈 #26). join·leave가 "방금 일어난 일"이라면
 * 이쪽은 "지금 상태"다.
 *
 * 본인이 들어 있다. 자기 입장은 자기가 받지 않는 설계라 본인을 빼면 스스로를 목록에 넣을 방법이
 * 없다.
 *
 * 입장 이벤트를 되풀이하는 방식 대신 타입을 나눈 이유는 #111(입퇴장 시스템 메시지)이 같은
 * presence.join을 읽기 때문이다. 명단 재생과 실제 입장이 같은 타입이면 방에 들어갈 때마다
 * 이미 있던 사람들이 방금 들어온 것처럼 보인다.
 */
export interface PresenceSnapshotFrame {
  type: 'presence.snapshot';
  threadId: string;
  participants: PresenceParticipant[];
}

/** 스트림 중 발생한 오류. HTTP 쪽 BffErrorEnvelope(lib/api/errors.ts)와 code/message/traceId를
 * 같은 모양으로 재사용한다. 연결 수립 자체가 실패하는 등 특정 방에 속하지 않는 오류는
 * threadId가 null일 수 있다.
 *
 * MESSAGE_NOT_SENT는 서버가 받은 협업방 메시지를 방에 보이기 전에 잃었다는 뜻이다(이슈 #557). 잃은 메시지마다 보낸 사람에게만
 * 온다. clientMsgId는 그렇게 잃었거나 서버가 받아들이지 않은 메시지를 가리킨다(이슈 #561). 그 밖의 오류나 옛 서버의
 * 프레임에는 null이거나 없다. */
export interface WsErrorFrame {
  type: 'error';
  threadId: string | null;
  code: string;
  message: string;
  traceId: string;
  clientMsgId?: string | null;
}

/**
 * 시스템 알림(이슈 #29). 위험 질문 사후 검증 배치(#28)가 감지한 것이나 토큰 소진 안내처럼
 * "실패"가 아니라 "통보"로 도착하는 것들이다.
 *
 * error에 얹지 않고 타입을 나눈 이유는 error가 이미 "이 턴이나 연결이 실패했다"는 재시도
 * 신호로 쓰이고 있어서다 — 실패가 아닌 통보를 섞으면 그 판단 기준이 흐려진다.
 *
 * severity가 표시 방식을 정한다(warning=배너, info=토스트). code로 가르지 않는 이유는 서버가
 * code를 하나 추가할 때마다 프론트가 그 목록을 따라 배포돼야 하기 때문이다. 모르는 severity는
 * 버리지 않고 warning으로 받는다(parse-frame.ts) — 위험 알림에서는 "안 보이는 것"이 "덜
 * 정확하게 보이는 것"보다 나쁘다.
 *
 * code/message/traceId는 error 프레임과 같은 결이다. 문구가 바뀌어도 분기할 키는 code다.
 * 다만 error처럼 코드→문구 표(errors.ts)로 바꾸지 않고 서버가 실은 message를 그대로 쓴다 —
 * 알림 문구는 배치가 감지한 내용에 따라 서버가 정하는 계약이다.
 *
 * 감지된 메시지를 지목하는 필드(msgId)는 이번 범위에 없다 — chat.message에 서버 메시지 id가
 * 실리지 않아 어느 말풍선인지 특정할 수 없고, 그 변경은 별도 이슈로 분리했다(#29 코멘트).
 */
export interface SystemNoticeFrame {
  type: 'system.notice';
  threadId: string | null;
  severity: 'warning' | 'info';
  code: string;
  message: string;
  traceId: string;
}

/**
 * 참여자 명단이 바뀌었음을 알리는 프레임(이슈 #129·#172). presence(#25·#26)가 "지금 접속해
 * 있는가"를 다루는 것과 달리 이쪽은 "이 방의 참여자인가"다 — 접속 중이 아닌 사람이 초대되는
 * 경우처럼 presence로는 표현되지 않는 변화가 있어 타입이 따로 있다.
 *
 * 명단은 action과 상관없이 다시 불러온다 — 어느 액션이든 "다시 불러와"가 정답이다. 다만
 * 참가자가 되거나 빠진 변경(INVITED·REMOVED)은 서버가 대화 흐름에 입퇴장 줄을 남기고 그 줄의
 * msgId·seq를 함께 싣는다. 화면은 이력을 다시 읽지 않고 그 자리에 줄을 넣는다.
 */
export interface ParticipantChangedFrame {
  type: 'participant.changed';
  threadId: string;
  /**
   * 서버가 지금 보내는 값은 INVITED·REMOVED·OWNER_TRANSFERRED·INVITE_PENDING·INVITE_REVOKED
   * 다섯이지만 union으로 좁히지 않는다 — 화면이 이 값으로 분기하지 않는데 좁혀 두면 서버가
   * 액션을 하나 더한 순간 프론트를 배포하기 전까지 통지가 통째로 사라진다.
   */
  action: string;
  subject: string;
  displayName: string;
  /** 이 변경으로 남은 입퇴장 줄의 id(이력 MsgItem.id와 같다). 줄을 남기지 않은 변경이면 null이다. */
  msgId: string | null;
  /** 그 줄의 seq. msgId와 함께 채워진다. */
  seq: number | null;
  /** 그 줄이 저장된 시각(ISO-8601, 이슈 #417). 이력(MsgItem.createdAt)과 같다. 옛 서버는 보내지 않는다. */
  createdAt?: string | null;
}

/**
 * 승인 요청이 생겼거나 승인·반려로 처리됐음을 방 전체에 알린다(이슈 #407). 요청한 메시지의 내용은 싣지 않는다 —
 * 토스트·모달은 화면이 requesterSubject·targetSubject가 자기 자신인지로 띄울지 정하고, 내용은 REST 목록에서 읽는다.
 * 저장하지 않으므로 접속하지 않았던 사람은 목록 조회로 대기 중인 요청을 본다. 사건마다 대화 흐름에 승인 줄이
 * 남고, 그 줄의 msgId·seq를 함께 싣는다.
 */
export interface ApprovalChangedFrame {
  type: 'approval.changed';
  threadId: string;
  approvalId: string;
  /**
   * 서버가 지금 보내는 값은 REQUESTED·APPROVED·REJECTED 셋이지만 union으로 좁히지 않는다 —
   * participant.changed의 action과 같은 판단이다.
   */
  event: string;
  requesterSubject: string;
  requesterDisplayName: string;
  targetSubject: string;
  targetDisplayName: string;
  /** 이 사건으로 남은 승인 줄의 id. 줄을 남기지 못했으면 null이다. */
  msgId: string | null;
  /** 그 줄의 seq. msgId와 함께 채워진다. */
  seq: number | null;
  /** 승인을 요청한 원글의 id(이슈 #416). 이 필드가 없던 서버가 보낸 줄이면 null이다. */
  originMsgId: string | null;
  /** 반려 사유(이슈 #416). 반려가 아니거나 사유를 적지 않았으면 null이다. */
  reason: string | null;
  /** 승인 줄이 저장된 시각(ISO-8601, 이슈 #417). 줄을 남기지 못했거나 옛 서버면 보내지 않는다. */
  createdAt?: string | null;
}

/**
 * 아직 시작하지 않은 @AI 턴의 상태(이슈 #160). 방마다 AI 턴은 한 번에 하나라, 앞 턴이 있으면 뒤
 * 턴은 기다린다 — 이 신호가 없으면 화면은 "느린 응답"과 "대기 중"을 구분하지 못한다.
 *
 * queued는 기다리기 시작했다는 뜻이다. 방에 막 들어온 연결에도 기다리는 턴마다 온다(이슈 #551). 턴이
 * 실제로 시작되면 이 프레임은 따로 오지 않고, 같은 turnId를 단 chat.activity(THINKING, 협업방만)나
 * chat.answer가 오는 것이 곧 시작이다. cancelled는 시작하기 전에 끝났다는 뜻이다(시작한 턴의 중지는
 * chat.answer cancelled가 알린다).
 *
 * 방 전체에 온다. 턴을 부른 발화의 chat.message 에코에도 같은 turnId가 실려 있어 다른 참여자의
 * 화면도 이 값으로 말풍선을 찾는다. 전문가를 여럿 불렀으면 첫 턴만 그렇고, 나머지는 askedMsgId로 잇는다(이슈 #548).
 */
export interface ChatQueuedFrame {
  type: 'chat.queued';
  threadId: string;
  turnId: string | null;
  status: 'queued' | 'cancelled';
  /** 부른 역할 에이전트. `@AI`거나 1:1이면 null이다(이슈 #551). 옛 서버는 보내지 않는다. */
  agent?: ChatAnswerFrame['agent'];
  /**
   * 이 턴이 답할 메시지의 id. 서버가 처리하기 전에 방이 닫힌 `@AI` 메시지면 null이다(이슈 #551·#556). 옛 서버는 보내지
   * 않는다.
   */
  askedMsgId?: string | null;
}

/**
 * 클라이언트 ping에 대한 서버의 응답(이슈 #160). 방에 속한 프레임이 아니라 threadId가 없다.
 * 하트비트(ws-connection.ts, 이슈 #161)는 pong만이 아니라 어떤 프레임이든 받았는지로 생존을 본다.
 */
export interface PongFrame {
  type: 'pong';
}

/**
 * 같은 방의 다른 사람이 입력 중이거나 멈췄음을 알린다. 서버는 저장하지 않고, 입력한 본인(같은 사람의
 * 다른 탭 포함)에게는 보내지 않는다. active=false가 유실될 수 있어 받는 쪽은 갱신이 끊기면 스스로
 * 지운다(lib/chat/typing.ts).
 */
export interface ChatTypingFrame {
  type: 'chat.typing';
  threadId: string;
  subject: string;
  displayName: string;
  active: boolean;
}

/**
 * presence가 없는 방(DIRECT)의 구독이 걸렸다는 답(이슈 #382). COLLAB 방의 presence.snapshot과 같은
 * 자리에 오고, 방 상태에 접을 것은 없다 — 선제 갱신이 새 소켓의 구독 완료를 알고(ws-connection.ts), 화면이
 * 구독 전에 빠진 대화를 마저 받는 데(use-room.ts) 쓴다.
 */
export interface RoomSubscribedFrame {
  type: 'room.subscribed';
  threadId: string;
}

/**
 * AI 턴이 도구를 실행하기 시작했거나(active=true) 끝냈음(false)을 알린다(이슈 #397). 서버는 저장하지 않고,
 * 이미 끝난 턴의 늦은 알림은 보내지 않는다(시작이 턴 종료와 엇갈리면 끝을 바로 이어 보낸다). msgId는 chat.answer의 msgId와 같은 턴 식별자다. kind는 종류
 * 코드이고 문구는 화면이 고른다(lib/chat/activity.ts) — 모르는 코드도 받는다. target은 검색어·주소·파일
 * 이름처럼 그 도구가 다루는 대상이다. kind가 THINKING이면 도구가 아니라 첫 글자를 기다리는 중이다 — 협업방에는
 * 답변이 시작될 때 방 전체에 온다(이슈 #551). seq는 그 답변의 번호다 — 첫 글자 전에 연결이 끊기면 그 앞부터 다시
 * 받는다(이슈 #555). 옛 서버는 보내지 않는다.
 */
export interface ChatActivityFrame {
  type: 'chat.activity';
  threadId: string;
  msgId: string;
  turnId: string | null;
  kind: string;
  target: string | null;
  active: boolean;
  agent: ChatAnswerFrame['agent'];
  seq?: number | null;
}

/** 서버 WsFrame과 대응하는 전체 유니온. 새 타입이 추가되면 여기 한 곳만 넓히면 되고,
 * frame-router.ts의 exhaustive switch가 미처리 케이스를 컴파일 타임에 잡아준다. */
export type WsFrame =
  | ChatAnswerFrame
  | ChatMessageFrame
  | PresenceJoinFrame
  | PresenceLeaveFrame
  | PresenceSnapshotFrame
  | ParticipantChangedFrame
  | SystemNoticeFrame
  | WsErrorFrame
  | ChatQueuedFrame
  | PongFrame
  | ChatTypingFrame
  | RoomSubscribedFrame
  | ApprovalChangedFrame
  | ChatActivityFrame;

/** WsFrame 서브타입의 type 태그 리터럴만 뽑은 유니온. parse-frame.ts의 태그 검증에 쓴다. */
export type WsFrameType = WsFrame['type'];

/* ────────────────────────────────────────────────────────────────────────────
 * 클라이언트 → 서버 (이슈 #160)
 *
 * 위쪽 WsFrame이 서버가 내려보내는 것이라면 아래는 올려보내는 것이다. 유니온을 나누는 이유는
 * 방향마다 허용 집합이 다르기 때문이다 — 한 유니온에 합치면 서버 전용 타입을 올려보낼 수
 * 있는지가 타입만 봐서는 드러나지 않는다. 서버 계약은 InboundFrame.java가 미러링한다.
 * ──────────────────────────────────────────────────────────────────────────── */

/**
 * 참여자 발화. 식별자 둘은 보내기 전에 클라이언트가 만든다.
 * - clientMsgId: 이 메시지의 임시 id. 서버가 chat.message 에코에 돌려준다 — 먼저 그린 말풍선과
 *   에코를 맞추는 키다.
 * - turnId: 이 발화가 부를 수 있는 AI 턴의 id. 서버가 턴을 만들 때만 쓰고(협업방은 @AI 멘션),
 *   에코와 그 턴의 chat.answer·chat.queued에 돌려준다. 에코 전에도 이 값으로 취소할 수 있다.
 *   턴을 만들지는 서버가 정하므로 모든 발화에 싣는다.
 * model은 턴에 쓸 게이트웨이 모델 별칭이고 생략하면 서버 기본값을 쓴다.
 * attachmentIds는 POST /api/attachments로 미리 올린 첨부다 — 본인이 올렸고 아직 다른 발화에 실리지
 * 않은 것만 받는다. 첨부가 있으면 content가 비어도 된다.
 * threadId는 말할 방이다(이슈 #161) — 이 커넥션이 구독한 방이어야 하고, 아니면 NOT_SUBSCRIBED가 온다.
 * timeZone은 브라우저의 시간대(IANA 이름, 예: Asia/Seoul)다. 이 발화가 부른 AI 턴이 현재 시각을 답할 때
 * 쓰고, 생략하거나 서버가 해석하지 못하면 서버 기본 시간대를 쓴다.
 * handoffMsgId는 이어서 물을 앞 답변의 id다(이슈 #547, 협업방 전용) — 같은 방의 끝난 SOL·FIN·LAW 답변이 아니면 서버가 참조만 버리고
 * 메시지는 그대로 올린다.
 */
export interface ClientChatMessageFrame {
  type: 'chat.message';
  threadId: string;
  content: string;
  model?: string;
  clientMsgId?: string;
  turnId?: string;
  attachmentIds?: string[];
  timeZone?: string;
  handoffMsgId?: string;
}

/**
 * 이미 올린 내 메시지를 그대로 AI에게 묻는다(이슈 #486). 협업방 전용이다. 새 사람 메시지는 생기지 않고, 답변이 chat.answer로 온다.
 * 서버가 작성자·멘션 없음·아직 묻지 않음을 확인해 어긋나면 error(MALFORMED_REQUEST·NOT_AUTHOR·HAS_MENTION·ALREADY_ASKED 등)를
 * 돌려준다. turnId는 클라이언트가 만든 턴 식별자 — 취소와 답변 매칭에 쓴다.
 */
export interface ClientChatAskFrame {
  type: 'chat.ask';
  threadId: string;
  msgId: string;
  model?: string;
  turnId?: string;
  timeZone?: string;
}

/** 진행 중이거나 기다리는 @AI 턴을 멈춘다. 그 턴을 부른 발화의 turnId로 가리킨다. 서버는 이
 * 커넥션이 보낸 발화의 턴만 찾으므로, 멈출 턴이 없으면(이미 끝났거나 다른 커넥션의 턴) 아무 응답도
 * 오지 않는다. threadId는 커넥션이 여러 방을 나르므로(#161) 어느 방의 턴인지 가르는 값이다. */
export interface ClientChatCancelFrame {
  type: 'chat.cancel';
  threadId: string;
  turnId: string;
}

/** 이 커넥션으로 그 방을 듣기 시작한다/그만 듣는다(이슈 #161). 구독이 걸리면 그 방의
 * presence.snapshot이 가장 먼저 오고, 참가자가 아니면 그 방 threadId로 FORBIDDEN이 온다. 어느 쪽이든
 * 커넥션은 유지된다. 재연결 뒤 다시 거는 것은 클라이언트 몫이다(ws-connection.ts). */
export interface ClientRoomSubscribeFrame {
  type: 'room.subscribe';
  threadId: string;
}

export interface ClientRoomUnsubscribeFrame {
  type: 'room.unsubscribe';
  threadId: string;
}

/** 연결이 살아 있는지 묻는다. 서버는 곧바로 pong으로 답한다. */
export interface ClientPingFrame {
  type: 'ping';
}

/** 협업방에서 지금 입력 중인지 알린다. 누구인지는 서버가 커넥션으로 채운다. 1:1 방이나 구독하지 않은
 * 방이면 서버가 조용히 버린다. */
export interface ClientChatTypingFrame {
  type: 'chat.typing';
  threadId: string;
  active: boolean;
}

/** 서버 InboundFrame과 대응하는 전체 유니온. */
export type ClientFrame =
  | ClientChatAskFrame
  | ClientChatMessageFrame
  | ClientChatCancelFrame
  | ClientRoomSubscribeFrame
  | ClientRoomUnsubscribeFrame
  | ClientPingFrame
  | ClientChatTypingFrame;
