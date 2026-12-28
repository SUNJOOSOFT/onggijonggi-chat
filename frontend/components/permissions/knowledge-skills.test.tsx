// @vitest-environment jsdom
/********************************************************
 파일명 : knowledge-skills.test.tsx (components/permissions)
 설 명 : [스킬] 탭(이슈 #540) — 목록과 상태, 만들기·고치기와 상한, 다른 관리자의 저장, 응답을 못 받은 요청의 재전송, 되돌리기,
 켜고 끄기·표시·이동·삭제와 확인 창, 쓰던 글이 남는 것, 화면이 바뀔 때의 초점을 본다.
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
import { useState } from 'react';
import { toast } from 'sonner';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import type { KnowledgeSkill } from '@/lib/api/knowledge-skills';
import { RbacApiError } from '@/lib/api/rbac-management';
import { KnowledgeSkills } from './knowledge-skills';

const tree = vi.hoisted(() => ({ fetchKnowledgeNodes: vi.fn() }));
const api = vi.hoisted(() => ({
  listKnowledgeSkills: vi.fn(),
  createKnowledgeSkill: vi.fn(),
  saveKnowledgeSkill: vi.fn(),
  restoreKnowledgeSkill: vi.fn(),
  changeSkillAgents: vi.fn(),
  moveKnowledgeSkill: vi.fn(),
  setKnowledgeSkillEnabled: vi.fn(),
  deleteKnowledgeSkill: vi.fn(),
  listSkillVersions: vi.fn(),
  listSkillHistory: vi.fn(),
}));
vi.mock('@/lib/api/knowledge', () => tree);
vi.mock('@/lib/api/knowledge-skills', () => api);
vi.mock('sonner', () => ({ toast: { error: vi.fn() } }));

const node = (id: string, name: string, skillCount = 0) => ({
  id,
  name,
  parentId: null,
  common: id === 'common',
  documentCount: 7,
  skillCount,
});
const nodes = [
  node('common', '공통 조직'),
  node('sales', '영업', 2),
  node('dev', '개발'),
];
const skill = (overrides: Partial<KnowledgeSkill> = {}): KnowledgeSkill => ({
  id: 's1',
  nodeId: 'sales',
  name: 'budget',
  agents: ['common'],
  status: 'ACTIVE',
  shadowed: false,
  version: 2,
  label: '예산 검토',
  description: '예산을 물으면 쓴다',
  body: '표를 본다.',
  updatedAt: '2026-12-28T00:00:00Z',
  ...overrides,
});
const listOf = (...skills: KnowledgeSkill[]) => ({
  nameMaxLength: 10,
  labelMaxLength: 10,
  descriptionMaxLength: 20,
  bodyMaxLength: 30,
  skills,
});
const has = (...skills: KnowledgeSkill[]) =>
  api.listKnowledgeSkills.mockResolvedValue(listOf(...skills));

const button = (name: string | RegExp) =>
  screen.getByRole<HTMLButtonElement>('button', { name });
const click = (name: string | RegExp) => fireEvent.click(button(name));
const field = (name: string) =>
  screen.getByLabelText<HTMLInputElement | HTMLTextAreaElement>(name);
const type = (name: string, value: string) =>
  fireEvent.change(field(name), { target: { value } });
/** 가장 위에 열린 창. */
const dialog = () => {
  const open = screen.getAllByRole('alertdialog');
  return within(open[open.length - 1]);
};
const submit = (name: string) =>
  fireEvent.click(dialog().getByRole('button', { name }));
const offline = () => new TypeError('Failed to fetch');

const ask = vi.fn(() => true);
/** 화면 틀(knowledge-admin.tsx)이 하는 만큼만 한다. */
function Screen() {
  const [dirty, setDirty] = useState(false);
  return (
    <KnowledgeSkills
      tenant={{ key: 'acme', name: '에이스' }}
      onDirty={(_, value) => setDirty(value)}
      mayLeave={() => !dirty || ask()}
    />
  );
}
async function open(place = /영업/) {
  render(<Screen />);
  fireEvent.click(await screen.findByRole('button', { name: place }));
  await waitFor(() =>
    expect(screen.queryByText('스킬을 불러오는 중…')).toBeNull(),
  );
}
function fill() {
  type('보이는 이름', ' 출장 정산 ');
  type('설명', '출장비를\n물으면 쓴다');
  type('본문', '1. 영수증을 본다.');
}

