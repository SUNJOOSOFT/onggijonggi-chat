// @vitest-environment jsdom
/********************************************************
 파일명 : agent-instructions-admin.test.tsx (components/permissions)
 설 명 : 전문가 지식 관리 화면의 [지침] 탭(이슈 #535) — 저장·이력·되돌리기, 다른 관리자의 저장과 겹칠 때, 응답을 못 받은 저장의 재전송,
 저장하지 않은 글이 있을 때의 이동을 본다.
 *********************************************************/

import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import type { InstructionSlot } from '@/lib/api/agents';
import { RbacApiError } from '@/lib/api/rbac-management';
import { KnowledgeAdmin } from './knowledge-admin';

const api = vi.hoisted(() => ({
  listAgentTenants: vi.fn(),
  fetchAgentInstructions: vi.fn(),
  fetchInstructionVersions: vi.fn(),
  saveInstruction: vi.fn(),
  restoreInstruction: vi.fn(),
  saveAgentRole: vi.fn(),
}));
vi.mock('@/lib/api/agents', () => api);
vi.mock('@/components/sidebar-toggle', () => ({ SidebarToggle: () => null }));
vi.mock('next/navigation', () => ({
  usePathname: () => '/admin/knowledge',
  useRouter: () => ({ replace: vi.fn() }),
  useSearchParams: () => new URLSearchParams(),
}));

const slot = (
  key: InstructionSlot['key'],
  overrides: Partial<InstructionSlot> = {},
): InstructionSlot => ({
  key,
  content: '',
  version: 0,
  savedBy: null,
  imported: false,
  savedAt: null,
  baseChanged: false,
  role: null,
  defaultRole: key === 'common' ? null : '기본 설명',
  ...overrides,
});
const saved = (content: string, version: number, savedBy = '황정민') => ({
  content,
  version,
  savedBy,
  savedAt: '2026-12-28T00:00:00Z',
});

/** 서버의 네 칸. fin만 바꿔 쓴다. */
function serverHas(fin: Partial<InstructionSlot>) {
  api.fetchAgentInstructions.mockResolvedValue({
    maxLength: 10,
    roleMaxLength: 5,
    slots: [slot('common'), slot('sol'), slot('fin', fin), slot('law')],
  });
}

const box = () => screen.getByLabelText<HTMLTextAreaElement>('FIN 지침');
const section = () => within(box().closest('section') as HTMLElement);
const saveButton = () =>
  section().getByRole<HTMLButtonElement>('button', { name: '지침 저장' });
const write = (text: string) =>
  fireEvent.change(box(), { target: { value: text } });

async function open() {
  render(<KnowledgeAdmin />);
  await screen.findByLabelText('FIN 지침');
}

beforeEach(() => {
  vi.resetAllMocks();
  api.listAgentTenants.mockResolvedValue([
    { key: 'acme', name: '에이스' },
    { key: 'beta', name: '베타' },
  ]);
  api.fetchInstructionVersions.mockResolvedValue([]);
  serverHas(saved('재무', 1));
});
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

