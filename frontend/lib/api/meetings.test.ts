/********************************************************
 파일명 : meetings.test.ts (lib/api)
 설 명 : 회의 기록 REST 클라이언트(이슈 #620)의 주소와 몸, 답변이 저장되는 중일 때의 재시도, 거절 코드를 본다. 응답의 모양은 서버의 HTTP
 테스트가 못 박은 것이다.
 *********************************************************/

import { afterEach, beforeEach, expect, it, vi } from 'vitest';

import { authFetch } from './http';
import {
  type Meeting,
  MeetingError,
  deleteMeeting,
  listMeetings,
  redraftMeeting,
  saveMeeting,
  startMeeting,
} from './meetings';

vi.mock('./http', () => ({ authFetch: vi.fn() }));
const fetched = vi.mocked(authFetch);

const decided = {
  topic: '승인 기준',
  kind: 'DECIDED' as const,
  text: '3,000만 원',
  reason: '건수가 많다',
  rejected: [{ text: '5,000만 원', reason: null }],
  since: '2027-01-01',
  owner: null,
  due: null,
  agents: ['fin'],
};
const drafted: Meeting = {
  id: 'm1',
  answerId: 'a1',
  status: 'DRAFTED',
  version: 1,
  basis: 4,
  progress: null,
  skipped: 3,
  range: {
    firstAt: '2026-12-29T01:00:00Z',
    lastAt: '2026-12-29T01:00:00Z',
    messages: 20,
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
  lines: [],
  draft: [
    {
      key: 'd1',
      ...decided,
      match: 'NEW',
      changed: false,
      saved: null,
      near: null,
      previous: {
        lineId: 'l1',
        date: '2026-12-22',
        ...decided,
        relation: 'CHANGED',
        overlap: true,
      },
    },
  ],
};
const refusal = (status: number, code: string) =>
  Response.json({ error: { code } }, { status });

beforeEach(() => {
  vi.useFakeTimers();
  fetched.mockReset();
});
afterEach(() => {
  vi.useRealTimers();
});

it('답변이 저장되는 중일 때만 1초 간격으로 두 번까지 다시 연다', async () => {
  fetched
    .mockResolvedValueOnce(refusal(409, 'MEETING_ANSWER_PENDING'))
    .mockResolvedValueOnce(refusal(409, 'MEETING_ANSWER_PENDING'))
    .mockResolvedValueOnce(Response.json(drafted));
  const opened = startMeeting('room/1', 'a1');
  await vi.advanceTimersByTimeAsync(1999);
  expect(fetched).toHaveBeenCalledTimes(2);
  await vi.advanceTimersByTimeAsync(1);
  await expect(opened).resolves.toEqual(drafted);
  const [url, init] = fetched.mock.calls[2];
  expect(url).toContain('/api/threads/room%2F1/meetings');
  expect(init).toMatchObject({ method: 'POST', body: '{"answerId":"a1"}' });

  fetched.mockReset();
  fetched.mockImplementation(async () =>
    refusal(409, 'MEETING_ANSWER_PENDING'),
  );
  const refused = expect(startMeeting('room-1', 'a1')).rejects.toMatchObject({
    code: 'MEETING_ANSWER_PENDING',
    message: '답변을 저장하는 중이에요. 잠시 뒤 다시 눌러 주세요.',
  });
  await vi.advanceTimersByTimeAsync(5000);
  await refused;
  expect(fetched).toHaveBeenCalledTimes(3);

  fetched.mockReset();
  fetched.mockResolvedValue(refusal(409, 'MEETING_NOT_MINUTES'));
  await expect(startMeeting('room-1', 'a1')).rejects.toBeInstanceOf(
    MeetingError,
  );
  expect(fetched).toHaveBeenCalledTimes(1);
});

it('다시 만들기, 남기기, 지우기, 목록의 주소와 몸을 보낸다', async () => {
  fetched.mockImplementation(async () => Response.json(drafted));
  await redraftMeeting('room-1', 'm1');
  const save = { version: 1, basis: 4, lines: [], replacements: [] };
  await saveMeeting('room-1', 'm1', save);
  await deleteMeeting('room-1', 'm1', 5);
  fetched.mockResolvedValue(Response.json({ meetings: [drafted] }));
  await expect(listMeetings('room-1')).resolves.toEqual([drafted]);
  expect(
    fetched.mock.calls.map(([url, init]) => [
      init?.method ?? 'GET',
      String(url).split('/meetings')[1],
      init?.body,
    ]),
  ).toEqual([
    ['POST', '/m1/draft', undefined],
    ['PUT', '/m1', JSON.stringify(save)],
    ['DELETE', '/m1?version=5', undefined],
    ['GET', '', undefined],
  ]);
});

it('연결이 끊긴 것은 거절과 다르게 알린다', async () => {
  fetched.mockRejectedValue(new TypeError('Failed to fetch'));
  const failure = await redraftMeeting('room-1', 'm1').catch((cause) => cause);
  expect(failure).not.toBeInstanceOf(MeetingError);
  expect(failure.message).toContain('서버에 연결하지 못했어요');
});
