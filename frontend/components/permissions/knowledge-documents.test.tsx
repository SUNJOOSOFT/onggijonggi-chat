// @vitest-environment jsdom
/********************************************************
 파일명 : knowledge-documents.test.tsx (components/permissions)
 설 명 : [서류철] 탭(이슈 #538) — 조직 트리와 목록, 늦게 온 응답, 처리 중 다시 읽기, 등록·교체·표시·등급(이슈 #545)·이동·삭제와 확인 창, 응답을
 못 받은 요청의 재전송, 버전과 이력을 본다.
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
import { toast } from 'sonner';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import type {
  KnowledgeAttention,
  KnowledgeDocument,
  KnowledgeGrading,
  KnowledgeMark,
  KnowledgeVersion,
} from '@/lib/api/knowledge';
import { RbacApiError } from '@/lib/api/rbac-management';
import { KnowledgeDocuments } from './knowledge-documents';

const api = vi.hoisted(() => ({
  fetchKnowledgeNodes: vi.fn(),
  listKnowledgeDocuments: vi.fn(),
  registerKnowledgeDocument: vi.fn(),
  replaceKnowledgeDocument: vi.fn(),
  reprocessKnowledgeVersion: vi.fn(),
  changeKnowledgeAgents: vi.fn(),
  changeKnowledgeGrade: vi.fn(),
  moveKnowledgeDocument: vi.fn(),
  deleteKnowledgeDocument: vi.fn(),
  listKnowledgeVersions: vi.fn(),
  listKnowledgeHistory: vi.fn(),
}));
vi.mock('@/lib/api/knowledge', () => api);
vi.mock('sonner', () => ({ toast: { error: vi.fn() } }));

const node = (id: string, name: string, parentId: string | null = null) => ({
  id,
  name,
  parentId,
  common: id === 'common',
  documentCount: 0,
  skillCount: 0,
});
const version = (
  seq: number,
  status: KnowledgeVersion['status'] = 'READY',
  error: string | null = null,
): KnowledgeVersion => ({
  id: `v${seq}`,
  seq,
  fileName: `규정${seq}.pdf`,
  fileSize: 1,
  status,
  error,
  userName: '황정민 대리',
  createdAt: '2026-12-28T00:00:00Z',
});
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
const GRADE_NAMES = { NORMAL: '공개', INTERNAL: '사내용', SECRET: '극비' };
/** 조직 목록 응답에서 조직 말고 늘 있는 것. */
const rest: {
  gradeNames: typeof GRADE_NAMES;
  attention: KnowledgeAttention[];
} = { gradeNames: GRADE_NAMES, attention: [] };
const item = (
  overrides: Partial<KnowledgeDocument> = {},
): KnowledgeDocument => ({
  id: 'd1',
  nodeId: 'sales',
  title: '예산 규정',
  agents: ['common'],
  category: '기타',
  grading: grading(),
  current: version(2),
  latest: version(2),
  createdAt: '2026-12-28T00:00:00Z',
  updatedAt: '2026-12-28T00:00:00Z',
  ...overrides,
});
const working = item({ current: null, latest: version(1, 'PROCESSING') });
const has = (...documents: KnowledgeDocument[]) =>
  api.listKnowledgeDocuments.mockResolvedValue(documents);

const button = (name: string | RegExp) =>
  screen.getByRole<HTMLButtonElement>('button', { name });
const click = (name: string | RegExp) => fireEvent.click(button(name));
/** 가장 위에 열린 창. */
const dialog = () => {
  const open = screen.getAllByRole('alertdialog');
  return within(open[open.length - 1]);
};
const submit = (name: string) =>
  fireEvent.click(dialog().getByRole('button', { name }));
const pick = (file = new File(['본문'], '예산 편성.pdf')) => {
  fireEvent.change(screen.getByLabelText('파일'), {
    target: { files: [file] },
  });
  // 등록 창이면 등급까지 골라야 보낼 수 있다.
  const grade = screen.queryByLabelText('공개');
  if (grade) fireEvent.click(grade);
};
const offline = () => new TypeError('Failed to fetch');

async function open(place = /영업/) {
  render(<KnowledgeDocuments tenant={{ key: 'acme', name: '에이스' }} />);
  fireEvent.click(await screen.findByRole('button', { name: place }));
  await waitFor(() =>
    expect(screen.queryByText('서류철을 불러오는 중…')).toBeNull(),
  );
}

beforeEach(() => {
  vi.resetAllMocks();
  api.fetchKnowledgeNodes.mockResolvedValue({
    maxFileBytes: 2 * 1024 * 1024,
    ...rest,
    nodes: [
      node('common', '공통 조직'),
      node('dev', '개발'),
      { ...node('sales', '영업'), documentCount: 2 },
      node('sub', '국내', 'sales'),
    ],
  });
  has(item());
  // 서버는 바꾼 뒤의 문서로 답한다.
  api.changeKnowledgeAgents.mockImplementation(
    async (_: string, id: string, __: string, agents: KnowledgeMark[]) =>
      item({ id, agents }),
  );
  api.moveKnowledgeDocument.mockImplementation(
    async (_: string, id: string, __: string, nodeId: string) =>
      item({ id, nodeId }),
  );
});
afterEach(() => {
  cleanup();
  vi.useRealTimers();
});

