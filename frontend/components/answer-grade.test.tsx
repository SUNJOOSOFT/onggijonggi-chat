// @vitest-environment jsdom

/********************************************************
 파일명 : answer-grade.test.tsx
 설 명 : 답변 아래 등급 표시와 근거 칩(이슈 #544). 대외비 이상만 보이고, 이름과 지금 등급은 방 문서 목록에서 온다.
 *********************************************************/

import type { Citation } from '@/lib/api/chat';
import type { ThreadDocument } from '@/lib/api/thread-documents';
import type { RenderedMessage } from '@/lib/chat/rendered-message';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { CitationsPanel } from './citations-panel';
import { AnswerGradeNote, GradesContext } from './grade-chip';
import { PreviewMessage } from './message';
import { TooltipProvider } from './ui/tooltip';

vi.mock('./markdown', () => ({
  Markdown: ({ children }: { children: string }) => <span>{children}</span>,
}));
vi.mock('./message-actions', () => ({ MessageActions: () => null }));
vi.mock('./message-editor', () => ({ MessageEditor: () => null }));

afterEach(cleanup);

const cited = (title: string, grade: string | null): Citation => ({
  docId: title,
  title,
  snippet: '발췌',
  score: 1,
  chunkId: title,
  grade,
});

describe('AnswerGradeNote', () => {
  it('근거 가운데 가장 높은 등급을 근거 목록을 펼치지 않아도 보인다', () => {
    render(
      <AnswerGradeNote
        citations={[cited('a', 'INTERNAL'), cited('b', 'SECRET')]}
      />,
    );
    expect(screen.getByText('기밀 근거 포함')).toBeTruthy();
  });

  it('일반과 판정 전만 있으면 아무것도 붙지 않는다', () => {
    const { container } = render(
      <AnswerGradeNote
        citations={[cited('a', 'NORMAL'), cited('b', 'PENDING')]}
      />,
    );
    expect(container.innerHTML).toBe('');
  });

  it('배포가 정한 이름을 쓰고, 판정이 끝난 문서는 목록의 지금 등급으로 보인다', () => {
    render(
      <GradesContext.Provider
        value={{
          documents: [{ id: 'a', grade: 'INTERNAL' } as ThreadDocument],
          gradeNames: { NORMAL: '공개', INTERNAL: '사내용', SECRET: '극비' },
        }}
      >
        <AnswerGradeNote citations={[cited('a', 'PENDING')]} />
      </GradesContext.Provider>,
    );
    expect(screen.getByText('사내용 근거 포함')).toBeTruthy();
  });

  it('멈춘 답변은 근거 없이 저장된 등급으로 같은 모양과 이름을 보인다', () => {
    const { container } = render(
      <AnswerGradeNote citations={[cited('a', 'SECRET')]} />,
    );
    const finished = container.innerHTML;
    cleanup();
    const stopped = render(<AnswerGradeNote citations={[]} stoppedSecret />);
    expect(stopped.container.innerHTML).toBe(finished);
    cleanup();
    render(
      <GradesContext.Provider
        value={{
          documents: [],
          gradeNames: { NORMAL: '공개', INTERNAL: '사내용', SECRET: '극비' },
        }}
      >
        <AnswerGradeNote citations={[]} stoppedSecret />
      </GradesContext.Provider>,
    );
    expect(screen.getByText('극비 근거 포함')).toBeTruthy();
  });
});

it('근거 목록은 대외비·기밀·판정 전에만 칩을 붙인다', () => {
  render(
    <CitationsPanel
      state={{
        status: 'success',
        citations: [
          cited('일반 문서', 'NORMAL'),
          cited('모르는 문서', null),
          cited('비밀 문서', 'SECRET'),
          cited('새 문서', 'PENDING'),
        ],
      }}
    />,
  );
  fireEvent.click(screen.getByRole('button'));
  const chipOf = (title: string) =>
    screen.getByText(title).closest('li')?.querySelector('span')?.textContent;
  expect(chipOf('일반 문서')).toBeUndefined();
  expect(chipOf('모르는 문서')).toBeUndefined();
  expect(chipOf('비밀 문서')).toBe('기밀');
  expect(chipOf('새 문서')).toBe('등급 판정 전');
});

