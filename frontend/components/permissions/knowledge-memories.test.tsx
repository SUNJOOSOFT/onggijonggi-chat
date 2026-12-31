// @vitest-environment jsdom
/********************************************************
 파일명 : knowledge-memories.test.tsx (components/permissions)
 설 명 : [기억] 탭(이슈 #542) — 승인 대기와 이의 요청의 처리, 고치거나 옮겨 승인, 대체할 것이 끝난 후보, 견줄 것 하나를 못 읽어도 처리할
 수 있는 것, 확정·정리 후보·끝난 기억, 완전 삭제의 경고, 응답을 못 받은 요청의 재전송을 본다.
 *********************************************************/

import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import type {
  KnowledgeMemory,
  KnowledgeObjection,
} from '@/lib/api/knowledge-memories';
import { RbacApiError } from '@/lib/api/rbac-management';
import { KnowledgeMemories, useMemoryCounts } from './knowledge-memories';

const tree = vi.hoisted(() => ({ fetchKnowledgeNodes: vi.fn() }));
const api = vi.hoisted(() => ({
  listConfirmedMemories: vi.fn(),
  countMemories: vi.fn(),
  listWaitingMemories: vi.fn(),
  listStaleMemories: vi.fn(),
  listEndedMemories: vi.fn(),
  readMemorySource: vi.fn(),
  listSimilarMemories: vi.fn(),
  listRelatedDocuments: vi.fn(),
  listMemoryGrounds: vi.fn(),
  listMemoryUses: vi.fn(),
  listMemoryHistory: vi.fn(),
  approveMemory: vi.fn(),
  rejectMemory: vi.fn(),
  replaceMemory: vi.fn(),
  cancelMemory: vi.fn(),
  changeMemoryAgents: vi.fn(),
  moveMemory: vi.fn(),
  purgeMemory: vi.fn(),
  rejectObjection: vi.fn(),
}));
vi.mock('@/lib/api/knowledge', () => tree);
vi.mock('@/lib/api/knowledge-memories', () => api);
vi.mock('sonner', () => ({ toast: { error: vi.fn() } }));

const gradeNames = { NORMAL: '공개', INTERNAL: '사내용', SECRET: '극비' };
const node = (id: string, name: string) => ({
  id,
  name,
  parentId: null,
  common: id === 'common',
  documentCount: 7,
  skillCount: 8,
});
const memory = (change: Partial<KnowledgeMemory> = {}): KnowledgeMemory => ({
  id: 'm1',
  nodeId: 'fin',
  nodeName: '재무팀',
  nodeActive: true,
  agents: ['fin'],
  fact: '품의 기준은 500만 원이다',
  status: 'CONFIRMED',
  usable: true,
  reason: null,
  userName: '황정민 대리',
  createdAt: '2026-12-01T00:00:00Z',
  approvedAt: '2026-12-01T00:00:00Z',
  startsAt: '2026-12-01T00:00:00Z',
  endsAt: null,
  expiresAt: null,
  expiring: false,
  replaces: false,
  previousFact: null,
  previousNodeId: null,
  together: null,
  share: false,
  revives: false,
  uses: 0,
  lastUsedAt: null,
  grade: 'NORMAL',
  ...change,
});
const candidate = (change: Partial<KnowledgeMemory> = {}) =>
  memory({
    status: 'CANDIDATE',
    usable: false,
    approvedAt: null,
    expiresAt: '2026-12-31T00:00:00Z',
    ...change,
  });
const objection = (
  change: Partial<KnowledgeObjection> = {},
): KnowledgeObjection => ({
  id: 'o1',
  memory: memory(),
  reason: '올랐습니다',
  proposed: '품의 기준은 700만 원이다',
  userName: '이정재 과장',
  createdAt: '2026-12-02T00:00:00Z',
  ...change,
});
const waits = (
  candidates: KnowledgeMemory[],
  objections: KnowledgeObjection[] = [],
) => api.listWaitingMemories.mockResolvedValue({ candidates, objections });

const button = (name: string | RegExp) =>
  screen.getByRole<HTMLButtonElement>('button', { name });
const click = (name: string | RegExp) => fireEvent.click(button(name));
const dialog = () => within(screen.getByRole('alertdialog'));
const submitButton = (name: string) =>
  dialog().getByRole<HTMLButtonElement>('button', { name });
const submit = (name: string) => fireEvent.click(submitButton(name));
const type = (name: string, value: string) =>
  fireEvent.change(dialog().getByLabelText(name), { target: { value } });
const id = expect.any(String);

/** 화면 틀(knowledge-admin.tsx)이 하는 만큼만 한다. */
function Screen({ view }: { view?: string }) {
  const [counts, reloadCounts] = useMemoryCounts('acme');
  return (
    <KnowledgeMemories
      tenant={{ key: 'acme', name: '에이스' }}
      counts={counts}
      initialView={view}
      reloadCounts={reloadCounts}
    />
  );
}
async function open(view = '승인 대기') {
  render(<Screen />);
  if (view !== '승인 대기') click(view);
  await waitFor(() =>
    expect(screen.queryByText('기억을 불러오는 중…')).toBeNull(),
  );
}

