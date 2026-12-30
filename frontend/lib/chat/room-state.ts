/********************************************************
 파일명 : room-state.ts (lib/chat)
 설 명 : 방에 도착한 WS 프레임(#8 계약)을 화면이 그릴 수 있는 상태로 축약한다(이슈 #19).
 협업방과 1:1 방이 같은 프레임 계약을 쓰므로 축약 규칙도 하나다 — 그래서 lib/collab이 아니라
 lib/chat에 둔다. 방 종류를 가르는 것은 이 파일이 아니라 구독을 거는 훅 쪽이다.

 React 밖의 순수 함수로 둔 이유는 두 가지다. 하나는 vitest 환경이 'node'라 컴포넌트를 띄우지
 않고 프레임 순서에 따른 결과만 시험할 수 있다는 것이고, 다른 하나는 이 축약이 화면보다 오래
 살아남을 규칙이라는 것이다 — 방 레지스트리(#16)와 `@AI` 분기(#17)가 서버에 들어와도 프레임을
 상태로 접는 방식 자체는 바뀌지 않는다.

 접속(presence)과 참가는 다르게 남는다. 참여자 목록(#26)은 지금 접속한 사람이라 presence 프레임으로
 갱신하고, 메시지 흐름의 입퇴장 줄은 참가자가 되거나 빠진 사건이라 서버가 저장한 SYSTEM 메시지(이력)와
 participant.changed로만 들어온다 — 방 목록과 방을 오가는 것은 입퇴장이 아니다. 승인 요청·처리 줄(#407)도
 같은 방식으로 SYSTEM 메시지(이력)와 approval.changed로만 들어온다.

 `chat.answer`의 citations·restrictedResultsOmitted는 현재 AI 답변에 누적한다. 참여자 목록은
 붙는 순간 오는 `presence.snapshot`(#26)으로 채우고, 그 뒤로는 `presence.join`·`presence.leave`
 (#25)로 갱신한다 — 이 목록은 "지금 방에 붙어 있는 사람"이지 "이 방에 들어올 자격이 있는
 사람"이 아니다(후자는 #20·#23의 몫이다).
 *********************************************************/

import type { Citation } from '@/lib/api/chat';
import { friendlyMessageForCode } from '@/lib/api/errors';
import type { MeetingRef, ThreadMessageItem } from '@/lib/api/thread-history';
import { citationKey } from '@/lib/chat/citations';
import type {
  ChatAnswerFrame,
  HandoffRef,
  MessageAttachment,
  PresenceParticipant,
  SavedMemory,
  SkillDraft,
  SystemNoticeFrame,
  WsFrame,
} from '@/lib/transport/frames';

/** chat.answer가 실어 보내는 진행 상태. 프레임 계약에서 그대로 따와 둘이 어긋나지 않게 한다. */
type AnswerStatus = ChatAnswerFrame['status'];

/**
 * AI 답변이 평범하게 끝나지 않은 사유. 실시간 프레임(chat.answer.status)과 이력(MsgItem.status) 양쪽에서 온다 — 실패도
 * msgId를 단 failed 끝 프레임으로 온다(이슈 #413 결정 8).
 */
export type TerminalStatus = 'cancelled' | 'denied' | 'failed';

/** 평범한 완료가 아닌 종료인지. 화면이 "중지됨"·"거부됨"을 표시할 근거다. */
function isTerminalStatus(status: AnswerStatus): status is TerminalStatus {
  return status === 'cancelled' || status === 'denied' || status === 'failed';
}

/**
 * 도구가 아니라 첫 글자를 기다리는 중이라는 활동 종류(이슈 #413 결정 9). 협업방에는 답변이 시작될 때와 글자 없이 도구가
 * 끝날 때마다 오고(이슈 #551), 1:1에는 방에 막 들어온 화면에만 온다.
 */
export const THINKING_ACTIVITY = 'THINKING';

/** 방에 접근할 수 없다는 뜻의 에러 코드(백엔드 ErrorFrame이 02·EDGE에서 쓰는 값). */
const FORBIDDEN_CODE = 'FORBIDDEN';
/**
 * AI 턴이 끝났다는 오류 코드. INTERNAL_ERROR는 넣지 않는다 — 서버가 메시지 하나를 처리하지 못했다고 보낸 사람에게만 답할 때도
 * 쓰는 코드라, 여기 두면 남이 부른 답변의 진행 표시와 흐르는 말풍선까지 그 사람 화면에서 끝난다(이슈 #551). 턴이 정말
 * 실패했으면 msgId를 단 failed 끝 프레임이 먼저 온다.
 */
const TERMINAL_AI_ERROR_CODES = new Set([
  'MODEL_UNAVAILABLE',
  'AI_TURN_TIMEOUT',
  'AI_TOOL_CALL_NOT_EXECUTED',
]);
/** 방의 AI 작업이 닫혀 기다리던 요청이 모두 취소됐다는 오류 코드. */
const WAITING_CANCELLED_CODE = 'MESSAGE_DELIVERY_FAILED';
/** 이미 AI에게 물은 메시지라서 "AI에게 묻기"를 거절한다는 오류 코드. */
const ALREADY_ASKED_CODE = 'ALREADY_ASKED';

/** 방의 AI 답변·요청에 관한 오류인지. 방 모두에게 오므로 내가 보낸 메시지의 결과로 읽으면 안 된다. */
export function isAnswerError(code: string): boolean {
  return TERMINAL_AI_ERROR_CODES.has(code) || code === WAITING_CANCELLED_CODE;
}

/** 메시지 하나. 사람과 AI를 role이 아니라 보낸 사람 유무로 가른다 — 협업방에는 보낸 사람이 여럿이다. */
export interface RoomMessage {
  /** 서버가 준 msgId(이슈 #190). 이력과 실시간이 같은 메시지를 가리키는 근거다. */
  id: string;
  /** 보낸 화면이 붙인 임시 id(이슈 #564). 보낸 화면이 자기 질문을 알아보는 데 쓴다. 싣지 않는 옛 서버의 이력에는 없다. */
  clientMsgId?: string | null;
  /** 방 안에서의 순서. 정렬과 따라잡기 커서로만 쓰고 연속성은 가정하지 않는다. */
  seq: number;
  /** 사람이 보낸 것이면 그 사람, AI 답변이면 null. */
  from: PresenceParticipant | null;
  content: string;
  /** AI 답변이 아직 흐르는 중인지. 사람 메시지는 언제나 false다. */
  streaming: boolean;
  /**
   * AI 답변이 평범하게 끝나지 않았다면 그 사유(이슈 #162, §3.2). 정상 종료·사람 메시지는 null이다.
   *
   * streaming과 겹치지 않는다 — streaming은 "아직 흐르는가"이고 이쪽은 "왜 끝났는가"다. 끝난
   * 답변은 둘 다 봐야 화면이 "중지됨"과 평범한 완료를 가른다.
   *
   * 실시간 프레임(chat.answer.status)과 이력(MsgItem.status) 양쪽에서 채운다. 이력에서도
   * 읽어야 방을 다시 열었을 때 중지 표시가 살아남는다.
   */
  terminalStatus: TerminalStatus | null;
  /**
   * 이 AI 답변을 불러낸 턴의 식별자(이슈 #160). 사람 메시지와 REST 이력은 null이다 —
   * 이력에는 저장되지 않는 값이고, 지나간 턴은 어차피 중지할 수 없기 때문이다.
   *
   * 서버는 그 턴을 요청한 사람의 취소만 받는다(이슈 #413 — 예전엔 보낸 연결).
   */
  turnId: string | null;
  /**
   * 이 AI 답변을 받는 내가 요청한 사람인지(이슈 #413). 서버가 받는 사람마다 채워 보낸다 — 방을 떠났다 돌아와도(새
   * 연결·새로고침) 중지 버튼을 띄우는 근거다. 사람 메시지·이력은 false다.
   */
  mine: boolean;
  citations: Citation[];
  restrictedResultsOmitted: boolean;
  /** 방 문서 검색이 FOUND가 아니었을 때의 안내(이슈 #353). 재접속 복원 대상이 아니라 그 턴에만
   * 실시간으로 실려 온다 — 이력(toRoomMessage)에서는 항상 null이다. */
  groundingNotice: ChatAnswerFrame['groundingNotice'];
  /** 협업방에서 `@SOL`·`@FIN`·`@LAW`로 멘션해 역할별 페르소나로 답했을 때의 표시(이슈 #357).
   * groundingNotice와 달리 메시지에 저장돼 이력(toRoomMessage)에서도 복원된다. */
  agent: ChatAnswerFrame['agent'];
  /** 사람 메시지에 실린 첨부. 이름만 든다. AI 답변은 언제나 빈 배열이다. */
  attachments: MessageAttachment[];
  /** 이 사람 메시지를 지금 내가 그대로 AI에게 물을 수 있는지(이슈 #486). 협업방 화면이 버튼을 보일 근거다. 서버가 채운 값을 따른다. */
  askable?: boolean;
  /** 이 AI 답변이 응한 사람 메시지의 id(이슈 #486). 화면이 그 메시지에 "AI 질의됨" 칩을 단다. 멘션을 붙여 보낸 메시지와 나중에 물은 메시지가 같다.
   * 1:1은 이 값으로 답변의 질문을 찾는다(이슈 #572). */
  askedMsgId?: string | null;
  /** 이 사람 메시지가 이어서 묻는 앞 답변(이슈 #547). 화면이 메시지 위에 "FIN 답변 이어서" 칩을 단다. */
  handoff?: HandoffRef | null;
  /** 이 AI 답변이 저장한 기억(이슈 #541). 답변이 끝나거나 방에 들어올 때 온다. */
  memories?: SavedMemory[];
  /** 저장을 부탁받았는데 이 답변에서 저장한 기억이 없다(이슈 #541). 모델이 저장했다고 말했을 수 있어 화면이 알린다. */
  nothingSaved?: boolean;
  /** 이 AI 답변이 만든 스킬 초안(이슈 #540). 기억과 같은 때 온다. */
  skillDraft?: SkillDraft | null;
  /** 스킬을 만들어 달라고 부탁받았는데 이 답변에서 만든 초안이 없다(이슈 #540). nothingSaved와 같은 까닭으로 알린다. */
  nothingDrafted?: boolean;
  /** 웹에서 찾아 달라고 부탁받았는데 이 답변이 찾지 못했거나 찾지 않았다. nothingSaved와 같은 까닭으로 알린다. */
  webNotice?: ChatAnswerFrame['webNotice'];
  /** 멈춘 이 답변에 저장된 등급이 기밀이다(이슈 #544). 근거가 오지 않으므로 화면은 이 값으로 등급을 알린다. */
  stoppedSecret?: boolean;
  /** 이 답변이 회의록이고 본 대화의 범위가 서버에 남아 있다(이슈 #619). */
  minutes?: boolean;
  /** 이 회의록 답변의 회의 기록(이슈 #620). 이력으로만 온다. */
  meeting?: MeetingRef | null;
  /**
   * 서버가 저장한 생성 시각(ISO-8601, 이슈 #417). 이력은 늘 가지고 있고, 실시간 프레임은 1:1·옛 서버에서는 싣지 않아 null일 수
   * 있다. 한 번 얻은 시각은 null로 되돌리지 않고, 이력으로 다시 받으면 저장값으로 맞춘다.
   */
  createdAt: string | null;
  /**
   * 앞에 빈틈이 있어 아직 붙이지 못한 조각(이슈 #413). 방에 들어올 때 받는 지금까지 내용과 방 프레임은 서로 다른 길로
   * 와 순서가 섞인다 — 지금까지 내용보다 뒤 조각이 먼저 오면 버리지 않고 들고 있다가 앞이 채워지면 붙인다. 버리면 그 뒤
   * 조각도 모두 빈틈 뒤라 끝 프레임까지 글자가 멈춘다. 흐르는 AI 답변에만 있다.
   */
  heldChunks?: readonly AnswerChunk[];
}

