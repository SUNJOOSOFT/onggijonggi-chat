/********************************************************
 파일명 : hover-scrollbar.ts (lib)
 설 명 : 마우스를 올렸을 때만 스크롤바를 보이는 영역에 쓰는 이벤트 핸들러. globals.css의 .scrollbar-hover 클래스와 짝이다.
 CSS :hover만으로는 Chrome에서 영역을 벗어나도 막대가 남는 경우가 있어 data-hover 속성을 직접 바꾼다.
 사용: <div className="overflow-y-auto scrollbar-hover" {...hoverScrollbar}>
 *********************************************************/

import type { MouseEvent } from 'react';

export const hoverScrollbar = {
  onMouseEnter: (event: MouseEvent<HTMLElement>) => {
    event.currentTarget.dataset.hover = 'true';
  },
  onMouseLeave: (event: MouseEvent<HTMLElement>) => {
    event.currentTarget.dataset.hover = 'false';
  },
};