beforeEach(() => {
  vi.resetAllMocks();
  tree.fetchKnowledgeNodes.mockResolvedValue({
    maxFileBytes: 1,
    nodes: [
      node('common', '공통 조직'),
      node('fin', '재무팀'),
      node('sales', '영업팀'),
    ],
    gradeNames,
  });
  api.listMemoryGrounds.mockResolvedValue({
    documents: [],
    others: [],
    raised: false,
  });
  api.countMemories.mockResolvedValue({ waiting: 2, nodes: { fin: 3 } });
  api.readMemorySource.mockResolvedValue({ deleted: false, messages: [] });
  api.listSimilarMemories.mockResolvedValue({ checked: true, memories: [] });
  api.listRelatedDocuments.mockResolvedValue({ checked: true, documents: [] });
  api.listMemoryUses.mockResolvedValue({ total: 0, answers: [] });
  api.listMemoryHistory.mockResolvedValue({ lineage: [], events: [] });
  waits([candidate()]);
});
afterEach(cleanup);

it('링크가 고른 보기로 열고, 모르는 보기면 승인 대기를 연다', () => {
  const chosen = () =>
    screen
      .getAllByRole('button', { pressed: true })
      .map((each) => each.textContent);
  render(<Screen view="ended" />);
  expect(chosen()).toEqual(['끝난 기억']);
  cleanup();
  render(<Screen view="unknown" />);
  expect(chosen()).toEqual(['승인 대기']);
});

