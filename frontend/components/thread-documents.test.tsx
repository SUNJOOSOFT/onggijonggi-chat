// @vitest-environment jsdom
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  ThreadDocumentsButton,
  ThreadDocumentsPanel,
  ThreadDocumentsProvider,
} from './thread-documents';
import * as api from '@/lib/api/thread-documents';
import { notifyRateLimited, resetRateLimitForTest } from '@/lib/api/rate-limit';

vi.mock('@/lib/api/thread-documents', () => ({
  listThreadDocuments: vi.fn(),
  uploadThreadDocument: vi.fn(),
  changeThreadDocument: vi.fn(),
  changeThreadDocumentGrade: vi.fn(),
  downloadThreadDocument: vi.fn(),
  downloadThreadAttachment: vi.fn(),
  registerThreadAttachment: vi.fn(),
  listThreadOutputs: vi.fn(),
  downloadThreadOutput: vi.fn(),
}));
const doc: api.ThreadDocument = {
  id: 'doc1',
  fileName: 'guide.txt',
  size: 100,
  status: 'PENDING',
  pinned: false,
  own: true,
  canPin: true,
  canUnpin: true,
  canDelete: true,
  canReadOriginal: true,
  canReprocess: false,
  grade: 'PENDING',
  judgedGrade: 'PENDING',
  gradeReason: null,
  gradeTargets: [],
  createdAt: '2026-10-02T00:00:00Z',
};
const listing: api.ThreadDocumentsListing = {
  threadStatus: 'ACTIVE',
  canUpload: true,
  documents: [doc],
  attachments: [],
  gradeNames: { NORMAL: '일반', INTERNAL: '대외비', SECRET: '기밀' },
};
const attachment: api.ThreadAttachment = {
  id: 'file1',
  fileName: '근로기준법.pdf',
  size: 2048,
  senderSubject: 'sub-kim',
  own: false,
  canReadOriginal: true,
  canRegister: true,
  registered: false,
  createdAt: '2026-10-14T00:00:00Z',
};
/** 좁은 화면 구성: 헤더 버튼으로 여는 시트. */
function room(threadId: string, available = true) {
  return (
    <ThreadDocumentsProvider threadId={threadId} available={available}>
      <ThreadDocumentsButton />
    </ThreadDocumentsProvider>
  );
}
function denied() {
  return Object.assign(new Error('접근 불가'), { status: 404 });
}
function open() {
  fireEvent.click(screen.getByRole('button', { name: /방 문서/ }));
}
function close() {
  fireEvent.click(screen.getByRole('button', { name: 'Close' }));
}
/** 방 문서·출력·채팅 첨부 탭을 고른다. 출력 탭은 출력을 읽은 뒤에 생기므로 나타날 때까지 기다린다. */
async function showTab(name: RegExp) {
  fireEvent.click(await screen.findByRole('tab', { name }));
}
/** 문서 행의 ⋯ 메뉴를 키보드로 연다(jsdom에는 Radix 메뉴가 쓰는 포인터 이벤트가 없다). */
async function menu(item: string) {
  fireEvent.keyDown(screen.getByRole('button', { name: '문서 작업' }), {
    key: 'Enter',
  });
  return screen.findByRole('menuitem', { name: item });
}
async function choose(item: string) {
  fireEvent.click(await menu(item));
}
function select(file: File) {
  fireEvent.change(screen.getByLabelText('등록할 방 문서'), {
    target: { files: [file] },
  });
}
beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(api.listThreadDocuments).mockResolvedValue(listing);
  vi.mocked(api.listThreadOutputs).mockResolvedValue([]);
  vi.mocked(api.changeThreadDocument).mockResolvedValue();
});
afterEach(() => {
  cleanup();
  resetRateLimitForTest();
});

