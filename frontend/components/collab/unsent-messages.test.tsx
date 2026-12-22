// @vitest-environment jsdom

/********************************************************
 파일명 : unsent-messages.test.tsx (components/collab)
 설 명 : 보내지 못한 메시지(이슈 #557) 줄의 내용·재전송·삭제를 본다.
 *********************************************************/

import {
  cleanup,
  fireEvent,
  render,
  screen,
  within,
} from '@testing-library/react';
import { toast } from 'sonner';
import { afterEach, describe, expect, it, vi } from 'vitest';

import type { UnsentMessage } from '@/lib/chat/use-room';
import { UnsentMessages } from './unsent-messages';

vi.mock('sonner', () => ({ toast: { error: vi.fn() } }));

const MESSAGES: UnsentMessage[] = [
  { clientMsgId: 'c1', content: '첫 말', attachmentIds: [], sending: false },
  {
    clientMsgId: 'c2',
    content: '',
    attachmentIds: ['f1', 'f2'],
    sending: false,
  },
];

function show(
  props: Partial<React.ComponentProps<typeof UnsentMessages>> = {},
) {
  const onResend = vi.fn(() => true);
  const onDiscard = vi.fn();
  render(
    <UnsentMessages
      messages={MESSAGES}
      canSend
      onResend={onResend}
      onDiscard={onDiscard}
      {...props}
    />,
  );
  return { onResend, onDiscard };
}

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

describe('UnsentMessages', () => {
  it('메시지마다 한 줄씩 보이고, 첨부만 보낸 메시지는 첨부 수로 알려 준다', () => {
    show();
    const rows = screen.getAllByRole('listitem');
    expect(rows).toHaveLength(2);
    expect(within(rows[0]).getByText('첫 말')).toBeTruthy();
    expect(within(rows[0]).queryByText(/첨부/)).toBeNull();
    expect(within(rows[1]).getByText('첨부 2개')).toBeTruthy();
  });

  it('누른 줄의 메시지만 다시 보내거나 지운다', () => {
    const { onResend, onDiscard } = show();
    const rows = screen.getAllByRole('listitem');
    fireEvent.click(within(rows[1]).getByRole('button', { name: '재전송' }));
    fireEvent.click(within(rows[0]).getByRole('button', { name: '삭제' }));
    expect(onResend.mock.calls).toEqual([['c2']]);
    expect(onDiscard.mock.calls).toEqual([['c1']]);
    expect(toast.error).not.toHaveBeenCalled();
  });

  it('두 번 눌러도 그 자리로 온 다른 줄까지 보내거나 지우지 않는다', () => {
    const { onResend, onDiscard } = show();
    for (const name of ['재전송', '삭제']) {
      const [first, second] = screen.getAllByRole('button', { name });
      fireEvent.click(second, { detail: 1 });
      fireEvent.click(first, { detail: 2 });
    }
    expect(onResend.mock.calls).toEqual([['c2']]);
    expect(onDiscard.mock.calls).toEqual([['c2']]);
  });

  it('다시 보내는 동안은 그렇다고 보이고 또 보내지 못하게 한다', () => {
    show({ messages: [{ ...MESSAGES[0], sending: true }] });
    expect(screen.getByRole('alert').textContent).toBe(
      '다시 보내는 중입니다.첫 말',
    );
    const resend = screen.getByRole('button', { name: '재전송' });
    expect((resend as HTMLButtonElement).disabled).toBe(true);
  });

  it('끊겨 있으면 재전송을 막고, 막기 전에 끊겨 못 보냈으면 알린다', () => {
    show({ canSend: false });
    const resend = screen.getAllByRole('button', { name: '재전송' })[0];
    expect((resend as HTMLButtonElement).disabled).toBe(true);
    cleanup();

    show({ onResend: () => false });
    fireEvent.click(screen.getAllByRole('button', { name: '재전송' })[0]);
    expect(toast.error).toHaveBeenCalledTimes(1);
  });

  it('보내지 못한 메시지가 없으면 자리를 차지하지 않는다', () => {
    show({ messages: [] });
    expect(screen.queryByRole('list')).toBeNull();
  });
});
