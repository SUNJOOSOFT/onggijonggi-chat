import type { RoomMessage } from '@/lib/chat/room-state';

/** 답변이 응한 원 메시지를 한 줄로 줄인 인용. 불러온 범위 밖이면 null이다(이슈 #488). */
export type ReplyQuote = { author: string; text: string } | null;

const AI_MENTION_PREFIX = /^\s*@AI\b\s*/i;

/** 인용에 보일 원문: 앞의 `@AI`를 떼고 공백을 한 칸으로 줄인다. 본문이 없고 첨부만 있으면 "(첨부)". */
export function quoteText(original: RoomMessage): string {
  const text = original.content
    .replace(AI_MENTION_PREFIX, '')
    .replace(/\s+/g, ' ')
    .trim();
  if (text !== '') return text;
  return original.attachments.length > 0 ? '(첨부)' : '';
}

/**
 * AI 답변 위에 보일 인용을 정한다. 바로 위 메시지에 답한 경우(`previousId`가 원 메시지)는 인용이 필요 없어
 * `undefined`, 원문이 불러온 범위 밖이면 `null`(대체 문구), 찾으면 인용을 돌려준다.
 */
export function resolveReplyQuote(
  answer: RoomMessage,
  previousId: string | null,
  byId: ReadonlyMap<string, RoomMessage>,
): ReplyQuote | undefined {
  const askedId = answer.askedMsgId;
  if (answer.from !== null || !askedId || askedId === previousId) {
    return undefined;
  }
  const original = byId.get(askedId);
  if (!original) return null;
  return {
    author: original.from?.displayName ?? 'AI',
    text: quoteText(original),
  };
}

/**
 * AI 답변 맨 위의 한 줄 인용. 누르면 원 메시지로 이동한다 — 아직 불러오지 않았으면 이전 대화를 불러오며 찾는다.
 * quote가 null이면 원문을 아직 불러오지 않은 것이다.
 */
export function ReplyQuoteLine({
  quote,
  seeking = false,
  onJump,
}: {
  quote: ReplyQuote;
  /** 원 메시지를 찾는 중이면 true — 문구를 바꾸고 다시 누르지 못하게 한다. */
  seeking?: boolean;
  onJump?: () => void;
}) {
  return (
    <button
      type="button"
      className="mb-2 block w-full truncate rounded-r-md border-l-4 border-violet-400 bg-violet-50 px-2 py-1 text-left text-xs text-violet-950 transition-colors hover:bg-violet-100 disabled:cursor-wait disabled:hover:bg-violet-50 dark:border-violet-400/60 dark:bg-violet-500/10 dark:text-violet-100 dark:hover:bg-violet-500/20 dark:disabled:hover:bg-violet-500/10"
      data-testid="reply-quote"
      title="원 메시지로 이동"
      disabled={seeking || onJump === undefined}
      onClick={onJump}
    >
      {seeking ? (
        '↩ 원 메시지를 찾는 중…'
      ) : quote === null ? (
        '↩ 이전 메시지에 대한 답'
      ) : (
        <>
          ↩ <span className="font-semibold">{quote.author}</span>: {quote.text}
        </>
      )}
    </button>
  );
}
