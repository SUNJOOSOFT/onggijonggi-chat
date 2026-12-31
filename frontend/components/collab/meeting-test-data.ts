/********************************************************
 파일명 : meeting-test-data.ts (components/collab)
 설 명 : 회의 기록(이슈 #620)의 테스트가 함께 쓰는 서버 응답. 모양은 서버의 HTTP 테스트와 같고 내용은 지어낸 것이다.
 *********************************************************/

import type {
  Meeting,
  MeetingDraftLine,
  MeetingLine,
  MeetingLineRef,
  MeetingLineText,
  MeetingMemory,
} from '@/lib/api/meetings';

export const words = (
  change: Partial<MeetingLineText> = {},
): MeetingLineText => ({
  topic: '승인 기준',
  kind: 'DECIDED',
  text: '3,000만 원부터 승인한다',
  reason: null,
  rejected: [],
  since: null,
  owner: null,
  due: null,
  agents: ['fin'],
  ...change,
});

export const savedRef = (
  change: Partial<MeetingLineRef> = {},
): MeetingLineRef => ({
  lineId: 'past-1',
  meetingId: 'm0',
  date: '2026-12-22',
  ...words(),
  memory: null,
  ...change,
});

/** 줄에서 보내 승인을 기다리는 기억. */
export const waiting = (
  change: Partial<MeetingMemory> = {},
): MeetingMemory => ({
  id: 'mem-1',
  state: 'WAITING',
  text: '승인 기준: 3,000만 원부터 승인한다',
  agents: ['fin'],
  startsOn: null,
  status: 'CANDIDATE',
  share: false,
  cancellable: true,
  replaceable: false,
  resendable: false,
  ...change,
});
/** 확정되어 쓰이는 기억. */
export const confirmed = (change: Partial<MeetingMemory> = {}) =>
  waiting({
    state: 'CONFIRMED',
    status: 'CONFIRMED',
    replaceable: true,
    ...change,
  });
/** 거두거나 반려된, 다시 보낼 수 있는 것. */
export const ended = (change: Partial<MeetingMemory> = {}) =>
  waiting({
    state: 'WITHDRAWN',
    status: 'CANCELLED',
    cancellable: false,
    resendable: true,
    ...change,
  });

export const draftLine = (
  key: string,
  change: Partial<MeetingDraftLine> = {},
): MeetingDraftLine => ({
  key,
  ...words(),
  match: 'NEW',
  changed: false,
  saved: null,
  previous: null,
  near: null,
  ...change,
});

export const savedLine = (
  id: string,
  change: Partial<MeetingLine> = {},
): MeetingLine => ({
  id,
  ...words(),
  date: '2026-12-29',
  written: false,
  current: true,
  previous: null,
  later: null,
  closed: null,
  memory: null,
  ...change,
});

export const meeting = (change: Partial<Meeting> = {}): Meeting => ({
  id: 'm1',
  answerId: 'a1',
  status: 'DRAFTED',
  version: 1,
  basis: 4,
  progress: null,
  skipped: 0,
  range: {
    firstAt: '2026-12-29T01:00:00Z',
    lastAt: '2026-12-29T01:17:00Z',
    messages: 23,
    unread: null,
  },
  grade: 'NORMAL',
  memorySavable: true,
  savedBy: null,
  savedAt: null,
  updatedBy: null,
  updatedAt: null,
  deletedBy: null,
  deletedAt: null,
  deletable: false,
  draft: [],
  lines: [],
  ...change,
});

export const savedMeeting = (
  lines: MeetingLine[],
  change: Partial<Meeting> = {},
): Meeting =>
  meeting({
    status: 'SAVED',
    version: 2,
    basis: 6,
    savedBy: '김서연 대리',
    savedAt: '2026-12-29T02:00:00Z',
    lines,
    ...change,
  });