describe('트리와 목록', () => {
  it('조직마다 서류철 수를 보이고, 고른 조직에 붙은 것만 읽는다', async () => {
    await open();
    expect(button(/영업/).textContent).toContain('2');
    expect(api.listKnowledgeDocuments).toHaveBeenCalledTimes(1);
    expect(api.listKnowledgeDocuments).toHaveBeenCalledWith('acme', 'sales');
    expect(screen.getByText('예산 규정')).toBeTruthy();
    expect(screen.getByText('사용 중(v2)')).toBeTruthy();
    expect(screen.getByText('전문가: 공통')).toBeTruthy();
    expect(screen.getByText('카테고리: 기타')).toBeTruthy();
  });

  it('조직을 빠르게 바꾸면 늦게 온 앞 조직의 목록은 보이지 않는다', async () => {
    let late: (documents: KnowledgeDocument[]) => void = () => {};
    api.listKnowledgeDocuments.mockImplementation((_: string, id: string) =>
      id === 'sales'
        ? new Promise((resolve) => {
            late = resolve;
          })
        : Promise.resolve([item({ id: 'd2', title: '개발 규정' })]),
    );
    render(<KnowledgeDocuments tenant={{ key: 'acme', name: '에이스' }} />);
    fireEvent.click(await screen.findByRole('button', { name: /영업/ }));
    click(/개발/);
    await screen.findByText('개발 규정');
    await act(async () => late([item()]));
    expect(screen.queryByText('예산 규정')).toBeNull();
    expect(screen.getByText('개발 규정')).toBeTruthy();
  });

  it('다른 조직을 고르면 새 목록이 오기 전에도 앞 조직의 목록은 치운다', async () => {
    await open();
    api.listKnowledgeDocuments.mockReturnValue(new Promise(() => {}));
    click(/개발/);
    expect(screen.getByRole('heading', { name: '개발' })).toBeTruthy();
    expect(screen.queryByText('예산 규정')).toBeNull();
  });

  it('겹쳐 읽은 조직 가운데 먼저 보낸 답이 늦게 와도 숫자가 되돌아가지 않는다', async () => {
    const counted = (documentCount: number) => ({
      maxFileBytes: 1,
      ...rest,
      nodes: [{ ...node('sales', '영업'), documentCount }],
    });
    await open();
    let late: (value: unknown) => void = () => {};
    api.fetchKnowledgeNodes.mockReturnValueOnce(
      new Promise((resolve) => {
        late = resolve;
      }),
    );
    api.fetchKnowledgeNodes.mockResolvedValueOnce(counted(9));
    click('새로고침');
    click('새로고침');
    await waitFor(() => expect(button(/영업/).textContent).toContain('9'));
    await act(async () => late(counted(5)));
    expect(button(/영업/).textContent).toContain('9');
  });

  it('회사를 바꾸면 늦게 온 앞 회사의 조직은 보이지 않는다', async () => {
    let late: (value: unknown) => void = () => {};
    api.fetchKnowledgeNodes.mockImplementation((key: string) =>
      key === 'acme'
        ? new Promise((resolve) => {
            late = resolve;
          })
        : Promise.resolve({
            maxFileBytes: 1,
            ...rest,
            nodes: [node('b', '베타 조직')],
          }),
    );
    const { rerender } = render(
      <KnowledgeDocuments tenant={{ key: 'acme', name: '에이스' }} />,
    );
    rerender(<KnowledgeDocuments tenant={{ key: 'beta', name: '베타' }} />);
    await screen.findByText('베타 조직');
    await act(async () =>
      late({ maxFileBytes: 1, ...rest, nodes: [node('a', '에이스 조직')] }),
    );
    expect(screen.queryByText('에이스 조직')).toBeNull();
  });

  it('태깅을 끈 배포에서는 카테고리와 추천이 없을 뿐 나머지는 보인다', async () => {
    has(item({ category: null }));
    await open();
    expect(screen.queryByText(/카테고리/)).toBeNull();
    expect(screen.queryByText(/추천/)).toBeNull();
    expect(button('새 버전').disabled).toBe(false);
  });

  it('볼 수 없게 된 목록은 치우고, 일시적인 실패면 마지막 목록을 둔다', async () => {
    await open();
    api.listKnowledgeDocuments.mockRejectedValueOnce(offline());
    click('새로고침');
    await screen.findByText('서류철 목록을 불러오지 못했어요.');
    expect(screen.getByText('예산 규정')).toBeTruthy();
    api.listKnowledgeDocuments.mockRejectedValueOnce(
      new RbacApiError(403, '권한 없음'),
    );
    click('새로고침');
    await screen.findByText('권한 없음');
    expect(screen.queryByText('예산 규정')).toBeNull();
  });
});

