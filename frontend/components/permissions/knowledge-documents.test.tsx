// @vitest-environment jsdom
/********************************************************
 파일명 : knowledge-documents.test.tsx (components/permissions)
 설 명 : [서류철] 탭(이슈 #538) — 조직 트리와 목록, 늦게 온 응답, 처리 중 다시 읽기, 등록·교체·표시·이동·삭제와 확인 창, 응답을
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
  KnowledgeDocument,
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
const item = (
  overrides: Partial<KnowledgeDocument> = {},
): KnowledgeDocument => ({
  id: 'd1',
  nodeId: 'sales',
  title: '예산 규정',
  agents: ['common'],
  category: '기타',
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
const pick = (file = new File(['본문'], '예산 편성.pdf')) =>
  fireEvent.change(screen.getByLabelText('파일'), {
    target: { files: [file] },
  });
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
        : Promise.resolve({ maxFileBytes: 1, nodes: [node('b', '베타 조직')] }),
    );
    const { rerender } = render(
      <KnowledgeDocuments tenant={{ key: 'acme', name: '에이스' }} />,
    );
    rerender(<KnowledgeDocuments tenant={{ key: 'beta', name: '베타' }} />);
    await screen.findByText('베타 조직');
    await act(async () =>
      late({ maxFileBytes: 1, nodes: [node('a', '에이스 조직')] }),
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
      },
      expect.any(File),
    );
    expect(screen.queryByRole('alertdialog')).toBeNull();
    expect(api.fetchKnowledgeNodes).toHaveBeenCalledTimes(2);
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
    expect(api.fetchKnowledgeNodes).toHaveBeenCalledTimes(2);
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

describe('버전과 이력', () => {
  it('버전마다 올린 사람과 상태를, 이력에는 무엇이 어떻게 바뀌었는지 보인다', async () => {
    api.listKnowledgeVersions.mockResolvedValue([version(2), version(1)]);
    const event = {
      actorName: '전도연 과장',
      createdAt: '2026-12-28T00:00:00Z',
    };
    api.listKnowledgeHistory.mockResolvedValue([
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
      expect.stringContaining('옮김(지금은 비활성인 조직 → 영업 › 국내)'),
      expect.stringContaining(
        '전도연 과장 · 전문가 표시 변경(공통 → FIN · LAW)',
      ),
      expect.stringContaining(
        '이름을 알 수 없는 관리자 · 새 버전 올림(v1 → v2)',
      ),
    ]);

    has(item({ updatedAt: '2026-12-28T02:00:00Z' }));
    click('새로고침');
    await waitFor(() =>
      expect(api.listKnowledgeHistory).toHaveBeenCalledTimes(2),
    );
  });
});
