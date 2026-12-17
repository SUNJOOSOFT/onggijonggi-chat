/********************************************************
 파일명 : mention.ts (lib/collab)
 설 명 : 메시지에 `@AI`·`@SOL`·`@FIN`·`@LAW` 멘션이 있는지 판정한다(이슈 #19·#357). 협업방은 멘션이 있을 때만 AI가
 답하므로(#13·#17 정책), 입력창이 "지금 이 문장은 누구를 부른다/부르지 않는다"를 미리 보여주는 데 쓴다.

 **판정의 주인은 서버다.** 확정 규칙은 백엔드 AiMentionParser이고, 화면은 그 전에 사용자를 돕기 위한 안내만 한다
 — 여기서 참이라고 답이 보장되는 게 아니라, 여기서 거짓이면 부르지 않을 것이라는 쪽이 사용자에게 중요한 정보다.
 그래서 관대하게(대소문자 무시) 잡는다. 서버는 서로 다른 종류의 멘션이 섞이면 거절하므로(ambiguous) 여기서도
 종류를 모아 알려 준다.
 *********************************************************/

import type { CallableKey } from './agents';

/** 입력창 안내와 자동 삽입에 함께 쓰는 표기. 서버가 실제로 읽는 문자열과 같아야 한다. */
export const AI_MENTION = '@AI';

/**
 * 백엔드 AiMentionParser와 같은 경계 계약이다. 앞에는 유니코드 문자·숫자·밑줄이 올 수 없고,
 * 뒤에는 ASCII 식별자 문자가 올 수 없다. 한글 접미는 호칭으로 보아 허용한다.
 */
const MENTION_SOURCE = '(?<![\\p{L}\\p{N}_])@(ai|sol|fin|law)(?![A-Za-z0-9_])';

/** 메시지에 쓰인 멘션의 종류(중복 없이, 처음 나온 순서). */
export function mentionedKinds(content: string): CallableKey[] {
  const kinds: CallableKey[] = [];
  for (const match of content.matchAll(new RegExp(MENTION_SOURCE, 'giu'))) {
    const kind = match[1].toLowerCase() as CallableKey;
    if (!kinds.includes(kind)) kinds.push(kind);
  }
  return kinds;
}

export function mentionsAi(content: string): boolean {
  return mentionedKinds(content).includes('ai');
}

/**
 * 입력 앞머리에 멘션을 넣는다. 이미 멘션이 있으면 지우고 새것 하나만 남긴다 — 서버는 서로 다른 종류가 섞이면
 * MALFORMED_REQUEST로 거절하므로 겹쳐 쌓으면 안 된다. 뒤 공백은 곧바로 이어 칠 때 `@AI본문`으로 붙지 않게 남긴다.
 */
export function withMention(content: string, mention: string): string {
  const stripped = content
    .replace(new RegExp(MENTION_SOURCE, 'giu'), '')
    .replace(/^[ \t]+/, '');
  return `${mention} ${stripped}`;
}
