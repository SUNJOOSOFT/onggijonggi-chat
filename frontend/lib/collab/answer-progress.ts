/********************************************************
 파일명 : answer-progress.ts (lib/collab)
 설 명 : 협업방에서 아직 글자가 나오지 않은 답변을 화면 읽기 프로그램이 읽을 문장으로 만든다(이슈 #551). 배지와 문구가
 화면에서는 따로 놓여 있어, 어느 전문가의 어떤 상태인지를 여기서 이어 붙인다.
 *********************************************************/

import { WAITING_LABEL, collabActivityLabel } from '@/lib/chat/activity';
import type { RoomActivity, WaitingAnswer } from '@/lib/chat/room-state';
import { agentInfo } from './agents';

/** 준비 중이거나 도구를 쓰는 답변. 없으면 빈 문자열이다. */
export function preparingText(preparing: RoomActivity | null): string {
  if (preparing === null) return '';
  return `${agentInfo(preparing.agent).label} ${collabActivityLabel(preparing.kind, preparing.target)}`;
}

/** 앞 답변이 끝나기를 기다리는 요청들. 없으면 빈 문자열이다. */
export function waitingText(waiting: readonly WaitingAnswer[]): string {
  return waiting
    .map((entry) => `${agentInfo(entry.agent).label} ${WAITING_LABEL}`)
    .join(', ');
}