describe('승인 대기', () => {
  it('건수와 만료 임박을 보이고, 그대로 승인하면 목록과 건수를 다시 읽는다', async () => {
    waits([candidate({ expiring: true })]);
    await open();
    await screen.findByRole('button', { name: '승인 대기 2' });
    screen.getByText(/만료 임박/);

    const before = api.countMemories.mock.calls.length;
    click(/^승인: /);
    waits([]);
    submit('승인');
    await screen.findByText('승인했어요. 30초쯤 뒤부터 답변에 쓰입니다.');
    await screen.findByText('처리할 것이 없습니다.');
    expect(api.approveMemory).toHaveBeenCalledWith('acme', 'm1', id, {
      fact: null,
      nodeId: null,
      withoutReplacing: false,
      expectedAgents: ['fin'],
    });
    expect(api.countMemories).toHaveBeenCalledTimes(before + 1);
  });

  it('등급을 배포가 정한 이름으로 보이고, 등급이 생기기 전의 기억은 등급 없음으로 보인다(이슈 #545)', async () => {
    waits(
      [candidate({ grade: 'SECRET' }), candidate({ id: 'm2', grade: null })],
      [objection()],
    );
    await open();
    await screen.findByText('극비');
    const rows = (name: string) =>
      within(screen.getByRole('list', { name })).getAllByRole('listitem');
    expect(rows('저장 요청')[0].textContent).toContain('극비');
    expect(rows('저장 요청')[1].textContent).toContain('등급 없음');
    expect(rows('이의 요청')[0].textContent).toContain('공개');
  });

  it('등급의 근거를 저장할 때와 지금의 등급으로 보이고, 볼 수 없는 것은 건수만 보인다', async () => {
    waits([candidate({ grade: 'SECRET' })]);
    api.listMemoryGrounds.mockResolvedValue({
      documents: [
        {
          kind: 'KNOWLEDGE_DOCUMENT',
          title: '취업규칙',
          saved: 'PENDING',
          now: 'NORMAL',
        },
        { kind: 'THREAD_DOCUMENT', title: null, saved: 'INTERNAL', now: null },
      ],
      others: [
        { kind: 'HIDDEN_DOCUMENT', count: 2, grade: 'SECRET', now: 'NORMAL' },
        { kind: 'MEMORY', count: 1, grade: 'INTERNAL', now: null },
      ],
      raised: false,
    });
    api.listMemoryHistory.mockResolvedValue({
      lineage: [],
      events: [
        {
          seq: 1,
          action: 'CREATED',
          actorName: '황정민 대리',
          source: null,
          before: null,
          after: { status: 'CANDIDATE', grade: 'SECRET' },
          createdAt: '2026-12-01T00:00:00Z',
        },
      ],
    });
    await open();
    click(/^원문과 비교: /);
    const part = await screen.findByRole('region', {
      name: '보안 등급의 근거',
    });
    await within(part).findByText('취업규칙');
    expect(
      within(part)
        .getAllByRole('listitem')
        .map((each) => each.textContent),
    ).toEqual([
      '취업규칙서류철 · 저장할 때 등급 판정 전 · 지금 공개',
      '삭제된 문서방 문서 · 저장할 때 사내용',
      '볼 수 없는 방 문서 2건가장 높은 등급 저장할 때 극비 · 지금 공개',
      '저장된 기억 1건가장 높은 등급 사내용',
    ]);
    expect(part.textContent).not.toContain('저장할 때는');
    expect(api.listMemoryGrounds).toHaveBeenCalledWith('acme', 'm1');
    await screen.findByText(/저장을 요청함 · 등급 극비/);
  });

  it('적힌 근거보다 기억의 등급이 높으면 그 사실을 알린다', async () => {
    const LINE =
      '저장할 때는 사내용(으)로 본 내용이 있었어요. 그 뒤 판정이 바뀌어도 기억의 등급은 그대로예요.';
    waits([candidate({ grade: 'INTERNAL' })]);
    api.listMemoryGrounds.mockResolvedValue({
      documents: [],
      others: [{ kind: 'SKILL', count: 1, grade: 'NORMAL', now: null }],
      raised: true,
    });
    await open();
    click(/^원문과 비교: /);
    await screen.findByText(LINE);
    await screen.findByText(/스킬 1건/);
    cleanup();
    api.listMemoryGrounds.mockResolvedValue({
      documents: [],
      others: [],
      raised: true,
    });
    await open();
    click(/^원문과 비교: /);
    await screen.findByText(LINE);
    expect(screen.queryByText(/저장하기 전에 본/)).toBeNull();
  });

  it('근거가 없는 것과 등급이 생기기 전이라 모르는 것을 가른다', async () => {
    await open();
    click(/^원문과 비교: /);
    await screen.findByText('저장하기 전에 본 문서나 기억이 없습니다.');
    cleanup();
    waits([candidate({ grade: null })]);
    await open();
    click(/^원문과 비교: /);
    await screen.findByText(/등급이 생기기 전에 저장해 근거를 알 수 없습니다/);
  });

  it('보기를 열 때마다 건수를 다시 읽는다', async () => {
    await open();
    api.countMemories.mockResolvedValue({ waiting: 5, nodes: {} });
    click('정리 후보');
    await screen.findByRole('button', { name: '승인 대기 5' });
  });

  it('새로고침하면 펼친 상세와 조직 목록도 다시 읽는다', async () => {
    await open();
    click(/^(원문과 비교|쓰인 답변과 이력): /);
    await screen.findByText(/비슷한 기억이 없습니다/);
    api.listSimilarMemories.mockResolvedValue({
      checked: true,
      memories: [memory({ id: 'm9', fact: '방금 승인한 기억' })],
    });
    tree.fetchKnowledgeNodes.mockResolvedValue({
      maxFileBytes: 1,
      nodes: [node('fin', '재무팀'), node('new', '새 조직')],
      gradeNames,
    });
    click('새로고침');
    await screen.findByText('방금 승인한 기억');
    click(/^승인: /);
    await dialog().findByRole('button', { name: '새 조직' });
    expect(dialog().queryByRole('button', { name: '영업팀' })).toBeNull();
  });

  it('앞날부터 적용되는 사실이면 승인하기 전에 알린다', async () => {
    waits([
      candidate({
        startsAt: '2999-01-01T00:00:00Z',
        replaces: true,
        previousFact: '옛 기준',
        previousNodeId: 'fin',
      }),
    ]);
    await open();
    screen.getByText(/^2999.*부터 적용됩니다/);
    click(/^승인: /);
    dialog().getByText(/^2999.*부터 적용되는 사실입니다.*이전 기억도 함께/);
  });

  it('비활성 조직의 후보는 다른 조직으로 옮겨야 승인되고, 모든 협업방 조직은 고를 수 없다', async () => {
    waits([candidate({ nodeActive: false })]);
    await open();
    screen.getByText(/재무팀\(비활성 조직\)/);
    click(/^승인: /);
    expect(submitButton('승인').disabled).toBe(true);
    expect(dialog().queryByRole('button', { name: /공통 조직/ })).toBeNull();
    fireEvent.click(await dialog().findByRole('button', { name: '영업팀' }));
    type('문장', ' 품의 기준은 600만 원이다 ');
    submit('승인');
    await screen.findByText(/승인했어요/);
    expect(api.approveMemory).toHaveBeenCalledWith('acme', 'm1', id, {
      fact: '품의 기준은 600만 원이다',
      nodeId: 'sales',
      withoutReplacing: false,
      expectedAgents: ['fin'],
    });
  });

  it('대체할 기억이 있으면 알리고, 끝났거나 다른 조직으로 옮기면 그냥 확정할지 고르게 한다', async () => {
    waits([
      candidate({
        replaces: true,
        agents: ['law'],
        previousFact: '옛 기준',
        previousNodeId: 'fin',
        together: ['fin', 'law'],
      }),
    ]);
    await open();
    click(/^승인: /);
    dialog().getByText(
      /이전 기억 "옛 기준"을\(를\) 대체합니다. FIN · LAW가 함께 씁니다/,
    );
    expect(submitButton('승인').disabled).toBe(false);
    fireEvent.click(await dialog().findByRole('button', { name: '영업팀' }));
    expect(submitButton('승인').disabled).toBe(true);
    dialog().getByText(/부탁한 대로 LAW만 씁니다/);
    fireEvent.click(dialog().getByRole('checkbox'));
    submit('승인');
    await screen.findByText(/승인했어요/);
    expect(api.approveMemory).toHaveBeenCalledWith('acme', 'm1', id, {
      fact: null,
      nodeId: 'sales',
      withoutReplacing: true,
      expectedAgents: ['law'],
    });
  });

  it('함께 쓰기 요청은 대체한다고 하지 않고, 문장을 고치면 대체한다고 알린다', async () => {
    waits([
      candidate({
        agents: ['law'],
        replaces: true,
        share: true,
        previousFact: '품의 기준은 500만 원이다',
        previousNodeId: 'fin',
        together: ['fin', 'law'],
        startsAt: '2999-01-01T00:00:00Z',
      }),
    ]);
    await open();
    screen.getByText(/^함께 쓰려는 기억: /);
    click(/^승인: /);
    dialog().getByText(
      '승인하면 이 기억을 FIN · LAW가 함께 씁니다. 글과 쓰인 기록은 그대로입니다.',
    );
    expect(dialog().queryByText(/대체합니다|이전 기억도/)).toBeNull();
    type('문장', '품의 기준은 700만 원이다');
    dialog().getByText(/대체합니다. FIN · LAW가 함께 씁니다/);
    expect(dialog().queryByText(/그대로입니다/)).toBeNull();
    fireEvent.click(await dialog().findByRole('button', { name: '영업팀' }));
    dialog().getByText(
      /함께 쓰려던 기억이 이미 끝났거나.*틀려서 끝났을 수 있으니 확인해 주세요.*부탁한 대로 LAW만 씁니다/,
    );
    expect(submitButton('승인').disabled).toBe(true);
  });

  it('함께 쓰기를 그대로 승인하면 다음 답변부터, 문장을 고치면 30초쯤 뒤부터라고 알린다', async () => {
    waits([
      candidate({
        agents: ['law'],
        replaces: true,
        share: true,
        previousFact: '품의 기준은 500만 원이다',
        previousNodeId: 'fin',
        together: ['fin', 'law'],
      }),
    ]);
    await open();
    click(/^승인: /);
    submit('승인');
    await screen.findByText('승인했어요. 다음 답변부터 함께 씁니다.');
    click(/^승인: /);
    type('문장', '품의 기준은 700만 원이다');
    submit('승인');
    await screen.findByText('승인했어요. 30초쯤 뒤부터 답변에 쓰입니다.');
  });

  it('함께 쓰기 요청의 전문가는 더할 전문가로 보인다', async () => {
    waits([candidate({ agents: ['law'], replaces: true, share: true })]);
    await open();
    click(/^전문가 바꾸기: /);
    dialog().getByText('더할 전문가');
    dialog().getByText('지금 이 기억을 쓰는 전문가는 그대로 함께 씁니다.');
  });

  it('전문가 바꾸기가 거절되면 그사이 바뀐 전문가를 창에 보이고, 끝나면 연 단추로 돌아간다', async () => {
    waits([candidate()]);
    api.changeMemoryAgents.mockRejectedValueOnce(
      new RbacApiError(409, '이미 바뀌었어요', 'MEMORY_STATE_CONFLICT'),
    );
    await open();
    const opener = button(/^전문가 바꾸기: /);
    opener.focus();
    fireEvent.click(opener);
    dialog().getByText('지금 전문가');
    fireEvent.click(dialog().getByLabelText('LAW'));
    waits([candidate({ agents: ['sol', 'fin'] })]);
    submit('바꾸기');
    await dialog().findByText('SOL · FIN');
    submit('바꾸기');
    await screen.findByText('전문가를 바꿨어요. 승인하면 쓰입니다.');
    await waitFor(() =>
      expect(document.activeElement).toBe(button(/^전문가 바꾸기: /)),
    );
  });

  it('승인 요청에 보고 있던 전문가를 함께 보낸다', async () => {
    waits([candidate()]);
    api.approveMemory.mockRejectedValueOnce(
      new RbacApiError(409, '이미 바뀌었어요', 'MEMORY_STATE_CONFLICT'),
    );
    await open();
    click(/^승인: /);
    dialog().getByText('FIN');
    waits([candidate({ agents: ['fin', 'law'] })]);
    submit('승인');
    await dialog().findByText('FIN · LAW');
    submit('승인');
    await screen.findByText(/승인했어요/);
    expect(
      api.approveMemory.mock.calls.map((call) => call[3].expectedAgents),
    ).toEqual([['fin'], ['fin', 'law']]);
  });

  it('기다리는 기억의 전문가를 바꾸고, 공통과 전문가는 함께 고르지 못한다', async () => {
    waits([candidate({ agents: ['common'] })]);
    await open();
    click(/^전문가 바꾸기: /);
    const box = (name: string) =>
      dialog().getByLabelText<HTMLInputElement>(name);
    expect(submitButton('바꾸기').disabled).toBe(true);
    fireEvent.click(box('FIN'));
    expect(box('공통').checked).toBe(false);
    fireEvent.click(box('LAW'));
    fireEvent.click(box('공통'));
    expect(box('FIN').checked).toBe(false);
    expect(submitButton('바꾸기').disabled).toBe(true);
    fireEvent.click(box('LAW'));
    fireEvent.click(box('FIN'));
    submit('바꾸기');
    await screen.findByText('전문가를 바꿨어요. 승인하면 쓰입니다.');
    expect(api.changeMemoryAgents).toHaveBeenCalledWith(
      'acme',
      'm1',
      id,
      ['common'],
      ['fin', 'law'],
    );
  });

  it('창을 연 사이 대체할 기억이 끝났으면, 거절된 뒤 열린 창에서 바로 고를 수 있다', async () => {
    const replacing = {
      replaces: true,
      previousFact: '옛 기준',
      previousNodeId: 'fin',
    };
    waits([candidate(replacing)]);
    api.approveMemory.mockRejectedValueOnce(
      new RbacApiError(409, '이미 끝났어요', 'MEMORY_REPLACEMENT_GONE'),
    );
    await open();
    click(/^승인: /);
    waits([candidate({ ...replacing, previousNodeId: null })]);
    submit('승인');
    await dialog().findByText('이미 끝났어요');
    fireEvent.click(await dialog().findByRole('checkbox'));
    submit('승인');
    await screen.findByText(/승인했어요/);
    expect(api.approveMemory.mock.calls[1][3].withoutReplacing).toBe(true);
  });

  it('반려는 이유가 있어야 하고, 응답을 못 받으면 같은 요청으로 다시 보낸다', async () => {
    api.rejectMemory.mockRejectedValueOnce(new TypeError('Failed to fetch'));
    await open();
    click(/^반려: /);
    expect(submitButton('보내기').disabled).toBe(true);
    type('이유', '근거가 없습니다');
    submit('보내기');
    await dialog().findByText(/반영됐는지 확인하지 못했어요/);
    await waitFor(() => expect(submitButton('보내기').disabled).toBe(false));
    submit('보내기');
    await screen.findByText('반려했어요.');
    const [first, second] = api.rejectMemory.mock.calls;
    expect(second).toEqual(first);
    expect(first[3]).toBe('근거가 없습니다');
  });

  it('원문과 견줄 것을 펼칠 때 읽고, 하나를 못 읽어도 나머지를 보고 처리한다', async () => {
    api.readMemorySource.mockResolvedValue({
      deleted: false,
      messages: [
        {
          userName: '황정민 대리',
          agent: null,
          content: '기억해 줘',
          createdAt: '2026-12-01T00:00:00Z',
          origin: true,
        },
        {
          userName: null,
          agent: 'fin',
          content: '기억했습니다',
          createdAt: '2026-12-01T00:00:01Z',
          origin: false,
        },
      ],
    });
    api.listSimilarMemories.mockResolvedValue({ checked: false, memories: [] });
    api.listRelatedDocuments.mockRejectedValueOnce(new TypeError('끊김'));
    await open();
    expect(api.readMemorySource).not.toHaveBeenCalled();
    click(/^(원문과 비교|쓰인 답변과 이력): /);
    await screen.findByText('기억해 줘');
    screen.getByText(/FIN · /, { selector: 'span' });
    screen.getByText(/지금은 끝까지 확인하지 못했어요/);
    expect(screen.queryByText(/비슷한 기억이 없습니다/)).toBeNull();
    expect(button(/^승인: /).disabled).toBe(false);
    click('관련 서류철 다시 읽기');
    await screen.findByText('관련된 서류철이 없습니다.');
  });

  /** 서버 응답(KnowledgeMemoryHttpTest)의 모양이다. */
  const source = (meeting: 'DISCUSSED' | 'WRITTEN' | null) => ({
    deleted: false,
    meeting,
    messages: [
      {
        userId: 'u1',
        userName: '황정민 대리',
        agent: null,
        content: '500만 원부터 품의한다',
        createdAt: '2026-12-01T00:00:00Z',
        origin: true,
      },
      {
        userId: null,
        userName: null,
        agent: 'fin',
        content: '기준을 확인했습니다',
        createdAt: '2026-12-01T00:00:01Z',
        origin: false,
      },
    ],
  });
  const created = (after: object) => ({
    lineage: [],
    events: [
      {
        seq: 1,
        action: 'CREATED',
        actorName: '황정민 대리',
        source: null,
        reason: null,
        before: null,
        after: { status: 'CANDIDATE', ...after },
        createdAt: '2026-12-01T00:00:00Z',
      },
    ],
  });
  const compare = async () => {
    await open();
    click(/^(원문과 비교|쓰인 답변과 이력): /);
    await screen.findByText('500만 원부터 품의한다');
    await screen.findByText(/저장을 요청함/);
  };

  it.each([
    ['DISCUSSED', '회의에서 정한 글'],
    ['WRITTEN', '회의록을 부탁한 글'],
  ] as const)(
    '회의에서 온 기억은 회의에서 정한 글로, 직접 쓴 것은 회의 기록에서 직접 씀으로 보인다: %s',
    async (meeting, said) => {
      api.readMemorySource.mockResolvedValue(source(meeting));
      api.listMemoryHistory.mockResolvedValue(created({ meeting: true }));
      await compare();
      // 기억이 된 글에만 붙는다.
      expect(screen.getAllByText(new RegExp(` · ${said}$`))).toHaveLength(1);
      expect(screen.queryByText(/기억해 달라고 한 글/)).toBeNull();
      // 대화에 없는 글이라, 표시한 메시지를 그 글로 읽지 않게 따로 알린다.
      expect(screen.queryAllByText(/^회의 기록에서 직접 씀/)).toHaveLength(
        meeting === 'WRITTEN' ? 1 : 0,
      );
      screen.getByText(/ · 회의 기록에서 저장을 요청함$/);
    },
  );

  it('회의에서 온 것이 아니면 지금 문구 그대로다', async () => {
    api.readMemorySource.mockResolvedValue(source(null));
    api.listMemoryHistory.mockResolvedValue(created({}));
    await compare();
    expect(screen.getAllByText(/ · 기억해 달라고 한 글$/)).toHaveLength(1);
    screen.getByText(/황정민 대리 · 저장을 요청함$/);
    expect(screen.queryByText(/회의/)).toBeNull();
  });

  it('방이 지워졌으면 원문이 삭제됐다고 보인다', async () => {
    api.readMemorySource.mockResolvedValue({ deleted: true, messages: [] });
    await open();
    click(/^(원문과 비교|쓰인 답변과 이력): /);
    await screen.findByText('원문이 삭제됐습니다.');
  });
});

