// @vitest-environment jsdom

import type { RenderedMessage } from '@/lib/chat/rendered-message';
// 근거 패널을 펼쳐도 사용자 말풍선이 오른쪽에 붙어 있는지 본다(이슈 #443).
import { cleanup, render, screen } from '@testing-library/react';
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

const render1 = (role: RenderedMessage['role']) =>
  render(
    <TooltipProvider>
      <PreviewMessage
        chatId="c1"
        message={message(role)}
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
});