describe('처리 상태', () => {
  const reads = () => api.listKnowledgeDocuments.mock.calls.length;
  // act가 끝나야 화면이 갱신되므로 다시 읽는 간격마다 나눠 흘린다.
  const wait = async (ms: number) => {
    for (let left = ms; left >= 0; left -= 10_000)
      await act(() => vi.advanceTimersByTimeAsync(Math.min(left, 10_000)));
  };
  async function openNow() {
    vi.useFakeTimers();
    const view = render(
      <KnowledgeDocuments tenant={{ key: 'acme', name: '에이스' }} />,
    );
    await wait(0);
    click(/영업/);
    await wait(0);
    return view;
  }

  it('처리 중인 것이 없으면 다시 읽지 않는다', async () => {
    await openNow();
    await wait(60_000);
    expect(reads()).toBe(1);
  });

  it('처리 중이면 다시 읽고, 끝나고 카테고리까지 붙으면 멈춘다', async () => {
    has(working);
    await openNow();
    expect(screen.getByText('처리 중')).toBeTruthy();
    await wait(20_000);
    expect(reads()).toBe(3);
    has(item({ category: null }));
    await wait(10_000);
    has(item({ category: '재무·회계' }));
    await wait(10_000);
    expect(reads()).toBe(5);
    expect(screen.getByText(/추천: FIN/)).toBeTruthy();
    await wait(120_000);
    expect(reads()).toBe(5);
  });

  it('카테고리가 끝내 붙지 않으면 정해진 만큼만 더 읽는다', async () => {
    has(working);
    await openNow();
    has(item({ category: null }));
    await wait(300_000);
    expect(reads()).toBe(7);
  });

  it('처리가 끝난 뒤에 화면을 열어도 카테고리를 기다린다', async () => {
    has(item({ category: null }));
    await openNow();
    has(item());
    await wait(10_000);
    expect(screen.getByText('카테고리: 기타')).toBeTruthy();
    await wait(300_000);
    expect(reads()).toBe(2);
  });

  it('화면을 떠나면 멈춘다', async () => {
    has(working);
    const { unmount } = await openNow();
    unmount();
    await wait(60_000);
    expect(reads()).toBe(1);
  });

  it('실패하면 이유를 보이고 다시 시도한다. 쓰던 버전은 계속 쓴다고 알린다', async () => {
    has(item({ latest: version(3, 'FAILED', 'EMPTY_TEXT') }));
    api.reprocessKnowledgeVersion.mockResolvedValue(undefined);
    await open();
    expect(
      screen.getByText('사용 중(v2) · 새 버전 처리 실패(v3)'),
    ).toBeTruthy();
    expect(
      screen.getByText(/글자를 찾지 못했어요.*이전 버전\(v2\)을 계속 씁니다/),
    ).toBeTruthy();
    has(item({ latest: version(3, 'PROCESSING') }));
    click('다시 시도');
    await screen.findByText('사용 중(v2) · 새 버전 처리 중(v3)');
    expect(api.reprocessKnowledgeVersion).toHaveBeenCalledWith(
      'acme',
      'd1',
      'v3',
    );
    expect(button('새 버전').disabled).toBe(true);
  });
});

