// @vitest-environment jsdom

/********************************************************
 파일명 : memory-citations.test.tsx
 설 명 : 답변에 쓰인 기억의 근거 표시(이슈 #541). 누르기 전에는 묻지 않고, 볼 수 없는 방과 지워진 방을 구분해 보이는지 본다.
 *********************************************************/

import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';

import type { Citation } from '@/lib/api/chat';
import {
  type MemorySource,
  fetchMemorySource,
} from '@/lib/api/thread-memories';
import { CitationsPanel } from './citations-panel';

vi.mock('@/lib/api/thread-memories', () => ({ fetchMemorySource: vi.fn() }));

const fetchSource = vi.mocked(fetchMemorySource);

afterEach(() => {
  cleanup();
  vi.resetAllMocks();
});

const MEMORY: Citation = {
  kind: 'MEMORY',
  docId: null,
  title: '기억',
  snippet: '품의 기준은 500만 원이다',
  score: 0.8,
  chunkId: 'mem-1',
  node: '재무팀',
  agent: 'fin',
  savedOn: '2026-07-02',
};

function open(citations: Citation[], threadId?: string) {
  render(
    <CitationsPanel
      threadId={threadId}
      state={{
        status: 'success',
        citations,
        restrictedResultsOmitted: false,
      }}
    />,
  );
}

function source(change: Partial<MemorySource> = {}): MemorySource {
  return {
    requester: '황정민 대리',
    roomState: 'VISIBLE',
    threadId: 'room-2',
    title: '예산 방',
    ...change,
  };
}

const toggle = () => screen.getByRole('button', { name: /기억/ });

describe('MemoryCitations', () => {
  it('기억마다 표시·노드·저장일을 보이고, 누르기 전에는 묻지 않는다', () => {
    open(
      [
        MEMORY,
        { ...MEMORY, chunkId: 'mem-2', agent: 'common', savedOn: '2026-08-01' },
      ],
      'room-1',
    );

    expect(
      screen.getAllByRole('button').map((button) => button.textContent),
    ).toEqual([
      '📝 FIN 기억 · 재무팀 · 2026-07-02',
      '📝 공통 기억 · 재무팀 · 2026-08-01',
    ]);
    expect(screen.queryByText('품의 기준은 500만 원이다')).toBeNull();
    expect(fetchSource).not.toHaveBeenCalled();
  });

  it('누르면 문장과 요청자, 나온 방의 링크를 편다', async () => {
    fetchSource.mockResolvedValue(source());
    open([MEMORY], 'room-1');

    fireEvent.click(toggle());

    expect(screen.getByText('품의 기준은 500만 원이다')).toBeTruthy();
    expect(screen.getByText('저장일 2026-07-02 · 노드 재무팀')).toBeTruthy();
    expect(await screen.findByText('요청자 황정민 대리')).toBeTruthy();
    expect(
      screen.getByRole('link', { name: '예산 방' }).getAttribute('href'),
    ).toBe('/collab/room-2');
    expect(fetchSource).toHaveBeenCalledWith('room-1', 'mem-1');
  });

  it('볼 수 없는 방, 지워진 방, 지금 방은 링크 없이 그렇다고 적는다', async () => {
    const gone = { threadId: null, title: null };
    for (const [found, text] of [
      [source({ ...gone, roomState: 'HIDDEN' }), '나온 방 볼 수 없는 방'],
      [source({ ...gone, roomState: 'DELETED' }), '나온 방 삭제된 방'],
      [source({ threadId: 'room-1' }), '나온 방 이 방'],
    ] as const) {
      fetchSource.mockResolvedValue(found);
      open([MEMORY], 'room-1');
      fireEvent.click(toggle());

      expect(await screen.findByText(text)).toBeTruthy();
      expect(screen.queryByRole('link')).toBeNull();
      cleanup();
    }
  });

  it('묻지 못하면 이유를 보이고, 다시 펴면 다시 묻는다', async () => {
    fetchSource.mockRejectedValueOnce(new Error('연결하지 못했어요'));
    fetchSource.mockResolvedValueOnce(source({ requester: null }));
    open([MEMORY], 'room-1');

    fireEvent.click(toggle());
    expect((await screen.findByRole('alert')).textContent).toBe(
      '연결하지 못했어요',
    );
    expect(screen.getByText('품의 기준은 500만 원이다')).toBeTruthy();

    fireEvent.click(toggle());
    fireEvent.click(toggle());
    expect(await screen.findByText('요청자 알 수 없음')).toBeTruthy();
  });

  it('함께 쓰는 전문가를 모두 보인다', () => {
    open([{ ...MEMORY, agents: ['fin', 'law'] }]);
    expect(toggle().textContent).toBe(
      '📝 FIN · LAW 기억 · 재무팀 · 2026-07-02',
    );
  });

  it('agents가 없는 옛 근거도 연다', () => {
    open([{ ...MEMORY, agents: null }]);
    expect(toggle().textContent).toBe('📝 FIN 기억 · 재무팀 · 2026-07-02');
  });

  it('그 뒤 쓰이지 않게 된 기억이면 단추 이름 끝에 그 뒤 바뀜을 붙인다', () => {
    open([{ ...MEMORY, changed: true }]);
    fireEvent.click(
      screen.getByRole('button', {
        name: '📝 FIN 기억 · 재무팀 · 2026-07-02 · 그 뒤 바뀜',
      }),
    );
    expect(screen.getByText('품의 기준은 500만 원이다')).toBeTruthy();
  });

  it('표시가 없거나 false면 붙이지 않는다', () => {
    for (const changed of [undefined, null, false]) {
      open([{ ...MEMORY, changed }]);
      expect(toggle().textContent).toBe('📝 FIN 기억 · 재무팀 · 2026-07-02');
      cleanup();
    }
  });
});