describe('이의 요청', () => {
  it('제안한 문장으로 고치거나 취소하면 그 요청을 함께 보낸다', async () => {
    waits([], [objection()]);
    await open();
    screen.getByText('이정재 과장: 올랐습니다');
    click(/^고치기: /);
    submit('고치기');
    await screen.findByText(/고쳤어요/);
    expect(api.replaceMemory).toHaveBeenCalledWith(
      'acme',
      'm1',
      id,
      'fin',
      '품의 기준은 700만 원이다',
      'o1',
    );
    click(/^기억 취소: /);
    submit('기억 취소');
    await screen.findByText(/취소했어요/);
    expect(api.cancelMemory).toHaveBeenCalledWith(
      'acme',
      'm1',
      id,
      'fin',
      'o1',
    );
  });

  it('창을 연 사이 옮겨졌으면 지금 조직을 보이고, 다시 누르면 그 조직으로 보낸다', async () => {
    waits([], [objection()]);
    api.cancelMemory.mockRejectedValueOnce(
      new RbacApiError(409, '이미 바뀌었어요', 'MEMORY_STATE_CONFLICT'),
    );
    await open();
    click(/^기억 취소: /);
    dialog().getByText('재무팀');
    waits(
      [],
      [objection({ memory: memory({ nodeId: 'sales', nodeName: '영업팀' }) })],
    );
    submit('기억 취소');
    await dialog().findByText('영업팀');
    dialog().getByText('이미 바뀌었어요');
    submit('기억 취소');
    await screen.findByText(/취소했어요/);
    expect(api.cancelMemory.mock.calls.map((call) => call[3])).toEqual([
      'fin',
      'sales',
    ]);
  });

  it('공백만 다른 문장은 고친 것이 아니고, 글자나 숫자가 없으면 보낼 수 없다', async () => {
    waits([], [objection({ proposed: null })]);
    await open();
    click(/^고치기: /);
    type('고친 문장', ' 품의  기준은\n500만 원이다 ');
    expect(submitButton('고치기').disabled).toBe(true);
    type('고친 문장', '…!');
    expect(submitButton('고치기').disabled).toBe(true);
    dialog().getByText('글자나 숫자가 하나는 있어야 합니다.');
    type('고친 문장', '품의  기준은\n600만 원이다');
    submit('고치기');
    await screen.findByText(/고쳤어요/);
    expect(api.replaceMemory.mock.calls[0][4]).toBe('품의 기준은 600만 원이다');
  });

  it('글이 완전히 삭제된 요청도 처리할 수 있다', async () => {
    waits([], [objection({ reason: null, proposed: null })]);
    await open();
    screen.getByText('이정재 과장: (완전히 삭제된 글)');
    expect(button(/^받아들이지 않기: /).disabled).toBe(false);
  });

  it('받아들이지 않으면 이유와 함께 그 요청만 끝낸다', async () => {
    waits([], [objection()]);
    await open();
    click(/^받아들이지 않기: /);
    type('이유', '아직 맞습니다');
    submit('보내기');
    await screen.findByText(/기억은 그대로 쓰입니다/);
    expect(api.rejectObjection).toHaveBeenCalledWith(
      'acme',
      'o1',
      id,
      '아직 맞습니다',
    );
    expect(api.rejectMemory).not.toHaveBeenCalled();
  });
});