describe('보안 등급', () => {
  const raised: api.ThreadDocument = {
    ...doc,
    grade: 'SECRET',
    judgedGrade: 'INTERNAL',
    gradeReason: '업무 자료다',
    gradeTargets: ['NORMAL', 'INTERNAL'],
  };
  function show(...documents: api.ThreadDocument[]) {
    vi.mocked(api.listThreadDocuments).mockResolvedValue({
      ...listing,
      documents,
    });
    render(room('room'));
    open();
  }
  const submit = () => screen.getByRole('button', { name: '등급 바꾸기' });
  const reason = () => screen.getByRole('textbox', { name: /이유/ });
  const sent = (call: number) =>
    vi.mocked(api.changeThreadDocumentGrade).mock.calls[call][2];

  it('칩은 배포가 정한 이름이고, 초점을 두면 최종 등급이 아니라 AI 판정과 그 이유를 보인다', async () => {
    show(raised);
    const chip = await screen.findByRole('button', { name: '기밀' });
    fireEvent.focus(chip);
    expect((await screen.findByRole('tooltip')).textContent).toContain(
      'AI 판정: 대외비 — 업무 자료다',
    );
  });

  it('판정 전이면 그렇게 보이고, 이유 없는 기본 등급을 AI 판정이라고 하지 않는다', async () => {
    show(doc, {
      ...doc,
      id: 'doc2',
      grade: 'INTERNAL',
      judgedGrade: 'INTERNAL',
    });
    await screen.findByRole('button', { name: '등급 판정 전' });
    fireEvent.focus(screen.getByRole('button', { name: '대외비' }));
    expect((await screen.findByRole('tooltip')).textContent).toContain(
      '기준 등급: 대외비',
    );
  });

  it('바꿀 수 있는 등급이 없으면 메뉴를 쓸 수 없다', async () => {
    show(doc);
    await screen.findByText('guide.txt');
    expect((await menu('등급 변경')).getAttribute('aria-disabled')).toBe(
      'true',
    );
  });

  it('고를 수 있는 등급만 보이고, 낮출 때는 이유를 적어야 보낼 수 있다', async () => {
    show(raised);
    await screen.findByText('guide.txt');
    await choose('등급 변경');
    expect(screen.getAllByRole('radio')).toHaveLength(2);
    fireEvent.click(screen.getByRole('radio', { name: '일반' }));
    expect((submit() as HTMLButtonElement).disabled).toBe(true);
    fireEvent.change(reason(), { target: { value: ' 공개됐다 ' } });
    fireEvent.click(submit());
    await waitFor(() => expect(screen.queryByRole('radio')).toBeNull());
    expect(vi.mocked(api.changeThreadDocumentGrade).mock.calls[0]).toEqual([
      'room',
      'doc1',
      {
        requestId: expect.any(String),
        grade: 'NORMAL',
        expected: 'SECRET',
        expectedJudged: 'INTERNAL',
        reason: '공개됐다',
      },
    ]);
  });

  it('올릴 때는 이유가 없어도 되고, 판정 전에 기밀로 정하는 것도 올리기다', async () => {
    show({ ...doc, gradeTargets: ['SECRET'] });
    await screen.findByText('guide.txt');
    await choose('등급 변경');
    fireEvent.click(submit());
    await waitFor(() =>
      expect(api.changeThreadDocumentGrade).toHaveBeenCalled(),
    );
    expect(sent(0)).toMatchObject({
      grade: 'SECRET',
      expected: 'PENDING',
      expectedJudged: 'PENDING',
      reason: null,
    });
  });

  it('실패하면 창을 남기고, 그사이 목록이 바뀌어도 연 순간의 값과 같은 요청 UUID로 다시 보낸다', async () => {
    vi.mocked(api.changeThreadDocumentGrade)
      .mockRejectedValueOnce(new Error('연결 끊김'))
      .mockRejectedValueOnce(new Error('연결 끊김'))
      .mockResolvedValue();
    show(raised);
    await screen.findByText('guide.txt');
    await choose('등급 변경');
    fireEvent.click(screen.getByRole('radio', { name: '대외비' }));
    fireEvent.change(reason(), { target: { value: '잘못 올렸다' } });
    fireEvent.click(submit());
    expect((await screen.findByRole('alert')).textContent).toBe('연결 끊김');

    // 서버에는 이미 반영돼 있었다. 폴링이 새 등급을 가져온다.
    vi.mocked(api.listThreadDocuments).mockResolvedValue({
      ...listing,
      documents: [{ ...raised, grade: 'INTERNAL', gradeTargets: ['SECRET'] }],
    });
    const reads = vi.mocked(api.listThreadDocuments).mock.calls.length;
    await act(async () => {
      document.dispatchEvent(new Event('visibilitychange'));
    });
    expect(vi.mocked(api.listThreadDocuments).mock.calls.length).toBe(
      reads + 1,
    );
    fireEvent.click(submit());
    await waitFor(() =>
      expect(api.changeThreadDocumentGrade).toHaveBeenCalledTimes(2),
    );
    expect(sent(1)).toEqual(sent(0));

    await screen.findByRole('alert');
    fireEvent.change(reason(), { target: { value: '다른 이유' } });
    fireEvent.click(submit());
    await waitFor(() =>
      expect(api.changeThreadDocumentGrade).toHaveBeenCalledTimes(3),
    );
    expect(sent(2).requestId).not.toBe(sent(0).requestId);
  });

  it('그사이 등급이 바뀌었으면 다시 열라고 알리고, 닫으면 목록을 다시 읽는다', async () => {
    vi.mocked(api.changeThreadDocumentGrade).mockRejectedValue(
      Object.assign(new Error('충돌'), { status: 409 }),
    );
    show({ ...doc, gradeTargets: ['SECRET'] });
    await screen.findByText('guide.txt');
    await choose('등급 변경');
    fireEvent.click(submit());
    expect((await screen.findByRole('alert')).textContent).toContain(
      '창을 닫고 다시 열어',
    );
    const reads = vi.mocked(api.listThreadDocuments).mock.calls.length;
    fireEvent.click(screen.getByRole('button', { name: '취소' }));
    await waitFor(() =>
      expect(vi.mocked(api.listThreadDocuments).mock.calls.length).toBe(
        reads + 1,
      ),
    );
    expect(screen.queryByRole('alert')).toBeNull();
  });
});

describe('패널 접기와 진행 중 업로드', () => {
  it('닫힌 동안 성공한 업로드는 다시 열어도 이전 파일을 재전송하지 않는다', async () => {
    let resolveUpload!: (value: api.ThreadDocument) => void;
    vi.mocked(api.uploadThreadDocument).mockImplementation(
      () =>
        new Promise((resolve) => {
          resolveUpload = resolve;
        }),
    );
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    select(new File(['text'], 'new.txt'));
    close();
    await act(async () => resolveUpload(doc));
    open();
    await screen.findByText('guide.txt');
    expect(screen.queryByText('new.txt')).toBeNull();
    expect(screen.queryByRole('button', { name: '다시 시도' })).toBeNull();
    expect(api.uploadThreadDocument).toHaveBeenCalledTimes(1);
  });

  it('닫았다 다시 연 동안 실패하면 파일과 재시도 UUID를 유지하고 오류를 표시한다', async () => {
    let rejectUpload!: (error: Error) => void;
    vi.mocked(api.uploadThreadDocument).mockImplementationOnce(
      () =>
        new Promise((_, reject) => {
          rejectUpload = reject;
        }),
    );
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    select(new File(['text'], 'new.txt'));
    const id = vi.mocked(api.uploadThreadDocument).mock.calls[0][1];
    close();
    open();
    await screen.findByText('guide.txt');
    await act(async () => rejectUpload(new Error('업로드 실패')));
    expect(screen.getByRole('alert').textContent).toContain('업로드 실패');
    fireEvent.click(screen.getByRole('button', { name: '다시 시도' }));
    await waitFor(() =>
      expect(api.uploadThreadDocument).toHaveBeenCalledTimes(2),
    );
    expect(vi.mocked(api.uploadThreadDocument).mock.calls[1][1]).toBe(id);
  });
});

