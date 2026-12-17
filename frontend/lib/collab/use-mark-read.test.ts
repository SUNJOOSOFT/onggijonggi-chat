// @vitest-environment jsdom

/********************************************************
 파일명 : use-mark-read.test.ts (lib/collab)
 설 명 : 방을 보는 동안 읽음 표시를 언제 보내고 언제 묶거나 미루는지를 본다(이슈 #236).
 *********************************************************/

import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { markThreadRead } from '@/lib/api/thread-read';
import type { RoomEntry } from '@/lib/chat/room-state';
import {
  MARK_INTERVAL_MS,
  lastReadableSeq,
  useMarkRead,
} from './use-mark-read';

vi.mock('@/lib/api/thread-read', () => ({ markThreadRead: vi.fn() }));
const mark = vi.mocked(markThreadRead);

const said = (seq: number, streaming = false) =>
  ({ id: `m${seq}`, seq, streaming, content: '말' }) as unknown as RoomEntry;
const joined = (seq: number) =>
  ({ id: `n${seq}`, seq, event: 'join', participant: {} }) as RoomEntry;

let visibility: DocumentVisibilityState = 'visible';
function show(next: DocumentVisibilityState) {
  visibility = next;
  act(() => {
    document.dispatchEvent(new Event('visibilitychange'));
  });
}

const open = (entries: RoomEntry[]) =>
  renderHook(({ entries }) => useMarkRead('room', entries), {
    initialProps: { entries },
  });

beforeEach(() => {
  visibility = 'visible';
  vi.spyOn(document, 'visibilityState', 'get').mockImplementation(
    () => visibility,
  );
  vi.useFakeTimers();
  mark.mockResolvedValue(undefined);
});
afterEach(() => {
  cleanup();
  vi.useRealTimers();
  vi.restoreAllMocks();
  mark.mockReset();
});

describe('lastReadableSeq', () => {
  it('쓰는 중인 답변과 시스템 줄을 뺀 마지막 seq다', () => {
    expect(lastReadableSeq([said(1), said(4), said(5, true), joined(6)])).toBe(
      4,
    );
    expect(lastReadableSeq([joined(1)])).toBeNull();
  });
});

describe('useMarkRead(이슈 #236)', () => {
  it('방을 열면 바로 알리고, 이어지는 메시지는 간격마다 한 번으로 묶는다', () => {
    const { rerender } = open([said(1)]);
    expect(mark.mock.calls).toEqual([['room', 1]]);

    rerender({ entries: [said(1), said(2)] });
    rerender({ entries: [said(1), said(2), said(3)] });
    expect(mark).toHaveBeenCalledTimes(1);
    vi.advanceTimersByTime(MARK_INTERVAL_MS);
    expect(mark.mock.calls).toEqual([
      ['room', 1],
      ['room', 3],
    ]);
  });

  it('방을 떠날 때 아직 안 보낸 것을 보내고, 보낼 것이 없으면 보내지 않는다', () => {
    const first = open([said(1)]);
    first.rerender({ entries: [said(1), said(2)] });
    first.unmount();
    expect(mark.mock.calls.at(-1)).toEqual(['room', 2]);

    mark.mockClear();
    const second = open([said(5)]);
    second.unmount();
    expect(mark).toHaveBeenCalledTimes(1);
  });

  it('숨은 탭에 온 메시지는 탭으로 돌아왔을 때 읽은 것이 된다', () => {
    visibility = 'hidden';
    const { unmount } = open([said(1)]);
    expect(mark).not.toHaveBeenCalled();
    show('visible');
    expect(mark.mock.calls).toEqual([['room', 1]]);
    unmount();
  });

  it('숨은 채로 떠나면 읽지 않은 것이다', () => {
    visibility = 'hidden';
    open([said(1)]).unmount();
    expect(mark).not.toHaveBeenCalled();
  });

  it('보내지 못했으면 방을 떠날 때 다시 보낸다', async () => {
    mark.mockRejectedValueOnce(new Error('429'));
    const { unmount } = open([said(1)]);
    await act(async () => undefined);
    unmount();
    expect(mark).toHaveBeenCalledTimes(2);
  });
});