beforeEach(() => {
  vi.resetAllMocks();
  ask.mockReturnValue(true);
  tree.fetchKnowledgeNodes.mockResolvedValue({ maxFileBytes: 1, nodes });
  api.listSkillVersions.mockResolvedValue([]);
  has(skill());
});
afterEach(cleanup);

describe('목록', () => {
  it('트리에는 스킬 수를, 목록에는 상태와 버전을 보인다', async () => {
    has(
      skill({ agents: ['fin', 'law'] }),
      skill({ id: 's2', name: 'off', label: '끈 스킬', status: 'DISABLED' }),
      skill({ id: 's3', name: 'draft', label: '쓰는 글', status: 'DRAFT' }),
    );
    await open();
    expect(button(/영업/).textContent).toContain('스킬 2');
    expect(api.listKnowledgeSkills).toHaveBeenCalledWith('acme', 'sales');
    const items = screen
      .getAllByRole('listitem')
      .filter((item) => item.textContent?.includes('고치기'));
    expect(items[0].textContent).toMatch(
      /예산 검토 budget사용 중전문가: FIN · LAWv2/,
    );
    expect(items[1].textContent).toContain('사용 안 함');
    expect(within(items[1]).getByText('다시 사용')).toBeTruthy();
    expect(items[2].textContent).toContain('초안');
    expect(within(items[2]).queryByText('다시 사용')).toBeNull();
    expect(screen.queryByText(/제품 기본 스킬과/)).toBeNull();
  });

  it('제품 기본 스킬과 이름이 같으면 쓰이지 않는다고 알린다', async () => {
    has(skill({ shadowed: true }));
    await open();
    screen.getByText(/제품 기본 스킬과 이름이 같아 쓰이지 않습니다/);
  });
});

describe('만들기', () => {
  it('바꿀 수 없는 것과 설명의 쓰임을 알리고, 다듬은 글을 보낸 뒤 목록과 숫자를 다시 읽는다', async () => {
    api.createKnowledgeSkill.mockResolvedValue(skill());
    await open();
    click('스킬 만들기');
    screen.getByText('근거 · 출처 · 웹 · 보안 규칙은 스킬로 바꿀 수 없습니다.');
    screen.getByText(/AI가 이 설명을 보고 언제 쓸지 고릅니다/);
    expect(button('만들기').disabled).toBe(true);
    fill();
    click('만들기');
    await screen.findByText(/"출장 정산"을\(를\) 만들었어요/);
    expect(api.createKnowledgeSkill).toHaveBeenCalledWith('acme', {
      requestId: expect.any(String),
      nodeId: 'sales',
      name: '',
      agents: ['common'],
      label: '출장 정산',
      description: '출장비를 물으면 쓴다',
      body: '1. 영수증을 본다.',
    });
    expect(api.listKnowledgeSkills).toHaveBeenCalledTimes(2);
    expect(tree.fetchKnowledgeNodes).toHaveBeenCalledTimes(2);
  });

  it('서버가 준 상한을 넘거나 표시가 없으면 보낼 수 없다. 이모지는 한 글자로 센다', async () => {
    await open();
    click('스킬 만들기');
    fill();
    for (const [name, value, limit] of [
      ['보이는 이름', '출장 정산', 10],
      ['설명', '설명', 20],
      ['본문', '본문', 30],
      ['AI가 부르는 이름(선택)', '', 10],
    ] as const) {
      type(name, '🙂'.repeat(limit));
      expect(button('만들기').disabled).toBe(false);
      type(name, '🙂'.repeat(limit + 1));
      expect(button('만들기').disabled).toBe(true);
      type(name, value);
    }
    expect(button('만들기').disabled).toBe(false);
    fireEvent.click(screen.getByLabelText('공통'));
    expect(button('만들기').disabled).toBe(true);
  });

  it('모든 협업방에서 쓰이는 조직이면 회사와 스킬 이름을 보이며 묻고, 닫으면 보내지 않는다', async () => {
    api.createKnowledgeSkill.mockResolvedValue(skill());
    has();
    await open(/공통 조직/);
    click('스킬 만들기');
    fill();
    click('만들기');
    dialog().getByText('이 스킬은 모든 협업방에서 쓰입니다');
    dialog().getByText('에이스');
    dialog().getByText('출장 정산');
    submit('취소');
    expect(api.createKnowledgeSkill).not.toHaveBeenCalled();
    click('만들기');
    submit('만들기');
    await waitFor(() =>
      expect(api.createKnowledgeSkill).toHaveBeenCalledTimes(1),
    );
  });

  it('답을 못 받으면 글을 두고 같은 요청으로, 서버가 거절했거나 글을 바꿨으면 새 요청으로 보낸다', async () => {
    api.createKnowledgeSkill
      .mockRejectedValueOnce(offline())
      .mockRejectedValueOnce(new RbacApiError(409, '이름이 같은 스킬'))
      .mockRejectedValueOnce(offline())
      .mockResolvedValueOnce(skill());
    await open();
    click('스킬 만들기');
    fill();
    click('만들기');
    await screen.findByText(/저장됐는지 확인하지 못했어요/);
    expect(field('본문').value).toBe('1. 영수증을 본다.');
    click('만들기');
    await screen.findByText('이름이 같은 스킬');
    click('만들기');
    await screen.findByText(/저장됐는지 확인하지 못했어요/);
    type('AI가 부르는 이름(선택)', 'trip');
    click('만들기');
    await screen.findByText(/만들었어요/);
    const ids = api.createKnowledgeSkill.mock.calls.map(
      ([, values]) => values.requestId,
    );
    expect(ids[1]).toBe(ids[0]);
    expect(new Set(ids).size).toBe(3);
  });
});

