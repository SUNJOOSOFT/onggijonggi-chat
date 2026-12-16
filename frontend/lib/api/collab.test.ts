import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('./http', () => ({ authFetch: vi.fn() }));

import {
  createCollabThread,
  fetchCollabThreads,
  fetchWorkspaces,
  removeParticipant,
} from './collab';
import { authFetch } from './http';

const mockedAuthFetch = vi.mocked(authFetch);

describe('createCollabThread', () => {
  beforeEach(() => {
    mockedAuthFetch.mockReset();
  });

  it('제목만 담은 POST로 새 방 id를 요청한다', async () => {
    mockedAuthFetch.mockResolvedValue(
      Response.json({ id: '11111111-1111-4111-8111-111111111111' }),
    );

    await expect(createCollabThread('  새 방  ')).resolves.toEqual({
      id: '11111111-1111-4111-8111-111111111111',
    });
    expect(mockedAuthFetch).toHaveBeenCalledExactlyOnceWith(
      '/api/collab/threads',
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ title: '  새 방  ' }),
      },
    );
  });

  it('실패 응답 본문을 호출부가 오류 봉투로 해석할 수 있게 보존한다', async () => {
    mockedAuthFetch.mockResolvedValue(
      Response.json({ error: { code: 'VALIDATION_ERROR' } }, { status: 400 }),
    );

    await expect(createCollabThread('')).rejects.toThrow('VALIDATION_ERROR');
  });

  it('워크스페이스를 고르면 본문에 workspaceId를 싣고, 재시도 키는 헤더로 보낸다', async () => {
    mockedAuthFetch.mockResolvedValue(
      Response.json({ id: '11111111-1111-4111-8111-111111111111' }),
    );

    await createCollabThread('인사팀 방', 'ws-1', 'key-1');

    expect(mockedAuthFetch).toHaveBeenCalledExactlyOnceWith(
      '/api/collab/threads',
      {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'Idempotency-Key': 'key-1',
        },
        body: JSON.stringify({ title: '인사팀 방', workspaceId: 'ws-1' }),
      },
    );
  });
});

describe('fetchWorkspaces', () => {
  beforeEach(() => {
    mockedAuthFetch.mockReset();
  });

  it('서버가 준 워크스페이스 목록을 그대로 돌려준다', async () => {
    const workspaces = [
      { id: 'c', parentId: null, name: '공용', kind: 'COMMON', depth: 1 },
      { id: 'hr', parentId: null, name: '인사팀', kind: 'ORG', depth: 1 },
    ];
    mockedAuthFetch.mockResolvedValue(Response.json(workspaces));

    await expect(fetchWorkspaces()).resolves.toEqual(workspaces);
    expect(mockedAuthFetch).toHaveBeenCalledExactlyOnceWith('/api/workspaces');
  });
});

describe('목록 조회 공유 — 사이드바가 폭 전환 때마다 다시 그려져도 요청이 연달아 나가지 않는다', () => {
  // 공유 캐시는 모듈 상태다 — 앞선 테스트의 항목이 만료되도록 시계를 매번 충분히 앞으로 보낸다.
  let clock = Date.parse('2026-12-15T00:00:00Z');
  beforeEach(() => {
    mockedAuthFetch.mockReset();
    clock += 60_000;
    vi.useFakeTimers({ toFake: ['Date'] });
    vi.setSystemTime(clock);
  });
  afterEach(() => vi.useRealTimers());

  it('같은 목록을 5초 안에 다시 부르면 한 번만 요청한다', async () => {
    mockedAuthFetch.mockImplementation(async () => Response.json([]));

    await fetchCollabThreads();
    await fetchCollabThreads();

    expect(mockedAuthFetch).toHaveBeenCalledTimes(1);
  });

  it('동시에 부른 호출은 한 요청을 같이 쓴다', async () => {
    mockedAuthFetch.mockImplementation(async () => Response.json([]));

    await Promise.all([fetchCollabThreads(), fetchCollabThreads()]);

    expect(mockedAuthFetch).toHaveBeenCalledTimes(1);
  });

  it('5초가 지나면 새로 읽는다', async () => {
    mockedAuthFetch.mockImplementation(async () => Response.json([]));

    await fetchCollabThreads();
    vi.setSystemTime(clock + 6_000);
    await fetchCollabThreads();

    expect(mockedAuthFetch).toHaveBeenCalledTimes(2);
  });

  it('실패한 조회는 남기지 않아 바로 다시 시도한다', async () => {
    mockedAuthFetch.mockResolvedValueOnce(
      new Response('boom', { status: 500 }),
    );
    mockedAuthFetch.mockImplementation(async () => Response.json([]));

    await expect(fetchCollabThreads()).rejects.toThrow('boom');
    await expect(fetchCollabThreads()).resolves.toEqual([]);

    expect(mockedAuthFetch).toHaveBeenCalledTimes(2);
  });

  it('방이나 참여자를 바꾸면 공유해 둔 목록을 버린다', async () => {
    mockedAuthFetch.mockImplementation(async () => Response.json([]));

    await fetchCollabThreads();
    await removeParticipant('thread-1', 'sub-1');
    await fetchCollabThreads();

    // 조회 1 + 제거 1 + 조회 1
    expect(mockedAuthFetch).toHaveBeenCalledTimes(3);
  });

  it('목록 종류마다 따로 공유한다', async () => {
    mockedAuthFetch.mockImplementation(async () => Response.json([]));

    await fetchCollabThreads();
    await fetchWorkspaces();

    expect(mockedAuthFetch).toHaveBeenCalledTimes(2);
  });
});