describe('방 문서 실제 UI', () => {
  it.each(['pin', 'unpin', 'delete'] as const)(
    '%s 응답 유실 뒤 같은 의도의 재시도는 요청 UUID를 재사용한다',
    async (action) => {
      vi.mocked(api.listThreadDocuments).mockResolvedValue({
        ...listing,
        documents: [{ ...doc, pinned: action === 'unpin' }],
      });
      vi.mocked(api.changeThreadDocument)
        .mockRejectedValueOnce(new Error('응답 유실'))
        .mockResolvedValue();
      render(room('room'));
      open();
      await screen.findByText('guide.txt');
      const label =
        action === 'pin'
          ? '고정'
          : action === 'unpin'
            ? '고정 해제'
            : '삭제 확인';
      if (action === 'delete') await choose('삭제');
      fireEvent.click(screen.getByRole('button', { name: label }));
      await screen.findByText('응답 유실');
      fireEvent.click(screen.getByRole('button', { name: label }));
      await waitFor(() =>
        expect(api.changeThreadDocument).toHaveBeenCalledTimes(2),
      );
      const calls = vi.mocked(api.changeThreadDocument).mock.calls;
      expect(calls[1][3]).toBe(calls[0][3]);
    },
  );
  it('성공이 확인된 뒤 새 변경은 새 요청 UUID를 사용한다', async () => {
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    fireEvent.click(screen.getByRole('button', { name: '고정' }));
    await waitFor(() =>
      expect(api.listThreadDocuments).toHaveBeenCalledTimes(3),
    );
    await waitFor(() =>
      expect(
        (
          screen.getByRole('button', {
            name: '고정',
          }) as HTMLButtonElement
        ).disabled,
      ).toBe(false),
    );
    fireEvent.click(screen.getByRole('button', { name: '고정' }));
    await waitFor(() =>
      expect(api.changeThreadDocument).toHaveBeenCalledTimes(2),
    );
    const calls = vi.mocked(api.changeThreadDocument).mock.calls;
    expect(calls[1][3]).not.toBe(calls[0][3]);
  });
  it('실패 뒤 반대 변경을 선택하면 이전 요청 UUID를 재사용하지 않는다', async () => {
    vi.mocked(api.changeThreadDocument).mockRejectedValueOnce(
      new Error('응답 유실'),
    );
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    fireEvent.click(screen.getByRole('button', { name: '고정' }));
    await screen.findByText('응답 유실');
    vi.mocked(api.listThreadDocuments).mockResolvedValue({
      ...listing,
      documents: [{ ...doc, pinned: true }],
    });
    fireEvent.click(screen.getByRole('button', { name: '목록 다시 조회' }));
    fireEvent.click(await screen.findByRole('button', { name: '고정 해제' }));
    await waitFor(() =>
      expect(api.changeThreadDocument).toHaveBeenCalledTimes(2),
    );
    const calls = vi.mocked(api.changeThreadDocument).mock.calls;
    expect(calls[1][2]).toBe('unpin');
    expect(calls[1][3]).not.toBe(calls[0][3]);
  });
  it('실패 뒤 방을 바꾸면 같은 문서의 변경에도 새 요청 UUID를 사용한다', async () => {
    vi.mocked(api.changeThreadDocument).mockRejectedValueOnce(
      new Error('응답 유실'),
    );
    const { rerender } = render(room('old'));
    open();
    await screen.findByText('guide.txt');
    fireEvent.click(screen.getByRole('button', { name: '고정' }));
    await screen.findByText('응답 유실');
    rerender(room('new'));
    await screen.findByText('guide.txt');
    fireEvent.click(screen.getByRole('button', { name: '고정' }));
    await waitFor(() =>
      expect(api.changeThreadDocument).toHaveBeenCalledTimes(2),
    );
    const calls = vi.mocked(api.changeThreadDocument).mock.calls;
    expect(calls[1][0]).toBe('new');
    expect(calls[1][3]).not.toBe(calls[0][3]);
  });
  it.each(['locked', 'missing', 'denied'] as const)(
    '삭제 확인 중 최신 조회가 %s이면 확인창을 닫는다',
    async (state) => {
      render(room('room'));
      open();
      await screen.findByText('guide.txt');
      await choose('삭제');
      expect(screen.getByRole('alertdialog')).toBeTruthy();
      if (state === 'denied')
        vi.mocked(api.listThreadDocuments).mockRejectedValue(denied());
      else
        vi.mocked(api.listThreadDocuments).mockResolvedValue({
          ...listing,
          documents: state === 'missing' ? [] : [{ ...doc, canDelete: false }],
        });
      // 확인창이 뒤 화면을 가리므로 다음 폴링 대신 숨은 버튼을 직접 누른다.
      fireEvent.click(
        screen.getByRole('button', { name: '목록 다시 조회', hidden: true }),
      );
      await waitFor(() => expect(screen.queryByRole('alertdialog')).toBeNull());
      expect(api.changeThreadDocument).not.toHaveBeenCalled();
    },
  );
  it.each([
    ['PENDING', '처리 대기'],
    ['PROCESSING', '처리 중'],
    ['READY', '검색 준비 완료'],
    ['FAILED', '처리 실패'],
  ] as const)('처리 상태 %s를 %s로 구분해 표시한다', async (status, label) => {
    vi.mocked(api.listThreadDocuments).mockResolvedValue({
      ...listing,
      documents: [{ ...doc, status }],
    });
    render(room('room'));
    open();
    await screen.findByText(new RegExp(label));
  });
  it('draft는 서버 조회·업로드 없이 기존 첨부 안내만 표시한다', () => {
    render(room('draft', false));
    open();
    expect(screen.getByText(/첫 메시지를 보내/)).toBeTruthy();
    expect(api.listThreadDocuments).not.toHaveBeenCalled();
    expect(screen.queryByLabelText('등록할 방 문서')).toBeNull();
  });
  it('열린 실제 방에서 처리 상태를 표시하고 등록은 고정과 분리한다', async () => {
    vi.mocked(api.uploadThreadDocument).mockResolvedValue(doc);
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    const file = new File(['text'], 'new.txt', { type: 'text/plain' });
    select(file);
    await waitFor(() =>
      expect(api.uploadThreadDocument).toHaveBeenCalledWith(
        'room',
        expect.any(String),
        file,
      ),
    );
    expect(api.changeThreadDocument).not.toHaveBeenCalled();
    expect(screen.getByText(/처리 대기/)).toBeTruthy();
  });
  it('등록 실패 뒤 파일과 동일 등록 UUID를 유지한다', async () => {
    vi.mocked(api.uploadThreadDocument).mockRejectedValue(
      new Error('저장 실패'),
    );
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    select(new File(['text'], 'new.txt'));
    await screen.findByText('저장 실패');
    expect(screen.getByText('new.txt')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '다시 시도' }));
    await waitFor(() =>
      expect(api.uploadThreadDocument).toHaveBeenCalledTimes(2),
    );
    expect(vi.mocked(api.uploadThreadDocument).mock.calls[0][1]).toEqual(
      vi.mocked(api.uploadThreadDocument).mock.calls[1][1],
    );
  });
  it('삭제는 확인 후 실행하고 성공 뒤 조회 실패를 저장 실패로 처리하지 않는다', async () => {
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    await choose('삭제');
    expect(api.changeThreadDocument).not.toHaveBeenCalled();
    vi.mocked(api.listThreadDocuments).mockRejectedValue(
      new Error('조회 실패'),
    );
    fireEvent.click(screen.getByRole('button', { name: '삭제 확인' }));
    await screen.findByText(/변경은 저장됐지만/);
    expect(api.changeThreadDocument).toHaveBeenCalledTimes(1);
    expect(api.changeThreadDocument).toHaveBeenCalledWith(
      'room',
      'doc1',
      'delete',
      expect.any(String),
    );
  });
  it('읽기 전용 방에서는 원본만 제공하고 등록·고정·삭제를 숨긴다', async () => {
    vi.mocked(api.listThreadDocuments).mockResolvedValue({
      ...listing,
      canUpload: false,
      documents: [{ ...doc, canPin: false, canUnpin: false, canDelete: false }],
    });
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    expect(screen.getByText('이 방은 읽기 전용입니다.')).toBeTruthy();
    expect(screen.queryByRole('button', { name: '고정' })).toBeNull();
    expect(screen.queryByLabelText('등록할 방 문서')).toBeNull();
    expect(await menu('원본 내려받기')).toBeTruthy();
    expect(screen.queryByRole('menuitem', { name: '삭제' })).toBeNull();
  });
  it('늦은 이전 방 조회가 현재 방 목록을 덮지 않는다', async () => {
    let resolveOld!: (value: api.ThreadDocumentsListing) => void;
    vi.mocked(api.listThreadDocuments).mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          resolveOld = resolve;
        }),
    );
    const { rerender } = render(room('old'));
    open();
    rerender(room('new'));
    await screen.findByText('guide.txt');
    await act(async () =>
      resolveOld({ ...listing, documents: [{ ...doc, fileName: 'old.txt' }] }),
    );
    expect(screen.queryByText('old.txt')).toBeNull();
  });
  it('현재 권한을 서버가 회수하면 기존 목록과 작업 버튼을 제거한다', async () => {
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    vi.mocked(api.listThreadDocuments).mockRejectedValue(denied());
    fireEvent.click(screen.getByRole('button', { name: '목록 다시 조회' }));
    await screen.findByText('접근 불가');
    expect(screen.queryByText('guide.txt')).toBeNull();
  });
  it('일시적인 조회 실패는 마지막 목록과 확인창을 유지한다', async () => {
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    await choose('삭제');
    vi.mocked(api.listThreadDocuments).mockRejectedValue(
      Object.assign(new Error('저장소 장애'), { status: 503 }),
    );
    fireEvent.click(
      screen.getByRole('button', { name: '목록 다시 조회', hidden: true }),
    );
    await screen.findByText('저장소 장애');
    expect(screen.getByText('guide.txt')).toBeTruthy();
    expect(screen.getByRole('alertdialog')).toBeTruthy();
  });
  it('조회 성공은 변경 실패 문구를 지우지 않는다', async () => {
    vi.mocked(api.changeThreadDocument).mockRejectedValueOnce(
      new Error('상태가 바뀜'),
    );
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    fireEvent.click(screen.getByRole('button', { name: '고정' }));
    await screen.findByText('상태가 바뀜');
    fireEvent.click(screen.getByRole('button', { name: '목록 다시 조회' }));
    await waitFor(() =>
      expect(api.listThreadDocuments).toHaveBeenCalledTimes(3),
    );
    expect(screen.getByText('상태가 바뀜')).toBeTruthy();
  });
  it('실패 뒤 최신 목록을 받으면 다음 변경은 새 요청 UUID를 쓴다', async () => {
    vi.mocked(api.changeThreadDocument).mockRejectedValueOnce(
      new Error('응답 유실'),
    );
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    fireEvent.click(screen.getByRole('button', { name: '고정' }));
    await screen.findByText('응답 유실');
    fireEvent.click(screen.getByRole('button', { name: '목록 다시 조회' }));
    await waitFor(() =>
      expect(api.listThreadDocuments).toHaveBeenCalledTimes(3),
    );
    fireEvent.click(await screen.findByRole('button', { name: '고정' }));
    await waitFor(() =>
      expect(api.changeThreadDocument).toHaveBeenCalledTimes(2),
    );
    const calls = vi.mocked(api.changeThreadDocument).mock.calls;
    expect(calls[1][3]).not.toBe(calls[0][3]);
  });
  it('탭이 가려진 동안은 폴링하지 않고 돌아오면 바로 갱신한다', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    const visibility = vi.spyOn(document, 'visibilityState', 'get');
    try {
      render(room('room'));
      open();
      await screen.findByText('guide.txt');
      visibility.mockReturnValue('hidden');
      // 닫힌 동안 개수용 조회 1회 + 열 때 1회
      await act(async () => vi.advanceTimersByTime(30_000));
      expect(api.listThreadDocuments).toHaveBeenCalledTimes(2);
      visibility.mockReturnValue('visible');
      await act(async () =>
        document.dispatchEvent(new Event('visibilitychange')),
      );
      expect(api.listThreadDocuments).toHaveBeenCalledTimes(3);
    } finally {
      visibility.mockRestore();
      vi.useRealTimers();
    }
  });
  it('처리 실패 문서만 다시 처리하고 응답 유실 뒤 재시도는 같은 요청 UUID를 쓴다', async () => {
    vi.mocked(api.listThreadDocuments).mockResolvedValue({
      ...listing,
      documents: [{ ...doc, status: 'FAILED', canReprocess: true }],
    });
    vi.mocked(api.changeThreadDocument)
      .mockRejectedValueOnce(new Error('응답 유실'))
      .mockResolvedValue();
    render(room('room'));
    open();
    await screen.findByText(/처리 실패/);
    fireEvent.click(screen.getByRole('button', { name: '다시 처리' }));
    await screen.findByText('응답 유실');
    fireEvent.click(screen.getByRole('button', { name: '다시 처리' }));
    await waitFor(() =>
      expect(api.changeThreadDocument).toHaveBeenCalledTimes(2),
    );
    const calls = vi.mocked(api.changeThreadDocument).mock.calls;
    expect(calls[0][2]).toBe('reprocess');
    expect(calls[1][3]).toBe(calls[0][3]);
  });
  it.each([
    [true, '답변에 쓰이지 않습니다. 다시 처리해 주세요.'],
    [
      false,
      '답변에 쓰이지 않습니다. 올린 사람이나 방장이 다시 처리할 수 있어요.',
    ],
  ])(
    '고정된 처리 실패 문서는 답변에서 빠진다고 알린다(다시 처리 가능 %s)',
    async (canReprocess, notice) => {
      vi.mocked(api.listThreadDocuments).mockResolvedValue({
        ...listing,
        documents: [{ ...doc, status: 'FAILED', pinned: true, canReprocess }],
      });
      render(room('room'));
      open();
      expect(await screen.findByText(notice)).toBeTruthy();
    },
  );

  it('고정하지 않은 처리 실패 문서에는 답변 안내를 붙이지 않는다', async () => {
    vi.mocked(api.listThreadDocuments).mockResolvedValue({
      ...listing,
      documents: [{ ...doc, status: 'FAILED', pinned: false }],
    });
    render(room('room'));
    open();
    await screen.findByText(/처리 실패/);
    expect(screen.queryByText(/답변에 쓰이지 않습니다/)).toBeNull();
  });

  it('처리 대기 문서에는 다시 처리 버튼이 없다', async () => {
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    expect(screen.queryByRole('button', { name: '다시 처리' })).toBeNull();
  });
  it('작업 버튼은 어느 문서의 것인지 설명으로 알린다', async () => {
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    for (const name of ['고정', '문서 작업'])
      expect(
        screen.getByRole('button', { name, description: 'guide.txt' }),
      ).toBeTruthy();
  });
  it('중복 제출을 같은 이벤트 회차에서도 차단한다', async () => {
    vi.mocked(api.changeThreadDocument).mockImplementation(
      () => new Promise(() => {}),
    );
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    const pin = screen.getByRole('button', { name: '고정' });
    fireEvent.click(pin);
    fireEvent.click(pin);
    expect(api.changeThreadDocument).toHaveBeenCalledTimes(1);
  });

  it('이전 방 변경 후 조회 실패를 새 방 오류로 표시하지 않는다', async () => {
    let rejectOld!: (error: Error) => void;
    vi.mocked(api.listThreadDocuments)
      .mockResolvedValueOnce(listing)
      .mockResolvedValueOnce(listing)
      .mockImplementationOnce(
        () =>
          new Promise((_, reject) => {
            rejectOld = reject;
          }),
      )
      .mockResolvedValue(listing);
    const { rerender } = render(room('old'));
    open();
    await screen.findByText('guide.txt');
    fireEvent.click(screen.getByRole('button', { name: '고정' }));
    await waitFor(() =>
      expect(api.listThreadDocuments).toHaveBeenCalledTimes(3),
    );
    rerender(room('new'));
    await screen.findByText('guide.txt');
    await act(async () => rejectOld(new Error('이전 방 조회 중단')));
    expect(screen.queryByRole('alert')).toBeNull();
    expect(
      (screen.getByRole('button', { name: '고정' }) as HTMLButtonElement)
        .disabled,
    ).toBe(false);
  });

  it.each([false, true])(
    'FAILED 원본 열람 capability %s를 적용한다',
    async (canReadOriginal) => {
      vi.mocked(api.listThreadDocuments).mockResolvedValue({
        ...listing,
        documents: [{ ...doc, status: 'FAILED', canReadOriginal }],
      });
      render(room('room'));
      open();
      await screen.findByText('guide.txt');
      const item = await menu('원본 내려받기');
      expect(item.getAttribute('aria-disabled') === 'true').toBe(
        !canReadOriginal,
      );
    },
  );
});

