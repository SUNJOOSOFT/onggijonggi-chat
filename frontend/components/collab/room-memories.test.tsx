// @vitest-environment jsdom

/********************************************************
 파일명 : room-memories.test.tsx (components/collab)
 설 명 : 방 기억 목록(이슈 #542) — 열 때만 읽는 것, 내 요청과 이의 요청의 결과, 서버가 정한 대로 바로 바꾸거나 이의 요청을 남기는 것,
 거절된 뒤 다시 읽는 것, 응답을 못 받은 요청의 재전송을 본다.
 *********************************************************/

import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';

import type { RoomMemories, RoomMemory } from '@/lib/api/thread-memories';
import { RoomMemoriesButton } from './room-memories';

const api = vi.hoisted(() => ({
  fetchRoomMemories: vi.fn(),
  fetchMemorySource: vi.fn(),
  changeThreadMemoryAgents: vi.fn(),
  correctThreadMemory: vi.fn(),
  objectToThreadMemory: vi.fn(),
}));
vi.mock('@/lib/api/thread-memories', () => api);

const memory = (change: Partial<RoomMemory> = {}): RoomMemory => ({
  id: 'mem-1',
  nodeId: 'fin-node',
  agents: ['fin'],
  nodeName: '재무팀',
  fact: '품의 기준은 300만 원이다',
  savedOn: '2026-12-01',
  startsOn: null,
  endsOn: null,
  status: 'CONFIRMED',
  action: 'OBJECT',
  revives: null,
  objected: false,
  ...change,
});
const has = (change: Partial<RoomMemories>) =>
  api.fetchRoomMemories.mockResolvedValue({
    savable: true,
    memories: [],
    requests: [],
    objections: [],
    ...change,
  });
const button = (name: string | RegExp) =>
  screen.getByRole<HTMLButtonElement>('button', { name });
const type = (name: string, value: string) =>
  fireEvent.change(screen.getByLabelText(name), { target: { value } });
const texts = (name: string) =>
  within(screen.getByRole('list', { name }))
    .getAllByRole('listitem')
    .map((item) => item.textContent);

async function open() {
  render(<RoomMemoriesButton threadId="room-1" />);
  expect(api.fetchRoomMemories).not.toHaveBeenCalled();
  fireEvent.click(button('이 방에서 쓰이는 기억'));
  await waitFor(() => expect(screen.queryByText('불러오는 중…')).toBeNull());
}
async function openWrong() {
  await open();
  fireEvent.click(button(/^이 기억이 틀렸어요/));
}

beforeEach(() => {
  vi.resetAllMocks();
  has({ memories: [memory()] });
});
afterEach(cleanup);

it('기억의 범위와 적용 기간을 보이고, 바꿀 수 없거나 이미 알린 것에는 버튼이 없다', async () => {
  has({
    memories: [
      memory({
        agents: ['fin', 'law'],
        startsOn: '2027-01-01',
        objected: true,
      }),
      memory({
        id: 'mem-2',
        agents: ['common'],
        fact: '옛 기준',
        endsOn: '2027-01-01',
        action: null,
      }),
    ],
  });
  await open();
  const [first, second] = texts('쓰이는 기억');
  expect(first).toContain(
    'FIN · LAW · 재무팀 · 저장일 2026-12-01 · 2027-01-01부터 적용',
  );
  expect(first).toContain('처리를 기다리고 있어요');
  expect(second).toContain('공통 · 재무팀');
  expect(second).toContain('2027-01-01부터 쓰지 않음');
  expect(screen.queryByRole('button', { name: /^이 기억이 틀/ })).toBeNull();
});

it('바로 고칠 수 있으면 내 이의 요청이 열려 있어도 버튼을 보인다', async () => {
  has({ memories: [memory({ action: 'DIRECT', objected: true })] });
  await openWrong();
  expect(button('쓰지 않기').disabled).toBe(false);
  screen.getByText('이의 요청이 처리를 기다리고 있어요');
});

it('기밀로 다루는 기억은 바로 거두되, 고칠 때는 이유를 적어 이의 요청을 남긴다(이슈 #545)', async () => {
  has({ memories: [memory({ action: 'WITHDRAW' })] });
  await openWrong();
  expect(button('쓰지 않기').disabled).toBe(false);
  fireEvent.click(screen.getByLabelText('맞는 문장으로 바꾸기'));
  screen.getByText(/기밀이거나 정해지지 않은 기억이에요/);
  expect(screen.queryByText(/바로 적용됩니다/)).toBeNull();
  type('틀린 이유', '올랐습니다');
  expect(button('보내기').disabled).toBe(true);
  type('맞는 문장', '품의 기준은 500만 원이다');
  fireEvent.click(button('보내기'));
  await screen.findByText(/이의 요청을 남겼어요/);
  expect(api.objectToThreadMemory).toHaveBeenCalledWith(
    'room-1',
    'mem-1',
    expect.any(String),
    '올랐습니다',
    '품의 기준은 500만 원이다',
  );
  expect(api.correctThreadMemory).not.toHaveBeenCalled();
});

