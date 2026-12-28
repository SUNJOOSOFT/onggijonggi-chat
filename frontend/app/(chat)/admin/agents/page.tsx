/********************************************************
 파일명 : page.tsx (app/(chat)/admin/agents)
 설 명 : 전문가 지침 화면의 예전 주소(이슈 #535). 전문가 지식 관리의 [지침] 탭으로 보낸다(이슈 #538).
 *********************************************************/

import { redirect } from 'next/navigation';

export default function Page() {
  redirect('/admin/knowledge?tab=instructions');
}