describe('AgentInstructions', () => {
  it('칸 넷과 바꿀 수 없는 규칙의 안내를 보인다', async () => {
    await open();
    for (const label of ['공통', 'SOL', 'FIN', 'LAW'])
      expect(screen.getByLabelText(`${label} 지침`)).toBeTruthy();
    expect(
      screen.getByText('근거 · 출처 · 웹 · 보안 규칙은 바꿀 수 없습니다.'),
    ).toBeTruthy();
    expect(screen.queryByLabelText('공통 역할 설명')).toBeNull();
    expect(section().getByText(/버전 1 · 황정민/)).toBeTruthy();
  });

  it('권한이 없으면 이유만 보이고 칸은 나오지 않는다', async () => {
    api.listAgentTenants.mockRejectedValue(new RbacApiError(403, '권한 없음'));
    render(<KnowledgeAdmin />);
    expect((await screen.findByRole('alert')).textContent).toContain(
      '권한 없음',
    );
    expect(api.fetchAgentInstructions).not.toHaveBeenCalled();
  });

  it('고친 버전과 함께 저장하고, 저장한 뒤에는 저장할 것이 없다', async () => {
    api.saveInstruction.mockResolvedValue({ version: 2 });
    await open();
    expect(saveButton().disabled).toBe(true);
    write('새 글 ');
    serverHas(saved('새 글', 2));
    fireEvent.click(saveButton());

    await section().findByText('저장했어요(버전 2).');
    expect(api.saveInstruction).toHaveBeenCalledWith(
      'acme',
      'fin',
      { requestId: expect.any(String), expectedVersion: 1 },
      '새 글 ',
    );
    expect(box().value).toBe('새 글');
    expect(saveButton().disabled).toBe(true);
  });

  it('상한을 넘으면 저장할 수 없고 안내한다. 이모지는 한 글자로 센다', async () => {
    await open();
    write(`${'🙂'.repeat(10)}\n`);
    expect(section().getByText('10 / 10자')).toBeTruthy();
    expect(saveButton().disabled).toBe(false);
    write('🙂'.repeat(11));
    expect(saveButton().disabled).toBe(true);
    expect(section().getByRole('alert').textContent).toContain(
      '10자를 넘어 저장할 수 없습니다',
    );
  });

  it('기본판이 바뀌었으면 알리고, 같은 글로 다시 저장할 수 있다', async () => {
    serverHas({ ...saved('재무', 1), baseChanged: true });
    api.saveInstruction.mockResolvedValue({ version: 2 });
    await open();
    expect(section().getByText(/기본판이 바뀌었어요/)).toBeTruthy();
    serverHas(saved('재무', 2));
    fireEvent.click(saveButton());
    await waitFor(() =>
      expect(section().queryByText(/기본판이 바뀌었어요/)).toBeNull(),
    );
    expect(api.saveInstruction.mock.calls[0][3]).toBe('재무');
  });
});

describe('겹치는 저장과 재전송', () => {
  it('다른 관리자가 먼저 저장했으면 쓰던 글을 두고, 확인한 뒤에야 그 위에 저장한다', async () => {
    api.saveInstruction.mockRejectedValueOnce(new RbacApiError(409, '먼저'));
    await open();
    write('내 글');
    serverHas(saved('남의 글', 2, '전도연'));
    fireEvent.click(saveButton());

    const resume = await section().findByRole('button', {
      name: '버전 2 위에 이어서 쓰기',
    });
    expect(box().value).toBe('내 글');
    expect(saveButton().disabled).toBe(true);
    expect(section().queryByText('먼저')).toBeNull();

    api.saveInstruction.mockResolvedValue({ version: 3 });
    fireEvent.click(resume);
    fireEvent.click(saveButton());
    await waitFor(() => expect(api.saveInstruction).toHaveBeenCalledTimes(2));
    const [first, second] = api.saveInstruction.mock.calls.map(
      ([, , request]) => request,
    );
    expect(second.expectedVersion).toBe(2);
    expect(second.requestId).not.toBe(first.requestId);
  });

  it('안내를 보고 글을 되돌려도, 가려 둔 거절의 말이 다시 나오지 않는다', async () => {
    api.saveInstruction.mockRejectedValueOnce(new RbacApiError(409, '먼저'));
    await open();
    const before = box().value;
    write('내 글');
    serverHas(saved('남의 글', 2, '전도연'));
    fireEvent.click(saveButton());
    await section().findByText(/다른 관리자가 먼저 저장했어요\(버전 2\)/);
    write(before);
    await waitFor(() => expect(box().value).toBe('남의 글'));
    expect(section().queryByText('먼저')).toBeNull();
  });

  it('바뀐 글을 다시 읽지 못하면 거절의 말을 보인다', async () => {
    api.saveInstruction.mockRejectedValueOnce(new RbacApiError(409, '먼저'));
    await open();
    write('내 글');
    api.fetchAgentInstructions.mockRejectedValue(new Error('offline'));
    fireEvent.click(saveButton());
    await section().findByText('먼저');
    expect(box().value).toBe('내 글');
  });

  it('다른 칸을 저장하며 다시 읽어도, 쓰던 글이 남의 저장을 모르고 덮지 않는다', async () => {
    api.saveInstruction.mockResolvedValue({ version: 1 });
    await open();
    write('내 글');
    serverHas(saved('남의 글', 2, '전도연'));
    const law = screen.getByLabelText<HTMLTextAreaElement>('LAW 지침');
    fireEvent.change(law, { target: { value: '법무' } });
    fireEvent.click(
      within(law.closest('section') as HTMLElement).getByRole('button', {
        name: '지침 저장',
      }),
    );

    await section().findByText(/다른 관리자가 먼저 저장했어요\(버전 2\)/);
    expect(box().value).toBe('내 글');
    expect(saveButton().disabled).toBe(true);
  });

  it('응답을 못 받은 저장은 같은 요청으로 다시 보내고, 글을 바꾸면 새 요청이다', async () => {
    api.saveInstruction.mockRejectedValue(new TypeError('Failed to fetch'));
    await open();
    write('내 글');
    fireEvent.click(saveButton());
    await section().findByText(/저장됐는지 확인하지 못했어요/);
    expect(box().value).toBe('내 글');
    fireEvent.click(saveButton());
    await waitFor(() => expect(saveButton().disabled).toBe(false));
    write('고친 글');
    fireEvent.click(saveButton());
    await waitFor(() => expect(api.saveInstruction).toHaveBeenCalledTimes(3));

    const [first, second, third] = api.saveInstruction.mock.calls.map(
      ([, , request]) => request,
    );
    expect(second).toEqual(first);
    expect(third.requestId).not.toBe(first.requestId);
  });
});