describe('고치기', () => {
  it('보고 고친 버전과 함께 보내고, 바꾼 것이 없으면 보낼 수 없다', async () => {
    api.saveKnowledgeSkill.mockResolvedValue({ version: 3 });
    await open();
    click('고치기');
    expect(field('본문').value).toBe('표를 본다.');
    expect(button('저장').disabled).toBe(true);
    type('본문', '표를 두 번 본다.');
    click('저장');
    await screen.findByText(
      '"예산 검토"을(를) 저장했어요. 다음 답변부터 쓰입니다.',
    );
    expect(api.saveKnowledgeSkill).toHaveBeenCalledWith('acme', 's1', {
      requestId: expect.any(String),
      expectedVersion: 2,
      label: '예산 검토',
      description: '예산을 물으면 쓴다',
      body: '표를 두 번 본다.',
    });
  });

  it('쓰이지 않는 스킬이면 다음 답변부터 쓰인다고 하지 않는다', async () => {
    api.saveKnowledgeSkill.mockResolvedValue({ version: 3 });
    for (const off of [{ status: 'DISABLED' }, { shadowed: true }] as const) {
      has(skill(off));
      await open();
      click('고치기');
      type('본문', '새 글');
      click('저장');
      await screen.findByText('"예산 검토"을(를) 저장했어요.');
      cleanup();
    }
  });

  it('다른 관리자가 저장하고 다른 조직으로 옮겨 이 목록에 없어도 그 글을 보이고 이어서 쓰게 한다', async () => {
    api.saveKnowledgeSkill.mockRejectedValueOnce(
      new RbacApiError(409, '먼저 저장', 'SKILL_VERSION_CONFLICT'),
    );
    await open();
    click('고치기');
    type('본문', '내 글');
    has();
    const { label, description } = skill();
    api.listSkillVersions.mockResolvedValue([
      { version: 3, label, description, body: '남의 글' },
      { version: 2, label, description, body: '표를 본다.' },
    ]);
    click('저장');
    await screen.findByText('남의 글');
    expect(field('본문').value).toBe('내 글');
    click('v3 위에 이어서 쓰기');
    api.saveKnowledgeSkill.mockResolvedValueOnce({ version: 4 });
    click('저장');
    await screen.findByText(/저장했어요/);
    expect(api.saveKnowledgeSkill.mock.calls[1][2]).toMatchObject({
      expectedVersion: 3,
      body: '내 글',
    });
  });

  it('다른 관리자가 먼저 저장했으면 그 글을 보이고, 쓰던 글을 두며, 이어서 쓰면 그 버전 위에 저장한다', async () => {
    api.saveKnowledgeSkill
      .mockRejectedValueOnce(
        new RbacApiError(409, '먼저 저장', 'SKILL_VERSION_CONFLICT'),
      )
      .mockResolvedValueOnce({ version: 4 });
    await open();
    click('고치기');
    type('본문', '내 글');
    has(skill({ version: 3, body: '남의 글' }));
    click('저장');
    await screen.findByText('남의 글');
    expect(field('본문').value).toBe('내 글');
    expect(button('저장').disabled).toBe(true);
    click('v3 위에 이어서 쓰기');
    expect(screen.queryByText('먼저 저장')).toBeNull();
    click('저장');
    await screen.findByText(/저장했어요/);
    expect(api.saveKnowledgeSkill.mock.calls[1][2]).toMatchObject({
      expectedVersion: 3,
      body: '내 글',
    });
  });

  it('답을 못 받은 저장이 이미 들어가 있으면 남의 저장으로 알리지 않는다', async () => {
    api.saveKnowledgeSkill.mockRejectedValue(offline());
    await open();
    click('고치기');
    type('본문', '내 글 ');
    has(skill({ version: 3, body: '내 글' }));
    click('저장');
    await screen.findByText('지금 저장된 글과 같아요(v3).');
    expect(screen.queryByText(/다른 관리자가/)).toBeNull();
    expect(screen.queryByText(/확인하지 못했어요/)).toBeNull();
    expect(button('저장').disabled).toBe(true);
    type('본문', '이어 쓴 글');
    expect(screen.queryByText(/확인하지 못했어요/)).toBeNull();
  });

  it('쓰던 글이 있으면 닫거나 조직을 바꾸기 전에 묻고, 거절하면 그대로 있는다', async () => {
    ask.mockReturnValue(false);
    await open();
    click('고치기');
    click('닫기');
    expect(ask).not.toHaveBeenCalled();
    click('고치기');
    type('설명', '새 설명');
    click('닫기');
    click(/개발/);
    expect(ask).toHaveBeenCalledTimes(2);
    expect(field('설명').value).toBe('새 설명');
    ask.mockReturnValue(true);
    click(/개발/);
    await screen.findByRole('heading', { name: '개발' });
  });

  it('쓰는 동안 조직이 비활성이 돼도 쓰던 글은 남는다', async () => {
    await open();
    click('고치기');
    type('본문', '내 글');
    api.saveKnowledgeSkill.mockRejectedValue(new RbacApiError(404, '없는 것'));
    api.listKnowledgeSkills.mockRejectedValue(new RbacApiError(404, '없는 것'));
    tree.fetchKnowledgeNodes.mockResolvedValue({
      maxFileBytes: 1,
      nodes: [nodes[0]],
    });
    click('저장');
    await waitFor(() =>
      expect(screen.queryByRole('button', { name: /영업/ })).toBeNull(),
    );
    expect(field('본문').value).toBe('내 글');
    screen.getByText('없는 것');
  });
});