it('기밀로 다루는 기억에 내 이의 요청이 열려 있어도 거둘 수 있다', async () => {
  has({ memories: [memory({ action: 'WITHDRAW', objected: true })] });
  await openWrong();
  expect(
    screen.getByLabelText<HTMLInputElement>('맞는 문장으로 바꾸기').disabled,
  ).toBe(true);
  fireEvent.click(button('쓰지 않기'));
  await screen.findByText('이 기억을 더 쓰지 않아요.');
  expect(api.correctThreadMemory).toHaveBeenCalledWith(
    'room-1',
    expect.objectContaining({
      id: 'mem-1',
      nodeId: 'fin-node',
      status: 'CONFIRMED',
    }),
    expect.any(String),
    null,
  );
  expect(api.objectToThreadMemory).not.toHaveBeenCalled();
});

it('더 쓰지 않으면 되살아날 이전 기억을 알린다', async () => {
  has({ memories: [memory({ action: 'DIRECT', revives: '옛 기준' })] });
  await openWrong();
  screen.getByText(/"옛 기준"이\(가\) 다시 쓰입니다/);
  fireEvent.click(screen.getByLabelText('맞는 문장으로 바꾸기'));
  expect(screen.queryByText(/옛 기준/)).toBeNull();
});

it('기억을 남길 수 없는 방에서는 저장된다고 하지 않는다', async () => {
  has({});
  await open();
  screen.getByText(/기억해 달라고 하면 저장됩니다/);
  cleanup();
  api.fetchRoomMemories.mockClear();
  has({ savable: false });
  await open();
  screen.getByText(/이 방에서는 기억을 남길 수 없습니다/);
  expect(screen.queryByText(/저장됩니다/)).toBeNull();
});

it('내가 남긴 요청과 이의 요청의 결과와 관리자의 답을 보인다', async () => {
  const request = {
    agents: memory().agents,
    nodeName: '재무팀',
    reason: null,
    savedOn: '2026-12-01',
    expiresOn: null,
    replaces: false,
    share: false,
  };
  const objection = { proposed: null, savedOn: '2026-12-02', answer: null };
  has({
    requests: [
      {
        ...request,
        id: 'r1',
        fact: '하나',
        status: 'CANDIDATE',
        expiresOn: '2026-12-31',
      },
      {
        ...request,
        id: 'r2',
        fact: '둘',
        status: 'REJECTED',
        reason: '근거가 없습니다',
      },
      { ...request, id: 'r3', fact: null, status: 'CANCELLED' },
    ],
    objections: [
      { ...objection, id: 'o1', fact: '셋', reason: '틀림', status: 'OPEN' },
      {
        ...objection,
        id: 'o2',
        fact: '넷',
        reason: '틀림',
        proposed: '다섯',
        status: 'REJECTED',
        answer: '아직 맞습니다',
      },
      {
        ...objection,
        id: 'o3',
        fact: '여섯',
        reason: null,
        status: 'ACCEPTED',
      },
    ],
  });
  await open();
  const requests = texts('내가 저장을 요청한 기억');
  expect(requests[0]).toContain('관리자 승인을 기다려요 · 2026-12-31까지');
  expect(requests[1]).toContain('관리자의 답: 근거가 없습니다');
  expect(requests[2]).toContain('완전히 삭제된 기억이에요');
  const objections = texts('내가 남긴 이의 요청');
  expect(objections[0]).toContain('관리자가 확인하고 있어요');
  expect(objections[1]).toContain('제안한 문장: 다섯');
  expect(objections[1]).toContain('관리자의 답: 아직 맞습니다');
  expect(objections[1]).toContain('받아들여지지 않았어요 ·');
  expect(objections[2]).toContain('받아들여졌어요 ·');
  expect(objections[2]).toContain('내가 적은 글은 완전히 삭제됐어요');
});