describe('채팅 첨부', () => {
  it('다른 사람이 보낸 첨부에는 화면이 아는 보낸 사람 이름을 붙인다', async () => {
    vi.mocked(api.listThreadDocuments).mockResolvedValue({
      ...listing,
      attachments: [
        attachment,
        { ...attachment, id: 'file2', senderSubject: 'sub-unknown' },
      ],
    });
    render(
      <ThreadDocumentsProvider
        threadId="room"
        senderNames={new Map([['sub-kim', '김부장']])}
      >
        <ThreadDocumentsButton />
      </ThreadDocumentsProvider>,
    );
    open();
    await showTab(/^채팅 첨부/);
    expect(await screen.findByText('2KB · 김부장')).toBeTruthy();
    // 이름을 모르면 지어내지 않고 비워 둔다.
    expect(screen.getAllByText('2KB')).toHaveLength(1);
  });

  async function attachmentMenu(item: string) {
    fireEvent.keyDown(screen.getByRole('button', { name: '첨부 작업' }), {
      key: 'Enter',
    });
    return screen.findByRole('menuitem', { name: item });
  }

  it('보낸 첨부를 방 문서와 따로 보이고 원본을 내려받는다', async () => {
    vi.mocked(api.listThreadDocuments).mockResolvedValue({
      ...listing,
      attachments: [attachment],
    });
    vi.mocked(api.downloadThreadAttachment).mockResolvedValue(new Blob(['x']));
    URL.createObjectURL = vi.fn(() => 'blob:x');
    URL.revokeObjectURL = vi.fn();
    render(room('room'));
    open();
    await showTab(/^채팅 첨부/);
    expect(await screen.findByText('근로기준법.pdf')).toBeTruthy();
    expect(
      screen
        .getByRole('tab', { name: '채팅 첨부 1' })
        .getAttribute('aria-selected'),
    ).toBe('true');
    expect(screen.getByText('2KB')).toBeTruthy();
    fireEvent.click(await attachmentMenu('원본 내려받기'));
    await waitFor(() =>
      expect(api.downloadThreadAttachment).toHaveBeenCalledWith(
        'room',
        'file1',
      ),
    );
    expect(api.downloadThreadDocument).not.toHaveBeenCalled();
  });

  it('방 문서로 등록하면 목록을 다시 읽는다', async () => {
    vi.mocked(api.listThreadDocuments).mockResolvedValue({
      ...listing,
      attachments: [attachment],
    });
    vi.mocked(api.registerThreadAttachment).mockResolvedValue(doc);
    render(room('room'));
    open();
    await showTab(/^채팅 첨부/);
    await screen.findByText('근로기준법.pdf');
    const before = vi.mocked(api.listThreadDocuments).mock.calls.length;
    fireEvent.click(await attachmentMenu('방 문서로 등록'));
    await waitFor(() =>
      expect(api.registerThreadAttachment).toHaveBeenCalledWith(
        'room',
        'file1',
      ),
    );
    await waitFor(() =>
      expect(api.listThreadDocuments).toHaveBeenCalledTimes(before + 1),
    );
  });

  it('등록된 첨부와 원본 없는 첨부는 상태만 보이고 할 일을 숨긴다', async () => {
    vi.mocked(api.listThreadDocuments).mockResolvedValue({
      ...listing,
      attachments: [
        { ...attachment, registered: true, canRegister: false },
        {
          ...attachment,
          id: 'old',
          fileName: '예전.txt',
          size: null,
          own: true,
          canReadOriginal: false,
          canRegister: false,
        },
      ],
    });
    render(room('room'));
    open();
    await showTab(/^채팅 첨부/);
    expect(await screen.findByText(/방 문서로 등록됨/)).toBeTruthy();
    expect(screen.getByText('내가 보냄 · 원본 없음')).toBeTruthy();
    expect(screen.getAllByRole('button', { name: '첨부 작업' })).toHaveLength(
      1,
    );
    expect(
      (await attachmentMenu('원본 내려받기')).getAttribute('aria-disabled'),
    ).not.toBe('true');
    expect(
      screen.queryByRole('menuitem', { name: '방 문서로 등록' }),
    ).toBeNull();
  });

  it('첨부가 실린 메시지가 오면 폴링을 기다리지 않고 다시 읽는다', async () => {
    const view = (count: number) => (
      <ThreadDocumentsProvider threadId="room" attachmentCount={count}>
        <ThreadDocumentsButton />
      </ThreadDocumentsProvider>
    );
    const { rerender } = render(view(0));
    await waitFor(() =>
      expect(api.listThreadDocuments).toHaveBeenCalledTimes(1),
    );
    rerender(view(0));
    expect(api.listThreadDocuments).toHaveBeenCalledTimes(1);
    rerender(view(1));
    await waitFor(() =>
      expect(api.listThreadDocuments).toHaveBeenCalledTimes(2),
    );
  });
});