describe('상태와 자리', () => {
  it('사용 안 함과 다시 사용을 보낸다', async () => {
    api.setKnowledgeSkillEnabled
      .mockResolvedValueOnce(skill({ status: 'DISABLED' }))
      .mockResolvedValueOnce(skill());
    await open();
    has(skill({ status: 'DISABLED', updatedAt: '2026-12-28T01:00:00Z' }));
    click('사용 안 함');
    await waitFor(() => button('다시 사용'));
    click('다시 사용');
    await waitFor(() =>
      expect(api.setKnowledgeSkillEnabled).toHaveBeenCalledTimes(2),
    );
    expect(
      api.setKnowledgeSkillEnabled.mock.calls.map(([, id, , enabled]) => [
        id,
        enabled,
      ]),
    ).toEqual([
      ['s1', false],
      ['s1', true],
    ]);
  });

  it('표시를 바꾸고, 모든 협업방에서 쓰이는 조직으로 옮길 때 묻는다', async () => {
    api.changeSkillAgents.mockResolvedValue(
      skill({ agents: ['common', 'fin'] }),
    );
    api.moveKnowledgeSkill.mockResolvedValue(skill({ nodeId: 'common' }));
    await open();
    click('전문가 표시');
    fireEvent.click(dialog().getByLabelText('FIN'));
    submit('바꾸기');
    await screen.findByText(/전문가 표시를 바꿨어요/);
    expect(api.changeSkillAgents.mock.calls[0][3]).toEqual(['common', 'fin']);

    click('옮기기');
    fireEvent.click(dialog().getByRole('button', { name: /공통 조직/ }));
    submit('옮기기');
    dialog().getByText('이 스킬은 모든 협업방에서 쓰입니다');
    dialog().getByText('에이스');
    dialog().getByText('예산 검토 (budget)');
    expect(api.moveKnowledgeSkill).not.toHaveBeenCalled();
    submit('옮기기');
    await screen.findByText(/공통 조직\(으\)로 옮겼어요/);
    expect(api.moveKnowledgeSkill.mock.calls[0][3]).toBe('common');
  });

  it('다시 보낸 요청에 서버가 그사이 바뀐 상태로 답하면 바꿨다고 알리지 않는다', async () => {
    const replied = skill({ status: 'DRAFT', nodeId: 'dev', agents: ['law'] });
    api.setKnowledgeSkillEnabled.mockResolvedValue(skill({ status: 'ACTIVE' }));
    api.changeSkillAgents.mockResolvedValue(replied);
    api.moveKnowledgeSkill.mockResolvedValue(replied);
    await open();
    click('사용 안 함');
    await screen.findByText(/스킬 상태가 방금 바뀌었어요/);
    click('전문가 표시');
    fireEvent.click(dialog().getByLabelText('FIN'));
    submit('바꾸기');
    await waitFor(() => dialog().getByText(/스킬 상태가 방금 바뀌었어요/));
    submit('취소');
    click('옮기기');
    fireEvent.click(dialog().getByRole('button', { name: /공통 조직/ }));
    submit('옮기기');
    submit('옮기기');
    await waitFor(() => dialog().getByText(/스킬 상태가 방금 바뀌었어요/));
  });

  it('답이 오기 전에 다른 조직으로 갔으면 실패를 알림으로 보인다', async () => {
    let fail: (reason: unknown) => void = () => {};
    api.setKnowledgeSkillEnabled.mockReturnValueOnce(
      new Promise((_, reject) => {
        fail = reject;
      }),
    );
    await open();
    click('사용 안 함');
    has();
    click(/개발/);
    await screen.findByText('이 조직에 붙은 스킬이 없습니다.');
    await act(async () => fail(new RbacApiError(403, '권한 없음')));
    expect(toast.error).toHaveBeenCalledWith('"예산 검토": 권한 없음');
  });

  it('편집 화면을 열면 그 제목으로, 닫거나 저장하면 그 조직의 스킬로 초점이 간다', async () => {
    api.saveKnowledgeSkill.mockResolvedValue({ version: 3 });
    await open();
    const section = () => screen.getByRole('region', { name: '영업 스킬' });
    expect(document.activeElement).not.toBe(section());
    click('스킬 만들기');
    expect(document.activeElement).toBe(
      screen.getByRole('heading', { name: '스킬 만들기 — 영업' }),
    );
    click('닫기');
    expect(document.activeElement).toBe(section());
    click('고치기');
    expect(document.activeElement).toBe(
      screen.getByRole('heading', { name: /스킬 고치기/ }),
    );
    type('본문', '새 글');
    click('저장');
    await screen.findByText(/저장했어요/);
    expect(document.activeElement).toBe(section());
  });

  it('삭제는 회사와 스킬 이름을 보이며 묻고, 닫으면 보내지 않는다', async () => {
    api.deleteKnowledgeSkill.mockResolvedValue(undefined);
    await open();
    click('삭제');
    dialog().getByText('스킬을 삭제할까요?');
    dialog().getByText('에이스');
    dialog().getByText('예산 검토 (budget)');
    submit('취소');
    expect(api.deleteKnowledgeSkill).not.toHaveBeenCalled();
    click('삭제');
    has();
    submit('삭제');
    await screen.findByText('이 조직에 붙은 스킬이 없습니다.');
    expect(api.deleteKnowledgeSkill).toHaveBeenCalledTimes(1);
  });
});

