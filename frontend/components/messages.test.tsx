// @vitest-environment jsdom

// 진입 이력을 못 읽었을 때 빈 대화처럼 보이지 않는지(이슈 #442)와, 다시 물은 답변을 기다리는 자리(이슈 #572)를 본다.
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { Messages } from './messages';
import { TooltipProvider } from './ui/tooltip';

afterEach(() => {
  cleanup();
  Reflect.deleteProperty(HTMLElement.prototype, 'scrollHeight');
});

const baseProps = {
  chatId: 'c1',
  isLoading: false,
  messages: [],
  citationsByMessageId: {},
  terminalStatusByMessageId: {},
  failedMessageIds: [],
  onResendFailedMessage: () => undefined,
  onDiscardFailedMessage: () => undefined,
  onAppendTurn: () => undefined,
  onRegenerate: () => undefined,
};

describe('Messages — 이력을 못 읽은 빈 화면', () => {
  it('이력이 비어 있으면 환영 문구를 보인다', () => {
    render(<Messages {...baseProps} />);

    expect(screen.getByText(/옹기종기는/)).toBeTruthy();
    expect(screen.queryByText(/대화를 불러오지 못했어요/)).toBeNull();
  });

  it('이력을 읽는 중에는 환영 문구도 실패 안내도 보이지 않는다 — 429 재시도로 오래 걸려도 대화가 있는 방이 새 대화처럼 보이지 않게', () => {
    render(<Messages {...baseProps} historyPending />);

    expect(screen.queryByText(/옹기종기는/)).toBeNull();
    expect(screen.queryByText(/대화를 불러오지 못했어요/)).toBeNull();
  });

  it('이력을 못 읽었으면 환영 문구 대신 불러오지 못했다고 알린다', () => {
    render(<Messages {...baseProps} historyFailed />);

    expect(screen.getByText(/대화를 불러오지 못했어요/)).toBeTruthy();
    expect(screen.queryByText(/옹기종기는/)).toBeNull();
  });
});

describe('Messages — 답을 받지 못한 질문을 다시 묻기(이슈 #572)', () => {
  const failed = {
    ...baseProps,
    messages: [
      {
        id: 'u1',
        role: 'user' as const,
        content: '질문',
        attachments: [],
      },
      { id: 'a1', role: 'assistant' as const, content: '', attachments: [] },
    ],
    terminalStatusByMessageId: { a1: 'failed' as const },
  };

  it('"답변 다시 생성"은 누른 답변이 어느 것인지 알린다', () => {
    const onRegenerate = vi.fn();
    render(<Messages {...failed} onRegenerate={onRegenerate} />, {
      wrapper: TooltipProvider,
    });
    fireEvent.click(screen.getByLabelText('답변 다시 생성'));
    expect(onRegenerate).toHaveBeenCalledWith('a1');
  });

  it.each(['failed', 'denied'] as const)(
    '새 답변을 기다리는 동안 답을 받지 못한 답변(%s) 아래에 기다리는 자리를 하나만 보이고, 또 누르지 못하게 "답변 다시 생성"을 감춘다',
    (status) => {
      // jsdom에는 없다 — 목록이 바뀌면 맨 아래로 내린다.
      Element.prototype.scrollIntoView = vi.fn();
      const room = { ...failed, terminalStatusByMessageId: { a1: status } };
      const { rerender } = render(<Messages {...room} isLoading />, {
        wrapper: TooltipProvider,
      });
      expect(screen.getByText('생각 중…')).toBeTruthy();
      expect(screen.queryByLabelText('답변 다시 생성')).toBeNull();

      rerender(<Messages {...room} isLoading activityLabel="검색 중" />);
      expect(screen.getAllByText('검색 중')).toHaveLength(1);

      rerender(<Messages {...room} />);
      expect(screen.queryByText('생각 중…')).toBeNull();
      expect(screen.getByLabelText('답변 다시 생성')).toBeTruthy();
    },
  );

  it('그 뒤에 물은 질문의 끝난 답변이 마지막이면, 기다리는 동안에도 그 답변은 그대로 두고 아래에서 기다린다', () => {
    Element.prototype.scrollIntoView = vi.fn();
    // jsdom은 레이아웃이 없다 — 답변이 접힐 만큼 길다고 알린다.
    Object.defineProperty(HTMLElement.prototype, 'scrollHeight', {
      configurable: true,
      get: () => 2000,
    });
    const long = {
      id: 'a2',
      role: 'assistant' as const,
      content: '긴 답변',
      attachments: [],
      streaming: false,
    };
    const messages = [
      ...failed.messages,
      { ...failed.messages[0], id: 'u2', content: '뒤 질문' },
      long,
    ];
    const { rerender } = render(<Messages {...failed} messages={messages} />, {
      wrapper: TooltipProvider,
    });
    const expectUnchanged = () => {
      expect(screen.getByRole('button', { name: '더 보기' })).toBeTruthy();
      expect(screen.getByLabelText('답변 복사')).toBeTruthy();
    };
    expectUnchanged();

    rerender(<Messages {...failed} messages={messages} isLoading />);
    expectUnchanged();
    expect(screen.getAllByText('생각 중…')).toHaveLength(1);
    // 질문을 보내고 기다릴 때처럼, 답변을 기다리는 동안에는 다시 만들지 못한다.
    expect(screen.queryByLabelText('답변 다시 생성')).toBeNull();

    // 도구 문구도 그 답변의 것이 아니라 기다리는 자리의 것이다.
    rerender(
      <Messages
        {...failed}
        messages={messages}
        isLoading
        activityLabel="검색 중"
      />,
    );
    expectUnchanged();
    const label = screen.getByText('검색 중');
    expect(label.closest('[data-role]')?.textContent).toBe('AI검색 중');

    // 새 답변이 흐르기 시작하면 그 답변만 펼친 채 버튼 없이 보이고, 도구 문구는 그 아래에 붙는다.
    rerender(
      <Messages
        {...failed}
        messages={[
          ...messages,
          { ...long, id: 'a3', content: '새 답변', streaming: true },
        ]}
        isLoading
        activityLabel="검색 중"
      />,
    );
    expectUnchanged();
    expect(screen.queryByText('생각 중…')).toBeNull();
    expect(screen.getByText('검색 중').closest('[data-role]')).toBeNull();
    expect(screen.queryByLabelText('답변 다시 생성')).toBeNull();
  });
});