describe('등록', () => {
  it('제목은 파일 이름, 표시는 공통이 기본이고, 등록하면 목록과 트리의 숫자를 다시 읽는다', async () => {
    has();
    api.registerKnowledgeDocument.mockResolvedValue(working);
    await open();
    click('서류철 등록');
    pick();
    expect(screen.getByLabelText<HTMLInputElement>('제목').value).toBe(
      '예산 편성',
    );
    fireEvent.click(screen.getByLabelText('FIN'));
    fireEvent.click(screen.getByLabelText('공통'));
    has(working);
    submit('등록');
    await screen.findByText('처리 중');
    expect(api.registerKnowledgeDocument).toHaveBeenCalledWith(
      'acme',
      {
        requestId: expect.any(String),
        nodeId: 'sales',
        title: '예산 편성',
        agents: ['fin'],
        grade: 'NORMAL',
      },
      expect.any(File),
    );
    expect(screen.queryByRole('alertdialog')).toBeNull();
    // 탭을 열 때, 목록을 처음 읽을 때, 등록한 뒤.
    expect(api.fetchKnowledgeNodes).toHaveBeenCalledTimes(3);
  });

  it('형식이나 크기가 맞지 않거나 표시가 하나도 없으면 보낼 수 없다', async () => {
    await open();
    click('서류철 등록');
    const send = () =>
      dialog().getByRole<HTMLButtonElement>('button', { name: '등록' });
    expect(send().disabled).toBe(true);
    pick(new File(['x'], '규정.hwp'));
    expect(send().disabled).toBe(true);
    pick(new File([new Uint8Array(2 * 1024 * 1024 + 1)], '규정.pdf'));
    expect(screen.getByText('파일은 2MB까지 올릴 수 있어요.')).toBeTruthy();
    expect(send().disabled).toBe(true);
    pick();
    expect(send().disabled).toBe(false);
    fireEvent.click(screen.getByLabelText('공통'));
    expect(send().disabled).toBe(true);
  });

  it('등급을 미리 골라 두지 않고, 고르기 전에는 보낼 수 없다', async () => {
    await open();
    click('서류철 등록');
    fireEvent.change(screen.getByLabelText('파일'), {
      target: { files: [new File(['본문'], '예산 편성.pdf')] },
    });
    const send = () =>
      dialog().getByRole<HTMLButtonElement>('button', { name: '등록' });
    for (const radio of dialog().getAllByRole<HTMLInputElement>('radio'))
      expect(radio.checked).toBe(false);
    expect(send().disabled).toBe(true);
    dialog().getByText('등급을 골라야 등록할 수 있습니다.');
    fireEvent.click(screen.getByLabelText('극비'));
    expect(send().disabled).toBe(false);
  });

  it('모든 협업방에서 쓰이는 조직에는 기밀을 고를 수 없다', async () => {
    await open(/공통 조직/);
    click('서류철 등록');
    expect(screen.getByLabelText<HTMLInputElement>('극비').disabled).toBe(true);
    expect(screen.getByLabelText<HTMLInputElement>('사내용').disabled).toBe(
      false,
    );
    dialog().getByText(/극비 문서를 둘 수 없습니다/);
  });

  it('답을 못 받으면 입력을 두고 같은 요청으로 다시 보내고, 내용을 바꾸면 새 요청이다', async () => {
    api.registerKnowledgeDocument.mockRejectedValue(offline());
    await open();
    click('서류철 등록');
    pick();
    const ids = () =>
      api.registerKnowledgeDocument.mock.calls.map(
        ([, meta]) => meta.requestId,
      );
    const sendAgain = async (count: number) => {
      submit('등록');
      await waitFor(() => expect(ids()).toHaveLength(count));
      await screen.findByText(/저장됐는지 확인하지 못했어요/);
    };
    await sendAgain(1);
    expect(screen.getByLabelText<HTMLInputElement>('제목').value).toBe(
      '예산 편성',
    );
    await sendAgain(2);
    fireEvent.change(screen.getByLabelText('제목'), {
      target: { value: '새 제목' },
    });
    await sendAgain(3);
    // 이름이 같은 다른 파일도 새 요청이다.
    pick(new File(['다른 본문'], '예산 편성.pdf'));
    await sendAgain(4);
    const [first, second, third, fourth] = ids();
    expect(second).toBe(first);
    expect(new Set([first, third, fourth]).size).toBe(3);
  });

  it.each([401, 429])(
    '답을 못 받은 뒤 다시 보낸 것이 %d로 막혀도 같은 요청으로 다시 보낸다',
    async (status) => {
      api.registerKnowledgeDocument
        .mockRejectedValueOnce(offline())
        .mockRejectedValueOnce(new RbacApiError(status, '막힘'))
        .mockResolvedValueOnce(working);
      await open();
      click('서류철 등록');
      pick();
      submit('등록');
      await screen.findByText(/저장됐는지 확인하지 못했어요/);
      submit('등록');
      await screen.findByText('막힘');
      submit('등록');
      await screen.findByText(/등록했어요/);
      const ids = api.registerKnowledgeDocument.mock.calls.map(
        ([, meta]) => meta.requestId,
      );
      expect(ids).toHaveLength(3);
      expect(new Set(ids).size).toBe(1);
    },
  );

  it('적은 제목은 파일을 바꿔도 남고, 파일에서 온 제목은 파일을 빼면 비운다', async () => {
    await open();
    click('서류철 등록');
    const title = () => screen.getByLabelText<HTMLInputElement>('제목').value;
    const drop = () =>
      fireEvent.change(screen.getByLabelText('파일'), {
        target: { files: [] },
      });
    pick();
    drop();
    expect(title()).toBe('');
    pick(new File(['본문'], '여비 규정.pdf'));
    expect(title()).toBe('여비 규정');
    fireEvent.change(screen.getByLabelText('제목'), {
      target: { value: '출장비' },
    });
    drop();
    pick();
    expect(title()).toBe('출장비');
  });

  it('그사이 조직이 비활성이 돼 거절돼도 창과 입력, 이유가 남는다', async () => {
    api.registerKnowledgeDocument.mockRejectedValue(
      new RbacApiError(409, '비활성인 조직이에요.'),
    );
    await open();
    click('서류철 등록');
    pick();
    api.fetchKnowledgeNodes.mockResolvedValue({
      maxFileBytes: 2 * 1024 * 1024,
      ...rest,
      nodes: [node('dev', '개발')],
    });
    submit('등록');
    await waitFor(() =>
      expect(screen.queryByRole('button', { name: /영업/, hidden: true })).toBe(
        null,
      ),
    );
    dialog().getByText('비활성인 조직이에요.');
    expect(screen.getByLabelText<HTMLInputElement>('제목').value).toBe(
      '예산 편성',
    );
  });

  it('서버가 거절하면 이유를 보이고, 다시 보내면 새 요청이다', async () => {
    api.registerKnowledgeDocument.mockRejectedValue(
      new RbacApiError(409, '내용이 같은 파일이 이미 있어요.'),
    );
    await open();
    click('서류철 등록');
    pick();
    submit('등록');
    await screen.findByText('내용이 같은 파일이 이미 있어요.');
    submit('등록');
    await waitFor(() =>
      expect(api.registerKnowledgeDocument).toHaveBeenCalledTimes(2),
    );
    const [first, second] = api.registerKnowledgeDocument.mock.calls;
    expect(second[1].requestId).not.toBe(first[1].requestId);
  });

  it('모든 협업방에서 쓰이는 조직이면 문서와 회사를 보이며 묻고, 닫으면 보내지 않는다', async () => {
    api.registerKnowledgeDocument.mockResolvedValue(working);
    await open(/공통 조직/);
    click('서류철 등록');
    pick();
    submit('등록');
    dialog().getByText('이 문서는 모든 협업방에서 쓰입니다');
    dialog().getByText('에이스');
    dialog().getByText('예산 편성');
    submit('취소');
    expect(api.registerKnowledgeDocument).not.toHaveBeenCalled();

    submit('등록');
    submit('등록');
    await waitFor(() =>
      expect(api.registerKnowledgeDocument).toHaveBeenCalledTimes(1),
    );
  });
});

