/********************************************************
 파일명 : rendered-message.ts (lib/chat)
 설 명 : 화면이 말풍선 하나를 그리는 데 필요한 최소 모양.

 렌더 계층(messages.tsx·message.tsx·message-actions.tsx·message-editor.tsx)이 AI SDK의
 Message 타입을 직접 받던 것을 대신한다. 실제로 쓰이던 필드는 id·role·content 셋뿐이었는데,
 그 타입을 받는 것만으로 화면이 특정 SDK에 묶여 있었다.

 방 상태의 RoomMessage(room-state.ts)와 따로 두는 이유는 역할이 달라서다 — 그쪽은 프레임을
 접어 둔 도메인 상태(seq·turnId·citations까지 든다)이고, 이쪽은 "한 줄을 그리는 데
 필요한 것"이다. 사람과 AI를 RoomMessage는 보낸 사람 유무로, 이쪽은 role로 가른다.
 *********************************************************/

import type {
  ChatAnswerFrame,
  MessageAttachment,
} from '@/lib/transport/frames';

export interface RenderedMessage {
  id: string;
  role: 'user' | 'assistant';
  content: string;
  /** 사람 메시지에 실린 첨부. AI 답변은 빈 배열이다. */
  attachments: MessageAttachment[];
  /** 서버가 저장한 생성 시각(ISO-8601). 모르면(전송 실패한 로컬 메시지 등) null·생략(이슈 #417). */
  createdAt?: string | null;
  /** 서버가 받지 못해 방에는 없는 질문이다(이슈 #564). 실패한 답변을 다시 물을 때 그 답변의 질문으로 세지 않는다. */
  unsent?: boolean;
  /** 아직 흐르는 중인 AI 답변이다. */
  streaming?: boolean;
  /** 부탁받은 웹 검색을 하지 못했거나 하지 않은 AI 답변의 안내(RoomMessage.webNotice). */
  webNotice?: ChatAnswerFrame['webNotice'];
  /** 멈춘 AI 답변에 저장된 등급이 기밀이다(RoomMessage.stoppedSecret). */
  stoppedSecret?: boolean;
}