it('서류철 근거에도 칩과 답변 아래 표시가 붙는다(이슈 #545)', () => {
  const citations = [
    {
      ...cited('급여 규정', 'SECRET'),
      kind: 'KNOWLEDGE',
      node: '재무팀',
      version: 3,
    },
  ];
  render(
    <>
      <CitationsPanel state={{ status: 'success', citations }} />
      <AnswerGradeNote citations={citations} />
    </>,
  );
  expect(screen.getByText('기밀 근거 포함')).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: /서류철/ }));
  const source = screen.getByText('재무팀 · 급여 규정 (v3)').closest('li');
  expect(source?.querySelector('span')?.textContent).toBe('기밀');
});

it('기억 근거에도 칩과 답변 아래 표시가 붙고, 등급을 모르면 붙지 않는다(이슈 #545)', () => {
  const citations = ['SECRET', 'NORMAL', null].map((grade, index) => ({
    ...cited('기억', grade),
    kind: 'MEMORY',
    chunkId: `mem-${index}`,
    node: '재무팀',
    agent: 'fin',
    savedOn: '2026-07-02',
  }));
  render(
    <>
      <CitationsPanel state={{ status: 'success', citations }} />
      <AnswerGradeNote citations={citations} />
    </>,
  );
  expect(screen.getByText('기밀 근거 포함')).toBeTruthy();
  expect(
    screen
      .getAllByRole('listitem')
      .map((item) => item.querySelector('span')?.textContent),
  ).toEqual(['기밀', undefined, undefined]);
});

it('1:1은 근거 패널을 내 발화에, 등급 표시를 AI 답변에 붙인다', () => {
  const show = (role: RenderedMessage['role']) =>
    render(
      <TooltipProvider>
        <PreviewMessage
          chatId="c1"
          message={{ id: role, role, content: '글', attachments: [] } as never}
          isLoading={false}
          isLastMessage={false}
          citations={{ status: 'success', citations: [cited('a', 'SECRET')] }}
          onAppendTurn={() => undefined}
        />
      </TooltipProvider>,
    );
  show('user');
  expect(screen.getByText(/근거 검색됨/)).toBeTruthy();
  expect(screen.queryByText('기밀 근거 포함')).toBeNull();
  cleanup();
  show('assistant');
  expect(screen.getByText('기밀 근거 포함')).toBeTruthy();
  expect(screen.queryByText(/근거 검색됨/)).toBeNull();
});

it('1:1의 멈춘 답변은 본문이 있든 없든 표시만 보이고 근거 목록은 보이지 않는다', () => {
  const stopped = (content: string, stoppedSecret?: boolean) => (
    <TooltipProvider>
      <PreviewMessage
        chatId="c1"
        message={{
          id: 'a1',
          role: 'assistant',
          content,
          attachments: [],
          stoppedSecret,
        }}
        isLoading={false}
        isLastMessage={false}
        terminalStatus="cancelled"
        onAppendTurn={() => undefined}
      />
    </TooltipProvider>
  );
  for (const content of ['쓰던 답', '']) {
    render(stopped(content, true));
    expect(screen.getByText('기밀 근거 포함')).toBeTruthy();
    expect(screen.getByText('응답이 중단되었습니다.')).toBeTruthy();
    expect(screen.queryByText(/근거 검색됨/)).toBeNull();
    cleanup();
  }
  const view = render(stopped('쓰던 답'));
  expect(screen.queryByText('기밀 근거 포함')).toBeNull();
  view.rerender(stopped('쓰던 답', true));
  expect(screen.getByText('기밀 근거 포함')).toBeTruthy();
});