describe('바꾸기', () => {
  it('새 버전을 올린다. 답을 못 받으면 같은 요청으로 다시 보낸다', async () => {
    api.replaceKnowledgeDocument.mockRejectedValueOnce(offline());
    api.replaceKnowledgeDocument.mockResolvedValueOnce(item());
    await open();
    click('새 버전');
    pick();
    submit('올리기');
    await screen.findByText(/저장됐는지 확인하지 못했어요/);
    submit('올리기');
    await screen.findByText('"예산 규정"의 새 버전을 올렸어요.');
    const [first, second] = api.replaceKnowledgeDocument.mock.calls;
    expect(first.slice(0, 2)).toEqual(['acme', 'd1']);
    expect(second).toEqual(first);
  });

  it('추천을 누르면 그 표시로 바꾸고 추천이 사라진다', async () => {
    has(item({ category: '재무·회계', agents: ['common'] }));
    await open();
    has(item({ category: '재무·회계', agents: ['fin'] }));
    click('적용');
    await screen.findByText('전문가: FIN');
    expect(api.changeKnowledgeAgents).toHaveBeenCalledWith(
      'acme',
      'd1',
      expect.any(String),
      ['fin'],
    );
    expect(screen.queryByText(/추천/)).toBeNull();
  });

  it('표시를 여럿으로 바꾸고, 바뀐 것이 없으면 보낼 수 없다', async () => {
    await open();
    click('전문가 표시');
    const send = () =>
      dialog().getByRole<HTMLButtonElement>('button', { name: '바꾸기' });
    expect(send().disabled).toBe(true);
    fireEvent.click(screen.getByLabelText('LAW'));
    fireEvent.click(screen.getByLabelText('SOL'));
    fireEvent.click(send());
    await waitFor(() =>
      expect(api.changeKnowledgeAgents.mock.calls[0][3]).toEqual([
        'common',
        'sol',
        'law',
      ]),
    );
  });

  it('답을 못 받은 뒤 다른 관리자가 바꿨으면, 같은 값으로 바꿔도 새 요청이다', async () => {
    const before = item({ category: '재무·회계' });
    has(before);
    api.changeKnowledgeAgents.mockRejectedValueOnce(offline());
    await open();
    has({ ...before, updatedAt: '2026-12-28T01:00:00Z' });
    click('적용');
    await screen.findByText(/저장됐는지 확인하지 못했어요/);
    await waitFor(() =>
      expect(api.listKnowledgeDocuments).toHaveBeenCalledTimes(2),
    );
    await waitFor(() => expect(button('적용').disabled).toBe(false));
    click('적용');
    await waitFor(() =>
      expect(api.changeKnowledgeAgents).toHaveBeenCalledTimes(2),
    );
    const [first, second] = api.changeKnowledgeAgents.mock.calls;
    expect(second[2]).not.toBe(first[2]);
  });

  it('다시 보낸 요청에 서버가 그사이 바뀐 상태로 답하면 바꿨다고 알리지 않는다', async () => {
    has(item({ category: '재무·회계' }));
    await open();
    api.changeKnowledgeAgents.mockRejectedValueOnce(offline());
    click('적용');
    await screen.findByText(/저장됐는지 확인하지 못했어요/);
    await waitFor(() => expect(button('적용').disabled).toBe(false));
    api.changeKnowledgeAgents.mockResolvedValueOnce(item({ agents: ['law'] }));
    click('적용');
    await screen.findByText(/문서 상태가 방금 바뀌었어요/);
    expect(screen.queryByText(/바꿨어요/)).toBeNull();

    api.moveKnowledgeDocument.mockResolvedValueOnce(item({ nodeId: 'dev' }));
    click('옮기기');
    fireEvent.click(dialog().getByRole('button', { name: /국내/ }));
    submit('옮기기');
    await waitFor(() => dialog().getByText(/문서 상태가 방금 바뀌었어요/));
  });

  it('답이 오기 전에 다른 조직으로 갔으면 실패를 알림으로 보인다', async () => {
    has(item({ category: '재무·회계' }));
    await open();
    let fail: (reason: unknown) => void = () => {};
    api.changeKnowledgeAgents.mockReturnValueOnce(
      new Promise((_, reject) => {
        fail = reject;
      }),
    );
    click('적용');
    has();
    click(/개발/);
    await screen.findByText('이 조직에 붙은 서류철이 없습니다.');
    await act(async () => fail(new RbacApiError(403, '권한 없음')));
    expect(toast.error).toHaveBeenCalledWith('"예산 규정": 권한 없음');
  });

  it('창을 닫으면 창을 연 버튼으로, 그 버튼이 곧 없어지거나 꺼지면 그 조직의 서류철로 초점이 간다', async () => {
    await open();
    button('옮기기').focus();
    click('옮기기');
    submit('취소');
    await waitFor(() => expect(document.activeElement).toBe(button('옮기기')));
    const section = () => screen.getByRole('region', { name: '영업 서류철' });
    // 목록은 창이 닫힌 뒤에 온다. 그때까지 버튼이 남아 있어도 거기로 가지 않는다.
    let list: (documents: KnowledgeDocument[]) => void = () => {};
    const listLater = () =>
      api.listKnowledgeDocuments.mockReturnValueOnce(
        new Promise((resolve) => {
          list = resolve;
        }),
      );
    listLater();
    api.replaceKnowledgeDocument.mockResolvedValue(item());
    button('새 버전').focus();
    click('새 버전');
    pick();
    submit('올리기');
    await waitFor(() => expect(document.activeElement).toBe(section()));
    await act(async () => list([item()]));

    listLater();
    button('옮기기').focus();
    click('옮기기');
    fireEvent.click(dialog().getByRole('button', { name: /국내/ }));
    submit('옮기기');
    await waitFor(() => expect(document.activeElement).toBe(section()));
    expect(screen.getByText('예산 규정')).toBeTruthy();
    await act(async () => list([]));
    expect(document.activeElement).toBe(section());
  });

  it('트리에서 고른 조직으로 옮긴다. 지금 조직은 고를 수 없다', async () => {
    await open();
    click('옮기기');
    expect(
      dialog().getByRole<HTMLButtonElement>('button', { name: /영업/ })
        .disabled,
    ).toBe(true);
    fireEvent.click(dialog().getByRole('button', { name: /국내/ }));
    dialog().getByText('영업 › 국내');
    has();
    submit('옮기기');
    await screen.findByText('이 조직에 붙은 서류철이 없습니다.');
    expect(api.moveKnowledgeDocument).toHaveBeenCalledWith(
      'acme',
      'd1',
      expect.any(String),
      'sub',
    );
    // 탭을 열 때, 목록을 처음 읽을 때, 바꾼 뒤.
    expect(api.fetchKnowledgeNodes).toHaveBeenCalledTimes(3);
  });

  it('모든 협업방에서 쓰이는 조직으로 옮길 때 묻고, 닫으면 보내지 않는다', async () => {
    await open();
    click('옮기기');
    fireEvent.click(dialog().getByRole('button', { name: /공통 조직/ }));
    submit('옮기기');
    dialog().getByText('이 문서는 모든 협업방에서 쓰입니다');
    submit('취소');
    expect(api.moveKnowledgeDocument).not.toHaveBeenCalled();
    submit('옮기기');
    submit('옮기기');
    await waitFor(() =>
      expect(api.moveKnowledgeDocument).toHaveBeenCalledTimes(1),
    );
  });

  it('삭제는 되돌릴 수 없다고 알리고, 닫으면 보내지 않는다', async () => {
    api.deleteKnowledgeDocument.mockResolvedValue(undefined);
    await open();
    click('삭제');
    dialog().getByText(/원본 파일도 지워지며 되돌릴 수 없습니다/);
    dialog().getByText('에이스');
    dialog().getByText('예산 규정');
    submit('취소');
    expect(screen.queryByRole('alertdialog')).toBeNull();
    expect(api.deleteKnowledgeDocument).not.toHaveBeenCalled();
    click('삭제');
    has();
    submit('삭제');
    await screen.findByText('이 조직에 붙은 서류철이 없습니다.');
    expect(api.deleteKnowledgeDocument).toHaveBeenCalledTimes(1);
  });

  it('바꾸기 전에 읽기 시작한 목록이 늦게 와도 바꾼 뒤의 목록을 덮지 않는다', async () => {
    has(item({ category: '재무·회계' }));
    await open();
    let late: (documents: KnowledgeDocument[]) => void = () => {};
    api.listKnowledgeDocuments.mockReturnValueOnce(
      new Promise((resolve) => {
        late = resolve;
      }),
    );
    click('새로고침');
    has(item({ category: '재무·회계', agents: ['fin'] }));
    click('적용');
    await screen.findByText('전문가: FIN');
    await act(async () => late([item({ category: '재무·회계' })]));
    expect(screen.getByText('전문가: FIN')).toBeTruthy();
  });
});

