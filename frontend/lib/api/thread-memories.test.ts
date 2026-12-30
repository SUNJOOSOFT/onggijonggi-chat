/********************************************************
 파일명 : thread-memories.test.ts (lib/api)
 설 명 : 기억 취소와 출처(이슈 #541), 방 기억 목록과 틀렸다고 알리기(이슈 #542) 요청이 서버 계약대로 나가고, 거절이
 사용자 문구로 바뀌는지 본다.
 *********************************************************/

import { beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('./http', () => ({ authFetch: vi.fn() }));

import { friendlyMessageForCode } from './errors';
import { authFetch } from './http';
import {
  cancelThreadMemory,
  changeThreadMemoryAgents,
  correctThreadMemory,
  fetchMemorySource,
  fetchRoomMemories,
  objectToThreadMemory,
} from './thread-memories';

const fetcher = vi.mocked(authFetch);

beforeEach(() => {
  fetcher.mockReset();
});

describe('cancelThreadMemory', () => {
  it('방·기억 주소로 requestId와 보고 있던 상태를 보낸다', async () => {
    fetcher.mockResolvedValue(new Response(null, { status: 204 }));

    await cancelThreadMemory('room-1', 'mem-1', 'req-1', 'CANDIDATE');

    const [url, init] = fetcher.mock.calls[0];
    expect(url).toBe('/api/threads/room-1/memories/mem-1/cancel');
    expect(init?.method).toBe('POST');
    expect(init?.body).toBe(
      JSON.stringify({ requestId: 'req-1', expectedStatus: 'CANDIDATE' }),
    );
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
    await expect(cancelThreadMemory('r', 'm', 'q', 's')).rejects.toThrow(
      conflict,
    );

    fetcher.mockRejectedValue(new TypeError('Failed to fetch'));
    await expect(cancelThreadMemory('r', 'm', 'q', 's')).rejects.toThrow(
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

describe('방 기억 목록(이슈 #542)', () => {
  it('방 주소로 읽고, 바로 바꾸기와 이의 요청을 저마다의 주소로 보낸다', async () => {
    const list = { memories: [], requests: [], objections: [] };
    fetcher.mockResolvedValueOnce(Response.json(list));
    await expect(fetchRoomMemories('room-1')).resolves.toEqual(list);
    fetcher.mockResolvedValue(new Response(null, { status: 204 }));
    await correctThreadMemory(
      'room-1',
      { id: 'mem-1', status: 'CONFIRMED', nodeId: 'n1' },
      'q1',
      null,
    );
    await objectToThreadMemory('room-1', 'mem-1', 'q2', '틀림', '맞는 글');

    const base = '/api/threads/room-1/memories';
    expect(fetcher.mock.calls.map(([url, init]) => [url, init?.body])).toEqual([
      [base, undefined],
      [
        `${base}/mem-1/correct`,
        '{"requestId":"q1","expectedStatus":"CONFIRMED","expectedNodeId":"n1","fact":null}',
      ],
      [
        `${base}/mem-1/objections`,
        '{"requestId":"q2","reason":"틀림","fact":"맞는 글"}',
      ],
    ]);
  });

  it('전문가 바꾸기는 보고 있던 전문가를 함께 보낸다(이슈 #617)', async () => {
    fetcher.mockResolvedValue(new Response(null, { status: 204 }));
    await changeThreadMemoryAgents('room-1', 'mem-1', 'q', ['fin'], ['law']);
    const [url, init] = fetcher.mock.calls[0];
    expect([init?.method, url, init?.body]).toEqual([
      'PUT',
      '/api/threads/room-1/memories/mem-1/agents',
      '{"requestId":"q","expectedAgents":["fin"],"agents":["law"]}',
    ]);
  });

  it('바꾸는 사이 권한이 없어졌으면 다시 보라고 알린다', async () => {
    fetcher.mockResolvedValue(new Response('', { status: 403 }));
    await expect(
      correctThreadMemory(
        'r',
        { id: 'm', status: 's', nodeId: 'n' },
        'q',
        null,
      ),
    ).rejects.toThrow('권한이 바뀌었어요');
  });
});
