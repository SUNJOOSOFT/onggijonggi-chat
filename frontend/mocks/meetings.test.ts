/********************************************************
 파일명 : meetings.test.ts (mocks)
 설 명 : 회의 기록 목업(이슈 #620)이 실 서버처럼 거절하는지 본다. 거절하지 않으면 화면의 실수가 가짜 서버에서 드러나지 않는다.
 *********************************************************/

import { expect, it } from 'vitest';

import type { Meeting, MeetingSave } from '@/lib/api/meetings';
import { MeetingsMock } from './meetings';
import {
  ERROR_BEFORE_THREAD_ID,
  ERROR_MID_THREAD_ID,
  NORMAL_THREAD_ID,
} from './rooms';

function client(thread: string) {
  const mock = new MeetingsMock();
  const call = (method: string, path = '', body?: unknown) => {
    const [bare] = path.split('?');
    return mock.handle(
      new Request(`http://local/${path}`, {
        method,
        body: body === undefined ? undefined : JSON.stringify(body),
      }),
      [thread, 'meetings', ...bare.split('/').filter(Boolean)],
    );
  };
  const json = async <T>(...args: Parameters<typeof call>) =>
    (await (await call(...args)).json()) as T;
  const drafted = async (answerId: string) => {
    const { id } = await json<Meeting>('POST', '', { answerId });
    await call('GET', id);
    return json<Meeting>('GET', id);
  };
  const code = async (...args: Parameters<typeof call>) => {
    const response = await call(...args);
    return `${response.status} ${(await response.json()).error.code}`;
  };
  return { mock, call, json, drafted, code };
}
const saveOf = ({ version, basis, draft }: Meeting): MeetingSave => ({
  version,
  basis,
  lines: draft
    .filter(({ match }) => match === 'NEW')
    .map((line) => ({ ...line, agents: line.agents ?? [] })),
  replacements: [],
});

it('초안은 읽을 때마다 나아가고, 같은 답변에는 하나만 있다', async () => {
  const { json, mock } = client(NORMAL_THREAD_ID);
  const first = await json<Meeting>('POST', '', { answerId: 'a1' });
  expect(first).toMatchObject({
    status: 'DRAFTING',
    progress: { done: 0, total: 0 },
  });
  expect((await json<Meeting>('POST', '', { answerId: 'a1' })).id).toBe(
    first.id,
  );
  expect((await json<Meeting>('GET', first.id)).progress).toEqual({
    done: 1,
    total: 2,
  });
  const drafted = await json<Meeting>('GET', first.id);
  expect(drafted.status).toBe('DRAFTED');
  expect(drafted.draft.map(({ key, match }) => `${key} ${match}`)).toEqual([
    'd1 NEW',
    'd2 NEW',
    'd3 NEW',
    'd4 NEW',
    'd5 SAME',
    'd6 SAME',
    'd7 NEW',
  ]);
  expect(drafted.draft[1].previous?.relation).toBe('CHANGED');
  expect(mock.refOf(NORMAL_THREAD_ID, 'a1')?.status).toBe('DRAFTED');
});

it('가짜 서버는 옛 version과 basis, 이미 남긴 key, 고르지 않은 전문가를 거절한다', async () => {
  const { drafted, code, json } = client(NORMAL_THREAD_ID);
  const mine = await drafted('a1');
  const other = await drafted('a2');
  const body = saveOf(mine);
  const put = (change: Partial<MeetingSave>) =>
    code('PUT', mine.id, { ...body, ...change });

  expect(await put({ version: 9 })).toBe('409 MEETING_STATE_CONFLICT');
  expect(await put({ basis: 9 })).toBe('409 MEETING_STATE_CONFLICT');
  expect(await put({ lines: [] })).toBe('400 MEETING_LINE_INVALID');
  expect(await put({ lines: [{ ...body.lines[0], agents: null }] })).toBe(
    '400 MEETING_LINE_INVALID',
  );
  expect(await put({ lines: [{ ...mine.draft[4], agents: [] }] })).toBe(
    '400 MEETING_LINE_INVALID',
  );

  // 남기면 다른 초안의 basis가 옛것이 되고, 그 초안에서는 이미 남긴 줄이 된다.
  const saved = await json<Meeting>('PUT', mine.id, body);
  expect(saved.status).toBe('SAVED');
  expect(await code('PUT', other.id, saveOf(other))).toBe(
    '409 MEETING_STATE_CONFLICT',
  );
  const again = await json<Meeting>('GET', other.id);
  expect(again.draft.every(({ match }) => match === 'SAME')).toBe(true);
});

it('바꾸기는 지난 기록을 고치고, 고칠 때 빠진 줄은 없어지며, 지운 뒤에는 새로 만든다', async () => {
  const { drafted, json, call, code, mock } = client(NORMAL_THREAD_ID);
  const mine = await drafted('a1');
  const changed = mine.draft[4];
  await json('PUT', mine.id, {
    ...saveOf(mine),
    lines: [],
    replacements: [
      { ...changed, lineId: changed.saved?.lineId, agents: ['fin'] },
    ],
  });
  const { meetings } = await json<{ meetings: Meeting[] }>('GET');
  // 바꾸기만 한 기록은 줄이 없어 목록에 없다.
  expect(meetings).toHaveLength(1);
  const [past] = meetings;
  expect(past.updatedBy).toBe('나');
  expect(past.lines[1].text).toBe(changed.text);

  const [kept] = past.lines;
  const edited = await json<Meeting>('PUT', past.id, {
    version: past.version,
    lines: [{ ...kept, closed: true }],
    replacements: [],
  });
  expect(edited.lines).toHaveLength(1);
  expect(edited.lines[0]).toMatchObject({ current: false });
  expect(edited.lines[0].closed?.by).toBe('나');
  expect(await code('DELETE', `${past.id}?version=3`)).toBe('403 FORBIDDEN');

  const removed = await call('DELETE', `${mine.id}?version=2`);
  expect(removed.status).toBe(204);
  expect(mock.refOf(NORMAL_THREAD_ID, 'a1')).toBeNull();
  expect((await json<Meeting>('POST', '', { answerId: 'a1' })).id).not.toBe(
    mine.id,
  );
});

it('방마다 실패한 초안과 빈 목록을 볼 수 있다', async () => {
  const failing = client(ERROR_MID_THREAD_ID);
  const failed = await failing.drafted('a1');
  expect(failed.status).toBe('FAILED');
  await failing.call('POST', `${failed.id}/draft`);
  await failing.call('GET', failed.id);
  expect((await failing.json<Meeting>('GET', failed.id)).status).toBe(
    'DRAFTED',
  );
  const empty = client(ERROR_BEFORE_THREAD_ID);
  expect(await empty.json('GET')).toEqual({ meetings: [] });
});
