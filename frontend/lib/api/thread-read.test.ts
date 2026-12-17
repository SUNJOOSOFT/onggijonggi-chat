/********************************************************
 파일명 : thread-read.test.ts (lib/api)
 설 명 : 안 읽은 수 조회와 읽음 표시의 요청 모양, 그리고 읽음 표시가 끝난 뒤에 수를 세는 순서를 본다(이슈 #236).
 *********************************************************/

import { beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('./http', () => ({ authFetch: vi.fn() }));

import { authFetch } from './http';
import { fetchUnreadCounts, markThreadRead } from './thread-read';

const mockedAuthFetch = vi.mocked(authFetch);

beforeEach(() => mockedAuthFetch.mockReset());

describe('안 읽은 메시지 수와 읽음 표시(이슈 #236)', () => {
  it('방 id로 수를 찾을 수 있게 돌려준다', async () => {
    mockedAuthFetch.mockResolvedValue(
      Response.json([{ threadId: 'r1', count: 3 }]),
    );
    expect((await fetchUnreadCounts()).get('r1')).toBe(3);
    expect(mockedAuthFetch).toHaveBeenCalledExactlyOnceWith(
      '/api/collab/threads/unread',
    );
  });

  it('읽은 위치를 PUT으로 보내고, 실패하면 예외를 던진다', async () => {
    mockedAuthFetch.mockResolvedValueOnce(new Response(null, { status: 204 }));
    await markThreadRead('r1', 7);
    expect(mockedAuthFetch).toHaveBeenCalledExactlyOnceWith(
      '/api/collab/threads/r1/read',
      {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ seq: 7 }),
      },
    );
    mockedAuthFetch.mockResolvedValueOnce(new Response('no', { status: 404 }));
    await expect(markThreadRead('r1', 7)).rejects.toThrow('no');
  });

  it('보내는 중인 읽음 표시가 끝난 뒤에 수를 센다 — 방금 나온 방의 배지가 되살아나지 않는다', async () => {
    let finish: (res: Response) => void = () => undefined;
    mockedAuthFetch.mockReturnValueOnce(
      new Promise<Response>((resolve) => {
        finish = resolve;
      }),
    );
    mockedAuthFetch.mockResolvedValueOnce(Response.json([]));
    const read = markThreadRead('r1', 7);
    const counts = fetchUnreadCounts();
    await Promise.resolve();
    expect(mockedAuthFetch).toHaveBeenCalledTimes(1);
    finish(new Response(null, { status: 204 }));
    await Promise.all([read, counts]);
    expect(mockedAuthFetch).toHaveBeenCalledTimes(2);
  });
});