describe('등급', () => {
  const raised = grading({
    grade: 'SECRET',
    judged: 'SECRET',
    reason: '급여가 있다.',
  });
  const send = () =>
    dialog().getByRole<HTMLButtonElement>('button', { name: '바꾸기' });
  const reason = () => screen.getByLabelText(/^이유/);

  it('등급과 고른 등급, AI 판정과 이유, 검색에서 빠진 이유를 보인다', async () => {
    has(
      item({ grading: raised }),
      item({
        id: 'd2',
        title: '옛 규정',
        grading: grading({
          grade: 'PENDING',
          picked: null,
          judged: 'PENDING',
          blocked: 'NOT_PICKED',
        }),
      }),
    );
    await open();
    screen.getByText('극비');
    screen.getByText('고른 등급: 공개');
    screen.getByText('AI 판정: 극비 — 급여가 있다.');
    screen.getByText('검색 안 됨(v2)');
    screen.getByText(/등급을 골라 주세요/);
    expect(screen.queryByText('등급 판정 전')).toBeNull();
  });

  it('등급을 고르지 않은 문서도 판정을 기다리는 동안 다시 읽고, 고르기 전에는 지금 등급을 보이지 않는다', async () => {
    vi.useFakeTimers();
    const flow = (ms: number) => act(() => vi.advanceTimersByTimeAsync(ms));
    const unpicked = { grade: 'PENDING', picked: null, blocked: 'NOT_PICKED' };
    has(
      item({
        grading: grading({
          ...unpicked,
          judged: 'PENDING',
        } as Partial<KnowledgeGrading>),
      }),
    );
    render(<KnowledgeDocuments tenant={{ key: 'acme', name: '에이스' }} />);
    await flow(0);
    click(/영업/);
    await flow(0);
    screen.getByText('AI 판정: 기다리는 중');
    has(
      item({
        grading: grading({
          ...unpicked,
          judged: 'SECRET',
        } as Partial<KnowledgeGrading>),
      }),
    );
    await flow(10_000);
    click('보안 등급');
    dialog().getByText('AI 판정: 극비');
    dialog().getByText('아직 고르지 않음');
    expect(dialog().queryByText('지금 등급')).toBeNull();
    await flow(60_000);
    expect(api.listKnowledgeDocuments).toHaveBeenCalledTimes(2);
  });

  it('아직 판정하지 않은 버전의 등급을 낮추면, 그 판정으로 다시 올라갈 수 있다고 알린다', async () => {
    has(
      item({
        grading: grading({
          grade: 'PENDING',
          picked: 'SECRET',
          judged: 'PENDING',
          blocked: 'JUDGING',
        }),
      }),
    );
    await open();
    click('보안 등급');
    fireEvent.click(screen.getByLabelText('공개'));
    dialog().getByText(/아직 판정하지 않았습니다/);
    expect(dialog().queryByText(/새 버전을 더 높게/)).toBeNull();
  });

  it('낮추려면 이유가 있어야 하고, 보고 있던 값을 함께 보낸다', async () => {
    has(item({ grading: raised }));
    api.changeKnowledgeGrade.mockResolvedValue(item());
    await open();
    click('보안 등급');
    expect(send().disabled).toBe(true);
    fireEvent.click(screen.getByLabelText('공개'));
    expect(send().disabled).toBe(true);
    fireEvent.change(reason(), { target: { value: '  ' } });
    expect(send().disabled).toBe(true);
    fireEvent.change(reason(), { target: { value: ' 공개된 자료 ' } });
    fireEvent.click(send());
    await screen.findByText('"예산 규정"의 등급을 바꿨어요.');
    expect(api.changeKnowledgeGrade).toHaveBeenCalledWith(
      'acme',
      'd1',
      expect.any(String),
      {
        grade: 'NORMAL',
        versionId: 'v2',
        expected: 'SECRET',
        expectedPicked: 'NORMAL',
        expectedJudged: 'SECRET',
        reason: '공개된 자료',
      },
    );
  });

  it('AI 판정을 이유 없이 받아들인다. 이미 고른 등급은 다시 고를 수 없다', async () => {
    has(item({ grading: raised }));
    api.changeKnowledgeGrade.mockResolvedValue(
      item({ grading: grading({ ...raised, picked: 'SECRET' }) }),
    );
    await open();
    has(item({ grading: grading({ ...raised, picked: 'SECRET' }) }));
    click('보안 등급');
    fireEvent.click(screen.getByLabelText('극비'));
    dialog().getByText(/AI 판정을 받아들입니다/);
    fireEvent.click(send());
    await screen.findByText(/등급을 바꿨어요/);
    expect(api.changeKnowledgeGrade.mock.calls[0][3].reason).toBeNull();
    click('보안 등급');
    expect(screen.getByLabelText<HTMLInputElement>('극비').disabled).toBe(true);
  });

  it('모든 협업방에서 쓰이는 조직의 문서를 기밀로 올리면 검색에서 빠진다고 미리 알린다', async () => {
    has(item({ nodeId: 'common' }));
    await open(/공통 조직/);
    click('보안 등급');
    expect(dialog().queryByText(/검색에서 빠집니다/)).toBeNull();
    fireEvent.click(screen.getByLabelText('극비'));
    dialog().getByText(/검색에서 빠집니다/);
    expect(send().disabled).toBe(false);
  });

  it('답을 못 받으면 같은 요청으로 다시 보내고, 이유를 바꾸면 새 요청이다', async () => {
    api.changeKnowledgeGrade.mockRejectedValue(offline());
    await open();
    click('보안 등급');
    fireEvent.click(screen.getByLabelText('사내용'));
    for (const count of [1, 2, 3]) {
      if (count === 3) fireEvent.change(reason(), { target: { value: '왜' } });
      await waitFor(() => expect(send().disabled).toBe(false));
      fireEvent.click(send());
      await waitFor(() =>
        expect(api.changeKnowledgeGrade).toHaveBeenCalledTimes(count),
      );
      await screen.findByText(/저장됐는지 확인하지 못했어요/);
    }
    const [first, second, third] = api.changeKnowledgeGrade.mock.calls;
    expect(second).toEqual(first);
    expect(third[2]).not.toBe(first[2]);
  });

  it('기밀 문서는 모든 협업방에서 쓰이는 조직으로 옮길 수 없다', async () => {
    has(item({ grading: raised }));
    await open();
    click('옮기기');
    fireEvent.click(dialog().getByRole('button', { name: /공통 조직/ }));
    dialog().getByText(/기밀 서류철을 둘 수 없어요/);
    expect(
      dialog().getByRole<HTMLButtonElement>('button', { name: '옮기기' })
        .disabled,
    ).toBe(true);
  });

  it('판정을 기다리는 동안 다시 읽고, 끝나면 멈추고 확인할 것도 새로 읽는다', async () => {
    vi.useFakeTimers();
    const flow = (ms: number) => act(() => vi.advanceTimersByTimeAsync(ms));
    has(
      item({
        grading: grading({
          grade: 'PENDING',
          judged: 'PENDING',
          blocked: 'JUDGING',
        }),
      }),
    );
    render(<KnowledgeDocuments tenant={{ key: 'acme', name: '에이스' }} />);
    await flow(0);
    click(/영업/);
    await flow(0);
    screen.getByText('등급 판정 중이라 아직 검색되지 않습니다.');
    // 카테고리를 기다리는 횟수보다 오래 기다린다.
    for (let count = 0; count < 9; count++) await flow(10_000);
    expect(api.listKnowledgeDocuments).toHaveBeenCalledTimes(10);
    // 탭을 열 때와 목록을 처음 읽을 때만이다. 등급이 그대로면 더 읽지 않는다.
    expect(api.fetchKnowledgeNodes).toHaveBeenCalledTimes(2);

    has(item({ grading: raised }));
    api.fetchKnowledgeNodes.mockResolvedValue({
      maxFileBytes: 1,
      gradeNames: GRADE_NAMES,
      nodes: [node('sales', '영업')],
      attention: [
        {
          documentId: 'd1',
          nodeId: 'sales',
          title: '예산 규정',
          kind: 'RAISED',
        },
      ],
    });
    await flow(10_000);
    button('확인할 것 1건');
    await flow(60_000);
    expect(api.listKnowledgeDocuments).toHaveBeenCalledTimes(11);
  });

  it('다른 조직을 보는 사이 판정된 문서도 그 조직을 다시 열면 확인할 것에 보인다', async () => {
    await open();
    api.fetchKnowledgeNodes.mockResolvedValue({
      maxFileBytes: 1,
      gradeNames: GRADE_NAMES,
      nodes: [node('sales', '영업'), node('dev', '개발')],
      attention: [
        {
          documentId: 'd1',
          nodeId: 'sales',
          title: '예산 규정',
          kind: 'RAISED',
        },
      ],
    });
    has(item({ grading: raised }));
    click(/개발/);
    await screen.findByRole('button', { name: '확인할 것 1건' });
  });

  it('확인할 것을 누르면 그 조직을 열고 그 문서로 초점을 옮긴다', async () => {
    api.fetchKnowledgeNodes.mockResolvedValue({
      maxFileBytes: 1,
      gradeNames: GRADE_NAMES,
      nodes: [node('sales', '영업'), node('dev', '개발')],
      attention: [
        { documentId: 'd2', nodeId: 'dev', title: '개발 규정', kind: 'RAISED' },
        {
          documentId: 'gone',
          nodeId: 'dev',
          title: '사라진 규정',
          kind: 'NOT_PICKED',
        },
      ],
    });
    await open();
    click('확인할 것 2건');
    has(
      item({ id: 'd3', title: '다른 규정' }),
      item({ id: 'd2', title: '개발 규정' }),
    );
    click(/^개발 규정/);
    await waitFor(() =>
      expect(document.activeElement?.id).toBe('knowledge-document-d2'),
    );
    expect(api.listKnowledgeDocuments).toHaveBeenLastCalledWith('acme', 'dev');
    // 같은 조직에서 다시 눌러도 새로 읽는다.
    click(/사라진 규정/);
    await screen.findByText('그 문서는 그사이 옮겨졌거나 삭제됐어요.');
  });

  it('확인할 것이 없으면 아무것도 보이지 않는다', async () => {
    await open();
    expect(screen.queryByText(/확인할 것/)).toBeNull();
  });
});

