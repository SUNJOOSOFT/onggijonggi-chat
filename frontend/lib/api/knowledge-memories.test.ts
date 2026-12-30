/********************************************************
 파일명 : knowledge-memories.test.ts (lib/api)
 설 명 : 기억 관리(이슈 #542)의 요청이 서버 계약의 주소·방식·본문으로 나가는지 본다.
 *********************************************************/

import { beforeEach, expect, it, vi } from 'vitest';

vi.mock('./http', () => ({ authFetch: vi.fn() }));

import { authFetch } from './http';
import {
  approveMemory,
  cancelMemory,
  changeMemoryAgents,
  countMemories,
  listConfirmedMemories,
  listEndedMemories,
  listMemoryGrounds,
  moveMemory,
  purgeMemory,
  readMemorySource,
  rejectMemory,
  rejectObjection,
  replaceMemory,
} from './knowledge-memories';

const fetcher = vi.mocked(authFetch);
const BASE = '/api/platform/knowledge/tenants/acme/memories';

beforeEach(() => {
  fetcher.mockReset();
});

it('읽기는 저마다의 주소로 나간다', async () => {
  fetcher.mockImplementation(async () => Response.json([]));
  await listConfirmedMemories('acme', 'n 1');
  await countMemories('acme');
  await listEndedMemories('acme');
  await listEndedMemories('acme', 'm9');
  await readMemorySource('acme', 'm1');
  await listMemoryGrounds('acme', 'm1');
  expect(fetcher.mock.calls.map(([url]) => url)).toEqual([
    `${BASE}?nodeId=n%201`,
    `${BASE}/counts`,
    `${BASE}/ended`,
    `${BASE}/ended?before=m9`,
    `${BASE}/m1/source`,
    `${BASE}/m1/grounds`,
  ]);
});

it('바꾸기는 보고 있던 상태와 요청 번호를 함께 보낸다', async () => {
  fetcher.mockImplementation(async () => new Response(null, { status: 204 }));
  await approveMemory('acme', 'm1', 'q', {
    fact: null,
    nodeId: 'n2',
    withoutReplacing: true,
    expectedAgents: ['fin'],
  });
  await rejectMemory('acme', 'm1', 'q', '이유');
  await replaceMemory('acme', 'm1', 'q', 'n1', '글', 'o1');
  await cancelMemory('acme', 'm1', 'q', 'n1', null);
  await moveMemory('acme', 'm1', 'q', 'n2', 'n1');
  await changeMemoryAgents('acme', 'm1', 'q', ['fin'], ['fin', 'law']);
  await purgeMemory('acme', 'm1', 'q', 'CONFIRMED');
  await rejectObjection('acme', 'o1', 'q', '이유');
  expect(
    fetcher.mock.calls.map(([url, init]) => [
      init?.method,
      url,
      JSON.parse(String(init?.body)),
    ]),
  ).toEqual([
    [
      'POST',
      `${BASE}/m1/approve`,
      {
        requestId: 'q',
        fact: null,
        nodeId: 'n2',
        withoutReplacing: true,
        expectedAgents: ['fin'],
      },
    ],
    ['POST', `${BASE}/m1/reject`, { requestId: 'q', reason: '이유' }],
    [
      'POST',
      `${BASE}/m1/replace`,
      { requestId: 'q', expectedNodeId: 'n1', fact: '글', objectionId: 'o1' },
    ],
    [
      'POST',
      `${BASE}/m1/cancel`,
      { requestId: 'q', expectedNodeId: 'n1', objectionId: null },
    ],
    [
      'PUT',
      `${BASE}/m1/node`,
      { requestId: 'q', nodeId: 'n2', expectedNodeId: 'n1' },
    ],
    [
      'PUT',
      `${BASE}/m1/agents`,
      { requestId: 'q', expectedAgents: ['fin'], agents: ['fin', 'law'] },
    ],
    [
      'POST',
      `${BASE}/m1/purge`,
      { requestId: 'q', expectedStatus: 'CONFIRMED' },
    ],
    [
      'POST',
      `${BASE}/objections/o1/reject`,
      { requestId: 'q', reason: '이유' },
    ],
  ]);
});
