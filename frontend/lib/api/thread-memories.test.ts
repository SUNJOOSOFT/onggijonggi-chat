/********************************************************
 파일명 : thread-memories.test.ts (lib/api)
 설 명 : 기억 취소 요청이 서버 계약대로 나가고, 거절이 사용자 문구로 바뀌는지 본다(이슈 #541).
 *********************************************************/

import { beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('./http', () => ({ authFetch: vi.fn() }));

import { friendlyMessageForCode } from './errors';
import { authFetch } from './http';
import { cancelThreadMemory } from './thread-memories';

const fetcher = vi.mocked(authFetch);

beforeEach(() => {
  fetcher.mockReset();
});

describe('cancelThreadMemory', () => {
  it('방·기억 주소로 requestId를 보낸다', async () => {
    fetcher.mockResolvedValue(new Response(null, { status: 204 }));

    await cancelThreadMemory('room-1', 'mem-1', 'req-1');

    const [url, init] = fetcher.mock.calls[0];
    expect(url).toBe('/api/threads/room-1/memories/mem-1/cancel');
    expect(init?.method).toBe('POST');
    expect(init?.body).toBe(JSON.stringify({ requestId: 'req-1' }));
  });

  it('이미 바뀐 기억이면 그 이유를, 연결 실패면 다시 해 보라고 알린다', async () => {
    const conflict = friendlyMessageForCode('MEMORY_STATE_CONFLICT');
    expect(conflict).toContain('기억');
    fetcher.mockResolvedValue(
      Response.json(
        {
          error: {
            code: 'MEMORY_STATE_CONFLICT',
            message: '',
            traceId: 't',
          },
        },
        { status: 409 },
      ),
    );
    await expect(cancelThreadMemory('r', 'm', 'q')).rejects.toThrow(conflict);

    fetcher.mockRejectedValue(new TypeError('Failed to fetch'));
    await expect(cancelThreadMemory('r', 'm', 'q')).rejects.toThrow(
      '서버에 연결하지 못했어요',
    );
  });
});
