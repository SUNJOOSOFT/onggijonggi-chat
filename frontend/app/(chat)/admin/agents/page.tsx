/********************************************************
 파일명 : page.tsx (app/(chat)/admin/agents)
 설 명 : 전문가 지침 관리 화면(이슈 #535). 조회·변경은 AgentInstructionsAdmin이 클라이언트에서 한다. 권한 판정이 꺼진 배포에서도
 쓰므로 권한 관리 화면의 틀(ManagementShell)을 거치지 않는다.
 *********************************************************/

import { AgentInstructionsAdmin } from '@/components/permissions/agent-instructions-admin';

export default function Page() {
  return <AgentInstructionsAdmin />;
}
