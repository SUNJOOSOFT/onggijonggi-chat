// @vitest-environment jsdom
/********************************************************
 파일명 : knowledge-skills.test.tsx (components/permissions)
 설 명 : [스킬] 탭(이슈 #540) — 목록과 상태, 만들기·고치기와 상한, 다른 관리자의 저장, 응답을 못 받은 요청의 재전송, 되돌리기,
 켜고 끄기·표시·이동·삭제와 확인 창, 쓰던 글이 남는 것, 화면이 바뀔 때의 초점, 보안 등급과 초안의 승인·반려를 본다.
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

import type { KnowledgeGrading } from '@/lib/api/knowledge';
import type { KnowledgeSkill, SkillReview } from '@/lib/api/knowledge-skills';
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
  changeSkillGrade: vi.fn(),
  fetchSkillReview: vi.fn(),
  fetchSkillDraft: vi.fn(),
  approveSkillDraft: vi.fn(),
  rejectSkillDraft: vi.fn(),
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
const gradeNames = { NORMAL: '일반', INTERNAL: '대외비', SECRET: '기밀' };
const grading = (
  overrides: Partial<KnowledgeGrading> = {},
): KnowledgeGrading => ({
  grade: 'NORMAL',
  picked: 'NORMAL',
  judged: 'NORMAL',
  reason: null,
  error: null,
  nextAt: null,
  blocked: null,
  ...overrides,
});
const review = (values: Partial<SkillReview> = {}) =>
  api.fetchSkillReview.mockResolvedValue({
    drafts: [],
    attention: [],
    ...values,
  });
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
  grading: grading(),
  updatedAt: '2026-12-28T00:00:00Z',
  ...overrides,
});
/** 저장의 답. 저장한 뒤의 스킬이 함께 온다. */
const saved = (overrides: Partial<KnowledgeSkill>) => ({
  version: overrides.version,
  skill: skill(overrides),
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
  fireEvent.click(screen.getByLabelText('일반'));
}

beforeEach(() => {
  vi.resetAllMocks();
  ask.mockReturnValue(true);
  tree.fetchKnowledgeNodes.mockResolvedValue({
    maxFileBytes: 1,
    gradeNames,
    nodes,
    attention: [],
  });
  review();
  api.listSkillVersions.mockResolvedValue([]);
  has(skill());
});
afterEach(cleanup);

describe('목록', () => {
  it('트리에는 스킬 수를, 목록에는 상태와 버전을 보인다', async () => {
    has(
      skill({ agents: ['fin', 'law'] }),
      skill({ id: 's2', name: 'off', label: '끈 스킬', status: 'DISABLED' }),
    );
    await open();
    expect(button(/영업/).textContent).toContain('스킬 2');
    expect(api.listKnowledgeSkills).toHaveBeenCalledWith('acme', 'sales');
    const items = screen
      .getAllByRole('listitem')
      .filter((item) => item.textContent?.includes('고치기'));
    expect(items[0].textContent).toMatch(
      /예산 검토 budget사용 중일반전문가: FIN · LAWv2/,
    );
    expect(items[1].textContent).toContain('사용 안 함');
    expect(within(items[1]).getByText('다시 사용')).toBeTruthy();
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
      grade: 'NORMAL',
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
    api.saveKnowledgeSkill.mockResolvedValue(saved({ version: 3 }));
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
    for (const off of [{ status: 'DISABLED' }, { shadowed: true }] as const) {
      api.saveKnowledgeSkill.mockResolvedValue(saved({ version: 3, ...off }));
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
    api.saveKnowledgeSkill.mockResolvedValueOnce(saved({ version: 4 }));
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
      .mockResolvedValueOnce(saved({ version: 4 }));
    await open();
    click('고치기');
    type('본문', '내 글');
    has(skill({ version: 3, body: '남의 글' }));
    click('저장');
    await screen.findByText('남의 글');
    expect(field('본문').value).toBe('내 글');
    expect(button('저장').disabled).toBe(true);
    expect(screen.queryByText('먼저 저장')).toBeNull();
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
      gradeNames,
      nodes: [nodes[0]],
      attention: [],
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
    api.saveKnowledgeSkill.mockResolvedValue(saved({ version: 3 }));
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

describe('보안 등급', () => {
  it('고르지 않으면 만들 수 없고, 모든 협업방에서 쓰이는 조직에는 기밀을 고를 수 없다', async () => {
    has();
    await open(/공통 조직/);
    click('스킬 만들기');
    type('보이는 이름', '이름');
    type('설명', '설명');
    type('본문', '본문');
    expect(button('만들기').disabled).toBe(true);
    screen.getByText('등급을 골라야 만들 수 있습니다.');
    expect(field('기밀').disabled).toBe(true);
    fireEvent.click(field('대외비'));
    expect(button('만들기').disabled).toBe(false);
    api.createKnowledgeSkill.mockResolvedValue(
      skill({ grading: grading({ grade: 'PENDING', blocked: 'JUDGING' }) }),
    );
    click('만들기');
    submit('만들기');
    await screen.findByText(
      '"이름"을(를) 만들었어요. AI의 등급 판정이 끝나야 쓰입니다.',
    );
  });

  it('쓰이지 않는 이유와 할 일, AI 판정을 보인다', async () => {
    const shown = async (values: Partial<KnowledgeGrading>, text: string) => {
      has(skill({ grading: grading(values) }));
      await open();
      screen.getByText(text);
      cleanup();
    };
    await shown({ grade: 'PENDING', picked: null }, '등급을 골라 주세요.');
    await shown(
      { grade: 'PENDING', picked: null, blocked: 'NOT_PICKED' },
      '등급을 골라 주세요. 고를 때까지 쓰이지 않습니다.',
    );
    await shown(
      { grade: 'PENDING', judged: 'PENDING', blocked: 'JUDGING' },
      '등급 판정 중이라 아직 쓰이지 않습니다.',
    );
    await shown(
      { grade: 'SECRET', judged: 'SECRET', blocked: 'SECRET_IN_COMMON' },
      '모든 협업방에서 쓰이는 조직의 기밀 스킬이라 쓰이지 않습니다. 다른 조직으로 옮기면 다시 쓰입니다.',
    );
    await shown(
      { grade: 'SECRET', judged: 'SECRET', reason: '급여표가 있다' },
      'AI 판정: 기밀 — 급여표가 있다',
    );
  });

  it('저장한 뒤의 안내는 화면의 조직과 옛 판정이 아니라 서버가 준 지금 상태를 따른다', async () => {
    const judging = grading({ judged: 'PENDING', blocked: 'JUDGING' });
    for (const [place, seen, now, note] of [
      [/공통 조직/, 'common', { grading: judging }, /AI의 등급 판정이 끝나야/],
      // 그사이 다른 관리자가 모든 협업방에서 쓰이는 조직으로 옮겼다.
      [
        /영업/,
        'sales',
        { nodeId: 'common', grading: judging },
        /AI의 등급 판정이 끝나야/,
      ],
      // 판정을 끈 뒤라 새 버전을 기다릴 판정이 없다.
      [
        /공통 조직/,
        'common',
        { grading: grading({ judged: null }) },
        /다음 답변부터 쓰입니다/,
      ],
    ] as const) {
      api.saveKnowledgeSkill.mockResolvedValue(saved({ version: 3, ...now }));
      has(skill({ nodeId: seen }));
      await open(place);
      click('고치기');
      type('본문', '새 글');
      click('저장');
      expect(
        (await screen.findByText(/"예산 검토"을\(를\) 저장했어요/)).textContent,
      ).toMatch(note);
      cleanup();
    }
  });

  it('모든 협업방에서 쓰이는 스킬에 기밀을 골라 두었으면, 고쳐도 판정을 기다린다고 하지 않는다', async () => {
    const secret = {
      nodeId: 'common',
      grading: grading({
        grade: 'SECRET',
        picked: 'SECRET',
        blocked: 'SECRET_IN_COMMON',
      }),
    };
    api.saveKnowledgeSkill.mockResolvedValue(saved({ version: 3, ...secret }));
    has(skill(secret));
    await open(/공통 조직/);
    click('고치기');
    type('본문', '새 글');
    click('저장');
    await screen.findByText(
      /저장했어요. 모든 협업방에서 쓰이는 조직에서는 이 등급의 스킬이 쓰이지 않습니다/,
    );
    expect(screen.queryByText(/판정이 끝나야/)).toBeNull();
  });

  it('낮추려면 이유를 적어야 하고, 보고 있던 등급과 버전을 함께 보낸다', async () => {
    const raised = grading({ grade: 'SECRET', judged: 'SECRET' });
    has(skill({ grading: raised }));
    api.changeSkillGrade.mockResolvedValue(
      skill({ grading: grading({ grade: 'INTERNAL', picked: 'INTERNAL' }) }),
    );
    await open();
    click('보안 등급');
    fireEvent.click(dialog().getByLabelText('대외비'));
    const change = () =>
      dialog().getByRole<HTMLButtonElement>('button', { name: '바꾸기' });
    expect(change().disabled).toBe(true);
    fireEvent.change(dialog().getByLabelText('이유(필수)'), {
      target: { value: ' 공개된 절차 ' },
    });
    submit('바꾸기');
    await screen.findByText('"예산 검토"의 등급을 바꿨어요.');
    expect(api.changeSkillGrade).toHaveBeenCalledWith(
      'acme',
      's1',
      expect.any(String),
      {
        grade: 'INTERNAL',
        version: 2,
        expected: 'SECRET',
        expectedPicked: 'NORMAL',
        expectedJudged: 'SECRET',
        reason: '공개된 절차',
      },
    );
  });

  it('확인할 것을 누르면 그 조직을 열고 그 스킬에 초점을 둔다', async () => {
    review({
      attention: [
        { skillId: 's1', nodeId: 'sales', label: '예산 검토', kind: 'RAISED' },
      ],
    });
    render(<Screen />);
    fireEvent.click(
      await screen.findByRole('button', { name: '확인할 것 1건' }),
    );
    fireEvent.click(
      screen.getByRole('button', { name: /영업 · AI가 고른 등급보다 높게/ }),
    );
    await waitFor(() =>
      expect(document.activeElement?.id).toBe('knowledge-skill-s1'),
    );
  });

  it('판정을 기다리는 동안 다시 읽고, 끝나면 확인할 것도 새로 읽은 뒤 멈춘다', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    try {
      has(skill({ grading: grading({ judged: 'PENDING' }) }));
      await open();
      await waitFor(() =>
        expect(api.fetchSkillReview).toHaveBeenCalledTimes(2),
      );
      has(skill({ grading: grading({ grade: 'SECRET', judged: 'SECRET' }) }));
      await act(() => vi.advanceTimersByTimeAsync(10_000));
      expect(api.listKnowledgeSkills).toHaveBeenCalledTimes(2);
      expect(api.fetchSkillReview).toHaveBeenCalledTimes(3);
      await act(() => vi.advanceTimersByTimeAsync(30_000));
      expect(api.listKnowledgeSkills).toHaveBeenCalledTimes(2);
    } finally {
      vi.useRealTimers();
    }
  });
});

describe('초안', () => {
  const item = {
    id: 'd1',
    nodeId: 'sales',
    nodeName: '영업',
    nodeActive: true,
    label: '품의 확인',
    createdAt: '2026-12-28T00:00:00Z',
  };
  const drafted = (overrides: Partial<KnowledgeSkill> = {}) =>
    skill({
      id: 'd1',
      name: 'skill-1',
      status: 'DRAFT',
      version: 1,
      label: '품의 확인',
      grading: grading({ grade: 'PENDING', picked: null, judged: null }),
      ...overrides,
    });
  const detail = (
    overrides: Partial<KnowledgeSkill> = {},
    room: object = { state: 'VISIBLE', title: '품의 방' },
    home: object = {},
  ) =>
    api.fetchSkillDraft.mockResolvedValue({
      skill: drafted(overrides),
      nodeName: '영업',
      nodeActive: true,
      ...home,
      suggestedGrade: 'INTERNAL',
      room,
      userName: '황정민 대리',
      createdAt: '2026-12-28T00:00:00Z',
    });
  async function openDraft(values: Partial<typeof item> = {}) {
    review({ drafts: [{ ...item, ...values }] });
    render(<Screen />);
    fireEvent.click(
      await screen.findByRole('button', { name: '승인을 기다리는 초안 1건' }),
    );
    fireEvent.click(screen.getByRole('button', { name: /^품의 확인/ }));
    await screen.findByRole('heading', { name: '스킬 초안 확인 — 품의 확인' });
  }

  it('추천 등급은 골라 두지 않고, 등급을 골라 고친 글과 함께 승인한다', async () => {
    detail();
    api.approveSkillDraft.mockResolvedValue(
      skill({ id: 'd1', label: '품의 점검' }),
    );
    await openDraft();
    screen.getByText('품의 방');
    screen.getByText(/황정민 대리/);
    screen.getByText(/대외비을\(를\) 추천합니다/);
    expect(button('승인').disabled).toBe(true);
    type('보이는 이름', ' 품의 점검 ');
    fireEvent.click(field('대외비'));
    review();
    click('승인');
    await screen.findByText(
      '"품의 점검"을(를) 승인했어요. 영업에 붙였습니다. 다음 답변부터 쓰입니다.',
    );
    expect(document.activeElement?.textContent).toContain('승인했어요');
    expect(api.approveSkillDraft).toHaveBeenCalledWith('acme', 'd1', {
      requestId: expect.any(String),
      expectedNodeId: 'sales',
      expectedVersion: 1,
      grade: 'INTERNAL',
      label: '품의 점검',
      description: '예산을 물으면 쓴다',
      body: '표를 본다.',
    });
    await waitFor(() =>
      expect(screen.queryByText(/승인을 기다리는 초안/)).toBeNull(),
    );
  });

  it('이유를 적어야 반려할 수 있다', async () => {
    detail({}, { state: 'DELETED', title: null });
    api.rejectSkillDraft.mockResolvedValue(undefined);
    await openDraft();
    screen.getByText('삭제된 방');
    click('반려');
    expect(
      dialog().getByRole<HTMLButtonElement>('button', { name: '반려' })
        .disabled,
    ).toBe(true);
    fireEvent.change(dialog().getByLabelText('이유(필수)'), {
      target: { value: '이미 있다' },
    });
    review();
    submit('반려');
    await screen.findByText('"품의 확인" 초안을 반려했어요.');
    expect(api.rejectSkillDraft).toHaveBeenCalledWith(
      'acme',
      'd1',
      expect.any(String),
      '이미 있다',
    );
  });

  it('꺼진 조직의 초안은 승인할 수 없고, 옮기면 고치던 글을 둔 채 승인할 수 있다', async () => {
    detail(
      { nodeId: 'closed' },
      { state: 'HIDDEN', title: null },
      { nodeName: '옛 팀', nodeActive: false },
    );
    api.moveKnowledgeSkill.mockResolvedValue(drafted({ nodeId: 'dev' }));
    await openDraft({ nodeId: 'closed', nodeName: '옛 팀', nodeActive: false });
    screen.getByText('볼 수 없는 방');
    screen.getByText(/이 조직은 꺼져 있어 승인할 수 없습니다/);
    type('본문', '고친 글');
    fireEvent.click(field('일반'));
    expect(button('승인').disabled).toBe(true);
    click('옮기기');
    expect(dialog().getByText('지금 조직').nextSibling?.textContent).toBe(
      '옛 팀',
    );
    fireEvent.click(dialog().getByRole('button', { name: /개발/ }));
    submit('옮기기');
    await screen.findByText('개발(으)로 옮겼어요.');
    expect(api.moveKnowledgeSkill).toHaveBeenCalledWith(
      'acme',
      'd1',
      expect.any(String),
      'dev',
      'DRAFT',
    );
    expect(field('본문').value).toBe('고친 글');
    expect(button('승인').disabled).toBe(false);
  });

  it('승인이 거절되면 지금 조직을 다시 읽어 보이고, 고치던 글은 둔다', async () => {
    detail();
    api.approveSkillDraft
      .mockRejectedValueOnce(
        new RbacApiError(409, '옮겨졌어요', 'SKILL_DRAFT_MOVED'),
      )
      .mockResolvedValueOnce(skill({ id: 'd1', nodeId: 'common' }));
    await openDraft();
    type('본문', '고친 글');
    fireEvent.click(field('일반'));
    detail({ nodeId: 'common' }, undefined, { nodeName: '공통 조직' });
    click('승인');
    await screen.findByText('옮겨졌어요');
    await waitFor(() => expect(field('기밀').disabled).toBe(true));
    expect(field('본문').value).toBe('고친 글');
    await waitFor(() => expect(button('승인').disabled).toBe(false));
    click('승인');
    dialog().getByText('이 스킬은 모든 협업방에서 쓰입니다');
    submit('승인');
    await screen.findByText(/승인했어요. 공통 조직에 붙였습니다/);
    expect(api.approveSkillDraft.mock.calls[1][2]).toMatchObject({
      expectedNodeId: 'common',
    });
  });

  it('응답을 못 받은 승인은 초안을 다시 읽지 못해도 같은 요청으로 다시 보내고, 답이 말하는 조직을 알린다', async () => {
    detail();
    api.approveSkillDraft.mockRejectedValueOnce(offline());
    await openDraft();
    fireEvent.click(field('일반'));
    api.fetchSkillDraft.mockRejectedValue(
      new RbacApiError(409, '상태', 'SKILL_STATE_CONFLICT'),
    );
    click('승인');
    await screen.findByText(/저장됐는지 확인하지 못했어요/);
    expect(api.fetchSkillDraft).toHaveBeenCalledTimes(2);
    expect(screen.queryByText(/다른 관리자가 먼저/)).toBeNull();
    api.approveSkillDraft.mockResolvedValueOnce(
      skill({ id: 'd1', nodeId: 'dev' }),
    );
    await waitFor(() => expect(button('승인').disabled).toBe(false));
    click('승인');
    await screen.findByText(/승인했어요. 개발에 붙였습니다/);
    const [first, second] = api.approveSkillDraft.mock.calls;
    expect(second[2]).toEqual(first[2]);
  });

  it('이미 그 조직에 있거나 응답을 잃은 이동이 들어가 있으면 그렇다고 알린다', async () => {
    for (const reason of [
      new RbacApiError(409, '이미 있어요', 'SKILL_ALREADY_THERE'),
      offline(),
    ]) {
      detail();
      api.moveKnowledgeSkill.mockRejectedValueOnce(reason);
      await openDraft();
      click('옮기기');
      fireEvent.click(dialog().getByRole('button', { name: /개발/ }));
      detail({ nodeId: 'dev' }, undefined, { nodeName: '개발' });
      submit('옮기기');
      await screen.findByText('초안이 이미 개발에 있어요.');
      expect(screen.queryByRole('alertdialog')).toBeNull();
      expect(screen.queryByText(/먼저 승인했거나|이미 있어요$/)).toBeNull();
      cleanup();
    }
  });

  it('이미 처리된 초안을 열었다가 닫으면 목록에서 빠진다', async () => {
    review({ drafts: [item] });
    render(<Screen />);
    fireEvent.click(
      await screen.findByRole('button', { name: '승인을 기다리는 초안 1건' }),
    );
    api.fetchSkillDraft.mockRejectedValue(
      new RbacApiError(409, '상태', 'SKILL_STATE_CONFLICT'),
    );
    click(/^품의 확인/);
    await screen.findByText(/먼저 승인했거나 반려한 초안/);
    review();
    click('닫기');
    await waitFor(() =>
      expect(screen.queryByText(/승인을 기다리는 초안/)).toBeNull(),
    );
  });

  it('트리에 없던 새 조직의 초안이면 꺼졌다고 하지 않고, 트리를 다시 읽어 승인하게 한다', async () => {
    detail({ nodeId: 'new' }, undefined, { nodeName: '새 팀' });
    const read = (more: object[] = []) => ({
      maxFileBytes: 1,
      gradeNames,
      nodes: [...nodes, ...more],
      attention: [],
    });
    let arrive = (_: object) => {};
    tree.fetchKnowledgeNodes.mockResolvedValueOnce(read()).mockReturnValue(
      new Promise((resolve) => {
        arrive = resolve;
      }),
    );
    await openDraft({ nodeId: 'new', nodeName: '새 팀' });
    await screen.findByText(/조직 목록을 다시 읽어야/);
    expect(screen.queryByText(/꺼져 있어/)).toBeNull();
    fireEvent.click(field('일반'));
    expect(button('승인').disabled).toBe(true);
    const reads = api.fetchSkillDraft.mock.calls.length;
    click('다시 조회');
    await waitFor(() =>
      expect(api.fetchSkillDraft).toHaveBeenCalledTimes(reads + 1),
    );
    await act(async () => arrive(read([node('new', '새 팀')])));
    await waitFor(() => expect(button('승인').disabled).toBe(false));
    expect(screen.queryByText(/조직 목록을 다시 읽어야/)).toBeNull();
  });

  it('다시 조회의 늦은 답이 그사이 옮긴 결과를 덮지 않는다', async () => {
    detail({ nodeId: 'new' }, undefined, { nodeName: '새 팀' });
    api.moveKnowledgeSkill.mockResolvedValue(drafted({ nodeId: 'dev' }));
    await openDraft({ nodeId: 'new', nodeName: '새 팀' });
    const before = await api.fetchSkillDraft();
    let arrive = (_: object) => {};
    api.fetchSkillDraft.mockReturnValue(
      new Promise((resolve) => {
        arrive = resolve;
      }),
    );
    click('다시 조회');
    click('옮기기');
    fireEvent.click(dialog().getByRole('button', { name: /개발/ }));
    submit('옮기기');
    await screen.findByText('개발(으)로 옮겼어요.');
    await act(async () => arrive(before));
    expect(screen.getByText('조직').nextSibling?.textContent).toBe('개발');
    expect(screen.queryByText(/조직 목록을 다시 읽어야/)).toBeNull();
  });

  it('다시 읽어도 없는 조직이면 되풀이해 읽지 않고, 목록에는 서버가 준 이름을 보인다', async () => {
    review({ drafts: [{ ...item, nodeId: 'new', nodeName: '새 팀' }] });
    render(<Screen />);
    fireEvent.click(
      await screen.findByRole('button', { name: '승인을 기다리는 초안 1건' }),
    );
    expect(button(/^품의 확인/).textContent).toMatch(/새 팀 · /);
    await waitFor(() =>
      expect(tree.fetchKnowledgeNodes).toHaveBeenCalledTimes(2),
    );
    await act(async () => {});
    expect(tree.fetchKnowledgeNodes).toHaveBeenCalledTimes(2);
  });

  it('다른 관리자가 먼저 처리했으면 이유를 보이고 글을 두며, 닫기 전에 묻는다', async () => {
    detail();
    api.approveSkillDraft.mockRejectedValue(
      new RbacApiError(409, '상태', 'SKILL_STATE_CONFLICT'),
    );
    await openDraft();
    type('본문', '고친 글');
    fireEvent.click(field('일반'));
    click('승인');
    await screen.findByText(/다른 관리자가 먼저 승인했거나 반려한 초안/);
    expect(field('본문').value).toBe('고친 글');
    ask.mockReturnValue(false);
    click('닫기');
    expect(ask).toHaveBeenCalledTimes(1);
    expect(field('본문').value).toBe('고친 글');
    ask.mockReturnValue(true);
    click('닫기');
    await screen.findByText(/조직을 고르면/);
  });

  it('모든 협업방에서 쓰이는 조직이면 기밀을 고를 수 없고 한 번 더 묻는다', async () => {
    detail({ nodeId: 'common' }, undefined, { nodeName: '공통 조직' });
    api.approveSkillDraft.mockResolvedValue(
      skill({ grading: grading({ judged: 'PENDING', blocked: 'JUDGING' }) }),
    );
    await openDraft({ nodeId: 'common', nodeName: '공통 조직' });
    expect(field('기밀').disabled).toBe(true);
    fireEvent.click(field('일반'));
    click('승인');
    dialog().getByText('이 스킬은 모든 협업방에서 쓰입니다');
    expect(api.approveSkillDraft).not.toHaveBeenCalled();
    submit('승인');
    await screen.findByText(/AI의 등급 판정이 끝나야 쓰입니다/);
  });

  it('초안을 닫으면 앞서 눌러 온 스킬로 초점이 가지 않는다', async () => {
    detail();
    review({
      drafts: [item],
      attention: [
        { skillId: 's1', nodeId: 'sales', label: '예산 검토', kind: 'RAISED' },
      ],
    });
    render(<Screen />);
    fireEvent.click(
      await screen.findByRole('button', { name: '확인할 것 1건' }),
    );
    click(/영업 · AI가 고른 등급보다/);
    await waitFor(() =>
      expect(document.activeElement?.id).toBe('knowledge-skill-s1'),
    );
    click('승인을 기다리는 초안 1건');
    click(/^품의 확인/);
    await screen.findByRole('heading', { name: /스킬 초안 확인/ });
    const reads = api.listKnowledgeSkills.mock.calls.length;
    click('닫기');
    await waitFor(() =>
      expect(api.listKnowledgeSkills.mock.calls.length).toBeGreaterThan(reads),
    );
    await screen.findByRole('button', { name: '고치기' });
    expect(document.activeElement?.id).not.toBe('knowledge-skill-s1');
  });

  it('초안의 기록을 사람 말로 보인다', async () => {
    const event = (seq: number, action: string, values: object) => ({
      seq,
      action,
      actorName: '황정민 대리',
      source: null,
      reason: null,
      before: null,
      after: null,
      createdAt: '2026-12-28T00:00:00Z',
      ...values,
    });
    api.listSkillHistory.mockResolvedValue([
      event(3, 'REJECTED', { reason: '이미 있다' }),
      event(2, 'APPROVED', {
        before: { version: 1 },
        after: { version: 2, grade: 'INTERNAL' },
      }),
      event(1, 'DRAFTED', { after: { nodeId: 'sales', agents: ['fin'] } }),
    ]);
    await open();
    click('버전과 이력');
    const history = await screen.findByRole('list', { name: '변경 이력' });
    expect(history.textContent).toContain('초안을 반려함 · 이유: 이미 있다');
    expect(history.textContent).toContain(
      '초안을 승인함(대외비 · 글을 고침 v1 → v2)',
    );
    expect(history.textContent).toContain('협업방에서 초안을 만듦(영업 · FIN)');
  });
});
