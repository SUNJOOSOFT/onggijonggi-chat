/********************************************************
 파일명 : page.tsx (app/(chat)/admin/knowledge-audit)
 설 명 : 지식 감사 화면(이슈 #546). 조회와 [확인함]은 KnowledgeAudit이 클라이언트에서 한다. 권한 판정이 꺼진 배포에서도 쓰므로
 권한 관리 화면의 틀(ManagementShell)을 거치지 않는다.
 *********************************************************/

import { KnowledgeAudit } from '@/components/permissions/knowledge-audit';

export default function Page() {
  return <KnowledgeAudit />;
}
