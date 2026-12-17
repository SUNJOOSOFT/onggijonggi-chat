/**
 * 사용자가 일부러 다른 곳으로 이동하는 동안(승인 칩·인용으로 원 메시지로 가는 등) 맨 아래로의 자동 스크롤을 잠깐 멈추는 표시.
 * 이동하면서 강조 테두리를 붙이는 DOM 변화를 자동 스크롤이 "새 내용"으로 보고 바닥으로 되돌려 보내는 것을 막는다(이슈 #488).
 * 목 대체되는 스크롤 훅과 떨어뜨려 두어, 훅을 목으로 바꾼 테스트에서도 이동 함수가 그대로 동작하게 한다.
 */
let pausedUntil = 0;

/** 지금부터 ms 동안 자동 스크롤을 멈춘다. */
export function pauseAutoScroll(ms: number): void {
  pausedUntil = Date.now() + ms;
}

/** 자동 스크롤을 멈춘 동안이면 true. */
export function isAutoScrollPaused(): boolean {
  return Date.now() < pausedUntil;
}
