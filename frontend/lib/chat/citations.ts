/********************************************************
 파일명 : citations.ts (lib/chat)
 설 명 : 근거(citations) 한 건을 다루는 작은 규칙들(이슈 #401). 방 문서 근거·웹 출처·방 대화 출처(이슈 #531)가 한 배열로 오므로
 종류를 가리고(kind가 없던 과거 근거는 방 문서), 같은 근거를 합치는 키를 고르고, 웹 주소를 링크로 열어도
 되는지 판단한다.
 *********************************************************/

import type { Citation } from '@/lib/api/chat';

export const DOCUMENT_CITATION = 'DOCUMENT';
export const WEB_CITATION = 'WEB';
export const CONVERSATION_CITATION = 'CONVERSATION';

/** 근거 종류. kind가 없던 과거 근거는 방 문서다. */
export function citationKind(citation: Citation): string {
  return citation.kind ?? DOCUMENT_CITATION;
}

/**
 * 같은 근거를 가리는 키. 방 문서는 청크(없으면 문서), 웹은 주소, 방 대화는 메시지다 — 같은 문서의 청크 여러 개가 하나로 뭉치지
 * 않고, 웹 출처끼리도 docId가 없어 뭉치지 않게 한다. 둘 다 없으면 null이다.
 */
export function citationKey(citation: Citation): string | null {
  const kind = citationKind(citation);
  if (kind === WEB_CITATION) return citation.url ?? null;
  if (kind === CONVERSATION_CITATION) return citation.msgId ?? null;
  return citation.chunkId ?? citation.docId ?? null;
}

/** 링크로 열어도 되는 웹 주소 — http·https만. 그 밖(javascript: 등)이나 해석할 수 없으면 null이다. */
export function safeWebUrl(url: string | null | undefined): string | null {
  if (!url) return null;
  try {
    const parsed = new URL(url);
    return parsed.protocol === 'http:' || parsed.protocol === 'https:'
      ? parsed.href
      : null;
  } catch {
    return null;
  }
}

/** 주소의 호스트(www. 제외). 해석할 수 없으면 null이다. */
export function hostOf(url: string | null | undefined): string | null {
  if (!url) return null;
  try {
    return new URL(url).hostname.replace(/^www\./, '');
  } catch {
    return null;
  }
}

/**
 * 방 문서 발췌(청크 본문)에서 마크다운 기호를 걷어 읽기 좋은 글로 만든다(이슈 #443). 제목 표시(`## 제3조`)·굵게·
 * 인라인 코드·링크 문법·인용·목록 표시를 지우고, 목록은 "• "로 바꾼다. 본문 글자는 바꾸지 않고, 3줄 넘게 이어진 빈 줄은 줄인다.
 */
export function plainSnippet(snippet: string): string {
  return snippet
    .split('\n')
    .map((line) =>
      line
        .replace(/^\s{0,3}#{1,6}\s+/, '')
        .replace(/^\s{0,3}>\s?/, '')
        .replace(/^\s*[-*+]\s+/, '• ')
        .replace(/\[([^\]]+)\]\([^)]*\)/g, '$1')
        .replace(/(\*\*|__)(.+?)\1/g, '$2')
        .replace(/`([^`]+)`/g, '$1')
        .trimEnd(),
    )
    .join('\n')
    .replace(/\n{3,}/g, '\n\n')
    .trim();
}