/** 위치(offset)를 단 답변 조각. */
export interface AnswerChunk {
  offset: number;
  delta: string;
}

/** 들고 있는 조각의 상한 — 앞이 끝내 안 채워져도 끝 프레임의 전체 내용이 메우므로 넘치는 것은 버린다. */
const MAX_HELD_CHUNKS = 200;

/**
 * 참가자가 되거나 참가가 끝난 것을 시간 순서에 남기는 줄. 목록(#26)이 "지금 누가 접속해 있나"라면
 * 이쪽은 "언제 누가 이 방에 들어오고 나갔나"다 — 그래서 상태가 아니라 메시지 흐름에 낀다.
 *
 * 서버가 SYSTEM 메시지로 저장한 줄이라 id·seq가 메시지와 같은 체계다. 이력과 실시간
 * (participant.changed)이 같은 줄을 id로 알아보고, seq 자리에 끼운다.
 *
 * 문구를 여기서 만들지 않고 사건과 사람만 담는다 — 어떻게 쓸지는 화면이 정하는 편이
 * 갈아끼우기 쉽다. 사람은 subject로 식별하고 표시는 displayName으로 한다(이슈 #130).
 */
export interface RoomMembershipNotice {
  id: string;
  seq: number;
  event: 'join' | 'leave';
  participant: PresenceParticipant;
  /** 줄이 저장된 시각(ISO-8601, 이슈 #417). 모르면 null·생략. */
  createdAt?: string | null;
}

/**
 * 승인 요청이 생기거나 승인·반려로 처리된 때 대화 흐름에 남는 줄(이슈 #407). 입퇴장 줄과 같은 SYSTEM
 * 메시지라 id·seq 체계가 같고, 이력과 실시간(approval.changed)이 같은 줄을 id로 알아본다.
 *
 * 요청한 메시지의 내용은 담지 않는다 — 누가 누구에게 무엇을 했는지만 남기고, 요청 내용은 요청자·지정된 사람이
 * 읽는 REST 목록에 있다. 문구는 입퇴장 줄처럼 화면이 정한다.
 */
export interface RoomApprovalNotice {
  id: string;
  seq: number;
  approvalId: string;
  event: 'requested' | 'approved' | 'rejected';
  requester: PresenceParticipant;
  target: PresenceParticipant;
  /** 승인을 요청한 원글의 id(이슈 #416). 이 필드가 생기기 전에 저장된 줄은 null이라 한 줄 문구로만 보인다. */
  originMsgId: string | null;
  /** 반려 사유(이슈 #416). 반려가 아니거나 사유를 적지 않았으면 null이다. */
  reason: string | null;
  /** 줄이 저장된 시각(ISO-8601, 이슈 #417). 모르면 null·생략. */
  createdAt?: string | null;
}

export type RoomNotice = RoomMembershipNotice | RoomApprovalNotice;

/** 대화 흐름에 놓이는 것. 사람·AI 메시지이거나, 입퇴장·승인 시스템 줄이다. */
export type RoomEntry = RoomMessage | RoomNotice;

/** 입퇴장 줄인지. 판별 태그를 따로 두지 않고 필드 유무로 가른다 — 메시지 쪽 모양을 건드리지 않으려는 것이다. */
export function isMembershipNotice(
  entry: RoomEntry,
): entry is RoomMembershipNotice {
  return 'participant' in entry;
}

export function isApprovalNotice(
  entry: RoomEntry,
): entry is RoomApprovalNotice {
  return 'approvalId' in entry;
}

/** 메시지가 아닌 시스템 줄인지(입퇴장·승인). 메시지만 다루는 곳이 이것으로 걸러낸다. */
export function isNotice(entry: RoomEntry): entry is RoomNotice {
  return isMembershipNotice(entry) || isApprovalNotice(entry);
}

/**
 * 방 위에 얹어두는 시스템 알림(이슈 #29). severity가 warning인 것만 여기 남는다 — info는
 * 지나가도 되는 안내라 토스트로 띄우고 상태에 남기지 않는다(use-collab-room.ts).
 *
 * 같은 code는 최신 1건만 남긴다. 위험 질문 배치가 30초마다 도는 계약(#27)이라 같은 사유가
 * 되풀이해서 오는데, 그때마다 배너가 쌓이면 방을 덮는다. 자리를 옮기지 않고 그 자리의 내용만
 * 갈아끼우는 것은 읽던 배너가 튀지 않게 하려는 것이다.
 */
export interface SystemNotice {
  code: string;
  message: string;
  traceId: string;
}

/** 서버가 message를 비워 보냈을 때 대신 쓸 문구. 계약상 오지 않아야 하지만, 빈 배너는 아무것도
 * 알리지 못하면서 자리만 차지한다 — 알림이 왔다는 사실 자체는 남긴다. */
const GENERIC_NOTICE_MESSAGE = '확인이 필요한 알림이 도착했습니다.';

/** 알림 문구. 배너(상태)와 토스트(훅) 두 경로가 같은 폴백을 쓰도록 여기 한 곳에 둔다. */
export function noticeMessage(message: string): string {
  return message === '' ? GENERIC_NOTICE_MESSAGE : message;
}

/** 서버가 보낸 오류. code가 FORBIDDEN이면 방을 그릴 수 없고, 그 외에는 방 위에 얹어 알린다. */
export interface RoomError {
  code: string;
  message: string;
  traceId: string;
  /** 서버가 잃었거나 받아들이지 않은 메시지(이슈 #561). 그 밖의 오류에는 없다. */
  clientMsgId?: string | null;
}

