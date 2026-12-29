// @vitest-environment jsdom

import type { RenderedMessage } from '@/lib/chat/rendered-message';
// 근거 패널을 펼쳐도 사용자 말풍선이 오른쪽에 붙어 있는지 본다(이슈 #443).
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { PreviewMessage } from './message';
import { TooltipProvider } from './ui/tooltip';

vi.mock('./markdown', () => ({
  Markdown: ({ children }: { children: string }) => <span>{children}</span>,
}));
vi.mock('./message-actions', () => ({ MessageActions: () => null }));
vi.mock('./message-editor', () => ({ MessageEditor: () => null }));

afterEach(cleanup);

const message = (role: RenderedMessage['role']): RenderedMessage =>
  ({
    id: 'm1',
    role,
    content: '현재 서울 날씨 알려줘',
    attachments: [],
  }) as unknown as RenderedMessage;

const render1 = (
  role: RenderedMessage['role'],
  change: Partial<RenderedMessage> = {},
) =>
  render(
    <TooltipProvider>
      <PreviewMessage
        chatId="c1"
        message={{ ...message(role), ...change }}
        isLoading={false}
        isLastMessage={false}
        onAppendTurn={() => undefined}
      />
    </TooltipProvider>,
  );

describe('PreviewMessage 말풍선 정렬', () => {
  it('사용자 말풍선 줄은 오른쪽 끝에 붙는다 — 근거 패널이 칸을 넓혀도 왼쪽으로 끌려가지 않는다', () => {
    render1('user');

    const row = screen.getByText('현재 서울 날씨 알려줘').closest('.flex-row');
    expect(row?.className).toContain('justify-end');
  });

  it('AI 답변은 풍선이 아니라 폭 전체를 쓰는 영역이다', () => {
    render1('assistant');

    const area = screen
      .getByText('현재 서울 날씨 알려줘')
      .closest('[class*="bg-muted"]');
    expect(area?.className).toContain('w-full');
    expect(screen.getByText('AI')).toBeTruthy();
  });

  it('내 발화는 오른쪽 풍선이고 "나" 라벨이 붙는다', () => {
    render1('user');

    const bubble = screen
      .getByText('현재 서울 날씨 알려줘')
      .closest('.rounded-2xl');
    expect(bubble).not.toBeNull();
    expect(screen.getByText('나')).toBeTruthy();
  });

  it('AI 답변 줄은 오른쪽으로 밀지 않는다', () => {
    render1('assistant');

    const row = screen.getByText('현재 서울 날씨 알려줘').closest('.flex-row');
    expect(row?.className ?? '').not.toContain('justify-end');
  });
  it('내 말풍선은 오른쪽에 붙어도 글자는 왼쪽 정렬이다 — 줄바꿈된 둘째 줄이 오른쪽으로 밀리지 않는다', () => {
    render1('user');

    const bubble = screen
      .getByText('현재 서울 날씨 알려줘')
      .closest('.rounded-2xl');
    expect(bubble?.className ?? '').not.toContain('text-right');
  });
});

describe('PreviewMessage 끝 안내와 실패한 발화', () => {
  const renderWith = (
    overrides: Partial<RenderedMessage>,
    props: Partial<Parameters<typeof PreviewMessage>[0]>,
  ) =>
    render(
      <TooltipProvider>
        <PreviewMessage
          chatId="c1"
          message={{ ...message('assistant'), ...overrides } as RenderedMessage}
          isLoading={false}
          isLastMessage={false}
          onAppendTurn={() => undefined}
          {...props}
        />
      </TooltipProvider>,
    );

  it('본문 없이 실패한 AI 답변도 안내를 AI 영역 안에 둔다', () => {
    renderWith({ content: '' }, { terminalStatus: 'failed' });

    const area = screen
      .getByText('답변을 만들지 못했습니다.')
      .closest('[class*="bg-muted"]');
    expect(area).not.toBeNull();
    expect(area?.textContent).toContain('AI');
  });

  it('본문이 있다 중단된 AI 답변은 본문 아래, 같은 영역 안에 안내를 둔다', () => {
    renderWith({}, { terminalStatus: 'cancelled' });

    const area = screen
      .getByText('응답이 중단되었습니다.')
      .closest('[class*="bg-muted"]');
    expect(area?.textContent).toContain('현재 서울 날씨 알려줘');
  });

  it('전송에 실패한 내 발화는 재전송과 삭제를 보이고, 삭제를 누르면 지운다', () => {
    const onDiscard = vi.fn();
    renderWith({ role: 'user' }, { failed: true, onDiscard });

    expect(screen.getByRole('button', { name: '재전송' })).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '삭제' }));
    expect(onDiscard).toHaveBeenCalledTimes(1);
  });
});

describe('PreviewMessage 수정 버튼', () => {
  it('수정 버튼은 내 말풍선 밖, 아래에 있다 — 말풍선 안 본문 앞에 빈칸을 만들지 않는다', () => {
    render1('user');

    const button = screen.getByRole('button', { name: '메시지 수정' });
    expect(button.closest('.rounded-2xl')).toBeNull();
    const bubble = screen
      .getByText('현재 서울 날씨 알려줘')
      .closest('.rounded-2xl');
    expect(bubble?.querySelector('button')).toBeNull();
  });

  it('넓은 화면에서는 마우스를 올리거나 키보드로 들어올 때만, 좁은(터치) 화면에서는 늘 보인다', () => {
    render1('user');

    const { className } = screen.getByRole('button', { name: '메시지 수정' });
    expect(className).toContain('md:opacity-0');
    expect(className).toContain('group-hover/message:opacity-100');
    expect(className).toContain('group-focus-within/message:opacity-100');
    expect(className).not.toMatch(/(^|\s)opacity-0/);
  });

  it('누르면 수정 모드로 바뀐다', () => {
    render1('user');

    fireEvent.click(screen.getByRole('button', { name: '메시지 수정' }));
    expect(screen.queryByText('현재 서울 날씨 알려줘')).toBeNull();
    expect(screen.queryByRole('button', { name: '메시지 수정' })).toBeNull();
  });

  it('AI 답변에는 수정 버튼이 없다', () => {
    render1('assistant');

    expect(screen.queryByRole('button', { name: '메시지 수정' })).toBeNull();
  });
});

describe('웹 검색 안내', () => {
  it('부탁받은 웹 검색을 하지 못했거나 하지 않은 답변 아래에만 보인다', () => {
    render1('assistant', { webNotice: 'not_searched' });
    screen.getByText('이 답변에서는 웹 검색을 하지 않았어요.');
    cleanup();
    render1('assistant', { webNotice: 'failed' });
    screen.getByText('웹 검색을 하지 못했어요.');
    cleanup();
    render1('assistant');
    expect(screen.queryByText(/웹 검색을/)).toBeNull();
  });

  it('본문이 그대로인 채 끝 프레임이 안내만 실어 와도 다시 그린다', () => {
    const view = render1('assistant');
    view.rerender(
      <TooltipProvider>
        <PreviewMessage
          chatId="c1"
          message={{ ...message('assistant'), webNotice: 'failed' }}
          isLoading={false}
          isLastMessage={false}
          onAppendTurn={() => undefined}
        />
      </TooltipProvider>,
    );
    screen.getByText('웹 검색을 하지 못했어요.');
  });
});
