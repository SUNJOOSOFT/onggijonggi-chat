/********************************************************
 파일명 : meetings-shown.test.ts (lib/collab)
 설 명 : 회의 기록을 숨기는 조건(이슈 #620) — 실제 서버에 붙으면 숨기고 가짜 서버로 띄우면 보인다.
 *********************************************************/

import { afterEach, expect, it, vi } from 'vitest';

afterEach(() => {
  vi.unstubAllEnvs();
  vi.resetModules();
});

it.each([
  ['실제 서버에 붙으면 숨긴다', 'http://localhost:8090', false],
  ['가짜 서버로 띄우면 보인다', '', true],
])('%s', async (_name, url, shown) => {
  vi.resetModules();
  vi.stubEnv('NEXT_PUBLIC_BFF_BASE_URL', url);
  const { meetingsShown } = await import('./meetings-shown');
  expect(meetingsShown()).toBe(shown);
});