export interface RoomState {
  /** 입장 순서대로의 참여자. 같은 사람의 join이 두 번 도착해도(재연결·스냅샷 재생) 한 번만 센다. */
  participants: PresenceParticipant[];
  messages: RoomEntry[];
  /** 닫기 전까지 방 위에 남아 있는 알림. 도착 순서대로다. */
  notices: SystemNotice[];
  error: RoomError | null;
  /**
   * 지금까지 받은 가장 큰 seq — 재접속 따라잡기의 커서다(이슈 #190).
   *
   * 아직 아무것도 못 받았으면 null이고, 그때 재접속하면 커서 없이 최근 이력 한 페이지를 다시 받는다.
   * 연속성은 가정하지 않는다: 블록 예약이 구멍을 남기므로 "다음 번호"가 아니라 "이 번호보다
   * 큰 것"을 요구하는 값으로만 쓴다.
   */
  lastSeq: number | null;
  /**
   * 만드는 중인데 아직 말풍선이 없는 AI 답변의 id → seq. 이력에서 PENDING이던 것(이슈 #413)과 시작 알림을 받은 것(이슈
   * #555)이다. 신호가 끊긴 사이 그 답이 끝나면 끝 프레임도 지금까지 내용도 오지 않는다 — 따라잡기 커서를 그 앞에서
   * 멈춰(catchUpCursor) 다음 따라잡기가 끝난 답을 다시 가져오게 한다. 그래서 진행 표시와 달리 연결이 끊겨도 지우지 않는다.
   * 말풍선이 생기거나 이력이 끝난 상태로 오면 더는 보지 않는다.
   */
  pendingAnswers: Record<string, number>;
  /**
   * 지금 AI 턴이 실행 중인 도구(이슈 #397). 방마다 AI 턴은 한 번에 하나라 한 칸이고, 다음 도구가 시작하면
   * 덮어쓴다. 도구 끝 알림, 그 턴 답변의 종료, 종결 오류, 연결 끊김(clearLiveProgress)에서 지운다 — 다시
   * 구독하면 서버가 지금 모습을 새로 보낸다.
   */
  activity: RoomActivity | null;
  /**
   * AI가 파일을 만들거나 등록하기 전에 기다리는 확인(이슈 #435). 한 턴에 하나씩만 기다린다. 기다림이 끝났다는
   * 알림, 그 턴 답변의 종료, 종결 오류, 연결 끊김에서 지운다 — 다시 붙으면 서버가 아직 기다리는 확인을 다시 준다.
   */
  confirmation: RoomConfirmation | null;
  /**
   * 앞 답변이 끝나기를 기다리는 AI 요청(이슈 #551). 온 순서대로 둔다. 활동과 달리 여러 개일 수 있어 따로 모으고,
   * 앞 답변이 실패해도 남는다. 시작·취소 신호와 연결 끊김에서 지운다.
   */
  waiting: WaitingAnswer[];
  /**
   * 이미 시작했거나 취소된 턴의 turnId(이슈 #551). 방에 들어올 때 받는 지금 모습은 방 프레임과 다른 길로 와서, 그
   * 턴의 시작·취소보다 늦은 "기다리는 중"이 올 수 있다 — 지울 신호가 이미 지나갔으므로 받지 않는다.
   */
  leftQueue: ReadonlySet<string>;
  /**
   * 이 화면에서 "AI에게 묻기"로 보낸 메시지 id → 그 턴(이슈 #486). 답변이 생기기까지 버튼을 감춰 연달아 누르는 것을
   * 막는다 — 판정은 서버가 한다. 시작하지 못하고 취소되거나(이슈 #556) 거절되면(이슈 #558) 지워 다시 물을 수 있게 한다.
   */
  asked: ReadonlyMap<string, string>;
  /**
   * asked 중 물은 뒤 신호가 끊긴 턴의 turnId(이슈 #558). 끊긴 사이의 취소·거절은 다시 오지 않아, 다시 붙은 뒤에는 서버가
   * 말해 주는 것만 믿는다(isAskPending).
   */
  interruptedAsks: ReadonlySet<string>;
  /**
   * 지금까지 이력으로 받은 가장 작은 seq(이슈 #480) — 위로 스크롤해 이전 분을 이어 받을 때의 커서다. 이력을 한 건도 못
   * 받았으면 null이다. 화면에 그린 줄이 아니라 서버가 준 행 기준이라, 그리지 않는 줄(SYSTEM·빈 예약 행)만 있는 분도
   * 지나쳐 간다.
   */
  oldestSeq: number | null;
  /** 이 앞에 아직 받지 못한 이력이 더 있는지(이슈 #480). 요청한 건수를 꽉 채워 받았으면 있다고 본다. */
  hasMoreHistory: boolean;
}

/** 실행 중인 도구 하나| null;
}

/** 실행 중인 도구 하나. 문구는 화면이 kind로 고른다(lib/chat/activity.ts). */
export interface RoomActivity {
  /** 그 턴의 AI 답변 msgId — 답변 말풍선이 이미 있으면 그 아래에 붙인다. */
  msgId: string;
  kind: string;
  target: string | null;
  agent: ChatAnswerFrame['agent'];
}

/** 요청자의 확인을 기다리는 도구 실행 하나(이슈 #435). mine이 true인 화면만 확인 모달을 띄운다. */
export interface RoomConfirmation {
  confirmationId: string;
  /** 그 턴의 AI 답변 msgId. */
  msgId: string;
  kind: string;
  target: string | null;
  /** 서버가 보낸 순간의 남은 시간(밀리초). 확인 모달이 받은 때부터 스스로 센다. */
  expiresInMs: number;
  mine: boolean;
}

/** 앞 답변이 끝나기를 기다리는 AI 요청 하나(이슈 #551). */
export interface WaitingAnswer {
  turnId: string;
  /** 부른 역할 에이전트. `@AI`면 null이다. */
  agent: ChatAnswerFrame['agent'];
}

export const initialRoomState: RoomState = {
  participants: [],
  messages: [],
  notices: [],
  error: null,
  lastSeq: null,
  pendingAnswers: {},
  activity: null,
  confirmation: null,
  waiting: [],
  leftQueue: new Set(),
  asked: new Map(),
  interruptedAsks: new Set(),
  oldestSeq: null,
  hasMoreHistory: false,
};

/**
 * 진행 중 표시와 기다리는 확인을 지운다. 확인은 다시 붙을 때 서버가 아직 기다리는 것을 다시 준다(이슈 #435) — 끊긴
 * 사이에 끝났으면 그 끝 알림을 못 받아 모달이 남으므로 함께 지운다.
 */
function clearActivity(state: RoomState): RoomState {
  return state.activity === null && state.confirmation === null
    ? state
    : { ...state, activity: null, confirmation: null };
}

/** 그 턴의 기다리는 확인만 지운다 — 답변이 끝나면 더 확인할 것이 없다(이슈 #435). */
function clearConfirmationOf(state: RoomState, msgId: string): RoomState {
  return state.confirmation?.msgId === msgId
    ? { ...state, confirmation: null }
    : state;
}

/**
 * 이 방의 신호가 끊겼을 때(연결 끊김·구독 해지) 진행 중 표시와 기다리는 요청을 지운다 — 끊긴 동안 끝·시작 알림을 놓칠 수
 * 있다(이슈 #397·#551). 다시 붙으면 서버가 지금 모습을 새로 보낸다. 그때까지 물어 둔 것은 끊긴 적이 있다고 적는다(이슈 #558).
 */
export function clearLiveProgress(state: RoomState): RoomState {
  const cleared = clearActivity(state);
  const quiet =
    cleared.waiting.length === 0 ? cleared : { ...cleared, waiting: [] };
  return quiet.asked.size === 0
    ? quiet
    : { ...quiet, interruptedAsks: new Set(quiet.asked.values()) };
}

/** 그 턴이 대기열을 떠났다고 적고(시작·취소) 기다리는 표시를 지운다. 답변 조각마다 불리므로 바뀔 것이 없으면 그대로 둔다. */
function leaveQueue(state: RoomState, turnId: string | null): RoomState {
  if (turnId === null || state.leftQueue.has(turnId)) return state;
  return {
    ...state,
    waiting: state.waiting.filter((entry) => entry.turnId !== turnId),
    leftQueue: new Set(state.leftQueue).add(turnId),
  };
}

/** "AI에게 묻기"로 이 메시지를 보냈다고 적는다. 다시 물으면 새 턴으로 바꾼다. */
export function markAsked(
  state: RoomState,
  msgId: string,
  turnId: string,
): RoomState {
  return { ...state, asked: new Map(state.asked).set(msgId, turnId) };
}

/** 취소되거나 거절된 턴으로 물었던 메시지를 다시 물을 수 있게 푼다. 그 뒤 다시 물었으면 턴이 달라 풀지 않는다. */
function releaseAsked(state: RoomState, turnId: string | null): RoomState {
  const left = [...state.asked].filter(([, asked]) => asked !== turnId);
  return left.length === state.asked.size
    ? state
    : { ...state, asked: new Map(left) };
}

/**
 * 이 화면에서 물은 것이 아직 살아 있어 "AI에게 묻기"를 감춰야 하는지(이슈 #558). 물은 뒤 신호가 끊긴 적이 없으면 물은 대로
 * 믿는다. 끊겼으면 그사이의 이력을 받을 때까지(caughtUp) 기다린 뒤, 시작했거나 차례를 기다린다고 서버가 알린 것만 감춘다 —
 * 취소·거절된 것과 서버에 닿지 못한 것은 다시 물을 수 있어야 한다. 끝난 답변은 이력의 askedMsgId로 화면이 따로 안다.
 */
