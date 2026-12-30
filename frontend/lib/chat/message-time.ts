/********************************************************
 파일명 : message-time.ts (lib/chat)
 설 명 : 메시지의 생성 시각을 화면에 보이는 모양으로 바꾼다(이슈 #417). 시각 문자열(ISO-8601)은 서버가 저장한 값이고,
 보는 사람의 기기 시간대로 표시한다. 협업방과 일반 대화가 같은 형식을 쓰도록 변환과 날짜 구분 계산을 여기 한곳에 둔다.
 형식은 이슈의 예시를 따른다 — 시각은 `오후 2:41`, 날짜 구분선은 `2026년 10월 16일 금요일`.
 timeZone을 넘기면 그 시간대로 계산한다(테스트용). 넘기지 않으면 보는 사람의 시간대다.
 *********************************************************/

const LOCALE = 'ko-KR';

function parse(iso: string | null | undefined): Date | null {
  if (!iso) return null;
  const date = new Date(iso);
  return Number.isNaN(date.getTime()) ? null : date;
}

/** `오후 2:41`. 시각을 모르거나 읽을 수 없으면 null이다. */
export function formatClockTime(
  iso: string | null | undefined,
  timeZone?: string,
): string | null {
  const date = parse(iso);
  if (date === null) return null;
  return new Intl.DateTimeFormat(LOCALE, {
    hour: 'numeric',
    minute: '2-digit',
    hour12: true,
    timeZone,
  }).format(date);
}

/** 두 시각이 같은 분인지. 하나라도 모르거나 읽을 수 없으면 false다. */
export function isSameMinute(
  leftIso: string | null | undefined,
  rightIso: string | null | undefined,
): boolean {
  const left = parse(leftIso);
  const right = parse(rightIso);
  if (left === null || right === null) return false;
  return (
    Math.floor(left.getTime() / 60_000) === Math.floor(right.getTime() / 60_000)
  );
}

/** 같은 날인지 가르는 키. 보는 사람의 시간대 기준 날짜다. */
function dayKey(date: Date, timeZone?: string): string {
  return new Intl.DateTimeFormat('en-CA', {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    timeZone,
  }).format(date);
}

/** `12-30`. */
export function formatShortDay(iso: string, timeZone?: string): string | null {
  const date = parse(iso);
  return date && dayKey(date, timeZone).slice(5);
}

/** `2026년 10월 16일 금요일`. */
export function formatDayLabel(
  iso: string | null | undefined,
  timeZone?: string,
): string | null {
  const date = parse(iso);
  if (date === null) return null;
  return new Intl.DateTimeFormat(LOCALE, {
    year: 'numeric',
    month: 'long',
    day: 'numeric',
    weekday: 'long',
    timeZone,
  }).format(date);
}

/**
 * 이 메시지 앞에 날짜 구분선을 넣어야 하면 그 문구를, 아니면 null을 돌려준다. 앞 시각이 없으면(대화의 첫 시각 있는 메시지)
 * 넣고, 앞 시각과 날짜가 다르면 넣는다. 이 메시지의 시각을 모르면 넣지 않는다.
 */
export function dayDividerLabel(
  previousIso: string | null | undefined,
  currentIso: string | null | undefined,
  timeZone?: string,
): string | null {
  const current = parse(currentIso);
  if (current === null) return null;
  const previous = parse(previousIso);
  if (
    previous !== null &&
    dayKey(previous, timeZone) === dayKey(current, timeZone)
  ) {
    return null;
  }
  return formatDayLabel(currentIso, timeZone);
}
