// @vitest-environment jsdom
/********************************************************
 파일명 : knowledge-audit.test.tsx (components/permissions)
 설 명 : 지식 감사 화면(이슈 #546) — 거르기와 이어 읽기, 먼저 볼 것, [확인함], [이 변경 되돌리기], 내용 보기, [재확인 필요], 무결성 검사의 경고.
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
import { afterEach, beforeEach, expect, it, vi } from 'vitest';

import type { AuditChange, AuditVerification } from '@/lib/api/knowledge-audit';
import { RbacApiError } from '@/lib/api/rbac-management';
import { KnowledgeAudit } from './knowledge-audit';

const api = vi.hoisted(() => ({
  fetchAuditTenants: vi.fn(),
  fetchAuditOptions: vi.fn(),
  fetchAuditChanges: vi.fn(),
  fetchAuditContent: vi.fn(),
  downloadAuditOriginal: vi.fn(),
  reviewAuditChange: vi.fn(),
  revertAuditChange: vi.fn(),
  fetchAuditRecheck: vi.fn(),
  fetchAuditVerification: vi.fn(),
  startAuditVerification: vi.fn(),
}));
vi.mock('@/lib/api/knowledge-audit', () => api);
vi.mock('@/components/sidebar-toggle', () => ({ SidebarToggle: () => null }));

const change = (seq: number, more: Partial<AuditChange> = {}): AuditChange => ({
  seq,
  kind: 'FOLDER',
  title: `문서${seq}`,
  nodeId: 'top',
  gradeOf: null,
  action: 'REGISTERED',
  actorName: '황정민 대리',
  source: null,
  reason: null,
  reasonHidden: false,
  before: null,
  after: { version: 1 },
  createdAt: '2026-12-01T00:00:00Z',
  signals: [],
  reviews: [],
  review: 'REVIEWABLE',
  openable: true,
  revert: 'AVAILABLE',
  memoryPlace: null,
  ...more,
});
const clean: AuditVerification = {
  running: false,
  checkedAt: '2026-12-01T00:00:00Z',
  lastSeq: 9,
  breakCount: 0,
  breaks: [],
};
/** 목록마다 다른 답. */
const pages = (attention: AuditChange[], recent: AuditChange[]) =>
  api.fetchAuditChanges.mockImplementation(
    async (_tenant: string, _filter: unknown, first: boolean) => ({
      items: first ? attention : recent,
      next: null,
    }),
  );