export function isAskPending(
  state: RoomState,
  msgId: string,
  caughtUp: boolean,
): boolean {
  const turnId = state.asked.get(msgId);
  if (turnId === undefined) return false;
  return (
    !caughtUp ||
    !state.interruptedAsks.has(turnId) ||
    state.leftQueue.has(turnId) ||
    state.waiting.some((entry) => entry.turnId === turnId)
  );
}

/** 그 msgId의 답변이 이미 있고 더 흐르지 않는지. 말풍선이 아직 없으면(도구가 첫 글자보다 먼저 돎) false다. */
function isFinishedAnswer(state: RoomState, msgId: string): boolean {
  const index = messageIndexById(state, msgId);
  if (index === null) return false;
  const entry = state.messages[index];
  return !isNotice(entry) && !entry.streaming;
}

/** 그 턴의 진행 중 표시만 지운다. 다른 턴의 표시는 그대로 둔다. */
function clearActivityOf(state: RoomState, msgId: string): RoomState {
  return state.activity?.msgId === msgId ? { ...state, activity: null } : state;
}

/** error.code가 방 접근 거부인지. 화면은 이 경우에만 방 대신 안내를 그린다. */
export function isForbidden(error: RoomError | null): boolean {
  return error?.code === FORBIDDEN_CODE;
}

export function clearRoomError(state: RoomState): RoomState {
  return state.error === null ? state : { ...state, error: null };
}

/** 알림 하나를 닫는다. 같은 code는 어차피 한 건뿐이라 code로 지운다. */
export function dismissNotice(state: RoomState, code: string): RoomState {
  const notices = state.notices.filter((notice) => notice.code !== code);
  return notices.length === state.notices.length
    ? state
    : { ...state, notices };
}

/** 같은 code가 이미 있으면 그 자리에서 갈아끼우고, 없으면 뒤에 붙인다. */
function upsertNotice(state: RoomState, frame: SystemNoticeFrame): RoomState {
  const notice: SystemNotice = {
    code: frame.code,
    message: noticeMessage(frame.message),
    traceId: frame.traceId,
  };
  const index = state.notices.findIndex(
    (current) => current.code === notice.code,
  );
  if (index === -1) {
    return { ...state, notices: [...state.notices, notice] };
  }
  const notices = [...state.notices];
  notices[index] = notice;
  return { ...state, notices };
}

/** 같은 msgId가 이미 흐름에 있는지. 이력과 실시간이 겹칠 때 한 번만 남기는 근거다(#190). */
function messageIndexById(state: RoomState, id: string): number | null {
  const index = state.messages.findIndex(
    (entry) => !isNotice(entry) && entry.id === id,
  );
  return index === -1 ? null : index;
}

/**
 * seq가 가리키는 자리에 메시지를 끼워 넣는다(이슈 #190).
 *
 * 앞에 붙는 진입 이력과 뒤에 붙는 재접속 따라잡기를 한 규칙으로 다루려는 것이다 — 어느
 * 쪽이든 "seq 순서대로 있어야 할 자리"는 같은 방식으로 구해진다. 입퇴장 줄도 seq가 있어
 * 메시지와 같은 규칙으로 자리를 찾는다.
 *
 * 흐름이 비었을 때는 커서로 가른다. 커서보다 큰 seq면 따라잡기라 끝에, 아니면 진입 이력이라
 * 앞에 둔다 — 이 경우에만 판단할 근거가 흐름 안에 없다.
 */
function insertBySeq(
  messages: RoomEntry[],
  incoming: RoomEntry[],
  cursor: number | null,
): RoomEntry[] {
  const merged = [...messages];
  for (const message of incoming) {
    let index: number | null = null;
    for (let i = merged.length - 1; i >= 0; i -= 1) {
      const entry = merged[i];
      if (entry.seq <= message.seq) {
        index = i + 1;
        break;
      }
      index = i;
    }
    if (index === null) {
      index = cursor !== null && message.seq > cursor ? merged.length : 0;
    }
    merged.splice(index, 0, message);
  }
  return merged;
}

/** 받은 것 중 가장 큰 seq. 커서는 뒤로 가지 않는다. `use-collab-room.ts`가 최초 연결
 * 따라잡기(#208)에서 `lastSeqRef`를 setState 렌더를 기다리지 않고 그 자리에서 미리 계산할
 * 때도 같은 규칙을 쓰려고 내보낸다 — 규칙이 두 곳에 따로 적히면 어긋날 수 있다. */
export function advanceCursor(current: number | null, seq: number): number {
  return current === null || seq > current ? seq : current;
}

/**
 * 재연결·따라잡기에 실을 커서(이슈 #413). 받은 가장 큰 seq(lastSeq)에서, 아직 흐르는 중인 AI 말풍선과 말풍선이 생기기 전인
 * 답변(pendingAnswers) 앞에서 멈춘다 — 끊긴 사이 그 답이 끝났으면 끝 프레임이 안 오는데, 커서가 그 seq를 지나 있으면
 * 따라잡기도 그 행을 다시 가져오지 않는다. 이미 받은 행이 다시 와도 applyHistory가 id로 거른다.
 *
 * 받은 메시지가 없으면 준비 중인 답변을 알아도 null이다 — 그 앞부터만 받으면 이전 대화가 빠진다(이슈 #555).
 */
export function catchUpCursor(state: RoomState): number | null {
  if (state.lastSeq === null) return null;
  let cursor = state.lastSeq;
  const holdBefore = (seq: number) => {
    cursor = Math.min(cursor, seq - 1);
  };
  for (const entry of state.messages) {
    if (!isNotice(entry) && entry.from === null && entry.streaming) {
      holdBefore(entry.seq);
    }
  }
  for (const [id, seq] of Object.entries(state.pendingAnswers)) {
    if (messageIndexById(state, id) === null) holdBefore(seq);
  }
  return cursor;
}

/** 이력을 받은 직후의 커서 — 상태가 반영되기 전에 따라잡기를 쏠 때 쓴다(use-room). catchUpCursor와 같은 규칙이다. */
export function historyCursor(
  current: number | null,
  items: ThreadMessageItem[],
): number | null {
  let cursor = items.reduce(
    (seen, item) => advanceCursor(seen, item.seq),
    current,
  );
  for (const item of items) {
    if (isPendingAnswer(item) && cursor !== null) {
      cursor = Math.min(cursor, item.seq - 1);
    }
  }
  return cursor;
}

/** 아직 만들어지는 중인(본문이 빈) AI 답변 행인지. */
function isPendingAnswer(item: ThreadMessageItem): boolean {
  return item.athKind === 'AGENT' && item.status === 'PENDING';
}

/**
 * 불러온 과거 대화를 흐름에 합친다(이슈 #190). 방 진입 시의 전체 이력과 재접속 시의 따라잡기가
 * 같은 함수를 쓴다 — 둘 다 "REST로 받은 메시지를 seq 자리에 넣는다"는 같은 일이다.
 *
 * 이미 있는 msgId는 건너뛴다 — 이력을 받기 전에 WS로 먼저 도착한 메시지가 있을 수 있고,
 * 그때 같은 말이 두 번 보이면 안 된다. 남는 것들은 seq로 정렬해 앞에 통째로 붙인다: 이력은
 * 진입 시점의 과거이고 지금 흐름에 있는 것은 그보다 새것이라, 둘을 섞어 정렬할 이유가 없다.
 *
 * PENDING·CANCELLED처럼 본문이 빈 행은 그리지 않는다 — 빈 말풍선은 아무것도 알리지 못하면서
 * 자리만 차지한다(chat.answer의 빈 패킷을 버리는 것과 같은 결).
 *
 * SYSTEM은 입퇴장 줄만 그린다. 나머지 SYSTEM은 사람도 AI도 아닌 줄을 이 화면이 표현할 방법이
 * 아직 없어서 그리지 않는다 — from이 null이면 AI 답변으로 보인다. 위험 알림은 system.notice
 * 배너가 따로 전한다(#29).
 */
export function applyHistory(
  state: RoomState,
  items: ThreadMessageItem[],
): RoomState {
  const settled = alignCreatedAt(settleStreamingAnswers(state, items), items);
  const restored = renderableEntries(items, settled);

  // 건너뛴 줄(SYSTEM·아직 빈 예약 행)도 커서는 지나쳐야 한다 — 그러지 않으면 다음 따라잡기가
  // 같은 것을 또 받아온다. 아직 빈 AI 답변 행은 따로 기억해 따라잡기 커서만 그 앞에서 멈춘다(catchUpCursor).
  const lastSeq = items.reduce(
    (cursor, item) => advanceCursor(cursor, item.seq),
    settled.lastSeq,
  );
  const pendingAnswers = { ...settled.pendingAnswers };
  for (const item of items) {
    if (isPendingAnswer(item)) pendingAnswers[item.id] = item.seq;
    else delete pendingAnswers[item.id];
  }
  if (restored.length === 0) return { ...settled, lastSeq, pendingAnswers };
  return {
    ...settled,
    messages: insertBySeq(settled.messages, restored, settled.lastSeq),
    lastSeq,
    pendingAnswers,
  };
}