describe('출력(AI가 만든 문서)', () => {
  const output: api.ThreadOutput = {
    id: 'out1',
    fileName: '주간 보고서.docx',
    fileKind: 'DOCX',
    fileSize: 2048,
    authorSubject: 'sub-kim',
    createdAt: '2026-10-19T01:00:00Z',
    grade: null,
  };
  function roomWithNames() {
    return (
      <ThreadDocumentsProvider
        threadId="room"
        senderNames={new Map([['sub-kim', '김대리']])}
      >
        <ThreadDocumentsButton />
      </ThreadDocumentsProvider>
    );
  }

  it('출력이 없으면 빈 상태를 안내한다', async () => {
    render(room('room'));
    open();
    await showTab(/^출력/);
    expect(screen.getByRole('tab', { name: '출력 0' })).toBeTruthy();
    expect(screen.getByText(/AI가 만든 문서가 없습니다/)).toBeTruthy();
  });

  it('출력의 파일명·형식·크기·만든 사람을 보이고 눌러서 내려받는다', async () => {
    vi.mocked(api.listThreadOutputs).mockResolvedValue([output]);
    vi.mocked(api.downloadThreadOutput).mockResolvedValue(new Blob(['x']));
    URL.createObjectURL = vi.fn(() => 'blob:x');
    URL.revokeObjectURL = vi.fn();
    render(roomWithNames());
    open();
    await showTab(/^출력/);
    expect(await screen.findByText('주간 보고서.docx')).toBeTruthy();
    expect(screen.getByRole('tab', { name: '출력 1' })).toBeTruthy();
    expect(screen.getByText(/DOCX · 2KB · 김대리/)).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '출력 내려받기' }));
    await waitFor(() =>
      expect(api.downloadThreadOutput).toHaveBeenCalledWith('room', 'out1'),
    );
    expect(api.downloadThreadDocument).not.toHaveBeenCalled();
  });

  it('출력에는 물려받은 등급을 배포가 정한 이름으로 보이고, 등급을 모르는 옛 출력에는 붙이지 않는다', async () => {
    vi.mocked(api.listThreadDocuments).mockResolvedValue({
      ...listing,
      gradeNames: { ...listing.gradeNames, SECRET: '극비' },
    });
    vi.mocked(api.listThreadOutputs).mockResolvedValue([
      { ...output, id: 'secret', fileName: '기밀 보고.docx', grade: 'SECRET' },
      { ...output, id: 'old', fileName: '옛 보고.docx' },
    ]);
    render(roomWithNames());
    open();
    await showTab(/^출력/);
    const card = async (name: string) =>
      (await screen.findByText(name)).closest('li')?.textContent;
    expect(await card('기밀 보고.docx')).toContain('극비DOCX');
    expect(await card('옛 보고.docx')).toContain('옛 보고.docxDOCX');
  });

  it('출력 조회가 실패해도 방 문서 목록은 그대로 보이고 오류를 알린다', async () => {
    vi.mocked(api.listThreadOutputs).mockRejectedValue(
      new Error('출력 서비스 오류'),
    );
    render(room('room'));
    open();
    expect(await screen.findByText('guide.txt')).toBeTruthy();
    expect((await screen.findByRole('alert')).textContent).toBe(
      '출력 서비스 오류',
    );
    // 권한 문제가 아니면 출력 탭은 개수 없이 남는다.
    expect(screen.getByRole('tab', { name: '출력' })).toBeTruthy();
  });

  it('요청 한도(429)로 한 번도 못 읽으면 패널에는 문구 없이 탭만 흐리게·누를 수 없게 둔다 — 설명은 위쪽 배너가 맡는다', async () => {
    const limited = () =>
      Object.assign(new Error('요청이 너무 많아요.'), { status: 429 });
    vi.mocked(api.listThreadDocuments).mockRejectedValue(limited());
    vi.mocked(api.listThreadOutputs).mockRejectedValue(limited());
    render(room('room'));
    open();

    await waitFor(() =>
      expect(
        (screen.getByRole('tab', { name: '방 문서' }) as HTMLButtonElement)
          .disabled,
      ).toBe(true),
    );
    expect(
      (screen.getByRole('tab', { name: '출력' }) as HTMLButtonElement).disabled,
    ).toBe(true);
    expect(
      (screen.getByRole('tab', { name: '채팅 첨부' }) as HTMLButtonElement)
        .disabled,
    ).toBe(true);
    expect(screen.queryByRole('alert')).toBeNull();
    expect(screen.queryByText(/불러오지 못했어요/)).toBeNull();
    expect(screen.queryByText(/고정한 문서 중 처리가 끝난/)).toBeNull();
  });

  it('이미 읽어 둔 목록은 다시 읽기가 한도에 걸려도 그대로 보이고 탭도 누를 수 있다', async () => {
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    vi.mocked(api.listThreadDocuments).mockRejectedValue(
      Object.assign(new Error('요청이 너무 많아요.'), { status: 429 }),
    );
    fireEvent.click(screen.getByRole('button', { name: '목록 다시 조회' }));
    await waitFor(() =>
      expect(api.listThreadDocuments).toHaveBeenCalledTimes(3),
    );

    expect(screen.getByText('guide.txt')).toBeTruthy();
    expect(screen.queryByRole('alert')).toBeNull();
    expect(
      (screen.getByRole('tab', { name: /^채팅 첨부/ }) as HTMLButtonElement)
        .disabled,
    ).toBe(false);
  });

  it('요청 한도로 못 읽었던 출력은 다시 읽으면 개수와 목록이 붙는다', async () => {
    vi.mocked(api.listThreadOutputs)
      .mockRejectedValueOnce(Object.assign(new Error('429'), { status: 429 }))
      .mockResolvedValue([output]);
    render(room('room'));
    await waitFor(() => expect(api.listThreadOutputs).toHaveBeenCalledTimes(1));
    open();

    await showTab(/^출력 1/);
    expect(screen.getByText('주간 보고서.docx')).toBeTruthy();
  });

  it('출력 내려받기가 실패하면 사용자 문구로 알린다', async () => {
    vi.mocked(api.listThreadOutputs).mockResolvedValue([output]);
    vi.mocked(api.downloadThreadOutput).mockRejectedValue(
      new Error('방이나 문서에 접근할 수 없어요.'),
    );
    render(room('room'));
    open();
    await showTab(/^출력/);
    await screen.findByText('주간 보고서.docx');
    fireEvent.click(screen.getByRole('button', { name: '출력 내려받기' }));
    expect((await screen.findByRole('alert')).textContent).toBe(
      '방이나 문서에 접근할 수 없어요.',
    );
  });
});

