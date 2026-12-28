/********************************************************
 파일명 : page.tsx (app/(chat)/admin/knowledge)
 설 명 : 전문가 지식 관리 화면(이슈 #538). 조회·변경은 KnowledgeAdmin이 클라이언트에서 한다. 권한 판정이 꺼진 배포에서도 쓰므로
 권한 관리 화면의 틀(ManagementShell)을 거치지 않는다. 탭을 주소에서 읽어 Suspense로 감싼다(없으면 빌드가 멈춘다).
 *********************************************************/

import { Suspense } from 'react';

import { KnowledgeAdmin } from '@/components/permissions/knowledge-admin';

export default function Page() {
  return (
    <Suspense>
      <KnowledgeAdmin />
    </Suspense>
  );
}