it('함께 쓰기를 요청한 것은 함께 쓰는지로 보인다(이슈 #617)', async () => {
  const request = {
    agents: ['law'] as RoomMemory['agents'],
    nodeName: '재무팀',
    fact: '품의 기준은 300만 원이다',
    reason: null,
    savedOn: '2026-12-01',
    expiresOn: null,
    replaces: false,
    share: true,
  };
  has({
    requests: [
      {
        ...request,
        id: 'r1',
        status: 'CANDIDATE',
        expiresOn: '2026-12-31',
      },
      { ...request, id: 'r2', status: 'CONFIRMED' },
      { ...request, id: 'r3', status: 'REJECTED', reason: '맞지 않습니다' },
      { ...request, id: 'r4', status: 'EXPIRED', agents: ['common'] },
    ],
  });
  await open();
  const requests = texts('내가 저장을 요청한 기억');
  expect(requests[0]).toContain(
    'LAW도 함께 쓰게 해 달라고 요청했어요. 관리자 확인이 필요해요 · 2026-12-31까지',
  );
  expect(requests[1]).toContain('LAW도 함께 쓰기로 했어요');
  expect(requests[2]).toContain('함께 쓰기가 승인되지 않았어요');
  expect(requests[2]).toContain('관리자의 답: 맞지 않습니다');
  expect(requests[3]).toContain('함께 쓰기 승인 기간이 지났어요');
});

it('권한이 없으면 이유를 적어 이의 요청을 남기고 목록을 다시 읽는다', async () => {
  await openWrong();
  expect(button('보내기').disabled).toBe(true);
  type('틀린 이유', '가'.repeat(301));
  expect(button('보내기').disabled).toBe(true);
  type('틀린 이유', '-');
  expect(button('보내기').disabled).toBe(true);
  type('틀린 이유', ' 올랐습니다 ');
  type('맞는 문장(선택)', '품의 기준은 500만 원이다');
  has({ memories: [memory({ objected: true })] });
  fireEvent.click(button('보내기'));

  await screen.findByText(/이의 요청을 남겼어요/);
  await screen.findByText('이의 요청이 처리를 기다리고 있어요');
  expect(api.objectToThreadMemory).toHaveBeenCalledWith(
    'room-1',
    'mem-1',
    expect.any(String),
    '올랐습니다',
    '품의 기준은 500만 원이다',
  );
  expect(api.correctThreadMemory).not.toHaveBeenCalled();
});

it('노드 관리자는 바로 거두거나 맞는 문장으로 바꾼다', async () => {
  has({ memories: [memory({ action: 'DIRECT' })] });
  await openWrong();
  fireEvent.click(button('쓰지 않기'));
  await screen.findByText('이 기억을 더 쓰지 않아요.');
  const seen = expect.objectContaining({
    id: 'mem-1',
    nodeId: 'fin-node',
    status: 'CONFIRMED',
  });
  expect(api.correctThreadMemory).toHaveBeenLastCalledWith(
    'room-1',
    seen,
    expect.any(String),
    null,
  );

  fireEvent.click(button(/^이 기억이 틀렸어요/));
  fireEvent.click(screen.getByLabelText('맞는 문장으로 바꾸기'));
  expect(button('바꾸기').disabled).toBe(true);
  type('맞는 문장', '품의  기준은\n300만 원이다 ');
  expect(button('바꾸기').disabled).toBe(true);
  type('맞는 문장', '품의 기준은 500만  원이다');
  fireEvent.click(button('바꾸기'));
  await screen.findByText(/새 문장으로 바꿨어요/);
  expect(api.correctThreadMemory).toHaveBeenLastCalledWith(
    'room-1',
    seen,
    expect.any(String),
    '품의 기준은 500만 원이다',
  );
});

it('창을 연 사이 옮겨졌으면 지금 조직을 보이고, 다시 누르면 그 조직으로 새로 보낸다', async () => {
  has({ memories: [memory({ action: 'DIRECT' })] });
  api.correctThreadMemory.mockRejectedValueOnce(new Error('이미 바뀌었어요'));
  await openWrong();
  has({
    memories: [
      memory({ action: 'DIRECT', nodeId: 'top', nodeName: '경영본부' }),
    ],
  });
  fireEvent.click(button('쓰지 않기'));
  const dialog = within(await screen.findByRole('alertdialog'));
  await dialog.findByText('경영본부');
  fireEvent.click(button('쓰지 않기'));
  await screen.findByText('이 기억을 더 쓰지 않아요.');
  const [first, second] = api.correctThreadMemory.mock.calls;
  expect([first[1].nodeId, second[1].nodeId]).toEqual(['fin-node', 'top']);
  expect(second[2]).not.toBe(first[2]);
});