describe('넓은 화면 오른쪽 패널', () => {
  beforeEach(() => {
    // jsdom에는 matchMedia가 없다. 넓은 화면(md 이상)으로 둔다.
    vi.stubGlobal(
      'matchMedia',
      vi.fn().mockImplementation((query: string) => ({
        matches: true,
        media: query,
        addEventListener: vi.fn(),
        removeEventListener: vi.fn(),
      })),
    );
  });
  afterEach(() => vi.unstubAllGlobals());

  it('넓은 화면에서 방을 열면 문서·출력 목록을 한 번씩만 읽는다 — 패널이 켜지는 전환이 다시 읽지 않는다', async () => {
    render(
      <ThreadDocumentsProvider threadId="room">
        <ThreadDocumentsPanel />
      </ThreadDocumentsProvider>,
    );
    expect(await screen.findByText('guide.txt')).toBeTruthy();
    await act(async () => undefined);

    expect(api.listThreadDocuments).toHaveBeenCalledTimes(1);
    expect(api.listThreadOutputs).toHaveBeenCalledTimes(1);
  });

  it('다른 방으로 옮기면 그 방의 목록을 새로 읽는다', async () => {
    const view = (threadId: string) => (
      <ThreadDocumentsProvider threadId={threadId}>
        <ThreadDocumentsPanel />
      </ThreadDocumentsProvider>
    );
    const { rerender } = render(view('room-a'));
    await screen.findByText('guide.txt');
    rerender(view('room-b'));
    await waitFor(() =>
      expect(api.listThreadDocuments).toHaveBeenCalledTimes(2),
    );
    await act(async () => undefined);

    expect(api.listThreadDocuments).toHaveBeenCalledTimes(2);
    expect(api.listThreadDocuments).toHaveBeenLastCalledWith(
      'room-b',
      expect.anything(),
    );
  });

  it('넓은 화면에서는 시트를 열지 않아도 목록을 보이고 폴링한다', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    try {
      render(
        <ThreadDocumentsProvider threadId="room">
          <ThreadDocumentsPanel />
        </ThreadDocumentsProvider>,
      );
      expect(await screen.findByText('guide.txt')).toBeTruthy();
      const before = vi.mocked(api.listThreadDocuments).mock.calls.length;
      await act(async () => vi.advanceTimersByTime(10_000));
      expect(api.listThreadDocuments).toHaveBeenCalledTimes(before + 1);
    } finally {
      vi.useRealTimers();
    }
  });
});

