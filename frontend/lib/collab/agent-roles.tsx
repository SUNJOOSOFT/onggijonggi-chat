'use client';

/********************************************************
 파일명 : agent-roles.tsx (lib/collab)
 설 명 : 회사가 바꾼 전문가 역할 설명(이슈 #535)을 한 번 받아 협업 화면 전체에 나눠 준다. 역할을 보이는 곳(입력창 칩, 대화 상대
 목록, 답변 배지)은 모두 useCallableAgents를 쓴다. 받기 전이거나 못 받으면 agents.ts의 기본 설명이다. 이름·멘션·색·넘겨줄
 상대는 회사가 바꾸지 못해 늘 agents.ts의 값이다.
 *********************************************************/

import {
  type ReactNode,
  createContext,
  useContext,
  useEffect,
  useState,
} from 'react';

import { fetchAgentRoles } from '@/lib/api/agents';
import { type AgentInfo, CALLABLE_AGENTS } from './agents';

const AgentsContext = createContext<readonly AgentInfo[]>(CALLABLE_AGENTS);

export function AgentRolesProvider({ children }: { children: ReactNode }) {
  const [agents, setAgents] = useState(CALLABLE_AGENTS);
  useEffect(() => {
    let alive = true;
    fetchAgentRoles()
      .then((roles) => {
        if (!alive) return;
        const changed = new Map(roles.map(({ key, role }) => [key, role]));
        setAgents(
          CALLABLE_AGENTS.map((agent) => ({
            ...agent,
            role: changed.get(agent.key) ?? agent.role,
          })),
        );
      })
      // 역할 설명은 부가 정보라 오류를 알리지 않고 기본 설명을 둔다.
      .catch(() => undefined);
    return () => {
      alive = false;
    };
  }, []);
  return (
    <AgentsContext.Provider value={agents}>{children}</AgentsContext.Provider>
  );
}

/** 부를 수 있는 에이전트 전부(보이는 순서대로). 역할 설명은 회사가 바꾼 것이 먼저다. */
export const useCallableAgents = () => useContext(AgentsContext);
