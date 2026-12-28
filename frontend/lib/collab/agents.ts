/********************************************************
 파일명 : agents.ts (lib/collab)
 설 명 : 협업방에서 부를 수 있는 AI 에이전트의 화면 정의 — 이름·역할 설명·멘션 표기·넘겨줄 상대. 백엔드 Agent enum
 (`@SOL`·`@FIN`·`@LAW`, 이슈 #357)과 `@AI`(역할 없는 기본 AI)를 한곳에 모아, 말풍선 배지·대화 상대 목록·입력창이 같은
 값을 쓰게 한다. 키는 프레임의 agent 값(ChatAnswerFrame['agent'])에서 파생해, 백엔드에 에이전트가 늘면 여기서
 타입 오류로 알아챈다. 색 클래스는 Tailwind가 훑는 components/collab/agent-style.ts에 있다.
 *********************************************************/

import type { ChatAnswerFrame } from '@/lib/transport/frames';

/** 역할이 있는 에이전트의 키(소문자). 백엔드 Agent enum의 JSON 표현과 같다. */
export type AgentKey = NonNullable<ChatAnswerFrame['agent']>;

/** `@AI`까지 포함한 호출 대상. */
export type CallableKey = AgentKey | 'ai';

export interface AgentInfo {
  key: CallableKey;
  /** 입력창에 넣는 멘션 표기. 서버가 읽는 문자열과 같아야 한다. */
  mention: string;
  /** 말풍선·목록에 보이는 이름. */
  label: string;
  /** 한 줄 역할의 기본값. 화면은 회사가 바꾼 설명을 먼저 보인다(agent-roles.tsx, 이슈 #535). */
  role: string;
  /** 답변 아래 넘겨주기 버튼을 둘 다른 전문가, 보이는 순서대로(이슈 #547). `@AI` 답변은 넘기지 않는다. */
  handoff: readonly AgentKey[];
}

const AI_INFO: AgentInfo = {
  key: 'ai',
  mention: '@AI',
  label: 'AI',
  role: '기본 AI (역할 구분 없음)',
  handoff: [],
};

const ROLE_AGENTS: Record<AgentKey, AgentInfo> = {
  sol: {
    key: 'sol',
    mention: '@SOL',
    label: 'SOL',
    role: '종합·일반 업무',
    handoff: ['fin', 'law'],
  },
  fin: {
    key: 'fin',
    mention: '@FIN',
    label: 'FIN',
    role: '재무 분석',
    handoff: ['law', 'sol'],
  },
  law: {
    key: 'law',
    mention: '@LAW',
    label: 'LAW',
    role: '법률·노무 검토',
    handoff: ['fin', 'sol'],
  },
};

/** 대화 상대 목록·입력창에 나열하는 순서. 기본 AI가 맨 앞이다. */
export const CALLABLE_AGENTS: readonly AgentInfo[] = [
  AI_INFO,
  ROLE_AGENTS.sol,
  ROLE_AGENTS.fin,
  ROLE_AGENTS.law,
];

/** 답변 프레임의 agent 값(`@AI`면 null)에 해당하는 정의. */
export function agentInfo(agent: ChatAnswerFrame['agent']): AgentInfo {
  return agent === null ? AI_INFO : ROLE_AGENTS[agent];
}

/** 멘션 종류('ai' 포함)에 해당하는 정의. */
export function callableInfo(key: CallableKey): AgentInfo {
  return key === 'ai' ? AI_INFO : ROLE_AGENTS[key];
}
