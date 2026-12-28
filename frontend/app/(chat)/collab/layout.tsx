/********************************************************
 파일명 : layout.tsx (app/(chat)/collab)
 설 명 : 협업 화면의 공통 레이아웃. 회사가 바꾼 전문가 역할 설명(이슈 #535)을 방을 옮길 때마다 다시 받지 않게 방보다 위에서
 한 번만 받는다.
 *********************************************************/

import { AgentRolesProvider } from '@/lib/collab/agent-roles';

export default function Layout({ children }: { children: React.ReactNode }) {
  return <AgentRolesProvider>{children}</AgentRolesProvider>;
}