const version = (seq: number, restoredFrom: number | null = null) => ({
  version: seq,
  label: `이름${seq}`,
  description: `설명${seq}`,
  body: `본문${seq}`,
  restoredFrom,
  userName: '황정민 대리',
  createdAt: '2026-12-28T00:00:00Z',
});

it('되돌리려는 사이 다른 관리자가 저장했으면 창을 닫고 이유를 보이며, 다시 고르면 새 버전 위에 되돌린다', async () => {
  api.listSkillVersions.mockResolvedValue([version(2), version(1)]);
  api.listSkillHistory.mockResolvedValue([]);
  api.restoreKnowledgeSkill
    .mockRejectedValueOnce(
      new RbacApiError(409, '먼저 저장', 'SKILL_VERSION_CONFLICT'),
    )
    .mockResolvedValueOnce({ version: 4 });
  await open();
  click('버전과 이력');
  await screen.findByText('본문1');
  click('v1의 글로 되돌리기');
  has(skill({ version: 3 }));
  api.listSkillVersions.mockResolvedValue([version(3), version(2), version(1)]);
  submit('되돌리기');
  await screen.findByText('먼저 저장');
  expect(screen.queryByRole('alertdialog')).toBeNull();
  await screen.findByText('본문3');
  click('v1의 글로 되돌리기');
  submit('되돌리기');
  await screen.findByText(/v1의 글로 되돌렸어요/);
  expect(api.restoreKnowledgeSkill.mock.calls[1][2]).toMatchObject({
    expectedVersion: 3,
    version: 1,
  });
});