describe('버전과 이력', () => {
  it('버전마다 올린 사람과 상태를, 이력에는 무엇이 어떻게 바뀌었는지 보인다', async () => {
    api.listKnowledgeVersions.mockResolvedValue([version(2), version(1)]);
    const event = {
      actorName: '전도연 과장',
      source: null,
      reason: null,
      createdAt: '2026-12-28T00:00:00Z',
    };
    api.listKnowledgeHistory.mockResolvedValue([
      {
        ...event,
        seq: 6,
        action: 'RESTORED',
        reason: '옛 규정이 맞음',
        before: { version: 2 },
        after: { version: 1, revertedSeq: 1 },
      },
      {
        ...event,
        seq: 5,
        action: 'LOWERED',
        reason: '공개된 자료',
        before: { grade: 'SECRET', picked: 'NORMAL' },
        after: { grade: 'NORMAL', picked: 'NORMAL' },
      },
      {
        ...event,
        seq: 4,
        action: 'RAISED',
        actorName: null,
        source: 'ETL',
        before: { grade: 'PENDING', picked: 'NORMAL' },
        after: { grade: 'SECRET', picked: 'NORMAL' },
      },
      {
        ...event,
        seq: 3,
        action: 'NODE_MOVED',
        before: { nodeId: 'closed' },
        after: { nodeId: 'sub' },
      },
      {
        ...event,
        seq: 2,
        action: 'AGENTS_CHANGED',
        before: { agents: ['common'] },
        after: { agents: ['law', 'fin'] },
      },
      {
        ...event,
        seq: 1,
        action: 'VERSION_REPLACED',
        actorName: null,
        before: { version: 1 },
        after: { version: 2 },
      },
      {
        ...event,
        seq: 0,
        action: 'REVIEWED',
        actorName: '감사자',
        before: null,
        after: { reviewedSeq: 1 },
      },
    ]);
    await open();
    click('버전과 이력');
    const lines = (name: string) =>
      within(screen.getByRole('list', { name }))
        .getAllByRole('listitem')
        .map((line) => line.textContent);
    await screen.findByRole('list', { name: '버전' });
    expect(lines('버전')).toEqual([
      expect.stringMatching(/^v2 · 규정2\.pdf · 황정민 대리 · .* · 사용 중$/),
      expect.stringMatching(/^v1 · 규정1\.pdf · 황정민 대리 · .* · 이전 버전$/),
    ]);
    expect(lines('변경 이력')).toEqual([
      expect.stringContaining(
        '이전 버전으로 되돌림(v2 → v1) · 감사 기록 1번을 되돌림 · 이유: 옛 규정이 맞음',
      ),
      expect.stringContaining(
        '전도연 과장 · 등급 낮춤(극비 → 공개) · 이유: 공개된 자료',
      ),
      expect.stringContaining('AI 판정 · 등급 올림(공개 → 극비)'),
      expect.stringContaining('옮김(지금은 비활성인 조직 → 영업 › 국내)'),
      expect.stringContaining(
        '전도연 과장 · 전문가 표시 변경(공통 → FIN · LAW)',
      ),
      expect.stringContaining(
        '이름을 알 수 없는 관리자 · 새 버전 올림(v1 → v2)',
      ),
      expect.stringContaining('감사자 · 확인함(지식 감사)'),
    ]);

    has(item({ updatedAt: '2026-12-28T02:00:00Z' }));
    click('새로고침');
    await waitFor(() =>
      expect(api.listKnowledgeHistory).toHaveBeenCalledTimes(2),
    );
  });
});
