/********************************************************
 파일명 : knowledge-audit.test.ts (lib/api)
 설 명 : 지식 감사(이슈 #546)의 거르기와 되돌리기가 서버에 가는 모양. 날짜는 보는 사람의 시간대로 그날의 끝까지 담아야 한다.
 *********************************************************/

import { expect, it, vi } from 'vitest';

import { fetchAuditChanges, revertAuditChange } from './knowledge-audit';
import { rbacRequest } from './rbac-management';

vi.mock('./rbac-management', () => ({ rbacRequest: vi.fn() }));

const sent = () => {
  const [path] = vi.mocked(rbacRequest).mock.lastCall ?? [''];
  return new URL(path, 'http://bff');
};
const empty = {
  kind: '',
  nodeId: '',
  actorId: '',
  from: '',
  to: '',
  system: false,
};

it('거르지 않은 칸은 보내지 않는다', () => {
  fetchAuditChanges('a/b', empty, false);
  expect(sent().pathname).toBe(
    '/api/platform/knowledge-audit/tenants/a%2Fb/changes',
  );
  expect([...sent().searchParams]).toEqual([]);
});

it('고른 날의 처음부터 다음 날 자정 전까지 보낸다', () => {
  fetchAuditChanges(
    'acme',
    {
      kind: 'FOLDER',
      nodeId: 'n',
      actorId: 'p',
      from: '2026-12-30',
      to: '2026-12-31',
      system: true,
    },
    true,
    12,
  );
  expect(Object.fromEntries(sent().searchParams)).toEqual({
    attention: 'true',
    kind: 'FOLDER',
    nodeId: 'n',
    actorId: 'p',
    from: new Date(2026, 11, 30).toISOString(),
    to: new Date(2027, 0, 1).toISOString(),
    system: 'true',
    before: '12',
  });
});

it('되돌리기는 감사자에게 열리지 않는 관리 경로로 보낸다', () => {
  revertAuditChange('a/b', 3, 'r', '이유');
  expect(vi.mocked(rbacRequest).mock.lastCall).toEqual([
    '/api/platform/knowledge/tenants/a%2Fb/changes/3/revert',
    'POST',
    { requestId: 'r', reason: '이유' },
  ]);
});
