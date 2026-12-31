/********************************************************
 파일명 : thread-history.ts (lib/api)
 설 명 : DIRECT·COLLAB 공용 메시지 이력을 클라이언트에서 조회한다. #162는 SSR
        prefetch가 아닌 이 경로와 afterSeq catch-up을 정본으로 사용한다.
 *********************************************************/

import type {
  ChatAnswerFrame,
  HandoffRef,
  MessageAttachment,
  SavedMemory,
  SkillDraft,
} from '@/lib/transport/frames';
import type { Citation } from './chat';
import { type HistoryPaging, bffUrl, threadMessagesPath } from './config';
import { authFetch } from './http';
import type { MeetingStatus } from './meetings';

/**
 * 메시지 이력 응답 항목(백엔드 MsgItem과 짝, 이슈 #190). DIRECT·COLLAB이 같은 엔드포인트 계약을
 * 쓰므로 타입도 하나다.
 *
 * seq는 방 안의 순서이자 따라잡기 커서다. 다만 서버가 seq를 블록으로 예약해 쓰지 않은 번호가
 * 구멍으로 남으므로 연속성은 가정하지 않는다 — 빠진 번호를 기다리면 안 된다.
 */
export interface ThreadMessageItem {
  id: string;
  seq: number;
  athKind: 'HUMAN' | 'AGENT' | 'SYSTEM';
  status: 'PENDING' | 'COMPLETE' | 'DENIED' | 'FAILED' | 'CANCELLED';
  content: string;
  /** HUMAN 작성자의 Keycloak subject. WS 프레임의 from과 같은 값이다. AGENT·SYSTEM은 null. */
  authorSubject: string | null;
  /** HUMAN 메시지 작성자의 표시 이름. AGENT·SYSTEM은 작성자가 없어 null이다. */
  authorDisplayName: string | null;
  /** 보낸 화면이 붙인 임시 메시지 id(이슈 #564). WS chat.message의 같은 필드와 짝이다. AI 답변·알림 줄, 저장하기 전의 옛 메시지는
   * null이고, 옛 서버의 응답에는 칸이 없다. */
  clientMsgId?: string | null;
  createdAt: string;
  completedAt: string | null;
  /** HUMAN 메시지에 실린 첨부. 없으면 빈 배열이다. WS chat.message의 같은 필드와 짝이다. */
  attachments: MessageAttachment[];
  /** 협업방에서 내가 AI 멘션 없이 올렸고 아직 AI에 묻지 않아 지금 그대로 물을 수 있으면 true(이슈 #486). 서버가 요청한 사람 몫으로 채운다. */
  askable?: boolean;
  /** AI 답변이 응한 사람 메시지의 id(이슈 #486). WS chat.answer의 같은 필드와 짝이다. 응한 메시지를 모르는 답변과 사람 메시지는
   * null이고, 옛 응답은 생략된다. */
  askedMsgId?: string | null;
  /** HUMAN 메시지가 이어서 묻는 앞 답변(이슈 #547). WS chat.message의 같은 필드와 짝이다. 없으면 null이고, 옛 서버의 응답에는 칸이 없다. */
  handoff?: HandoffRef | null;
  /** 협업방에서 `@SOL`·`@FIN`·`@LAW`로 멘션해 역할별 페르소나로 답했을 때만 채워진다(이슈
   * #357). `@AI`로 답했거나 HUMAN·SYSTEM이면 null이다 — WS chat.answer의 같은 필드와 짝이다.
   * 이 필드가 없던 과거 응답의 역직렬화 호환을 위해 optional이다. */
  agent?: 'sol' | 'fin' | 'law' | null;
  /** SYSTEM 메시지가 협업방 입퇴장 줄이면 그 내용. 그 밖의 메시지는 null이다 — WS
   * participant.changed의 msgId·seq와 짝이다. 이 필드가 없던 과거 응답과 맞물리도록 optional이다. */
  membership?: {
    event: 'JOINED' | 'LEFT';
    subject: string;
    displayName: string;
  } | null;
  /** SYSTEM 메시지가 협업방 승인 요청·처리 줄이면 그 내용(이슈 #407). 그 밖의 메시지는 null이다 — WS
   * approval.changed의 msgId·seq와 짝이다. 이 필드가 없던 과거 응답과 맞물리도록 optional이다. event는
   * 서버가 사건을 더해도 깨지지 않게 string으로 받는다. */
  approval?: {
    event: string;
    approvalId: string;
    requesterSubject: string;
    requesterDisplayName: string;
    targetSubject: string;
    targetDisplayName: string;
    /** 승인을 요청한 원글의 id(이슈 #416). 이 필드가 생기기 전에 저장된 줄은 null이다. */
    originMsgId?: string | null;
    /** 반려 사유(이슈 #416). 반려가 아니거나 사유를 적지 않았으면 null이다. */
    reason?: string | null;
  } | null;
  /** AGENT 답변에 저장된 근거(방 문서·웹 출처) — 실시간 chat.answer DONE 프레임과 같은 값이다(이슈 #401). 기억의 changed만 이력에 더 온다(이슈 #625).
   * 근거 없이 답했거나 HUMAN·SYSTEM이면 빈 배열이다. 목업·과거 응답 호환을 위해 optional이다. */
  citations?: Citation[];
  /** AGENT 답변이 저장한 기억(이슈 #541). 상태는 지금 값이다. 없으면 빈 배열이고, 옛 서버의 응답에는 칸이 없다. */
  memories?: SavedMemory[];
  /** 기억을 저장해 달라는 부탁에 답했는데 저장한 것이 없으면 true(이슈 #541). 옛 서버의 응답에는 칸이 없다. */
  nothingSaved?: boolean;
  /** 비슷한 기억이 있어 아직 저장하지 않은 것(이슈 #617). 고를 것이 남은 것과 이미 함께 쓰기로 한 것만 온다. 옛 서버의 응답에는 칸이 없다. */
  memoryChoices?: ChatAnswerFrame['memoryChoices'];
  /** AGENT 답변이 만든 스킬 초안(이슈 #540). 없으면 null이고, 옛 서버의 응답에는 칸이 없다. */
  skillDraft?: SkillDraft | null;
  /** 스킬을 만들어 달라는 부탁에 답했는데 만든 초안이 없으면 true(이슈 #540). 옛 서버의 응답에는 칸이 없다. */
  nothingDrafted?: boolean;
  /** 웹에서 찾아 달라는 부탁에 답했는데 찾지 못했거나 찾지 않았으면 그 안내. 옛 서버의 응답에는 칸이 없다. */
  webNotice?: ChatAnswerFrame['webNotice'];
  /** 멈춘 AGENT 답변에 저장된 등급이 기밀이면 true(이슈 #544). 옛 서버의 응답에는 칸이 없다. */
  stoppedSecret?: boolean;
  /** 회의록 답변이고 그 답이 본 대화의 범위가 남아 있으면 true(이슈 #619). 옛 서버의 응답에는 칸이 없다. */
  minutes?: boolean;
  /** 이 회의록 답변의 회의 기록(이슈 #620). 없거나 지웠으면 null이고, 옛 서버의 응답에는 칸이 없다. WS 프레임에는 싣지 않는다. */
  meeting?: MeetingRef | null;
}

/** 답변에 달린 회의 기록의 id와 상태. */
export interface MeetingRef {
  id: string;
  status: MeetingStatus;
}

export async function fetchThreadMessages(
  threadId: string,
  afterSeq?: number,
  paging?: HistoryPaging,
): Promise<{ status: number; messages: ThreadMessageItem[] }> {
  const response = await authFetch(
    bffUrl(threadMessagesPath(threadId, afterSeq, paging)),
  );
  if (!response.ok) return { status: response.status, messages: [] };
  return {
    status: response.status,
    messages: (await response.json()) as ThreadMessageItem[],
  };
}