describe('응답을 잃은 뒤 목록을 다시 읽었을 때', () => {
  /** LAW 칸을 저장해 네 칸을 다시 읽게 한다. */
  async function reloadWith(fin: Partial<InstructionSlot>) {
    serverHas(fin);
    const before = api.fetchAgentInstructions.mock.calls.length;
    api.saveInstruction.mockResolvedValueOnce({ version: 1 });
    const law = screen.getByLabelText<HTMLTextAreaElement>('LAW 지침');
    fireEvent.change(law, { target: { value: `법무 ${before}` } });
    fireEvent.click(
      within(law.closest('section') as HTMLElement).getByRole('button', {
        name: '지침 저장',
      }),
    );
    await waitFor(() =>
      expect(api.fetchAgentInstructions.mock.calls.length).toBe(before + 1),
    );
  }

  it('이어서 쓰기를 고른 저장은 새 버전을 보고 한 새 요청이다', async () => {
    api.saveInstruction.mockRejectedValueOnce(new TypeError('Failed to fetch'));
    await open();
    write('내 글');
    fireEvent.click(saveButton());
    await section().findByText(/저장됐는지 확인하지 못했어요/);
    await reloadWith(saved('남의 글', 2, '전도연'));
    fireEvent.click(
      await section().findByRole('button', { name: '버전 2 위에 이어서 쓰기' }),
    );
    api.saveInstruction.mockResolvedValueOnce({ version: 3 });
    fireEvent.click(saveButton());

    const calls = api.saveInstruction.mock.calls.filter(
      ([, key]) => key === 'fin',
    );
    expect(calls).toHaveLength(2);
    expect(calls[1][2].expectedVersion).toBe(2);
    expect(calls[1][2].requestId).not.toBe(calls[0][2].requestId);
  });

  it('내 저장이 들어가 있었으면 남의 저장이라고 하지 않고 받아들인다', async () => {
    api.saveInstruction.mockRejectedValueOnce(new TypeError('Failed to fetch'));
    await open();
    write('내 글 ');
    fireEvent.click(saveButton());
    await section().findByText(/저장됐는지 확인하지 못했어요/);
    await reloadWith(saved('내 글', 2));

    await section().findByText('지금 저장된 글과 같아요(버전 2).');
    expect(section().queryByText(/다른 관리자가 먼저 저장했어요/)).toBeNull();
    expect(box().value).toBe('내 글');
  });

  it('쓰던 글을 손으로 되돌리면 새 버전의 글을 보인다', async () => {
    await open();
    write('재무!');
    await reloadWith(saved('남의 글', 2, '전도연'));
    await section().findByText(/다른 관리자가 먼저 저장했어요/);
    write('재무');
    expect(box().value).toBe('남의 글');
    expect(section().queryByText(/다른 관리자가 먼저 저장했어요/)).toBeNull();
  });

  it('요청 한도에 막힌 재전송도 같은 요청으로 다시 보낸다', async () => {
    api.saveInstruction
      .mockRejectedValueOnce(new TypeError('Failed to fetch'))
      .mockRejectedValueOnce(new RbacApiError(429, '요청이 많아요'))
      .mockResolvedValueOnce({ version: 2 });
    await open();
    write('내 글');
    fireEvent.click(saveButton());
    await section().findByText(/저장됐는지 확인하지 못했어요/);
    fireEvent.click(saveButton());
    await section().findByText('요청이 많아요');
    fireEvent.click(saveButton());
    await section().findByText('저장했어요(버전 2).');

    const requests = api.saveInstruction.mock.calls.map(([, , r]) => r);
    expect(requests[1]).toEqual(requests[0]);
    expect(requests[2]).toEqual(requests[0]);
  });

  it('바뀌었다가 원래대로 돌아온 역할 설명도 새 요청으로 바꾼다', async () => {
    api.saveAgentRole.mockRejectedValueOnce(new TypeError('Failed to fetch'));
    await open();
    const input = screen.getByLabelText<HTMLInputElement>('FIN 역할 설명');
    const save = () =>
      fireEvent.click(
        section().getByRole('button', { name: '역할 설명 저장' }),
      );
    fireEvent.change(input, { target: { value: '자금' } });
    save();
    await section().findByText(/저장됐는지 확인하지 못했어요/);
    await reloadWith({ ...saved('재무', 1), role: '자금' });
    await reloadWith({ ...saved('재무', 1), role: null });
    await waitFor(() => expect(input.value).toBe(''));
    api.saveAgentRole.mockResolvedValueOnce(undefined);
    fireEvent.change(input, { target: { value: '자금' } });
    save();

    const [first, second] = api.saveAgentRole.mock.calls;
    expect(second[2]).not.toBe(first[2]);
  });

  it('그사이 다른 관리자가 바꾼 역할 설명을 다시 바꾸면 새 요청이다', async () => {
    api.saveAgentRole.mockRejectedValueOnce(new TypeError('Failed to fetch'));
    await open();
    const input = screen.getByLabelText<HTMLInputElement>('FIN 역할 설명');
    const save = () =>
      fireEvent.click(
        section().getByRole('button', { name: '역할 설명 저장' }),
      );
    fireEvent.change(input, { target: { value: '자금' } });
    save();
    await section().findByText(/저장됐는지 확인하지 못했어요/);
    await reloadWith({ ...saved('재무', 1), role: '자금' });
    await reloadWith({ ...saved('재무', 1), role: '세무' });
    await waitFor(() => expect(input.value).toBe('세무'));
    api.saveAgentRole.mockResolvedValueOnce(undefined);
    fireEvent.change(input, { target: { value: '자금' } });
    save();

    const [first, second] = api.saveAgentRole.mock.calls;
    expect(second[3]).toBe('자금');
    expect(second[2]).not.toBe(first[2]);
  });
});