describe('확정', () => {
  async function openNode() {
    await open('확정');
    fireEvent.click(await screen.findByRole('button', { name: /재무팀/ }));
    await screen.findAllByRole('button', {
      name: /^(원문과 비교|쓰인 답변과 이력): /,
    });
  }

  it('트리에 기억 수를 보이고, 조직의 기억을 옮긴다', async () => {
    api.listConfirmedMemories.mockResolvedValue([memory()]);
    await openNode();
    expect(button(/^재무팀/).textContent).toContain('기억 3');
    expect(button(/^영업팀/).textContent).toContain('기억 0');
    click(/^옮기기: /);
    fireEvent.click(dialog().getByRole('button', { name: '영업팀' }));
    submit('옮기기');
    await screen.findByText('영업팀(으)로 옮겼어요.');
    expect(api.moveMemory).toHaveBeenCalledWith(
      'acme',
      'm1',
      id,
      'sales',
      'fin',
    );
  });

  it('확정된 기억을 공통으로 넓히면 누가 쓰게 되는지 알린다', async () => {
    api.listConfirmedMemories.mockResolvedValue([memory()]);
    await openNode();
    click(/^전문가 바꾸기: /);
    expect(dialog().queryByText(/공통으로 하면/)).toBeNull();
    fireEvent.click(dialog().getByLabelText('공통'));
    dialog().getByText(/공통으로 하면 모든 전문가가/);
    submit('바꾸기');
    await screen.findByText('전문가를 바꿨어요. 다음 답변부터 쓰입니다.');
    expect(api.changeMemoryAgents.mock.calls[0].slice(3)).toEqual([
      ['fin'],
      ['common'],
    ]);
  });

  it('조직의 목록에서 사라진 기억을 끝내려 했으면 옮겨졌을 수 있다고 알린다', async () => {
    api.listConfirmedMemories.mockResolvedValue([memory()]);
    api.cancelMemory.mockRejectedValueOnce(
      new RbacApiError(409, '이미 바뀌었어요', 'MEMORY_STATE_CONFLICT'),
    );
    await openNode();
    click(/^취소: /);
    api.listConfirmedMemories.mockResolvedValue([]);
    submit('기억 취소');
    await dialog().findByText(/^이미 바뀌었어요 .*다른 조직으로 옮겨졌을 수/);
  });

  it('취소하면 되살아날 기억을 알리고, 이미 대체된 기억에는 완전 삭제만 있다', async () => {
    api.listConfirmedMemories.mockResolvedValue([
      memory({ replaces: true, previousFact: '옛 기준', revives: true }),
      memory({
        id: 'm2',
        fact: '곧 끝날 기준',
        status: 'REPLACED',
        endsAt: '2999-01-01T00:00:00Z',
      }),
    ]);
    await openNode();
    screen.getByText(/부터 쓰이지 않습니다/);
    expect(
      screen
        .getAllByRole('button', { name: /곧 끝날 기준/ })
        .map((each) => each.textContent),
    ).toEqual(['완전 삭제', '쓰인 답변과 이력']);
    click(/^취소: /);
    dialog().getByText(/"옛 기준"이\(가\) 다시 쓰입니다/);
  });

  it('쓰인 답변과 이력을 보이고, 볼 수 없는 방은 이름을 대지 않는다', async () => {
    api.listConfirmedMemories.mockResolvedValue([memory()]);
    const use = { usedAt: '2026-12-03T00:00:00Z', agent: 'fin' };
    api.listMemoryUses.mockResolvedValue({
      total: 60,
      answers: [
        { ...use, roomState: 'VISIBLE', threadId: 'r1', title: '예산 방' },
        { ...use, roomState: 'HIDDEN', threadId: null, title: null },
        { ...use, roomState: 'DELETED', threadId: null, title: null },
      ],
    });
    const event = {
      actorName: '황정민 대리',
      source: null,
      reason: null,
      before: null,
      after: null,
      createdAt: '2026-12-01T00:00:00Z',
    };
    api.listMemoryHistory.mockResolvedValue({
      lineage: [
        {
          id: 'm0',
          fact: null,
          agents: ['fin'],
          status: 'REPLACED',
          usable: false,
          startsAt: '2026-11-01T00:00:00Z',
          endsAt: '2026-12-01T00:00:00Z',
          expiresAt: null,
        },
        {
          id: 'm1',
          fact: '품의 기준은 500만 원이다',
          agents: ['fin', 'law'],
          status: 'CONFIRMED',
          usable: true,
          startsAt: '2026-12-01T00:00:00Z',
          endsAt: null,
          expiresAt: null,
        },
        {
          id: 'm2',
          fact: '기한이 지난 후보',
          agents: ['law'],
          status: 'CANDIDATE',
          usable: false,
          startsAt: '2999-01-01T00:00:00Z',
          endsAt: null,
          expiresAt: null,
        },
      ],
      events: [
        {
          ...event,
          seq: 4,
          action: 'RESTORED',
          after: { status: 'CONFIRMED', revertedSeq: 31 },
        },
        {
          ...event,
          seq: 6,
          action: 'AGENTS_CHANGED',
          before: { agents: ['fin'] },
          after: { agents: ['law', 'fin'] },
        },
        {
          ...event,
          seq: 5,
          action: 'CONFIRMED',
          before: { agents: ['law'] },
          after: { agents: ['fin', 'law'] },
        },
        { ...event, seq: 4, action: 'CONFIRMED', after: { sharedWith: 'm0' } },
        { ...event, seq: 3, action: 'REVIEWED' },
        {
          ...event,
          seq: 2,
          action: 'NODE_MOVED',
          before: { nodeId: 'sales' },
          after: { nodeId: 'fin' },
        },
        { ...event, seq: 1, action: 'CREATED', after: { replaces: 'm0' } },
      ],
    });
    await openNode();
    click(/^(원문과 비교|쓰인 답변과 이력): /);
    await screen.findByText(/답변 60개에 쓰였습니다. 최근 3개만/);
    expect(
      screen.getByRole('link', { name: '예산 방' }).getAttribute('href'),
    ).toBe('/collab/r1');
    screen.getByText(/^다른 방의 답변/);
    screen.getByText(/^지워진 답변/);
    await screen.findByText(/옮김\(영업팀 → 재무팀\)/);
    screen.getByText(/· 전문가를 바꿈\(FIN → FIN · LAW\)$/);
    screen.getByText(/· 승인함 · 전문가를 합침\(LAW → FIN · LAW\)$/);
    screen.getByText(/· 함께 쓰기를 승인함$/);
    screen.getByText(/이전 기억을 대체해 저장함/);
    screen.getByText('(완전히 삭제된 기억)');
    screen.getByText(/확인함\(지식 감사\)/);
    screen.getByText(/다시 확정함 · 감사 기록 31번을 되돌림$/);
    const [ended, used, overdue] = within(
      screen.getByRole('list', { name: '대체 이력' }),
    ).getAllByRole('listitem');
    expect(ended.textContent).toBe(
      '(완전히 삭제된 기억)다른 기억으로 대체됨 · FIN',
    );
    expect(used.textContent).toMatch(/확정 · FIN · LAW · 2026.*부터$/);
    expect(overdue.textContent).toBe('기한이 지난 후보승인 기간이 지남 · LAW');
    expect(api.readMemorySource).not.toHaveBeenCalled();
  });
});

