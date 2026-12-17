/********************************************************
 파일명 : speaker-color.ts (components/collab)
 설 명 : 사람마다 이름·아바타·말풍선 배경 색을 달리한다. 의미는 없고 구분용이다. 이름 글씨는 라이트에서 -700을 쓴다
 — -600은 흰 배경에서 글자 대비 4.5:1에 못 미치는 색이 있다. 클래스는 Tailwind가 훑는
 components/ 아래에서 전체 이름으로 적는다(조합하면 CSS가 만들어지지 않는다).

 색은 참여자 명단에서 처음 본 순서대로 하나씩 나눠 준다(extendSpeakerOrder). 여섯 명까지는 서로 다른 색이 되고, 한 번 받은
 순번은 화면에 있는 동안 바뀌지 않는다 — 서버 명단은 들어온 순서가 아니라 초대 대기·역할·subject 순이라, 명단 위치를 그대로
 쓰면 누가 들어오거나 위임할 때 이미 말한 사람의 색이 바뀐다. 명단에 없는 사람(아직 명단을 못 읽었거나 이미 나간 사람)은 subject를
 해시해 고른다 — 해시만 쓰면 세 명만 돼도 둘이 같은 색일 가능성이 절반에 가깝다.
 *********************************************************/

export interface SpeakerColor {
  /** 이름 글씨. */
  name: string;
  /** 아바타 원 배경. */
  avatar: string;
  /** 말풍선(메시지 줄) 배경. */
  bubble: string;
}

export const SPEAKER_COLORS: readonly SpeakerColor[] = [
  {
    name: 'text-blue-700 dark:text-blue-400',
    avatar: 'bg-blue-500/15',
    bubble: 'bg-blue-500/10',
  },
  {
    name: 'text-emerald-700 dark:text-emerald-400',
    avatar: 'bg-emerald-500/15',
    bubble: 'bg-emerald-500/10',
  },
  {
    name: 'text-orange-700 dark:text-orange-400',
    avatar: 'bg-orange-500/15',
    bubble: 'bg-orange-500/10',
  },
  {
    name: 'text-purple-700 dark:text-purple-400',
    avatar: 'bg-purple-500/15',
    bubble: 'bg-purple-500/10',
  },
  {
    name: 'text-pink-700 dark:text-pink-400',
    avatar: 'bg-pink-500/15',
    bubble: 'bg-pink-500/10',
  },
  {
    name: 'text-cyan-700 dark:text-cyan-400',
    avatar: 'bg-cyan-500/15',
    bubble: 'bg-cyan-500/10',
  },
];

/** 이미 정한 순번은 그대로 두고, 처음 보는 subject에 다음 순번을 붙인다. 바뀐 게 없으면 같은 Map을 돌려준다. */
export function extendSpeakerOrder(
  previous: ReadonlyMap<string, number>,
  subjects: readonly string[],
): ReadonlyMap<string, number> {
  const fresh = subjects.filter((subject) => !previous.has(subject));
  if (fresh.length === 0) return previous;
  const next = new Map(previous);
  for (const subject of fresh) next.set(subject, next.size);
  return next;
}

/** subject의 색. order는 extendSpeakerOrder로 정한 subject → 순번이다. */
export function speakerColor(
  subject: string,
  order: ReadonlyMap<string, number>,
): SpeakerColor {
  const index = order.get(subject);
  if (index !== undefined) return SPEAKER_COLORS[index % SPEAKER_COLORS.length];
  let hash = 0;
  for (const char of subject) hash = (hash * 31 + char.charCodeAt(0)) >>> 0;
  return SPEAKER_COLORS[hash % SPEAKER_COLORS.length];
}