describe('이력과 되돌리기', () => {
  const version = (content: string, number: number, savedBy = '황정민') => ({
    ...saved(content, number, savedBy),
    imported: false,
    restoredFrom: null,
  });

  it('화면보다 새 버전이 이력에 있으면 그것을 지금 쓰는 글로 보이고 칸도 다시 읽는다', async () => {
    api.fetchInstructionVersions.mockResolvedValue([
      version('남의 글', 2, '전도연'),
      version('재무', 1),
    ]);
    await open();
    serverHas(saved('남의 글', 2, '전도연'));
    fireEvent.click(section().getByRole('button', { name: '이력 보기' }));

    await section().findByRole('button', { name: '버전 1의 글로 되돌리기' });
    expect(
      section().queryByRole('button', { name: '버전 2의 글로 되돌리기' }),
    ).toBeNull();
    await waitFor(() => expect(box().value).toBe('남의 글'));
  });

  it('되돌리기의 답을 못 받으면 다시 되돌리라고 하고, 같은 요청으로 보낸다', async () => {
    serverHas(saved('둘째', 2));
    api.fetchInstructionVersions.mockResolvedValue([
      version('둘째', 2),
      version('처음', 1),
    ]);
    api.restoreInstruction.mockRejectedValue(new TypeError('Failed to fetch'));
    await open();
    fireEvent.click(section().getByRole('button', { name: '이력 보기' }));
    for (const times of [1, 2]) {
      const restore = await section().findByRole<HTMLButtonElement>('button', {
        name: '버전 1의 글로 되돌리기',
      });
      await waitFor(() => expect(restore.disabled).toBe(false));
      fireEvent.click(restore);
      fireEvent.click(await screen.findByRole('button', { name: '되돌리기' }));
      await waitFor(() =>
        expect(api.restoreInstruction).toHaveBeenCalledTimes(times),
      );
      await section().findByText(/이력에서 같은 버전을 다시 되돌려 주세요/);
    }
    const [first, second] = api.restoreInstruction.mock.calls;
    expect(second[2]).toEqual(first[2]);
  });

  it('다른 관리자의 저장을 알리는 동안에도 되돌리기의 실패는 보인다', async () => {
    api.saveInstruction.mockRejectedValueOnce(new RbacApiError(409, '먼저'));
    api.fetchInstructionVersions.mockResolvedValue([
      version('남의 글', 2),
      version('처음', 1),
    ]);
    api.restoreInstruction.mockRejectedValue(new TypeError('Failed to fetch'));
    await open();
    write('내 글');
    serverHas(saved('남의 글', 2, '전도연'));
    fireEvent.click(saveButton());
    await section().findByText(/다른 관리자가 먼저 저장했어요\(버전 2\)/);
    fireEvent.click(section().getByRole('button', { name: '이력 보기' }));
    fireEvent.click(
      await section().findByRole('button', { name: '버전 1의 글로 되돌리기' }),
    );
    fireEvent.click(await screen.findByRole('button', { name: '되돌리기' }));
    await section().findByText(/되돌렸는지 확인하지 못했어요/);
    section().getByText(/다른 관리자가 먼저 저장했어요\(버전 2\)/);
  });

  it('저장한 뒤 다시 읽기에 실패해도, 쓰던 글을 버리면 방금 저장한 글로 돌아간다', async () => {
    api.saveInstruction.mockResolvedValue({ version: 2 });
    await open();
    write('새 글');
    api.fetchAgentInstructions.mockRejectedValue(
      new TypeError('Failed to fetch'),
    );
    fireEvent.click(saveButton());
    await section().findByText(/최신 정보를 불러오지 못했어요/);
    write('새 글 더');
    fireEvent.click(section().getByRole('button', { name: '쓰던 글 버리기' }));
    expect(box().value).toBe('새 글');

    write('새 글 둘');
    fireEvent.click(saveButton());
    await waitFor(() => expect(api.saveInstruction).toHaveBeenCalledTimes(2));
    expect(api.saveInstruction.mock.calls[1][2].expectedVersion).toBe(2);
  });

  it('이력을 새 버전부터 보이고, 확인을 거쳐 이전 버전으로 되돌린다', async () => {
    serverHas(saved('둘째', 2));
    api.fetchInstructionVersions.mockResolvedValue([
      { ...saved('둘째', 2), imported: false, restoredFrom: null },
      {
        ...saved('처음', 1),
        savedBy: null,
        imported: true,
        restoredFrom: null,
      },
    ]);
    api.restoreInstruction.mockResolvedValue({ version: 3 });
    await open();
    fireEvent.click(section().getByRole('button', { name: '이력 보기' }));
    expect(await section().findByText(/설치 파일/)).toBeTruthy();
    expect(
      section().queryByRole('button', { name: '버전 2의 글로 되돌리기' }),
    ).toBeNull();

    fireEvent.click(
      section().getByRole('button', { name: '버전 1의 글로 되돌리기' }),
    );
    serverHas(saved('처음', 3));
    fireEvent.click(await screen.findByRole('button', { name: '되돌리기' }));

    await waitFor(() => expect(box().value).toBe('처음'));
    expect(api.restoreInstruction).toHaveBeenCalledWith(
      'acme',
      'fin',
      { requestId: expect.any(String), expectedVersion: 2 },
      1,
    );
    await waitFor(() =>
      expect(api.fetchInstructionVersions).toHaveBeenCalledTimes(2),
    );
  });
});