/** 이력 행 중 화면에 그릴 것만 seq 순서로 고른다. 이미 흐름에 있는 msgId는 뺀다. */
function renderableEntries(
  items: ThreadMessageItem[],
  state: RoomState,
): RoomEntry[] {
  const known = new Set(state.messages.map((entry) => entry.id));
  return (
    items
      .filter((item) => !known.has(item.id))
      .filter((item) => item.athKind !== 'SYSTEM' || isKnownSystemLine(item))
      // 빈 본문은 아직 채워지지 않은 예약 행(PENDING)이라 그리지 않는다. 다만 중지·거부로 끝난
      // 답변은 비는 것이 정상이고 그 사실 자체가 보여야 할 내용이라 예외로 남긴다 — 여기서
      // 걸러 버리면 방을 다시 열었을 때 "중지됨"이 조용히 사라진다.
      // 첨부만 보낸 사람 메시지도 본문이 비지만 보여야 할 내용이 있다.
      .filter(
        (item) =>
          item.content !== '' ||
          isKnownSystemLine(item) ||
          terminalStatusOf(item.status) !== null ||
          item.attachments.length > 0,
      )
      .sort((left, right) => left.seq - right.seq)
      .map(toRoomEntry)
  );
}

/** 이력 페이지의 가장 작은 seq를 기존 값과 합친다. */
function mergeOldestSeq(current: number | null, items: ThreadMessageItem[]) {
  return items.reduce<number | null>(
    (oldest, item) =>
      oldest === null || item.seq < oldest ? item.seq : oldest,
    current,
  );
}

/**
 * 방 진입 때 받은 "가장 최근 limit건"(이슈 #480)을 흐름에 합치고, 이어 받을 커서(oldestSeq)와 더 있는지를 기록한다.
 * 합치는 일은 applyHistory와 같다. 더 있는지는 서버가 준 행 수로 가른다 — 그리지 않는 줄이 섞여 화면의 줄 수와 다를 수 있다.
 */
export function applyHistoryPage(
  state: RoomState,
  items: ThreadMessageItem[],
  limit: number,
): RoomState {
  const merged = applyHistory(state, items);
  return {
    ...merged,
    oldestSeq: mergeOldestSeq(merged.oldestSeq, items),
    hasMoreHistory: items.length >= limit,
  };
}

/**
 * 위로 스크롤해 받은 이전 분(이슈 #480)을 흐름 앞에 끼운다. applyHistory를 쓰지 않는 이유는 그쪽이 따라잡기 커서(lastSeq)와
 * 만드는 중인 답변(pendingAnswers)을 함께 갱신하기 때문이다 — 오래된 PENDING 행이 거기 섞이면 다음 재연결의 커서가
 * 그 앞으로 되감겨 그 뒤를 전부 다시 받는다. 여기서는 줄만 끼우고 나머지 상태는 건드리지 않는다.
 */
export function applyOlderHistory(
  state: RoomState,
  items: ThreadMessageItem[],
  limit: number,
): RoomState {
  const restored = renderableEntries(items, state);
  return {
    ...state,
    messages:
      restored.length === 0
        ? state.messages
        : insertBySeq(state.messages, restored, state.lastSeq),
    oldestSeq: mergeOldestSeq(state.oldestSeq, items),
    hasMoreHistory: items.length >= limit,
  };
}

/**
 * 이미 화면에 있는 메시지의 생성 시각을 이력의 저장값으로 맞춘다(이슈 #417). 실시간 프레임의 시각은 저장 행을 만드는 때와
 * 수 밀리초~수 초 어긋날 수 있어, 같은 메시지가 보는 시점에 따라 다른 분으로 보이지 않게 저장값을 따른다.
 */
function alignCreatedAt(
  state: RoomState,
  items: ThreadMessageItem[],
): RoomState {
  const stored = new Map(items.map((item) => [item.id, item.createdAt]));
  let changed = false;
  const messages = state.messages.map((entry) => {
    const createdAt = stored.get(entry.id);
    if (!createdAt || createdAt === entry.createdAt) return entry;
    changed = true;
    return { ...entry, createdAt };
  });
  return changed ? { ...state, messages } : state;
}

/**
 * 화면에서 아직 흐르는 중인 AI 말풍선이 이력에서는 끝나 있으면(완료·중지·거부·실패) 이력의 내용·상태·근거로 마무리한다
 * (이슈 #413). 끊긴 사이 끝나 끝 프레임을 놓친 답이다 — 그 턴의 진행 표시도 끝 알림을 못 받았으니 지운다. 실패는
 * 서버가 받은 내용을 버렸으므로 흐르던 조각도 비운다. 이력이 아직 PENDING이면 건드리지 않는다 — 들어올 때 받는 지금까지
 * 내용과 이어 오는 조각이 채운다.
 */
function settleStreamingAnswers(
  state: RoomState,
  items: ThreadMessageItem[],
): RoomState {
  let next = state;
  for (const item of items) {
    if (item.athKind !== 'AGENT' || item.status === 'PENDING') continue;
    const index = messageIndexById(next, item.id);
    if (index === null) continue;
    const target = next.messages[index] as RoomMessage;
    if (!target.streaming) continue;
    const messages = [...next.messages];
    messages[index] = {
      ...target,
      content: item.content,
      streaming: false,
      terminalStatus: terminalStatusOf(item.status),
      citations: item.citations ?? target.citations,
      memories: item.memories ?? target.memories,
      nothingSaved: item.nothingSaved ?? target.nothingSaved,
      skillDraft: item.skillDraft ?? target.skillDraft,
      nothingDrafted: item.nothingDrafted ?? target.nothingDrafted,
      webNotice: item.webNotice ?? target.webNotice,
      stoppedSecret: item.stoppedSecret ?? target.stoppedSecret,
      minutes: item.minutes ?? target.minutes,
      meeting: item.meeting ?? target.meeting,
      agent: item.agent ?? target.agent,
    };
    next = clearConfirmationOf(
      clearActivityOf({ ...next, messages }, item.id),
      item.id,
    );
  }
  return next;
}

/** 승인 사건 이름을 줄의 event로. 모르는 값이면 null이다 — 서버가 사건을 더해도 화면이 깨지지 않게 한다. */
function approvalEventOf(event: string): RoomApprovalNotice['event'] | null {
  switch (event) {
    case 'REQUESTED':
      return 'requested';
    case 'APPROVED':
      return 'approved';
    case 'REJECTED':
      return 'rejected';
    default:
      return null;
  }
}

/** 화면이 그릴 줄을 아는 SYSTEM 메시지인지. 모르는 승인 사건은 그리지 않고 건너뛴다. */
function isKnownSystemLine(item: ThreadMessageItem): boolean {
  if (item.membership != null) return true;
  return item.approval != null && approvalEventOf(item.approval.event) !== null;
}

/** 입퇴장·승인 줄이면 그 줄로, 아니면 메시지로 옮긴다. */
function toRoomEntry(item: ThreadMessageItem): RoomEntry {
  const approvalEvent =
    item.approval == null ? null : approvalEventOf(item.approval.event);
  if (item.approval != null && approvalEvent !== null) {
    return {
      id: item.id,
      seq: item.seq,
      approvalId: item.approval.approvalId,
      event: approvalEvent,
      requester: {
        subject: item.approval.requesterSubject,
        displayName: item.approval.requesterDisplayName,
      },
      target: {
        subject: item.approval.targetSubject,
        displayName: item.approval.targetDisplayName,
      },
      originMsgId: item.approval.originMsgId ?? null,
      reason: item.approval.reason ?? null,
      createdAt: item.createdAt ?? null,
    };
  }
  if (item.membership == null) return toRoomMessage(item);
  return {
    id: item.id,
    seq: item.seq,
    event: item.membership.event === 'JOINED' ? 'join' : 'leave',
    participant: {
      subject: item.membership.subject,
      displayName: item.membership.displayName,
    },
    createdAt: item.createdAt ?? null,
  };
}

/** 이력 한 줄을 화면이 아는 모양으로. subject는 WS 프레임의 from과 같은 값이다(이슈 #190). */
function toRoomMessage(item: ThreadMessageItem): RoomMessage {
  return {
    id: item.id,
    clientMsgId: item.clientMsgId,
    seq: item.seq,
    from:
      item.athKind === 'HUMAN'
        ? {
            subject: item.authorSubject ?? '',
            displayName: item.authorDisplayName ?? item.authorSubject ?? '',
          }
        : null,
    content: item.content,
    streaming: false,
    terminalStatus: terminalStatusOf(item.status),
    turnId: null,
    mine: false,
    // 저장된 근거(방 문서·웹 출처)를 이력에서도 복원한다(이슈 #401). 안내(groundingNotice)·권한 제외는 저장되지 않는다.
    citations: item.citations ?? [],
    restrictedResultsOmitted: false,
    groundingNotice: null,
    agent: item.agent ?? null,
    attachments: item.attachments,
    askable: item.askable ?? false,
    askedMsgId: item.askedMsgId ?? null,
    handoff: item.handoff ?? null,
    memories: item.memories,
    nothingSaved: item.nothingSaved,
    skillDraft: item.skillDraft,
    nothingDrafted: item.nothingDrafted,
    webNotice: item.webNotice,
    stoppedSecret: item.stoppedSecret,
    minutes: item.minutes,
    meeting: item.meeting,
    createdAt: item.createdAt ?? null,
  };
}