it('실패하면 창과 이유를 두고 목록을 다시 읽으며, 같은 내용은 같은 요청으로 다시 보낸다', async () => {
  has({ memories: [memory({ action: 'DIRECT' })] });
  api.correctThreadMemory.mockRejectedValueOnce(new Error('권한이 바뀌었어요'));
  await openWrong();
  fireEvent.click(button('쓰지 않기'));
  expect((await screen.findByRole('alert')).textContent).toBe(
    '권한이 바뀌었어요',
  );
  await waitFor(() => expect(api.fetchRoomMemories).toHaveBeenCalledTimes(2));
  fireEvent.click(button('쓰지 않기'));
  await screen.findByText('이 기억을 더 쓰지 않아요.');
  const [first, second] = api.correctThreadMemory.mock.calls;
  expect(second[2]).toBe(first[2]);
});

it('조직의 관리자는 쓰이는 기억의 전문가를 바꾼다', async () => {
  has({
    memories: [
      memory({ action: 'WITHDRAW' }),
      memory({ id: 'mem-2', fact: '남의 조직 기억' }),
    ],
  });
  await open();
  fireEvent.click(button(/^전문가 바꾸기/));
  expect(button('바꾸기').disabled).toBe(true);
  fireEvent.click(screen.getByLabelText('LAW'));
  fireEvent.click(button('바꾸기'));
  await screen.findByText('전문가를 바꿨어요. 다음 답변부터 쓰입니다.');
  expect(api.changeThreadMemoryAgents).toHaveBeenCalledWith(
    'room-1',
    'mem-1',
    expect.any(String),
    ['fin'],
    ['fin', 'law'],
  );
  expect(api.fetchRoomMemories).toHaveBeenCalledTimes(2);
});

it('승인을 기다리는 내 요청의 전문가를 바꾸고, 거절되면 지금 전문가를 보이고 새로 보낸다', async () => {
  const request = {
    id: 'r1',
    agents: ['fin' as const],
    nodeName: '재무팀',
    fact: '하나',
    status: 'CANDIDATE',
    reason: null,
    savedOn: '2026-12-01',
    expiresOn: '2026-12-31',
    replaces: true,
    share: false,
  };
  has({
    requests: [
      request,
      { ...request, id: 'r2', fact: '둘', status: 'CONFIRMED' },
    ],
  });
  api.changeThreadMemoryAgents.mockRejectedValueOnce(new Error('이미 바뀜'));
  await open();
  fireEvent.click(button(/^전문가 바꾸기/));
  screen.getByText('지금 전문가');
  screen.getByText(/이전 기억을 쓰던 전문가는 그대로 함께/);
  fireEvent.click(screen.getByLabelText('공통'));
  screen.getByText(/공통으로 하면 모든 전문가가/);
  has({ requests: [{ ...request, agents: ['sol'] }] });
  fireEvent.click(button('바꾸기'));
  await screen.findByText('이미 바뀜');
  await waitFor(() =>
    expect(screen.getAllByText('SOL').length).toBeGreaterThan(1),
  );
  fireEvent.click(button('바꾸기'));
  await screen.findByText('전문가를 바꿨어요. 관리자가 승인하면 쓰입니다.');
  const [first, second] = api.changeThreadMemoryAgents.mock.calls;
  expect(first.slice(3)).toEqual([['fin'], ['common']]);
  expect(second.slice(3)).toEqual([['sol'], ['common']]);
  expect(second[2]).not.toBe(first[2]);
});

it('함께 쓰기 요청의 전문가는 지금 전문가가 아니라 더할 전문가로 보인다', async () => {
  has({
    requests: [
      {
        id: 'r1',
        agents: ['law'],
        nodeName: '재무팀',
        fact: '하나',
        status: 'CANDIDATE',
        reason: null,
        savedOn: '2026-12-01',
        expiresOn: '2026-12-31',
        replaces: false,
        share: true,
      },
    ],
  });
  await open();
  fireEvent.click(button(/^전문가 바꾸기/));
  screen.getByText('더할 전문가');
  expect(screen.queryByText('지금 전문가')).toBeNull();
  screen.getByText('지금 이 기억을 쓰는 전문가는 그대로 함께 씁니다.');
});

it('누가 남겼는지는 누를 때 묻고, 목록을 못 읽으면 다시 조회할 수 있다', async () => {
  api.fetchMemorySource.mockResolvedValue({
    requester: '황정민 대리',
    roomState: 'HIDDEN',
    threadId: null,
    title: null,
  });
  api.fetchRoomMemories.mockRejectedValueOnce(new Error('연결 실패'));
  await open();
  expect(screen.getByRole('alert').textContent).toContain('연결 실패');
  fireEvent.click(button('다시 조회'));
  fireEvent.click(await screen.findByRole('button', { name: /^누가 남겼/ }));
  await screen.findByText('요청자 황정민 대리');
  screen.getByText('나온 방 볼 수 없는 방');
  expect(api.fetchMemorySource).toHaveBeenCalledWith('room-1', 'mem-1');
});