it('버전마다 글을, 이력에는 바뀐 것을 보이고, 고른 버전으로 되돌린다', async () => {
  api.listSkillVersions.mockResolvedValue([
    version(3, 1),
    version(2),
    version(1),
  ]);
  const event = {
    actorName: '전도연 과장',
    createdAt: '2026-12-28T00:00:00Z',
    source: null,
    reason: null,
    before: null,
    after: null,
  };
  api.listSkillHistory.mockResolvedValue([
    { ...event, seq: 5, action: 'DISABLED' },
    {
      ...event,
      seq: 4,
      action: 'RESTORED',
      before: { version: 2 },
      after: { version: 3, restoredFrom: 1 },
    },
    {
      ...event,
      seq: 3,
      action: 'SAVED',
      before: { version: 1 },
      after: { version: 2 },
    },
    {
      ...event,
      seq: 1,
      action: 'CREATED',
      after: { nodeId: 'sales', agents: ['fin'] },
    },
  ]);
  api.restoreKnowledgeSkill.mockResolvedValue({ version: 4 });
  await open();
  click('버전과 이력');
  const history = await screen.findByRole('list', { name: '변경 이력' });
  expect(
    within(history)
      .getAllByRole('listitem')
      .map((line) => line.textContent?.split('전도연 과장 · ')[1]),
  ).toEqual([
    '사용 안 함으로 바꿈',
    'v1의 글로 되돌림(v2 → v3)',
    '고침(v1 → v2)',
    '만듦(영업 · FIN)',
  ]);
  screen.getByText('본문2');
  expect(
    screen.queryByRole('button', { name: 'v3의 글로 되돌리기' }),
  ).toBeNull();

  click('v2의 글로 되돌리기');
  expect(api.restoreKnowledgeSkill).not.toHaveBeenCalled();
  submit('되돌리기');
  await screen.findByText(/v2의 글로 되돌렸어요/);
  // 목록이 아니라 이력에서 본 지금 버전을 보낸다.
  expect(api.restoreKnowledgeSkill).toHaveBeenCalledWith('acme', 's1', {
    requestId: expect.any(String),
    expectedVersion: 3,
    version: 2,
  });
});