describe('정리 후보와 끝난 기억', () => {
  it('조직 목록을 못 읽었으면 비활성인 조직이라고 하지 않는다', async () => {
    tree.fetchKnowledgeNodes.mockRejectedValue(new TypeError('끊김'));
    api.listStaleMemories.mockResolvedValue([memory()]);
    api.listMemoryHistory.mockResolvedValue({
      lineage: [],
      events: [
        {
          seq: 1,
          action: 'NODE_MOVED',
          actorName: '황정민 대리',
          source: null,
          reason: null,
          before: { nodeId: 'sales' },
          after: { nodeId: 'fin' },
          createdAt: '2026-12-01T00:00:00Z',
        },
      ],
    });
    await open('정리 후보');
    click(/^쓰인 답변과 이력: /);
    await screen.findByText(/· 옮김$/);
    click(/^옮기기: /);
    dialog().getByText('재무팀');
    expect(screen.queryByText(/비활성인 조직/)).toBeNull();
  });

  it('늦게 온 옛 조직 목록이 새 목록을 덮지 않는다', async () => {
    api.listStaleMemories.mockResolvedValue([memory()]);
    await open('정리 후보');
    let late: (value: unknown) => void = () => {};
    tree.fetchKnowledgeNodes
      .mockReturnValueOnce(
        new Promise((resolve) => {
          late = resolve;
        }),
      )
      .mockResolvedValueOnce({
        maxFileBytes: 1,
        nodes: [node('new', '새 조직')],
        gradeNames,
      });
    click('새로고침');
    click('새로고침');
    click(/^옮기기: /);
    await dialog().findByRole('button', { name: '새 조직' });
    await act(async () =>
      late({ maxFileBytes: 1, nodes: [node('old', '옛 조직')], gradeNames }),
    );
    dialog().getByRole('button', { name: '새 조직' });
    expect(dialog().queryByRole('button', { name: '옛 조직' })).toBeNull();
  });

  it('정리 후보를 회사 전체로 보이고 완전 삭제 전에 남는 것을 알린다', async () => {
    api.listStaleMemories.mockResolvedValue([memory()]);
    await open('정리 후보');
    click(/^완전 삭제: /);
    dialog().getByText('되돌릴 수 없습니다.');
    dialog().getByText(/인용된 문장과 원래 대화의 글은 그대로/);
    submit('완전 삭제');
    await screen.findByText('문장을 완전히 지웠어요.');
    expect(api.purgeMemory).toHaveBeenCalledWith('acme', 'm1', id, 'CONFIRMED');
  });

  it('기한이 지났지만 아직 후보로 오는 기억은 만료로 보이고 완전 삭제만 둔다', async () => {
    api.listEndedMemories.mockResolvedValue([candidate({ expiresAt: null })]);
    await open('끝난 기억');
    screen.getByText(/승인 기간이 지남/);
    expect(screen.queryByRole('button', { name: /^(승인|반려): / })).toBeNull();
    click(/^완전 삭제: /);
    submit('완전 삭제');
    await screen.findByText('문장을 완전히 지웠어요.');
    expect(api.purgeMemory).toHaveBeenCalledWith('acme', 'm1', id, 'CANDIDATE');
  });

  it('아직 쓰이는 대체된 기억은 언제까지인지 알리고, 끝난 기억에는 적용일을 보이지 않는다', async () => {
    const later = '2999-01-01T00:00:00Z';
    api.listEndedMemories.mockResolvedValue([
      memory({ status: 'REPLACED', endsAt: later }),
      memory({
        id: 'm2',
        fact: '취소한 사실',
        status: 'CANCELLED',
        usable: false,
        startsAt: later,
      }),
      // 시작하기 전에 대체돼 쓰일 날이 없다.
      memory({
        id: 'm3',
        fact: '시작 전에 바뀐 사실',
        status: 'REPLACED',
        usable: false,
        startsAt: later,
        endsAt: later,
      }),
      memory({
        id: 'm4',
        fact: '함께 쓰는 사실',
        status: 'REPLACED',
        usable: false,
        share: true,
      }),
    ]);
    await open('끝난 기억');
    screen.getByText(/ · 함께 쓰기로 함 · /);
    expect(screen.getAllByText(/ · 다른 기억으로 대체됨 · /)).toHaveLength(2);
    expect(screen.getAllByText(/부터 쓰이지 않습니다/)).toHaveLength(1);
    expect(screen.queryByText(/부터 적용됩니다/)).toBeNull();
    click('완전 삭제: 품의 기준은 500만 원이다');
    dialog().getByText(/^2999.*까지 답변에 쓰이는 기억입니다/);
    fireEvent.click(dialog().getByRole('button', { name: '취소' }));
    click('완전 삭제: 취소한 사실');
    expect(dialog().queryByText(/까지 답변에 쓰이는/)).toBeNull();
  });

  it('끝난 기억은 한 쪽씩 이어 읽는다', async () => {
    const page = Array.from({ length: 50 }, (_, index) =>
      memory({
        id: `e${index}`,
        fact: `글 ${index}`,
        status: 'REJECTED',
        reason: '이유',
      }),
    );
    api.listEndedMemories.mockImplementation(
      async (_: string, before?: string) =>
        before ? [memory({ id: 'last', fact: '마지막 글' })] : page,
    );
    await open('끝난 기억');
    expect(screen.getAllByText('반려 이유: 이유')).toHaveLength(50);
    click('더 보기');
    await screen.findByText('마지막 글');
    expect(api.listEndedMemories).toHaveBeenLastCalledWith('acme', 'e49');
    expect(screen.queryByRole('button', { name: '더 보기' })).toBeNull();
  });

  it('더 보기는 읽는 동안과 실패한 뒤에도 남고, 다 읽으면 초점이 새로 온 첫 줄로 간다', async () => {
    const page = Array.from({ length: 50 }, (_, index) =>
      memory({ id: `e${index}`, fact: `글 ${index}`, status: 'CANCELLED' }),
    );
    let fail: (reason: unknown) => void = () => {};
    let next = (): Promise<KnowledgeMemory[]> =>
      new Promise((_, reject) => {
        fail = reject;
      });
    api.listEndedMemories.mockImplementation(
      async (_: string, before?: string) => (before ? next() : page),
    );
    await open('끝난 기억');
    button('더 보기').focus();
    click('더 보기');
    await screen.findByText('불러오는 중…');
    expect(button('더 보기').getAttribute('aria-disabled')).toBe('true');
    await act(async () => fail(new TypeError('끊김')));
    expect(document.activeElement).toBe(button('더 보기'));
    expect(button('더 보기').getAttribute('aria-disabled')).toBe('false');

    next = async () => [memory({ id: 'last', fact: '마지막 글' })];
    click('더 보기');
    const last = await screen.findByText('마지막 글');
    expect(screen.queryByRole('button', { name: '더 보기' })).toBeNull();
    expect(document.activeElement).toBe(last.closest('li'));
  });
});

it('함께 쓰는 전문가를 모두 보인다', async () => {
  waits([candidate({ agents: ['fin', 'law'] })]);
  await open();
  screen.getByText(/^FIN · LAW · 재무팀 · 승인 대기/);
});