describe('방 문서·출력·채팅 첨부 탭', () => {
  const output: api.ThreadOutput = {
    id: 'out1',
    fileName: '주간 보고서.docx',
    fileKind: 'DOCX',
    fileSize: 2048,
    authorSubject: 'sub-kim',
    createdAt: '2026-10-19T01:00:00Z',
    grade: null,
  };
  const many: api.ThreadDocument[] = Array.from({ length: 12 }, (_, index) => ({
    ...doc,
    id: `d${index}`,
    fileName: `규정_v${index + 1}.docx`,
  }));

  it('탭마다 개수를 보이고, 처음에는 방 문서 탭만 보인다', async () => {
    vi.mocked(api.listThreadDocuments).mockResolvedValue({
      ...listing,
      attachments: [attachment],
    });
    vi.mocked(api.listThreadOutputs).mockResolvedValue([output]);
    render(room('room'));
    open();

    expect(await screen.findByRole('tab', { name: '출력 1' })).toBeTruthy();
    expect(
      screen
        .getByRole('tab', { name: '방 문서 1' })
        .getAttribute('aria-selected'),
    ).toBe('true');
    expect(screen.getByRole('tab', { name: '채팅 첨부 1' })).toBeTruthy();
    expect(screen.getByText('guide.txt')).toBeTruthy();
    expect(screen.queryByText('주간 보고서.docx')).toBeNull();
    expect(screen.queryByText('근로기준법.pdf')).toBeNull();
  });

  it('탭을 누르면 그 목록만 보이고, 업로드 영역은 방 문서 탭에만 있다', async () => {
    vi.mocked(api.listThreadDocuments).mockResolvedValue({
      ...listing,
      attachments: [attachment],
    });
    vi.mocked(api.listThreadOutputs).mockResolvedValue([output]);
    render(room('room'));
    open();
    await showTab(/^출력/);

    expect(screen.getByText('주간 보고서.docx')).toBeTruthy();
    expect(screen.queryByText('guide.txt')).toBeNull();
    expect(screen.queryByLabelText('등록할 방 문서')).toBeNull();
    expect(screen.getByRole('tabpanel').getAttribute('aria-labelledby')).toBe(
      'thread-documents-tab-outputs',
    );
  });

  it('좌우 화살표와 Home·End로 탭을 옮긴다', async () => {
    vi.mocked(api.listThreadOutputs).mockResolvedValue([output]);
    render(room('room'));
    open();
    const first = await screen.findByRole('tab', { name: /^방 문서/ });
    await screen.findByRole('tab', { name: /^출력/ });
    const selected = () =>
      screen
        .getAllByRole('tab')
        .find((tab) => tab.getAttribute('aria-selected') === 'true')
        ?.textContent;

    fireEvent.keyDown(first, { key: 'ArrowRight' });
    expect(selected()).toBe('출력 1');
    fireEvent.keyDown(first, { key: 'End' });
    expect(selected()).toBe('채팅 첨부 0');
    fireEvent.keyDown(first, { key: 'ArrowRight' });
    expect(selected()).toBe('방 문서 1');
    fireEvent.keyDown(first, { key: 'ArrowLeft' });
    expect(selected()).toBe('채팅 첨부 0');
    expect(document.activeElement?.textContent).toBe('채팅 첨부 0');
  });

  it('고정·처리 안내는 방 문서 탭에만 보인다', async () => {
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    expect(screen.getByText(/고정한 문서 중 처리가 끝난/)).toBeTruthy();

    await showTab(/^채팅 첨부/);
    expect(screen.queryByText(/고정한 문서 중 처리가 끝난/)).toBeNull();
  });

  it('채팅 첨부가 없으면 무엇이 여기에 모이는지 안내한다', async () => {
    render(room('room'));
    open();
    await showTab(/^채팅 첨부/);
    expect(screen.getByText(/보낸 채팅 첨부가 없습니다/)).toBeTruthy();
  });

  it('보고 있던 출력 탭을 더 볼 수 없게 되면 방 문서 탭으로 돌아간다', async () => {
    let revoked = false;
    vi.mocked(api.listThreadOutputs).mockImplementation(async () => {
      if (revoked) throw denied();
      return [output];
    });
    render(room('room'));
    open();
    await showTab(/^출력/);
    revoked = true;
    fireEvent.click(screen.getByRole('button', { name: '목록 다시 조회' }));

    await waitFor(() =>
      expect(screen.queryByRole('tab', { name: /^출력/ })).toBeNull(),
    );
    expect(screen.getByText('guide.txt')).toBeTruthy();
  });

  it('탭 안의 목록은 마우스를 올릴 때만 스크롤바를 보인다(이슈 #479)', async () => {
    vi.mocked(api.listThreadDocuments).mockResolvedValue({
      ...listing,
      attachments: [attachment],
    });
    vi.mocked(api.listThreadOutputs).mockResolvedValue([output]);
    render(room('room'));
    open();

    const lists = [(await screen.findByText('guide.txt')).closest('ul')];
    await showTab(/^출력/);
    lists.push(screen.getByText('주간 보고서.docx').closest('ul'));
    await showTab(/^채팅 첨부/);
    const attachments = screen.getByText('근로기준법.pdf').closest('ul');
    lists.push(attachments);

    for (const list of lists) {
      expect(list?.className).toContain('scrollbar-hover');
    }
    fireEvent.mouseEnter(attachments as HTMLElement);
    expect(attachments?.dataset.hover).toBe('true');
    fireEvent.mouseLeave(attachments as HTMLElement);
    expect(attachments?.dataset.hover).toBe('false');
  });

  it('파일이 많아도 업로드 영역은 위에 남고 문서 목록만 따로 스크롤한다', async () => {
    vi.mocked(api.listThreadDocuments).mockResolvedValue({
      ...listing,
      documents: many,
    });
    render(room('room'));
    open();
    await screen.findByText('규정_v12.docx');

    const files = screen.getByText('규정_v1.docx').closest('ul');
    expect(files?.className).toContain('overflow-y-auto');
    expect(files?.contains(screen.getByLabelText('등록할 방 문서'))).toBe(
      false,
    );
  });

  it('문서가 없으면 목록에 최소 높이를 주지 않는다', async () => {
    vi.mocked(api.listThreadDocuments).mockResolvedValue({
      ...listing,
      documents: [],
    });
    const { container } = render(room('room'));
    open();
    await screen.findByText('등록된 문서가 없습니다.');
    const empty = container.ownerDocument.querySelector('ul.overflow-y-auto');
    expect(empty?.className).not.toContain('min-h-24');
  });
});

