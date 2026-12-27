/********************************************************
 파일명 : handoff.ts (lib/collab)
 설 명 : 전문가의 끝난 답변을 다른 전문가에게 넘겨 이어서 묻기(이슈 #547) — 넘길 수 있는 답변인지, 입력창에 채우는 글과
 연결 칩의 문구. 채운 글은 사용자가 고쳐서 보내는 평범한 메시지이고, 어느 답변을 잇는지는 글이 아니라 참조(HandoffRef)로 보낸다.
 *********************************************************/

import type { RoomMessage } from '@/lib/chat/room-state';
import type { HandoffRef } from '@/lib/transport/frames';
import { type AgentKey, agentInfo } from './agents';
import { withMention } from './mention';

/** 채우는 글에 쓰는 전문가마다의 관점. */
const PERSPECTIVE: Record<AgentKey, string> = {
  sol: '종합',
  fin: '재무',
  law: '법률',
};

/** 넘길 수 있는 답변이면 그 참조, 아니면 null. 끝난 전문가 답변만 넘긴다 — 서버도 받을 때 다시 확인한다. */
export function handoffRefOf(message: RoomMessage): HandoffRef | null {
  if (
    message.agent === null ||
    message.streaming ||
    message.terminalStatus !== null ||
    message.content === ''
  ) {
    return null;
  }
  return { msgId: message.id, agent: message.agent };
}

/** 입력창에 채우는 글. 멘션은 withHandoffDraft가 붙인다. */
export function handoffDraft(from: AgentKey, target: AgentKey): string {
  return `위 ${agentInfo(from).label} 답변을 ${PERSPECTIVE[target]} 관점에서 검토해 주세요`;
}

/** 어느 답변을 잇는지 알리는 칩의 글. */
export function handoffLabel(from: AgentKey): string {
  return `${agentInfo(from).label} 답변 이어서`;
}

/**
 * 입력 앞머리에 멘션과 채우는 글(draft)을 넣는다. 쓰던 글은 지우지 않고 아래 줄에 남긴다. 앞서 채운 글(previous)이 앞머리에
 * 그대로 있으면 그것만 바꾼다 — 버튼을 이어 눌러도 채운 글이 쌓이지 않는다.
 */
export function withHandoffDraft(
  content: string,
  previous: string,
  draft: string,
  mention: string,
): string {
  const head = `${mention} `;
  const typed = withMention(content, mention).slice(head.length);
  if (previous !== '' && typed.startsWith(previous)) {
    return `${head}${draft}${typed.slice(previous.length)}`;
  }
  return typed.trim() === '' ? `${head}${draft}` : `${head}${draft}\n${typed}`;
}
