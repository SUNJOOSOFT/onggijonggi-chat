/********************************************************
 파일명 : knowledge.test.ts (lib/api)
 설 명 : 서류철 파일 전송의 모양(이슈 #538). 서버는 meta 조각이 JSON 형식일 때만 읽고, 본문의 Content-Type은 브라우저가 경계 값과
 함께 붙여야 한다.
 *********************************************************/

import { expect, it, vi } from 'vitest';

import { authFetch } from './http';
import { registerKnowledgeDocument } from './knowledge';
import { RbacApiError } from './rbac-management';

vi.mock('./http', () => ({ authFetch: vi.fn() }));

it('파일과 JSON 조각을 함께 보내고, 거절 코드를 싣는다', async () => {
  vi.mocked(authFetch).mockResolvedValue(
    Response.json(
      { error: { code: 'KNOWLEDGE_DUPLICATE_FILE' } },
      { status: 409 },
    ),
  );
  const meta = {
    requestId: 'r',
    nodeId: 'n',
    title: '예산 규정',
    agents: ['fin' as const],
    grade: 'INTERNAL' as const,
  };
  const sent = registerKnowledgeDocument(
    '회사/1',
    meta,
    new File(['본문'], '규정.txt'),
  );
  await expect(sent).rejects.toMatchObject({
    status: 409,
    code: 'KNOWLEDGE_DUPLICATE_FILE',
    message: expect.stringContaining('내용이 같은 파일'),
  });
  await expect(sent).rejects.toBeInstanceOf(RbacApiError);

  const [url, init] = vi.mocked(authFetch).mock.calls[0];
  expect(url).toContain(`/tenants/${encodeURIComponent('회사/1')}/documents`);
  expect(init?.headers).toBeUndefined();
  const body = init?.body as FormData;
  const part = body.get('meta') as File;
  expect(part.type).toBe('application/json');
  expect(JSON.parse(await part.text())).toEqual(meta);
  expect((body.get('file') as File).name).toBe('규정.txt');
});
