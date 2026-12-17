/********************************************************
 파일명 : agent-style.ts (components/collab)
 설 명 : 에이전트별 색 클래스(이름 배지·색 점·답변 왼쪽 띠). lib/collab/agents.ts의 이름·역할과 키로 짝지어 쓴다.
 **이 파일이 components/ 아래에 있는 이유** — Tailwind는 tailwind.config.ts의 content(pages·components·app)만 훑어
 클래스를 만든다. lib/ 아래에 적으면 거기에만 있는 클래스는 CSS로 만들어지지 않아 색이 빠진다.
 클래스는 조합하지 않고 전체 이름을 적는다.

 배지는 라이트·다크 모두에서 읽히도록 진한 배경에 흰 글씨로 둔다(연한 배경+진한 글씨는 다크에서 대비가 낮았다).
 *********************************************************/

import type { CallableKey } from '@/lib/collab/agents';

export interface AgentStyle {
  /** 이름 배지(글씨·배경). */
  badge: string;
  /** 색 점. */
  dot: string;
  /** 답변 말풍선 왼쪽 띠. */
  bar: string;
}

const STYLES: Record<CallableKey, AgentStyle> = {
  ai: {
    badge: 'bg-zinc-600 text-white dark:bg-zinc-500',
    dot: 'bg-zinc-500',
    bar: 'border-l-zinc-500',
  },
  sol: {
    badge: 'bg-blue-600 text-white dark:bg-blue-500',
    dot: 'bg-blue-500',
    bar: 'border-l-blue-500',
  },
  fin: {
    badge: 'bg-emerald-700 text-white dark:bg-emerald-600',
    dot: 'bg-emerald-500',
    bar: 'border-l-emerald-500',
  },
  law: {
    badge: 'bg-violet-600 text-white dark:bg-violet-500',
    dot: 'bg-violet-500',
    bar: 'border-l-violet-500',
  },
};

export function agentStyle(key: CallableKey): AgentStyle {
  return STYLES[key];
}