const list = (name: string) => screen.getByRole('list', { name });
const titles = (name: string) =>
  within(list(name))
    .queryAllByText(/^서류철 "/)
    .map((each) => each.textContent);

beforeEach(() => {
  for (const mock of Object.values(api)) mock.mockReset();
  api.fetchAuditTenants.mockResolvedValue({
    manages: false,
    tenants: [
      { key: 'acme', name: '에이스' },
      { key: 'beta', name: '베타' },
    ],
  });
  api.fetchAuditOptions.mockResolvedValue({
    nodes: [{ id: 'top', parentId: null, name: '경영본부', active: true }],
    people: [{ id: 'p1', name: '황정민 대리' }],
    gradeNames: { NORMAL: '일반', INTERNAL: '대외비', SECRET: '기밀' },
  });
  api.fetchAuditVerification.mockResolvedValue(clean);
  api.fetchAuditRecheck.mockResolvedValue({ total: 0, items: [] });
  pages([], []);
});
afterEach(() => {
  cleanup();
  vi.useRealTimers();
});

it('위험 신호가 있는 것을 앞에 모으고, 확인하면 빠지며 그 줄에 확인한 사람이 보인다', async () => {
  const risky = change(3, { signals: ['WIDE_SCOPE', 'BURST'] });
  pages([risky], [change(4), risky]);
  api.reviewAuditChange.mockResolvedValue({
    ...risky,
    review: 'REVIEWED',
    reviews: [{ name: '감사자', at: '2026-12-02T00:00:00Z' }],
  });
  render(<KnowledgeAudit />);
  await screen.findAllByText('범위가 넓음');
  within(list('먼저 볼 것')).getByText('짧은 시간에 많이 바꿈');
  expect(titles('모든 변경')).toEqual([
    '서류철 "문서4" 등록',
    '서류철 "문서3" 등록',
  ]);

  const button = within(list('먼저 볼 것')).getByRole('button', {
    name: /확인함/,
  });
  button.focus();
  fireEvent.click(button);
  await screen.findByText('먼저 볼 것이 없습니다.');
  // 눌렀던 단추가 사라졌으므로 초점은 목록으로 가고, 남겼다고 알린다.
  const section = screen.getByRole('region', { name: '먼저 볼 것 목록' });
  expect(document.activeElement).toBe(section);
  expect(within(section).getByRole('status').textContent).toBe(
    '확인했다고 남겼어요: 기록 3번',
  );
  expect(api.reviewAuditChange).toHaveBeenCalledWith('acme', 3);
  within(list('모든 변경')).getByText(/확인한 사람: 감사자/);
  expect(screen.queryByRole('button', { name: /기록 3번.*확인함/ })).toBeNull();
});

it('확인하는 사이 다른 칸으로 옮긴 초점은 뺏지 않는다', async () => {
  pages([], [change(3)]);
  let answer: (value: AuditChange) => void = () => undefined;
  api.reviewAuditChange.mockReturnValue(
    new Promise((resolve) => {
      answer = resolve;
    }),
  );
  render(<KnowledgeAudit />);
  fireEvent.click(await screen.findByRole('button', { name: /확인함$/ }));
  screen.getByLabelText('시작일').focus();
  await act(async () => answer(change(3, { review: 'REVIEWED' })));
  screen.getByRole('status');
  expect(document.activeElement).toBe(screen.getByLabelText('시작일'));
});

it('확인하기 전에 떠난 조회가 늦게 와도 확인한 것이 다시 나타나지 않는다', async () => {
  const risky = change(3, { signals: ['WIDE_SCOPE'] });
  pages([risky], [risky]);
  let answer: (value: AuditChange) => void = () => undefined;
  api.reviewAuditChange.mockReturnValue(
    new Promise((resolve) => {
      answer = resolve;
    }),
  );
  render(<KnowledgeAudit />);
  await screen.findAllByText('범위가 넓음');
  fireEvent.click(
    within(list('먼저 볼 것')).getByRole('button', { name: /확인함/ }),
  );
  const late: ((value: unknown) => void)[] = [];
  api.fetchAuditChanges.mockImplementation(
    () => new Promise((resolve) => late.push(resolve)),
  );
  fireEvent.click(screen.getByRole('button', { name: '새로고침' }));
  await waitFor(() => expect(late).toHaveLength(2));
  await act(async () => answer({ ...risky, review: 'REVIEWED' }));
  await act(async () => {
    for (const each of late) each({ items: [risky], next: null });
  });
  expect(titles('먼저 볼 것')).toEqual([]);
  expect(titles('모든 변경')).toEqual(['서류철 "문서3" 등록']);
  expect(screen.queryByRole('button', { name: /확인함$/ })).toBeNull();
});

it('새로고침은 조직과 사람 이름도 다시 읽고, 올 때까지 있던 것을 둔다', async () => {
  pages([], [change(1), change(2, { nodeId: 'new' })]);
  render(<KnowledgeAudit />);
  await screen.findByText(/알 수 없는 조직/);
  let answer: (value: unknown) => void = () => undefined;
  api.fetchAuditOptions.mockReturnValue(
    new Promise((resolve) => {
      answer = resolve;
    }),
  );
  fireEvent.click(screen.getByRole('button', { name: '새로고침' }));
  await screen.findByText(/· 경영본부/);
  await act(async () =>
    answer({
      nodes: [
        { id: 'top', parentId: null, name: '경영본부', active: true },
        { id: 'new', parentId: null, name: '새 조직', active: true },
      ],
      people: [],
      gradeNames: {},
    }),
  );
  screen.getByText(/· 새 조직/);
  expect(screen.queryByText(/알 수 없는 조직/)).toBeNull();
});

it('자기 변경과 확인 기록에는 확인함이 없고, 실패하면 이유를 보이고 줄을 남긴다', async () => {
  pages(
    [],
    [
      change(3, {
        action: 'REVIEWED',
        review: 'NONE',
        openable: false,
        after: { reviewedSeq: 1 },
      }),
      change(2, { review: 'OWN' }),
      change(1),
    ],
  );
  api.reviewAuditChange.mockRejectedValue(new RbacApiError(403, '권한 없음'));
  render(<KnowledgeAudit />);
  await screen.findByText(/내가 바꾼 것이라/);
  const buttons = screen.getAllByRole('button', { name: /확인함$/ });
  expect(buttons).toHaveLength(1);

  fireEvent.click(buttons[0]);
  await screen.findByText('권한 없음');
  expect(titles('모든 변경')).toHaveLength(3);
});

it('거르기는 두 목록에 함께 걸리고, 시스템 변경은 처음에 숨긴다', async () => {
  render(<KnowledgeAudit />);
  await screen.findByText('조건에 맞는 변경이 없습니다.');
  expect(
    screen.getByRole<HTMLInputElement>('checkbox', {
      name: '시스템 변경 숨기기',
    }).checked,
  ).toBe(true);
  api.fetchAuditChanges.mockClear();

  fireEvent.change(screen.getByLabelText('조직'), { target: { value: 'top' } });
  fireEvent.click(screen.getByRole('checkbox', { name: '시스템 변경 숨기기' }));
  await waitFor(() =>
    expect(
      api.fetchAuditChanges.mock.calls
        .slice(-2)
        .map(([, filter, attention]) => [
          filter.nodeId,
          filter.system,
          attention,
        ]),
    ).toEqual([
      ['top', true, true],
      ['top', true, false],
    ]),
  );
});

it('늦게 온 앞 거르기의 답은 버린다', async () => {
  render(<KnowledgeAudit />);
  await screen.findByText('조건에 맞는 변경이 없습니다.');
  const late: ((value: unknown) => void)[] = [];
  api.fetchAuditChanges.mockImplementation(
    () => new Promise((resolve) => late.push(resolve)),
  );
  fireEvent.change(screen.getByLabelText('종류'), {
    target: { value: 'FOLDER' },
  });
  await waitFor(() => expect(late).toHaveLength(2));
  pages([], [change(8)]);
  fireEvent.change(screen.getByLabelText('종류'), { target: { value: '' } });
  await waitFor(() =>
    expect(titles('모든 변경')).toEqual(['서류철 "문서8" 등록']),
  );

  await act(async () => {
    for (const answer of late) answer({ items: [change(1)], next: null });
  });
  expect(titles('모든 변경')).toEqual(['서류철 "문서8" 등록']);
});

it('더 보기는 마지막 순번부터 이어 읽는다', async () => {
  api.fetchAuditChanges.mockImplementation(
    async (_tenant: string, _filter: unknown, first: boolean, before) =>
      first
        ? { items: [], next: null }
        : before === undefined
          ? { items: [change(9)], next: 9 }
          : { items: [change(8)], next: null },
  );
  render(<KnowledgeAudit />);
  fireEvent.click(await screen.findByRole('button', { name: '더 보기' }));
  await waitFor(() => expect(titles('모든 변경')).toHaveLength(2));
  expect(api.fetchAuditChanges.mock.lastCall?.[3]).toBe(9);
  expect(screen.queryByRole('button', { name: '더 보기' })).toBeNull();
});

it('더 보기는 읽는 동안에도 초점을 지키고, 마지막 쪽이면 새로 온 첫 줄로 옮긴다', async () => {
  pages([], []);
  render(<KnowledgeAudit />);
  await screen.findByText('조건에 맞는 변경이 없습니다.');
  const answers: ((value: unknown) => void)[] = [];
  const answer = (value: unknown) => act(async () => answers.shift()?.(value));
  api.fetchAuditChanges.mockImplementation((_tenant, _filter, first, before) =>
    first
      ? Promise.resolve({ items: [], next: null })
      : before === undefined
        ? Promise.resolve({ items: [change(9)], next: 9 })
        : new Promise((resolve, reject) =>
            answers.push((value) =>
              value instanceof Error ? reject(value) : resolve(value),
            ),
          ),
  );
  fireEvent.click(screen.getByRole('button', { name: '새로고침' }));
  const button = await screen.findByRole('button', { name: '더 보기' });
  button.focus();
  fireEvent.click(button);
  await waitFor(() => expect(answers).toHaveLength(1));
  expect(button.getAttribute('aria-disabled')).toBe('true');
  fireEvent.click(button);
  expect(answers).toHaveLength(1);

  // 실패해도 단추가 남아 그 자리에서 다시 누른다.
  await answer(new RbacApiError(500, '잠시 문제가 있어요'));
  screen.getByText('잠시 문제가 있어요');
  expect(document.activeElement).toBe(button);
  fireEvent.click(button);
  await answer({ items: [change(8)], next: 8 });
  expect(titles('모든 변경')).toHaveLength(2);
  expect(document.activeElement).toBe(button);
  expect(button.getAttribute('aria-disabled')).toBe('false');

  fireEvent.click(button);
  await answer({ items: [change(7), change(6)], next: null });
  expect(screen.queryByRole('button', { name: '더 보기' })).toBeNull();
  expect(document.activeElement).toBe(
    screen.getByText('서류철 "문서7" 등록').closest('li'),
  );
});

it('마지막 쪽에 새 줄이 없으면 목록으로 가고, 그사이 옮긴 초점은 뺏지 않는다', async () => {
  let answer: (value: unknown) => void = () => undefined;
  api.fetchAuditChanges.mockImplementation((_tenant, _filter, first, before) =>
    first
      ? Promise.resolve({ items: [], next: null })
      : before === undefined
        ? Promise.resolve({ items: [change(9)], next: 9 })
        : new Promise((resolve) => {
            answer = resolve;
          }),
  );
  render(<KnowledgeAudit />);
  const press = async () => {
    const button = await screen.findByRole('button', { name: '더 보기' });
    button.focus();
    fireEvent.click(button);
  };
  await press();
  await act(async () => answer({ items: [], next: null }));
  expect(document.activeElement).toBe(list('모든 변경'));

  fireEvent.click(screen.getByRole('button', { name: '새로고침' }));
  await press();
  screen.getByLabelText('시작일').focus();
  await act(async () => answer({ items: [change(8)], next: null }));
  expect(document.activeElement).toBe(screen.getByLabelText('시작일'));
});

it('내용은 열 때만 읽고, 고치는 화면으로 가는 길은 관리자에게만 있다', async () => {
  pages([], [change(3, { kind: 'INSTRUCTION', title: 'fin' })]);
  api.fetchAuditContent.mockResolvedValue({
    deleted: false,
    versions: [
      {
        version: 1,
        before: true,
        after: false,
        graded: false,
        current: false,
        text: '',
        file: null,
      },
      {
        version: 2,
        before: false,
        after: true,
        graded: false,
        current: true,
        text: '새 지침',
        file: null,
      },
    ],
  });
  render(<KnowledgeAudit />);
  const open = await screen.findByRole('button', { name: /내용 보기/ });
  expect(api.fetchAuditContent).not.toHaveBeenCalled();
  expect(screen.queryByRole('link', { name: '관리 화면에서 열기' })).toBeNull();
  fireEvent.click(open);
  await screen.findByText('새 지침');
  screen.getByText('v2 · 바꾼 뒤 · 지금 쓰는 버전');
  screen.getByText('비어 있음');
  cleanup();

  api.fetchAuditTenants.mockResolvedValue({
    manages: true,
    tenants: [{ key: 'acme', name: '에이스' }],
  });
  render(<KnowledgeAudit />);
  const link = await screen.findByRole('link', { name: '관리 화면에서 열기' });
  expect(link.getAttribute('href')).toBe(
    '/admin/knowledge?tab=instructions&tenant=acme',
  );
});

const asAdministrator = () =>
  api.fetchAuditTenants.mockResolvedValue({
    manages: true,
    tenants: [{ key: 'acme', name: '에이스' }],
  });

it('이유를 적어 되돌리면 두 목록을 다시 읽고, 되돌렸다고 알린다', async () => {
  asAdministrator();
  const moved = change(3, {
    action: 'NODE_MOVED',
    before: { nodeId: 'top' },
    after: { nodeId: 'gone', revertedSeq: 1 },
    signals: ['BURST'],
  });
  pages([moved], [moved]);
  api.revertAuditChange.mockResolvedValue(undefined);
  render(<KnowledgeAudit />);
  await screen.findAllByText('짧은 시간에 많이 바꿈');
  const button = within(list('먼저 볼 것')).getByRole('button', {
    name: '기록 3번 서류철 "문서3" 옮김 되돌리기',
  });
  button.focus();
  fireEvent.click(button);
  const dialog = within(await screen.findByRole('alertdialog'));
  dialog.getByText('알 수 없는 조직 → 경영본부');
  expect(dialog.queryByText('되돌린 기록')).toBeNull();
  const submit = dialog.getByRole<HTMLButtonElement>('button', {
    name: '되돌리기',
  });
  expect(submit.disabled).toBe(true);
  fireEvent.change(dialog.getByLabelText('이유(필수)'), {
    target: { value: ' 잘못 옮김 ' },
  });
  api.fetchAuditChanges.mockClear();
  pages([], [change(4, { action: 'NODE_MOVED' })]);
  fireEvent.click(submit);

  await screen.findByText('먼저 볼 것이 없습니다.');
  expect(screen.queryByRole('alertdialog')).toBeNull();
  expect(api.fetchAuditChanges).toHaveBeenCalledTimes(2);
  expect(api.revertAuditChange).toHaveBeenCalledWith(
    'acme',
    3,
    expect.any(String),
    '잘못 옮김',
  );
  const section = screen.getByRole('region', { name: '먼저 볼 것 목록' });
  expect(within(section).getByRole('status').textContent).toBe(
    '되돌렸어요: 기록 3번',
  );
  await waitFor(() => expect(document.activeElement).toBe(section));
});

it('답을 못 받으면 같은 요청으로 다시 보내고, 그 뒤에 바뀌었으면 알린다', async () => {
  asAdministrator();
  pages([], [change(3, { action: 'VERSION_REPLACED' })]);
  api.revertAuditChange
    .mockRejectedValueOnce(new TypeError('끊김'))
    .mockRejectedValueOnce(
      new RbacApiError(409, '그 뒤에 다시 바뀜 (추적 ID: t1)'),
    );
  render(<KnowledgeAudit />);
  fireEvent.click(await screen.findByRole('button', { name: /되돌리기$/ }));
  const dialog = within(await screen.findByRole('alertdialog'));
  dialog.getByText(/끝날 때까지 지금 버전을 씁니다/);
  fireEvent.change(dialog.getByLabelText('이유(필수)'), {
    target: { value: '이유' },
  });
  const submit = dialog.getByRole('button', { name: '되돌리기' });
  fireEvent.click(submit);
  await dialog.findByText(/되돌렸는지 알 수 없어요/);
  fireEvent.click(submit);
  await dialog.findByText('그 뒤에 다시 바뀜 (추적 ID: t1)');
  const [first, second] = api.revertAuditChange.mock.calls;
  expect(second).toEqual(first);

  // 보이던 목록이 옛것이므로 창을 닫으면 다시 읽는다.
  pages([], [change(3, { revert: 'CHANGED' })]);
  fireEvent.click(dialog.getByRole('button', { name: '취소' }));
  await screen.findByText('그 뒤에 다시 바뀌어 되돌릴 수 없습니다.');
  expect(screen.queryByRole('alertdialog')).toBeNull();
  const section = screen.getByRole('region', { name: '모든 변경 목록' });
  expect(within(section).getByRole('status').textContent).toBe(
    '목록을 다시 읽었어요.',
  );
  await waitFor(() => expect(document.activeElement).toBe(section));
});

it('되돌릴 수 없으면 단추 대신 이유를 보이고, 감사자에게는 둘 다 없다', async () => {
  const rows = [
    change(4, { revert: 'DELETED' }),
    change(3, { revert: 'NONE', action: 'REVIEWED' }),
    change(2, { revert: 'LATER' as never }),
  ];
  pages([], [change(5), ...rows]);
  render(<KnowledgeAudit />);
  await screen.findAllByRole('button', { name: /확인함$/ });
  expect(screen.queryByRole('button', { name: /되돌리기$/ })).toBeNull();
  expect(screen.queryByText(/되돌릴 수 없/)).toBeNull();
  cleanup();

  asAdministrator();
  pages([], rows);
  render(<KnowledgeAudit />);
  await screen.findByText('삭제되어 되돌릴 수 없습니다.');
  screen.getByText('여기서 되돌릴 수 없는 변경입니다.');
  expect(screen.getAllByText(/되돌릴 수 없/)).toHaveLength(2);
  expect(screen.queryByRole('button', { name: /되돌리기$/ })).toBeNull();
});

it('스킬은 스킬 탭으로 이어지고, 승인하지 않은 초안은 글이 없다고 보인다', async () => {
  asAdministrator();
  pages(
    [],
    [
      change(4, { kind: 'GRADE', gradeOf: 'SKILL', title: '주간 보고' }),
      change(3, { kind: 'SKILL', title: '주간 보고', action: 'NODE_MOVED' }),
    ],
  );
  api.fetchAuditContent.mockResolvedValue({ deleted: false, versions: [] });
  render(<KnowledgeAudit />);
  const links = await screen.findAllByRole('link', {
    name: '관리 화면에서 열기',
  });
  expect(links.map((link) => link.getAttribute('href'))).toEqual(
    Array(2).fill('/admin/knowledge?tab=skills&tenant=acme'),
  );
  for (const open of screen.getAllByRole('button', { name: /내용 보기/ }))
    fireEvent.click(open);
  expect(
    await screen.findAllByText('승인하지 않은 초안이라 글을 보이지 않습니다.'),
  ).toHaveLength(2);
});

it('서류철의 등급을 바꾼 기록은 이름을 보이고 서류철 탭으로 이어진다', async () => {
  api.fetchAuditTenants.mockResolvedValue({
    manages: true,
    tenants: [{ key: 'acme', name: '에이스' }],
  });
  pages(
    [],
    [
      change(3, {
        kind: 'GRADE',
        title: '급여 기준',
        action: 'LOWERED',
        reason: '공개된 자료',
        before: { of: 'KNOWLEDGE_DOCUMENT', grade: 'SECRET' },
        after: { of: 'KNOWLEDGE_DOCUMENT', grade: 'NORMAL' },
      }),
    ],
  );
  render(<KnowledgeAudit />);
  await screen.findByText('서류철 "급여 기준"의 등급 낮춤');
  screen.getByText('기밀 → 일반');
  screen.getByText('공개된 자료');
  expect(
    screen
      .getByRole('link', { name: '관리 화면에서 열기' })
      .getAttribute('href'),
  ).toBe('/admin/knowledge?tab=documents&tenant=acme');
});

it('서류철의 등급 기록은 등급을 바꾼 버전을 지금 버전보다 먼저 보인다', async () => {
  pages([], [change(3, { kind: 'GRADE', action: 'LOWERED' })]);
  const version = { before: false, after: false, text: null };
  api.fetchAuditContent.mockResolvedValue({
    deleted: false,
    versions: [
      {
        ...version,
        version: 1,
        graded: true,
        current: false,
        file: { id: 'v1', name: '옛.txt', size: 10 },
      },
      {
        ...version,
        version: 2,
        graded: false,
        current: true,
        file: { id: 'v2', name: '새.txt', size: 10 },
      },
    ],
  });
  render(<KnowledgeAudit />);
  fireEvent.click(await screen.findByRole('button', { name: /내용 보기/ }));
  await screen.findByText(/옛.txt/);
  expect(
    screen
      .getAllByRole('heading', { level: 3 })
      .map((each) => each.textContent)
      .filter((text) => text?.startsWith('v')),
  ).toEqual(['v1 · 등급을 바꾼 버전', 'v2 · 지금 쓰는 버전']);
});

it('방 문서의 등급을 바꾼 이유는 있다는 것만 보인다', async () => {
  const room = {
    kind: 'GRADE',
    title: null,
    action: 'RAISED',
    openable: false,
  };
  pages(
    [],
    [
      change(4, { ...room, reasonHidden: true }),
      change(3, { ...room, reasonHidden: false }),
    ],
  );
  render(<KnowledgeAudit />);
  await screen.findAllByText('방 문서의 등급 올림');
  expect(screen.getAllByText('방 안의 글이라 보이지 않습니다.')).toHaveLength(
    1,
  );
  expect(screen.getAllByText('이유')).toHaveLength(1);
});

it('스킬의 등급과 초안의 반려는 스킬의 것으로 이유와 함께 보인다', async () => {
  const skill = { title: '주간 보고', openable: false };
  pages(
    [],
    [
      change(4, {
        ...skill,
        kind: 'GRADE',
        gradeOf: 'SKILL',
        action: 'LOWERED',
        reason: '공개된 양식',
      }),
      change(3, {
        ...skill,
        kind: 'SKILL',
        action: 'REJECTED',
        reason: '이미 있는 스킬',
      }),
    ],
  );
  render(<KnowledgeAudit />);
  await screen.findByText('스킬 "주간 보고"의 등급 낮춤');
  screen.getByText('공개된 양식');
  screen.getByText('스킬 "주간 보고" 초안을 반려함');
  screen.getByText('이미 있는 스킬');
  expect(screen.queryByText(/방 문서|방 안의 글/)).toBeNull();
});

it('삭제된 서류철은 내용이 삭제됐다고 보인다', async () => {
  pages([], [change(3)]);
  api.fetchAuditContent.mockResolvedValue({ deleted: true, versions: [] });
  render(<KnowledgeAudit />);
  fireEvent.click(await screen.findByRole('button', { name: /내용 보기/ }));
  await screen.findByText('내용이 삭제됨');
});

it('저장한 지침이 없으면 문서 처리가 아니라 지침이 없다고 보인다', async () => {
  pages(
    [],
    [change(3, { kind: 'INSTRUCTION', title: 'fin', action: 'ROLE_CHANGED' })],
  );
  api.fetchAuditContent.mockResolvedValue({ deleted: false, versions: [] });
  render(<KnowledgeAudit />);
  fireEvent.click(await screen.findByRole('button', { name: /내용 보기/ }));
  await screen.findByText('저장한 지침이 없습니다.');
});

it('재확인이 필요한 것을 확인하면 목록에서 빠진다', async () => {
  const item = {
    kind: 'FOLDER',
    nodeId: 'top',
    checkedAt: '2025-01-01T00:00:00Z',
    changedBy: '황정민 대리',
    source: null,
  };
  api.fetchAuditRecheck.mockResolvedValue({
    total: 3,
    items: [
      {
        ...item,
        kind: 'INSTRUCTION',
        nodeId: null,
        seq: 4,
        title: 'fin',
        changedBy: null,
        source: 'IMPORT',
        review: 'REVIEWABLE',
      },
      { ...item, seq: 5, title: '예산', review: 'REVIEWABLE' },
      { ...item, seq: 6, title: '출장', review: 'OWN' },
    ],
  });
  api.reviewAuditChange.mockResolvedValue(change(5));
  render(<KnowledgeAudit />);
  fireEvent.click(await screen.findByRole('tab', { name: '재확인 필요' }));
  const button = await screen.findByRole('button', {
    name: '서류철 "예산" 확인함',
  });
  screen.getByText(/마지막으로 바꾼 사람: 시스템\(설치 파일\)/);
  button.focus();
  fireEvent.click(button);
  await waitFor(() => expect(screen.queryByText('서류철 "예산"')).toBeNull());
  expect(document.activeElement).toBe(
    screen.getByRole('region', { name: '재확인 필요 목록' }),
  );
  expect(screen.getByRole('status').textContent).toContain('서류철 "예산"');
  screen.getByText('서류철 "출장"');
  expect(
    screen.queryByRole('button', { name: '서류철 "출장" 확인함' }),
  ).toBeNull();
});

it('기억은 글 없이 어느 기억인지 보이고, 확인은 관리자만 한다', async () => {
  const item = {
    kind: 'MEMORY',
    title: null,
    nodeId: 'top',
    seq: 7,
    checkedAt: '2025-01-01T00:00:00Z',
    changedBy: '황정민 대리',
    source: null,
    memory: {
      agents: ['fin', 'law'],
      savedAt: '2024-05-01T00:00:00Z',
      uses: 12,
    },
  };
  api.fetchAuditRecheck.mockResolvedValue({
    total: 103,
    items: [{ ...item, review: 'MANAGER' }],
  });
  render(<KnowledgeAudit />);
  fireEvent.click(await screen.findByRole('tab', { name: '재확인 필요' }));
  const row = within(await screen.findByRole('list', { name: '재확인 필요' }));
  await row.findByText(/^기억 · 경영본부 · FIN · LAW · .+ 저장$/);
  screen.getByText(/103건 가운데 1건입니다. 내가 확인할 수 있는 것부터/);
  row.getByText(/답변에 12번 쓰임/);
  row.getByText('내용은 회사 관리자가 [기억] 탭에서 확인합니다.');
  expect(row.queryAllByRole('button')).toEqual([]);
  expect(row.queryByRole('link')).toBeNull();
  cleanup();

  api.fetchAuditTenants.mockResolvedValue({
    manages: true,
    tenants: [{ key: 'acme', name: '에이스' }],
  });
  api.fetchAuditRecheck.mockResolvedValue({
    total: 1,
    items: [{ ...item, review: 'REVIEWABLE' }],
  });
  render(<KnowledgeAudit />);
  fireEvent.click(await screen.findByRole('tab', { name: '재확인 필요' }));
  await screen.findByRole('button', { name: /^기억 · 경영본부.*확인함$/ });
  expect(screen.queryByRole('button', { name: /내용 보기/ })).toBeNull();
  expect(
    screen
      .getByRole('link', { name: '관리 화면에서 열기' })
      .getAttribute('href'),
  ).toBe('/admin/knowledge?tab=memories&tenant=acme&view=confirmed');
});

it('기억은 이유를 묻지 않고, 무엇이 바뀌는지 알린 뒤 바로 되돌린다', async () => {
  api.fetchAuditTenants.mockResolvedValue({
    manages: true,
    tenants: [{ key: 'acme', name: '에이스' }],
  });
  const memory = { kind: 'MEMORY', title: null, openable: false } as const;
  pages(
    [],
    [
      change(9, {
        ...memory,
        action: 'REPLACED',
        before: { status: 'CONFIRMED' },
        after: { status: 'REPLACED', replacedBy: '12345678-aaaa' },
        signals: ['WIDELY_USED', 'OBJECTION_OPEN'],
      }),
      change(8, {
        ...memory,
        action: 'CREATED',
        revert: 'TOGETHER',
        memoryPlace: 'CONFIRMED',
      }),
      change(7, {
        ...memory,
        action: 'OBJECTION_ACCEPTED',
        revert: 'OBJECTION_CLOSED',
        memoryPlace: 'ENDED',
      }),
      change(6, { ...memory, action: 'RESTORED', revert: 'REVIVED' }),
      change(5, {
        ...memory,
        action: 'AGENTS_CHANGED',
        before: { agents: ['fin'] },
        after: { agents: ['fin', 'law'] },
      }),
    ],
  );
  render(<KnowledgeAudit />);
  await screen.findByText('기억이 많이 쓰임');
  screen.getByText('이의 요청이 열려 있음');
  screen.getByText(/함께 바뀐 기록입니다/);
  screen.getByText(/같은 기억의 “취소” 또는 “다른 기억으로 대체” 기록에서/);
  screen.getByText(/취소되거나 삭제되어 다시 쓰인 기록입니다/);
  const link = '/admin/knowledge?tab=memories&tenant=acme';
  expect(
    screen
      .getAllByRole('link', { name: '관리 화면에서 열기' })
      .map((each) => each.getAttribute('href')),
  ).toEqual([link, `${link}&view=confirmed`, `${link}&view=ended`, link, link]);
  fireEvent.click(
    screen.getByRole('button', { name: /전문가 표시 변경 되돌리기/ }),
  );
  within(await screen.findByRole('alertdialog')).getByText(
    /^바꾸기 전의 전문가가 다시 씁니다\./,
  );
  fireEvent.click(
    within(screen.getByRole('alertdialog')).getByRole('button', {
      name: '취소',
    }),
  );
  fireEvent.click(
    screen.getByRole('button', { name: /다른 기억으로 대체 되돌리기/ }),
  );
  const dialog = within(await screen.findByRole('alertdialog'));
  dialog.getByText('대체됨 → 확정');
  dialog.getByText(/지금 대신 쓰는 기억은 쓰지 않습니다/);
  dialog.getByText(/기억은 되돌린 이유를 기록에 남기지 않아요/);
  expect(dialog.queryByRole('textbox')).toBeNull();
  expect(dialog.queryByText(/새 버전을 만듭니다/)).toBeNull();
  fireEvent.click(dialog.getByRole('button', { name: '되돌리기' }));
  await waitFor(() =>
    expect(api.revertAuditChange).toHaveBeenCalledExactlyOnceWith(
      'acme',
      9,
      expect.any(String),
      undefined,
    ),
  );
});

it('기록이 어긋났으면 탭을 바꿔도 경고가 남고, 회사를 바꾸면 그 회사의 결과를 보인다', async () => {
  api.fetchAuditVerification.mockImplementation(async (tenant: string) =>
    tenant === 'acme'
      ? {
          ...clean,
          breakCount: 7,
          breaks: [1, 2, 3, 4, 5, 6].map((seq) => ({
            seq,
            kind: 'RECORD_CHANGED',
          })),
        }
      : clean,
  );
  render(<KnowledgeAudit />);
  const alert = await screen.findByRole('alert');
  expect(alert.textContent).toContain('7곳 어긋났습니다');
  expect(alert.textContent).toContain('기록 1번: 기록의 내용이 바뀌었음');
  expect(alert.textContent).toContain('외 2곳');
  fireEvent.click(screen.getByRole('tab', { name: '재확인 필요' }));
  screen.getByRole('alert');

  fireEvent.change(screen.getByLabelText(/회사/), {
    target: { value: 'beta' },
  });
  await screen.findByText(/· 정상/);
  expect(screen.queryByRole('alert')).toBeNull();
});

it('검사가 끝날 때까지 다시 읽고, 결과가 새로 없으면 끝내지 못했다고 알린다', async () => {
  render(<KnowledgeAudit />);
  const button = await screen.findByRole('button', { name: '무결성 검사' });
  await waitFor(() => expect(button).toHaveProperty('disabled', false));
  vi.useFakeTimers();
  api.startAuditVerification.mockResolvedValue({ ...clean, running: true });
  api.fetchAuditVerification.mockResolvedValue({ ...clean, running: true });
  const passes = (ms: number) =>
    act(async () => {
      await vi.advanceTimersByTimeAsync(ms);
    });
  fireEvent.click(button);
  await passes(0);
  expect(button.textContent).toBe('검사 중…');
  await passes(3_000);
  expect(button.textContent).toBe('검사 중…');
  api.fetchAuditVerification.mockResolvedValue({
    ...clean,
    checkedAt: '2026-12-05T00:00:00Z',
    lastSeq: 12,
  });
  await passes(3_000);
  screen.getByText(/기록 12건 · 정상/);
  expect(screen.queryByRole('alert')).toBeNull();

  api.startAuditVerification.mockResolvedValue({
    ...clean,
    checkedAt: '2026-12-05T00:00:00Z',
  });
  fireEvent.click(button);
  await passes(0);
  expect(screen.getByRole('alert').textContent).toContain(
    '검사를 끝내지 못했어요',
  );
});

it('검사가 막 끝나는 순간에 읽어도 끝내지 못했다고 하지 않는다', async () => {
  render(<KnowledgeAudit />);
  const button = await screen.findByRole('button', { name: '무결성 검사' });
  await waitFor(() => expect(button).toHaveProperty('disabled', false));
  vi.useFakeTimers();
  // 서버가 "도는 중"을 본 뒤에 결과가 저장됐다.
  const saved = { ...clean, checkedAt: '2026-12-05T00:00:00Z' };
  api.startAuditVerification.mockResolvedValue({ ...saved, running: true });
  api.fetchAuditVerification.mockResolvedValue(saved);
  fireEvent.click(button);
  await act(async () => {
    await vi.advanceTimersByTimeAsync(0);
  });
  expect(button.textContent).toBe('검사 중…');
  await act(async () => {
    await vi.advanceTimersByTimeAsync(3_000);
  });
  expect(button.textContent).toBe('무결성 검사');
  expect(screen.queryByRole('alert')).toBeNull();
});

it('새로고침은 검사 결과도 다시 읽어, 매시간 검사가 찾은 어긋남을 보인다', async () => {
  render(<KnowledgeAudit />);
  await screen.findByText(/· 정상/);
  api.fetchAuditVerification.mockResolvedValue({
    ...clean,
    checkedAt: '2026-12-01T01:00:00Z',
    breakCount: 1,
    breaks: [{ seq: 4, kind: 'RECORD_MISSING' }],
  });
  fireEvent.click(await screen.findByRole('button', { name: '새로고침' }));
  screen.getByText(/· 정상/);
  expect((await screen.findByRole('alert')).textContent).toContain(
    '기록 4번: 기록이 빠졌음',
  );
});

it('검사를 시작하는 사이의 새로고침이 끝내지 못했다고 하지 않는다', async () => {
  render(<KnowledgeAudit />);
  await screen.findByText(/· 정상/);
  const refresh = await screen.findByRole('button', { name: '새로고침' });
  const button = screen.getByRole('button', { name: '무결성 검사' });
  let late: (value: AuditVerification) => void = () => undefined;
  let started: (value: AuditVerification) => void = () => undefined;
  api.fetchAuditVerification.mockReturnValue(
    new Promise((resolve) => {
      late = resolve;
    }),
  );
  api.startAuditVerification.mockReturnValue(
    new Promise((resolve) => {
      started = resolve;
    }),
  );
  fireEvent.click(refresh);
  fireEvent.click(button);
  const asked = api.fetchAuditVerification.mock.calls.length;
  fireEvent.click(refresh);
  expect(api.fetchAuditVerification).toHaveBeenCalledTimes(asked);
  await act(async () => started({ ...clean, running: true }));
  await act(async () => late(clean));
  expect(button.textContent).toBe('검사 중…');
  expect(screen.queryByRole('alert')).toBeNull();
});

it('검사를 시작하지 못하면 이유를 남긴 채 결과를 다시 읽는다', async () => {
  render(<KnowledgeAudit />);
  await screen.findByText(/· 정상/);
  const refresh = await screen.findByRole('button', { name: '새로고침' });
  const broken = {
    ...clean,
    checkedAt: '2026-12-01T01:00:00Z',
    breakCount: 1,
    breaks: [{ seq: 4, kind: 'RECORD_MISSING' }],
  };
  // 새로고침의 답은 단추를 누른 뒤에 와서 버려진다.
  let late: (value: AuditVerification) => void = () => undefined;
  api.fetchAuditVerification
    .mockReturnValueOnce(
      new Promise((resolve) => {
        late = resolve;
      }),
    )
    .mockResolvedValue(broken);
  api.startAuditVerification.mockRejectedValue(
    new RbacApiError(500, '시작하지 못함'),
  );
  fireEvent.click(refresh);
  fireEvent.click(screen.getByRole('button', { name: '무결성 검사' }));
  await screen.findByText(/기록 4번: 기록이 빠졌음/);
  await act(async () => late(broken));
  screen.getByText('시작하지 못함');
});

it('감사자도 관리자도 아니면 이유만 보인다', async () => {
  api.fetchAuditTenants.mockRejectedValue(new RbacApiError(403, '권한 없음'));
  render(<KnowledgeAudit />);
  await screen.findByText(/권한 없음/);
  expect(screen.queryByRole('tab')).toBeNull();
  expect(api.fetchAuditChanges).not.toHaveBeenCalled();
});