/**
 * 이력 행의 status를 화면이 쓰는 종료 사유로 옮긴다. 저장된 값은 대문자라 그대로 쓸 수 없다.
 *
 * FAILED도 남긴다(이슈 #413 결정 8) — 예전엔 "사용자가 고른 결말이 아니다"라며 버려, 빈 본문의 실패 행이 이력에서 아예
 * 사라졌다. 자리를 비운 사이 실패한 답을 돌아온 사람이 알 수 있어야 한다. "중지됨"과는 문구로 가른다.
 */
function terminalStatusOf(
  status: ThreadMessageItem['status'],
): TerminalStatus | null {
  if (status === 'CANCELLED') return 'cancelled';
  if (status === 'DENIED') return 'denied';
  if (status === 'FAILED') return 'failed';
  return null;
}

/** 명단에 이미 있는 사람인지. 같은 사람인지는 subject로만 가른다 — 표시 이름은 바뀔 수 있다. */
function hasParticipant(state: RoomState, subject: string): boolean {
  return state.participants.some(
    (participant) => participant.subject === subject,
  );
}

/** 명단에서 같은 subject가 겹치면 먼저 온 쪽을 남긴다(서버가 보내는 순서가 입장 순서다). */
function distinctBySubject(
  participants: PresenceParticipant[],
): PresenceParticipant[] {
  const bySubject = new Map<string, PresenceParticipant>();
  for (const participant of participants) {
    if (!bySubject.has(participant.subject)) {
      bySubject.set(participant.subject, participant);
    }
  }
  return [...bySubject.values()];
}

/**
 * participant.changed·approval.changed에 실려 온 입퇴장·승인 줄을 seq 자리에 넣는다. 이미 이력으로 받은 줄이면 건너뛴다.
 *
 * 커서(lastSeq)는 밀지 않는다. 이 줄의 seq는 방송 워커 밖에서 정해져, 그보다 작은 seq의 대화가
 * 아직 오는 중일 수 있다 — 여기서 커서를 밀면 그때 끊겼을 때 따라잡기가 그 대화를 건너뛴다.
 * 커서를 밀지 않아 다음 따라잡기가 이 줄을 다시 받아도 id로 걸러진다.
 */
function insertNotice(state: RoomState, notice: RoomNotice): RoomState {
  if (state.messages.some((entry) => entry.id === notice.id)) return state;
  return {
    ...state,
    messages: insertBySeq(state.messages, [notice], state.lastSeq),
  };
}

/** 같은 근거는 citationKey로 가린다 — 방 문서는 청크, 웹은 주소(이슈 #401). 예전엔 docId로 가려 같은 문서의
 * 청크 여러 개가 하나로 뭉쳤다. 키가 없는 근거는 합치지 않고 그대로 더한다. */
function mergeCitations(current: Citation[], incoming: Citation[]): Citation[] {
  const merged = [...current];
  const indexes = new Map<string, number>();
  merged.forEach((citation, index) => {
    const key = citationKey(citation);
    if (key !== null) indexes.set(key, index);
  });
  for (const citation of incoming) {
    const key = citationKey(citation);
    const index = key === null ? undefined : indexes.get(key);
    if (index === undefined) {
      if (key !== null) indexes.set(key, merged.length);
      merged.push(citation);
    } else {
      merged[index] = citation;
    }
  }
  return merged;
}

/**
 * 흐르는 중인 AI 답변의 자리. chat.answer는 이제 msgId로 직접 찾지만(이슈 #190), error
 * 프레임에는 msgId가 없어 "지금 흐르는 답변"을 뒤에서 찾는 이 방식이 아직 필요하다.
 */
function streamingAnswerIndex(state: RoomState): number | null {
  for (let index = state.messages.length - 1; index >= 0; index -= 1) {
    const message = state.messages[index];
    if (isNotice(message)) continue;
    if (message.from === null && message.streaming) return index;
  }
  return null;
}

/**
 * 지금 가진 답변 내용에 프레임을 적용한다(이슈 #413 결정 3·12).
 * - content(처음부터 그 시점까지 전체)가 있으면 지금 것보다 짧지 않을 때 통째로 바꾼다 — 짧으면 늦게 온 것이다.
 * - delta는 offset(답변의 몇 번째 글자부터인지)으로 이어 붙인다. 이미 가진 범위는 버리고, 겹친 앞부분은 잘라 내고,
 *   빈틈이 생기면(offset > 지금 길이) 붙이지 않고 들고 있다가(heldChunks) 앞이 채워지면 붙인다 — 화면의 내용은 언제나
 *   답변의 올바른 앞부분으로만 남는다. offset이 없으면(옛 서버) 예전처럼 이어 붙인다.
 * 길이는 UTF-16 단위(string.length) — 서버(Java String.length)와 같은 값으로 센다.
 */
function nextAnswerContent(
  current: string,
  held: readonly AnswerChunk[],
  frame: Pick<ChatAnswerFrame, 'delta' | 'offset' | 'content'>,
): { content: string; held: readonly AnswerChunk[] } {
  let content = current;
  if (frame.content != null && frame.content.length >= content.length) {
    content = frame.content;
  }
  let chunks = held;
  if (frame.delta !== '') {
    if (frame.offset == null) content += frame.delta;
    else chunks = [...held, { offset: frame.offset, delta: frame.delta }];
  }
  if (chunks.length === 0) return { content, held: chunks };
  // 위치 순으로 붙일 수 있는 것을 붙인다. 이미 가진 범위는 버리고 겹친 앞부분은 잘라 낸다. 빈틈 뒤 조각은 남긴다 —
  // 위치 순이라 하나가 남으면 그 뒤도 모두 빈틈 뒤다.
  const rest: AnswerChunk[] = [];
  for (const chunk of [...chunks].sort((a, b) => a.offset - b.offset)) {
    if (chunk.offset + chunk.delta.length <= content.length) continue;
    if (chunk.offset > content.length) {
      rest.push(chunk);
      continue;
    }
    content += chunk.delta.slice(content.length - chunk.offset);
  }
  return { content, held: rest.slice(0, MAX_HELD_CHUNKS) };
}

/**
 * 흐르는 중인 AI 답변에 프레임을 반영한다. 끝난 말풍선은 늦게 온 streaming 프레임이 다시 열지 않는다 — 방에 들어올 때
 * 받는 지금까지 내용과 방 프레임은 순서가 섞여 올 수 있다(이슈 #413).
 */