describe('창 폭이 기준선을 넘나들 때', () => {
  let wide = true;
  let listeners: Array<() => void> = [];
  beforeEach(() => {
    wide = true;
    listeners = [];
    vi.stubGlobal(
      'matchMedia',
      vi.fn().mockImplementation((query: string) => ({
        get matches() {
          return wide;
        },
        media: query,
        addEventListener: (_: string, listener: () => void) =>
          listeners.push(listener),
        removeEventListener: vi.fn(),
      })),
    );
  });
  afterEach(() => vi.unstubAllGlobals());

  async function resize(nextWide: boolean) {
    wide = nextWide;
    await act(async () => {
      for (const listener of listeners) listener();
    });
  }

  it('줄였다 키워도 직전에 읽은 목록을 다시 읽지 않는다', async () => {
    render(
      <ThreadDocumentsProvider threadId="room">
        <ThreadDocumentsPanel />
      </ThreadDocumentsProvider>,
    );
    expect(await screen.findByText('guide.txt')).toBeTruthy();
    await act(async () => undefined);
    expect(api.listThreadDocuments).toHaveBeenCalledTimes(1);

    await resize(false);
    await resize(true);
    await resize(false);
    await resize(true);

    expect(api.listThreadDocuments).toHaveBeenCalledTimes(1);
    expect(api.listThreadOutputs).toHaveBeenCalledTimes(1);
  });
});

describe('요청 한도가 풀린 뒤(이슈 #442)', () => {
  it('한도에 걸려 있는 동안은 목록 다시 조회 버튼을 잠그고, 풀리면 다시 누를 수 있다', async () => {
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    const button = () =>
      screen.getByRole('button', {
        name: '목록 다시 조회',
      }) as HTMLButtonElement;
    expect(button().disabled).toBe(false);

    act(() => notifyRateLimited('0', 'read'));
    expect(button().disabled).toBe(true);

    await waitFor(() => expect(button().disabled).toBe(false), {
      timeout: 3000,
    });
  });

  it('한도에 걸려 있는 동안은 파일 올리기를 잠그고(고르기·끌어 놓기 모두), 풀리면 다시 올릴 수 있다(이슈 #509)', async () => {
    vi.mocked(api.uploadThreadDocument).mockResolvedValue(doc);
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    const input = () =>
      screen.getByLabelText('등록할 방 문서') as HTMLInputElement;
    expect(input().disabled).toBe(false);

    act(() => notifyRateLimited('0', 'write'));
    expect(input().disabled).toBe(true);
    const area = input().closest('label') as HTMLElement;
    // 잠가도 놓기를 받아 막는다 — pointer-events를 끄면 브라우저가 놓은 파일을 열고 앱을 떠난다.
    expect(area.className).not.toContain('pointer-events-none');
    const dropped = fireEvent.drop(area, {
      dataTransfer: { files: [new File(['x'], 'a.txt')] },
    });
    expect(dropped).toBe(false);
    expect(api.uploadThreadDocument).not.toHaveBeenCalled();

    await waitFor(() => expect(input().disabled).toBe(false), {
      timeout: 3000,
    });
    select(new File(['x'], 'a.txt'));
    await waitFor(() =>
      expect(api.uploadThreadDocument).toHaveBeenCalledTimes(1),
    );
  });

  it('읽기와 바꾸기 가운데 걸린 쪽만 잠근다(이슈 #552)', async () => {
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    const refresh = () =>
      screen.getByRole('button', {
        name: '목록 다시 조회',
      }) as HTMLButtonElement;
    const input = () =>
      screen.getByLabelText('등록할 방 문서') as HTMLInputElement;

    act(() => notifyRateLimited('30', 'read'));
    expect(refresh().disabled).toBe(true);
    expect(input().disabled).toBe(false);

    act(() => resetRateLimitForTest());
    cleanup();
    render(room('room'));
    open();
    await screen.findByText('guide.txt');
    act(() => notifyRateLimited('30', 'write'));
    expect(refresh().disabled).toBe(false);
    expect(input().disabled).toBe(true);
  });

  it('닫힌 채 진입 조회가 실패했으면 한도가 풀릴 때 다시 읽어 헤더 개수를 되찾는다', async () => {
    vi.mocked(api.listThreadDocuments).mockRejectedValueOnce(new Error('429'));
    render(room('thr1'));
    await waitFor(() =>
      expect(api.listThreadDocuments).toHaveBeenCalledTimes(1),
    );

    act(() => notifyRateLimited('0', 'read'));

    await waitFor(
      () => expect(api.listThreadDocuments).toHaveBeenCalledTimes(2),
      { timeout: 3000 },
    );
  });
});