describe('역할 설명', () => {
  it('바꾼 설명을 저장하고, 상한을 넘으면 저장할 수 없다', async () => {
    api.saveAgentRole.mockResolvedValue(undefined);
    await open();
    const input = screen.getByLabelText<HTMLInputElement>('FIN 역할 설명');
    const button = section().getByRole<HTMLButtonElement>('button', {
      name: '역할 설명 저장',
    });
    expect(input.placeholder).toBe('기본 설명');
    fireEvent.change(input, { target: { value: '여섯글자설명' } });
    expect(button.disabled).toBe(true);
    fireEvent.change(input, { target: { value: '자금' } });
    serverHas({ ...saved('재무', 1), role: '자금' });
    fireEvent.click(button);
    await section().findByText('역할 설명을 저장했어요.');
    expect(api.saveAgentRole).toHaveBeenCalledWith(
      'acme',
      'fin',
      expect.any(String),
      '자금',
    );
  });
});

describe('저장하지 않은 글이 있을 때', () => {
  it('보조 키를 누르면 링크는 묻지 않고, 이 화면을 떠나는 버튼은 묻는다', async () => {
    const ask = vi.spyOn(window, 'confirm').mockReturnValue(false);
    const pressed = vi.fn((event: Event) => event.preventDefault());
    const link = document.createElement('a');
    link.href = '/collab';
    const button = document.createElement('button');
    button.dataset.leavesPage = '';
    for (const element of [link, button]) {
      element.addEventListener('click', pressed);
      document.body.append(element);
    }
    await open();
    write('내 글');

    fireEvent.click(link, { ctrlKey: true });
    expect(ask).not.toHaveBeenCalled();
    expect(pressed).toHaveBeenCalledTimes(1);
    fireEvent.click(button, { ctrlKey: true });
    expect(ask).toHaveBeenCalledTimes(1);
    expect(pressed).toHaveBeenCalledTimes(1);
    link.remove();
    button.remove();
  });

  it('회사를 바꾸거나 링크를 누르면 묻고, 거절하면 그대로 있는다', async () => {
    const ask = vi.spyOn(window, 'confirm').mockReturnValue(false);
    const follow = vi.fn((event: Event) => event.preventDefault());
    const link = document.createElement('a');
    link.href = '/collab';
    link.addEventListener('click', follow);
    document.body.append(link);
    await open();
    const company = screen.getByLabelText<HTMLSelectElement>(/회사/);

    fireEvent.click(link);
    expect(ask).not.toHaveBeenCalled();
    expect(follow).toHaveBeenCalledTimes(1);

    write('내 글');
    fireEvent.click(link);
    fireEvent.change(company, { target: { value: 'beta' } });
    expect(ask).toHaveBeenCalledTimes(2);
    expect(follow).toHaveBeenCalledTimes(1);
    expect(company.value).toBe('acme');
    expect(box().value).toBe('내 글');
    expect(
      fireEvent(window, new Event('beforeunload', { cancelable: true })),
    ).toBe(false);

    ask.mockReturnValue(true);
    fireEvent.change(company, { target: { value: 'beta' } });
    await waitFor(() =>
      expect(api.fetchAgentInstructions).toHaveBeenLastCalledWith('beta'),
    );
    await waitFor(() => expect(box().value).toBe('재무'));
    link.remove();
  });
});