function extendAnswer(
  state: RoomState,
  index: number,
  frame: Pick<
    ChatAnswerFrame,
    | 'delta'
    | 'offset'
    | 'content'
    | 'status'
    | 'citations'
    | 'restrictedResultsOmitted'
    | 'groundingNotice'
    | 'agent'
    | 'mine'
    | 'createdAt'
    | 'memories'
    | 'nothingSaved'
    | 'skillDraft'
    | 'nothingDrafted'
    | 'webNotice'
    | 'stoppedSecret'
    | 'minutes'
  >,
): RoomState {
  const messages = [...state.messages];
  const target = messages[index] as RoomMessage;
  if (!target.streaming) {
    // 이미 끝난 말풍선 — 늦게 온 streaming은 다시 열지 않고, 늦게 온 끝 프레임은 상태를 바꾸지 않는다(이력으로 먼저
    // 마무리했거나 같은 끝이 두 번 온 경우). 더 긴 최종 내용과 근거만 받는다.
    if (frame.status === 'streaming' || target.terminalStatus === 'failed') {
      return state;
    }
    messages[index] = {
      ...target,
      content: nextAnswerContent(target.content, [], { ...frame, delta: '' })
        .content,
      citations: mergeCitations(target.citations, frame.citations),
      // 이력으로 받은 기억은 그 뒤의 취소까지 담고 있어 끝 프레임으로 되돌리지 않는다.
      memories: target.memories?.length ? target.memories : frame.memories,
      nothingSaved: target.nothingSaved || frame.nothingSaved,
      skillDraft: target.skillDraft ?? frame.skillDraft,
      nothingDrafted: target.nothingDrafted || frame.nothingDrafted,
      webNotice: target.webNotice ?? frame.webNotice,
      stoppedSecret: target.stoppedSecret || frame.stoppedSecret,
      minutes: target.minutes || frame.minutes,
    };
    return { ...state, messages };
  }
  const next = nextAnswerContent(
    target.content,
    target.heldChunks ?? [],
    frame,
  );
  const { heldChunks: _held, ...rest } = target;
  messages[index] = {
    ...rest,
    // 끝난 답에는 들고 있던 조각이 필요 없다 — 끝 프레임의 전체 내용이 메웠다.
    ...(frame.status === 'streaming' && next.held.length > 0
      ? { heldChunks: next.held }
      : {}),
    // 실패는 서버가 받은 내용을 버렸다 — 흐르던 조각도 비운다(남기면 새로고침했을 때 달라진다).
    content: frame.status === 'failed' ? '' : next.content,
    // streaming 외의 모든 상태가 종료다 — 예전에는 done만 봐서 취소·거부된 답변이 영영 흐르는
    // 중으로 남았다(COLLAB은 그 둘을 안 써서 드러나지 않던 구멍이다).
    streaming: frame.status === 'streaming',
    terminalStatus:
      frame.status === 'streaming'
        ? target.terminalStatus
        : isTerminalStatus(frame.status)
          ? frame.status
          : null,
    mine: target.mine || frame.mine === true,
    citations: mergeCitations(target.citations, frame.citations),
    restrictedResultsOmitted:
      target.restrictedResultsOmitted || frame.restrictedResultsOmitted,
    // 서버는 프레임마다 지금의 안내를 싣는다. 한 번 못 찾고 다시 찾은 답변은 안내가 없어져야 한다(이슈 #537).
    groundingNotice: frame.groundingNotice,
    // 역할별 에이전트는 한 턴에 한 번만 정해지고 사라지지 않는다(이슈 #357).
    agent: target.agent ?? frame.agent,
    // 처음 얻은 생성 시각을 지킨다 — 이후 프레임이 시각 없이 와도 지워지지 않는다(이슈 #417).
    createdAt: target.createdAt ?? frame.createdAt ?? null,
    memories: frame.memories?.length ? frame.memories : target.memories,
    nothingSaved: target.nothingSaved || frame.nothingSaved,
    skillDraft: frame.skillDraft ?? target.skillDraft,
    nothingDrafted: target.nothingDrafted || frame.nothingDrafted,
    webNotice: frame.webNotice ?? target.webNotice,
    stoppedSecret: target.stoppedSecret || frame.stoppedSecret,
    minutes: target.minutes || frame.minutes,
  };
  return { ...state, messages };
}

/** 그 턴의 "생각 중" 표시(THINKING)를 지운다 — 첫 글자가 오면 더 기다리는 중이 아니다(이슈 #413 결정 9). */
function clearThinkingOf(state: RoomState, msgId: string): RoomState {
  return state.activity?.msgId === msgId &&
    state.activity.kind === THINKING_ACTIVITY
    ? { ...state, activity: null }
    : state;
}

/**
 * 처음 보는 AI 답변의 말풍선을 만든다. 목록 끝이 아니라 seq 자리에 넣는다 — 방에 들어올 때 받는 지금까지 내용은 이력으로
 * 먼저 그린 뒤의 대기 질문(seq가 더 큼)보다 앞에 놓여야 한다(이슈 #413). 커서는 지금처럼 이 seq까지 민다.
 */
function insertAnswer(state: RoomState, frame: ChatAnswerFrame): RoomState {
  const { [frame.msgId]: _seen, ...pendingAnswers } = state.pendingAnswers;
  const message: RoomMessage = {
    id: frame.msgId,
    seq: frame.seq,
    from: null,
    content: '',
    streaming: true,
    terminalStatus: null,
    turnId: frame.turnId,
    mine: false,
    citations: [],
    restrictedResultsOmitted: false,
    groundingNotice: null,
    agent: null,
    attachments: [],
    askedMsgId: frame.askedMsgId ?? null,
    createdAt: frame.createdAt ?? null,
  };
  const inserted: RoomState = {
    ...state,
    // 말풍선이 생겼으니 준비 중으로 적어 둔 것으로 커서를 멈출 까닭이 없다 — 이제 흐르는 말풍선으로 멈춘다.
    pendingAnswers,
    messages: insertBySeq(state.messages, [message], state.lastSeq),
    lastSeq: advanceCursor(state.lastSeq, frame.seq),
  };
  const index = messageIndexById(inserted, frame.msgId) as number;
  return extendAnswer(inserted, index, frame);
}

/**
 * 프레임 하나를 상태에 접는다. 알 수 없는 프레임은 parse-frame.ts가 이미 걸러내므로
 * 여기 도착하는 것은 계약 안의 프레임뿐이고, switch는 그 전부를 다룬다.
 */
