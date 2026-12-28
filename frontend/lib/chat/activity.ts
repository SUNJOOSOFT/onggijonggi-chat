/********************************************************
 파일명 : activity.ts (lib/chat)
 설 명 : AI 턴의 도구 실행 중 표시 문구(이슈 #397). 서버는 종류 코드(chat.activity의 kind)와 대상만 보내고 문구는
 여기서 고른다 — 오류 문구(lib/api/errors.ts)와 같은 원칙이다. 모르는 코드면 일반 문구를 쓴다. 새 도구가
 생기면 서버 ToolActivity에 종류를 더하고(빠지면 ToolActivityTest가 잡는다) 아래 표에 한 줄을 더한다.

 대상 다듬기는 나눠 맡는다 — 서버는 방에 내보내는 값 자체를 줄이고(제어 문자, 주소의 쿼리·조각·사용자 정보,
 100글자), 화면은 보이는 모양을 지킨다(주소의 %인코딩 풀기, 방향 바꾸기 문자 빼기 — visible-text.ts).
 *********************************************************/

import { THINKING_ACTIVITY } from './room-state';
import { readableUrl, withoutDisguising } from './visible-text';

const LABEL_BY_KIND: Record<string, string> = {
  WEB_SEARCH: '웹 검색 중…',
  WEB_FETCH: '페이지 읽는 중…',
  DOCUMENT_SEARCH: '방 문서 찾는 중…',
  KNOWLEDGE_SEARCH: '서류철 찾는 중…',
  DOCUMENT_REVISE: '개정본 만드는 중…',
  DOCUMENT_CREATE: '문서 만드는 중…',
  CONVERSATION_READ: '지난 대화 읽는 중…',
  SKILL_LOAD: '업무 절차 불러오는 중…',
  MEMORY_SAVE: '기억 저장하는 중…',
  SKILL_DRAFT: '스킬 초안 만드는 중…',
  // 도구가 아니라 첫 글자를 기다리는 중(이슈 #413 결정 9). 1:1의 문구다 — 협업방은 collabActivityLabel이 고른다.
  THINKING: '생각 중…',
};

/** 협업방에서 첫 글자를 기다리는 답변의 문구(이슈 #551). 이름은 배지가 보여 준다. */
export const PREPARING_LABEL = '답변 준비 중…';
/** 협업방에서 앞 답변이 끝나기를 기다리는 요청의 문구(이슈 #551). */
export const WAITING_LABEL = '앞 답변이 끝나면 시작합니다';

const GENERIC_LABEL = '작업 중…';

/** 진행 중 표시 문구. 대상(검색어·주소·파일 이름·스킬 이름)이 있으면 뒤에 붙인다. */
export function activityLabel(kind: string, target: string | null): string {
  const label = LABEL_BY_KIND[kind] ?? GENERIC_LABEL;
  if (!target) return label;
  return `${label} ${kind === 'WEB_FETCH' ? readableUrl(target) : withoutDisguising(target)}`;
}

/** 협업방의 진행 중 표시 문구. 도구 문구는 1:1과 같고, 첫 글자를 기다리는 중만 다르다(이슈 #551). */
export function collabActivityLabel(
  kind: string,
  target: string | null,
): string {
  return kind === THINKING_ACTIVITY
    ? PREPARING_LABEL
    : activityLabel(kind, target);
}
