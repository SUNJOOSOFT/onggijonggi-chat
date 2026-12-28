/********************************************************
 파일명 : thread-memories.test.ts (lib/api)
 설 명 : 기억 취소와 출처 요청이 서버 계약대로 나가고, 거절이 사용자 문구로 바뀌는지 본다(이슈 #541).
 *********************************************************/

import { beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('./http', () => ({ authFetch: vi.fn() }));

import { friendlyMessageForCode } from './errors';
import { authFetch } from './http';
import { cancelThreadMemory, fetchMemorySource } from './thread-memories';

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

describe('fetchMemorySource', () => {
  it('방·기억 주소로 읽고, 없으면 사용자 문구로 알린다', async () => {
    const source = {
      requester: '황정민 대리',
      roomState: 'HIDDEN',
      threadId: null,
      title: null,
    };
    fetcher.mockResolvedValue(Response.json(source));
    await expect(fetchMemorySource('room-1', 'mem-1')).resolves.toEqual(source);
    expect(fetcher.mock.calls[0][0]).toBe(
      '/api/threads/room-1/memories/mem-1/source',
    );

    fetcher.mockResolvedValue(new Response('', { status: 502 }));
    await expect(fetchMemorySource('r', 'm')).rejects.toThrow(
      '누가 남겼는지 불러오지 못했어요.',
    );
  });
});