export function applyFrame(state: RoomState, frame: WsFrame): RoomState {
  switch (frame.type) {
    // 접속은 참여자 목록만 바꾼다. 방 목록과 방을 오가는 것은 입퇴장이 아니라 흐름에 줄을 남기지 않는다.
    case 'presence.join': {
      // 이미 아는 사람의 join이 또 오면(재연결 등) 목록을 건드리지 않는다.
      if (hasParticipant(state, frame.subject)) return state;
      return {
        ...state,
        participants: [
          ...state.participants,
          { subject: frame.subject, displayName: frame.displayName },
        ],
      };
    }

    // 명단은 서버가 방금 뜬 것이라 지금까지 쌓인 것보다 정확하다 — 덧붙이지 않고 갈아끼운다.
    // 재연결하면 다시 오므로, 끊긴 사이에 오간 입퇴장을 놓쳤어도 여기서 맞춰진다.
    case 'presence.snapshot':
      return { ...state, participants: distinctBySubject(frame.participants) };

    case 'presence.leave': {
      // join과 대칭이다. 모르는 사람의 퇴장은 목록을 건드리지 않는다.
      if (!hasParticipant(state, frame.subject)) return state;
      return {
        ...state,
        participants: state.participants.filter(
          (participant) => participant.subject !== frame.subject,
        ),
      };
    }

    // 여기 participants는 접속자(presence)라 참가자 명단과 다른 목록이고, 명단은 REST로 읽는
    // 참여자 시트가 들고 있다 — 재조회는 use-room이 신호로 내보낸다(이슈 #129·#172).
    // 참가자가 되거나 빠진 변경이면 서버가 남긴 입퇴장 줄이 함께 실려 와 흐름에 넣는다.
    case 'participant.changed':
      if (frame.msgId === null || frame.seq === null) return state;
      if (frame.action !== 'INVITED' && frame.action !== 'REMOVED')
        return state;
      return insertNotice(state, {
        id: frame.msgId,
        seq: frame.seq,
        event: frame.action === 'INVITED' ? 'join' : 'leave',
        participant: {
          subject: frame.subject,
          displayName: frame.displayName,
        },
        createdAt: frame.createdAt ?? null,
      });

    // AI 턴 대기·시작 전 취소(이슈 #160). 협업방이 기다리는 요청을 그린다(이슈 #551) — 1:1 화면은 읽지 않는다.
    // turnId가 없으면 나중에 어느 줄을 지울지 알 수 없어 그리지 않는다(이 화면이 보내는 발화에는 늘 있다).
    case 'chat.queued': {
      const { turnId } = frame;
      if (frame.status === 'cancelled')
        return releaseAsked(leaveQueue(state, turnId), turnId);
      if (
        turnId === null ||
        state.leftQueue.has(turnId) ||
        state.waiting.some((entry) => entry.turnId === turnId)
      ) {
        return state;
      }
      return {
        ...state,
        waiting: [...state.waiting, { turnId, agent: frame.agent ?? null }],
      };
    }

    // 연결 생존 확인의 응답이라 방 상태와 무관하다. 허브(ws-rooms.ts)가 화면에 넘기지 않지만
    // WsFrame 유니온의 한 갈래라 여기서도 받는다.
    case 'pong':
      return state;

    // DIRECT 구독 완료(#382)는 방 상태와 무관하다. 허브가 프레임으로 넘기지 않고 onSubscribed로만 알린다.
    case 'room.subscribed':
      return state;

    // 입력 중 표시는 만료 시각이 있어 이 순수 상태에 두지 않는다 — use-room이 typing.ts로 따로 든다.
    case 'chat.typing':
      return state;

    // 승인 요청·처리(#407). 서버가 남긴 승인 줄이 함께 실려 와 흐름에 넣는다. 줄을 남기지 못했거나 모르는
    // 사건이면 흐름은 그대로이고, 토스트·모달은 use-room이 따로 다룬다.
    case 'approval.changed': {
      const event = approvalEventOf(frame.event);
      if (frame.msgId === null || frame.seq === null || event === null)
        return state;
      return insertNotice(state, {
        id: frame.msgId,
        seq: frame.seq,
        approvalId: frame.approvalId,
        event,
        requester: {
          subject: frame.requesterSubject,
          displayName: frame.requesterDisplayName,
        },
        target: {
          subject: frame.targetSubject,
          displayName: frame.targetDisplayName,
        },
        originMsgId: frame.originMsgId,
        reason: frame.reason,
        createdAt: frame.createdAt ?? null,
      });
    }

    // 도구 실행 중 표시(이슈 #397). 지금 도는 것 하나만 둔다 — 시작이면 덮어쓰고, 끝이면 그 턴의 것만 지운다.
    // 이미 끝난 답변의 늦은 시작은 받지 않는다 — 서버가 경합 때 끝을 바로 잇지만, 그 끝을 못 받으면 완료된 말풍선
    // 아래에 진행 표시가 남는다.
    case 'chat.activity': {
      // 무엇이든 그 턴의 신호가 왔으면 더 기다리는 중이 아니다(이슈 #551).
      const started = leaveQueue(state, frame.turnId);
      if (frame.active && isFinishedAnswer(started, frame.msgId))
        return started;
      // "생각 중"은 첫 글자 전에만 뜻이 있다 — 방에 들어올 때 받은 이 표시가 첫 조각보다 늦게 와도 남기지 않는다(이슈 #413).
      if (
        frame.active &&
        frame.kind === THINKING_ACTIVITY &&
        messageIndexById(started, frame.msgId) !== null
      ) {
        return started;
      }
      if (!frame.active) return clearActivityOf(started, frame.msgId);
      const { seq } = frame;
      return {
        ...started,
        activity: {
          msgId: frame.msgId,
          kind: frame.kind,
          target: frame.target,
          agent: frame.agent,
        },
        // 말풍선이 있으면 커서는 그것으로 멈추므로 적지 않는다.
        pendingAnswers:
          seq == null || messageIndexById(started, frame.msgId) !== null
            ? started.pendingAnswers
            : { ...started.pendingAnswers, [frame.msgId]: seq },
      };
    }

    // 도구 실행 전 확인(이슈 #435). 기다리는 중이면 담고, 끝났다는 알림이면 그 확인만 지운다. 이미 끝난 답변의
    // 늦은 기다림은 받지 않는다 — 서버가 턴이 끝나면 기다림을 풀므로 모달이 다시 뜰 까닭이 없다.
    case 'tool.confirmation':
      if (frame.status !== 'PENDING') {
        return state.confirmation?.confirmationId === frame.confirmationId
          ? { ...state, confirmation: null }
          : state;
      }
      if (isFinishedAnswer(state, frame.msgId)) return state;
      return {
        ...state,
        confirmation: {
          confirmationId: frame.confirmationId,
          msgId: frame.msgId,
          kind: frame.kind,
          target: frame.target,
          expiresInMs: frame.expiresInMs,
          mine: frame.mine === true,
        },
      };

    case 'chat.message':
      // 같은 메시지가 이력으로도 실시간으로도 올 수 있다 — msgId로 한 번만 남긴다(이슈 #190).
      if (messageIndexById(state, frame.msgId) !== null) return state;
      return {
        ...state,
        // 대개 맨 뒤다. 에코를 놓치고 다시 보내 돌려받은 처음의 에코는 그 뒤에 온 대화보다 앞이다(이슈 #564).
        messages: insertBySeq(
          state.messages,
          [
            {
              id: frame.msgId,
              clientMsgId: frame.clientMsgId,
              seq: frame.seq,
              from: { subject: frame.from, displayName: frame.fromDisplayName },
              content: frame.content,
              streaming: false,
              terminalStatus: null,
              turnId: null,
              mine: false,
              citations: [],
              restrictedResultsOmitted: false,
              groundingNotice: null,
              agent: null,
              attachments: frame.attachments,
              askable: frame.askable ?? false,
              handoff: frame.handoff ?? null,
              createdAt: frame.createdAt ?? null,
            },
          ],
          state.lastSeq,
        ),
        // 실시간으로 받은 것도 커서를 밀어준다 — 끊겼을 때 어디서부터 따라잡을지가 이 값이다.
        lastSeq: advanceCursor(state.lastSeq, frame.seq),
      };

    case 'chat.answer': {
      // 답변이 끝나면(완료·중지·거부·실패) 그 턴의 도구 진행 표시도 함께 지운다(이슈 #397). 글자가 오면 "생각 중"도 지운다(이슈 #413).
      // 답변이 온 턴은 더 기다리는 중이 아니다 — 시작 알림은 버려질 수 있는 힌트라 여기서도 지운다(이슈 #551).
      const hasText = frame.delta !== '' || (frame.content ?? '') !== '';
      const started = leaveQueue(state, frame.turnId);
      const answered =
        frame.status === 'streaming'
          ? hasText
            ? clearThinkingOf(started, frame.msgId)
            : started
          : clearConfirmationOf(
              clearActivityOf(started, frame.msgId),
              frame.msgId,
            );
      // 이전에는 "흐르는 중인 답변"을 뒤에서 찾았다. 이제 프레임이 자기 msgId를 들고 오므로
      // 그 값으로 직접 찾는다(이슈 #190) — 턴이 겹쳐도 어느 답변의 delta인지 분명하다.
      const index = messageIndexById(answered, frame.msgId);
      if (index !== null) {
        return extendAnswer(answered, index, frame);
      }
      // 아직 아무것도 안 실린 패킷으로 빈 말풍선을 만들 이유는 없다 — delta 없이 status만
      // 알리는 패킷도 유효한 계약이다(frames.ts 주석).
      //
      // 다만 cancelled·denied는 예외다. 거부된 답변은 언제나 본문이 비고, 즉시 취소된 답변도
      // 조각이 하나도 오지 않는다 — 여기서 걸러 버리면 "중지됨"을 걸어 둘 말풍선 자체가
      // 없어져 사용자에게는 아무 일도 일어나지 않은 것처럼 보인다(이슈 #162, §3.2).
      //
      // groundingNotice만 실린 패킷도 예외다 — 방 문서 근거를 못 찾았다는 안내는 delta가
      // 비어 있어도 사용자에게 보여야 한다(이슈 #353).
      if (
        !hasText &&
        frame.citations.length === 0 &&
        !frame.restrictedResultsOmitted &&
        !isTerminalStatus(frame.status) &&
        frame.groundingNotice === null &&
        frame.agent === null &&
        !frame.memories?.length &&
        !frame.skillDraft
      ) {
        return answered;
      }
      return insertAnswer(answered, frame);
    }

    // info 알림은 상태로 남기지 않는다 — 지나가도 되는 안내라 훅이 그 자리에서 토스트로
    // 띄운다(use-collab-room.ts). 여기서 걸러야 배너가 info로 채워지지 않는다.
    case 'system.notice':
      return frame.severity === 'info' ? state : upsertNotice(state, frame);

    case 'error': {
      const index = streamingAnswerIndex(state);
      // 종결 오류는 흐름만 끊는다 — 중지·거부와 달리 사용자가 고른 결말이 아니라
      // terminalStatus를 남기지 않는다. 사유는 방 위 배너(error)가 따로 알린다.
      const terminal = TERMINAL_AI_ERROR_CODES.has(frame.code);
      // 실패한 답은 그 msgId를 단 failed 끝 프레임이 먼저 실패로 끝낸다(이슈 #413). 여기는 그 프레임을 모르는 옛 서버를
      // 위한 대비라 예전처럼 흐름만 끝낸다 — 오류 프레임에는 msgId가 없어 실패로 단정하면 남의 답을 지울 수 있다.
      const ended =
        index !== null && terminal
          ? extendAnswer(state, index, {
              delta: '',
              offset: null,
              content: null,
              status: 'done',
              citations: [],
              restrictedResultsOmitted: false,
              groundingNotice: (state.messages[index] as RoomMessage)
                .groundingNotice,
              agent: null,
              mine: null,
            })
          : state;
      // 종결 오류는 턴을 끝내므로 도구 진행 표시도 지운다(이슈 #397). 답변 말풍선이 생기기 전에 끝났을 수도 있다.
      // 기다리는 요청은 앞 답변의 오류와 관계없이 남는다 — 방의 AI 작업이 통째로 닫혔다는 오류에서만 모두 지운다(이슈 #551).
      const settled = terminal ? clearActivity(ended) : ended;
      const waitingSettled =
        frame.code === WAITING_CANCELLED_CODE
          ? { ...settled, waiting: [] }
          : settled;
      // "AI에게 묻기"가 거절되면 traceId가 그 턴의 turnId다(이슈 #558) — 그 메시지만 다시 물을 수 있게 푼다. 방이 닫혔다는
      // 오류는 턴을 가리키지 않아 걸리지 않고, 취소된 것은 하나씩 알려 온다(이슈 #556). 이미 물은 메시지라는 거절과 시작한 뒤의
      // 오류는 풀지 않는다 — 실패한 답변도 물은 것으로 친다.
      const nextState =
        frame.code === ALREADY_ASKED_CODE || state.leftQueue.has(frame.traceId)
          ? waitingSettled
          : releaseAsked(waitingSettled, frame.traceId);
      return {
        ...nextState,
        error: {
          code: frame.code,
          message: friendlyMessageForCode(frame.code),
          traceId: frame.traceId,
          clientMsgId: frame.clientMsgId,
        },
      };
    }
  }
}
