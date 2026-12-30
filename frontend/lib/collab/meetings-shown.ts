/********************************************************
 파일명 : meetings-shown.ts (lib/collab)
 설 명 : 회의 기록의 버튼과 목록을 보일지(이슈 #620). 답변이 회의 기록을 읽게 될 때까지는 가짜 서버로 띄운 화면에서만 보인다.
 *********************************************************/

import { isMockMode } from '@/lib/api/config';

export const meetingsShown = (): boolean => isMockMode();
