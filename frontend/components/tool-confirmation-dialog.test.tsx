// @vitest-environment jsdom
/********************************************************
 파일명 : tool-confirmation-dialog.test.tsx (components)
 설 명 : AI 도구 실행 확인 모달이 무엇을 하려는지 묻고, 답을 서버 계약대로 보내며, 실패하면 다시 답할 수 있게
 두는지 본다(이슈 #435). 남은 초는 서버가 보낸 남은 시간에서 받은 뒤 흐른 시간을 빼 세므로 PC 시계가 틀려도 맞는지,
 그 값은 안내일 뿐이라 늦었는지는 화면이 아니라 서버가 판단하는지도 본다.
 *********************************************************/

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
  ToolConfirmationError,
  decideToolConfirmation,
} from '@/lib/api/tool-confirmations';
import type { RoomConfirmation } from '@/lib/chat/room-state';
import {
  ToolConfirmationDialog,
  confirmationQuestion,
} from './tool-confirmation-dialog';

vi.mock('@/lib/api/tool-confirmations', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/lib/api/tool-confirmations')>()),
  decideToolConfirmation: vi.fn(),
}));

const decide = vi.mocked(decideToolConfirmation);

function pending(overrides: Partial<RoomConfirmation> = {}): RoomConfirmation {
  return {
    confirmationId: 'confirm-1',
    msgId: 'agent-msg-1',
    kind: 'DOCUMENT_CREATE',
    target: '회의록',
    expiresInMs: 60_000,
    mine: true,
    ...overrides,
  };
}

/** 남은 초 안내 문구. */
function countdown(seconds: number): string {
  return `${seconds}초 안에 답하지 않으면 만들지 않습니다.`;
}

/** 1초 타이머와 시계(Date·performance)를 가짜로 바꾼다. 흐른 시간은 advance로만 간다. */
function fakeClock() {
  vi.useFakeTimers({
    toFake: ['setInterval', 'clearInterval', 'Date', 'performance'],
  });
}

function advance(ms: number) {
  act(() => {
    vi.advanceTimersByTime(ms);
  });
}

beforeEach(() => {
  decide.mockReset();
});
afterEach(() => {
  cleanup();
  vi.useRealTimers();
});

describe('confirmationQuestion', () => {
  it('종류와 대상으로 무엇을 할지 묻는다', () => {
    expect(confirmationQuestion('DOCUMENT_CREATE', '회의록')).toBe(
      '새 문서 「회의록」을(를) 만들어 방에 등록할까요?',
    );
    expect(confirmationQuestion('DOCUMENT_REVISE', '규정.docx')).toBe(
      '「규정.docx」의 개정본을 만들어 방 문서로 등록할까요?',
    );
    expect(confirmationQuestion('DOCUMENT_CREATE', null)).toBe(
      '새 문서를 만들어 방에 등록할까요?',
    );
  });
});

describe('ToolConfirmationDialog', () => {
  it('확인이 없으면 띄우지 않는다', () => {
    render(<ToolConfirmationDialog threadId="room-1" confirmation={null} />);
    expect(screen.queryByText('AI 작업 확인')).toBeNull();
  });

  it('만들기를 누르면 승인을 보내고, 서버 알림이 올 때까지 다시 누르지 못하게 한다', async () => {
    decide.mockResolvedValue();
    render(
      <ToolConfirmationDialog threadId="room-1" confirmation={pending()} />,
    );
    expect(
      screen.getByText('새 문서 「회의록」을(를) 만들어 방에 등록할까요?'),
    ).toBeTruthy();

    fireEvent.click(screen.getByRole('button', { name: '만들기' }));

    expect(decide).toHaveBeenCalledWith('room-1', 'confirm-1', true);
    await waitFor(() =>
      expect(
        (screen.getByRole('button', { name: '만들기' }) as HTMLButtonElement)
          .disabled,
      ).toBe(true),
    );
  });

  it('만들지 않기를 누르면 거절을 보낸다', () => {
    decide.mockResolvedValue();
    render(
      <ToolConfirmationDialog threadId="room-1" confirmation={pending()} />,
    );
    fireEvent.click(screen.getByRole('button', { name: '만들지 않기' }));
    expect(decide).toHaveBeenCalledWith('room-1', 'confirm-1', false);
  });

  it('보내기에 실패하면 사유를 보여 주고 다시 답할 수 있게 둔다', async () => {
    decide.mockRejectedValueOnce(
      new ToolConfirmationError('이미 끝난 확인입니다.', 404),
    );
    render(
      <ToolConfirmationDialog threadId="room-1" confirmation={pending()} />,
    );
    fireEvent.click(screen.getByRole('button', { name: '만들기' }));

    expect((await screen.findByRole('alert')).textContent).toBe(
      '이미 끝난 확인입니다.',
    );
    expect(
      (screen.getByRole('button', { name: '만들지 않기' }) as HTMLButtonElement)
        .disabled,
    ).toBe(false);
  });

  // 한 답변에서 문서를 두 개 만들면 확인이 연달아 온다. 다음 확인이 오면 앞 확인에서 잠근 버튼을 다시 풀어 줘야 한다 —
  // 이 처리가 빠지면 다음 확인에 답하지 못해 시간이 지나 그 문서는 만들어지지 않는다.
  it('앞 확인에 답한 뒤 다음 확인이 오면 버튼을 다시 누를 수 있다', async () => {
    decide.mockResolvedValue();
    const view = render(
      <ToolConfirmationDialog threadId="room-1" confirmation={pending()} />,
    );
    fireEvent.click(screen.getByRole('button', { name: '만들지 않기' }));
    await waitFor(() =>
      expect(
        (screen.getByRole('button', { name: '만들기' }) as HTMLButtonElement)
          .disabled,
      ).toBe(true),
    );

    // 서버의 거절 알림이 앞 확인을 닫고, 곧이어 다음 확인이 온다.
    view.rerender(
      <ToolConfirmationDialog threadId="room-1" confirmation={null} />,
    );
    view.rerender(
      <ToolConfirmationDialog
        threadId="room-1"
        confirmation={pending({
          confirmationId: 'confirm-2',
          target: '주간 업무보고',
        })}
      />,
    );

    expect(
      screen.getByText(
        '새 문서 「주간 업무보고」을(를) 만들어 방에 등록할까요?',
      ),
    ).toBeTruthy();
    for (const name of ['만들기', '만들지 않기']) {
      expect(
        (screen.getByRole('button', { name }) as HTMLButtonElement).disabled,
      ).toBe(false);
    }
    fireEvent.click(screen.getByRole('button', { name: '만들기' }));
    expect(decide).toHaveBeenLastCalledWith('room-1', 'confirm-2', true);
  });

  it('앞 확인의 오류 문구는 다음 확인에 남기지 않는다', async () => {
    decide.mockRejectedValueOnce(
      new ToolConfirmationError(
        '서버에 연결하지 못했어요. 잠시 후 다시 시도해 주세요.',
      ),
    );
    const view = render(
      <ToolConfirmationDialog threadId="room-1" confirmation={pending()} />,
    );
    fireEvent.click(screen.getByRole('button', { name: '만들기' }));
    expect((await screen.findByRole('alert')).textContent).toBe(
      '서버에 연결하지 못했어요. 잠시 후 다시 시도해 주세요.',
    );

    view.rerender(
      <ToolConfirmationDialog
        threadId="room-1"
        confirmation={pending({ confirmationId: 'confirm-2' })}
      />,
    );

    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('서버가 보낸 남은 시간을 받은 순간부터 초로 안내한다', () => {
    render(
      <ToolConfirmationDialog
        threadId="room-1"
        confirmation={pending({ expiresInMs: 90_000 })}
      />,
    );
    expect(screen.getByText(countdown(90))).toBeTruthy();
  });

  it('받은 뒤 흐른 시간만큼 1초씩 줄어든다', () => {
    fakeClock();
    render(
      <ToolConfirmationDialog
        threadId="room-1"
        confirmation={pending({ expiresInMs: 120_000 })}
      />,
    );
    expect(screen.getByText(countdown(120))).toBeTruthy();

    advance(1_000);
    expect(screen.getByText(countdown(119))).toBeTruthy();
    advance(29_000);
    expect(screen.getByText(countdown(90))).toBeTruthy();
  });

  // PC 시계의 "시각"을 쓰지 않는다 — 브라우저 콘솔에서 Date.now를 2분 30초 앞당긴 확인(12-28)과 같은 상황이다.
  // 시각으로 셌다면 앞당긴 쪽은 처음부터 0으로, 늦춘 쪽은 10분 넘게 남은 것으로 보였다.
  it.each([
    ['2분 30초 빠르게', 150_000],
    ['10분 느리게', -600_000],
  ])('PC 시계를 %s 바꿔도 남은 초는 흐른 시간대로 맞다', (_label, shift) => {
    fakeClock();
    render(
      <ToolConfirmationDialog
        threadId="room-1"
        confirmation={pending({ expiresInMs: 120_000 })}
      />,
    );

    vi.setSystemTime(Date.now() + shift);
    advance(2_000);

    expect(screen.getByText(countdown(118))).toBeTruthy();
  });

  // 기다리는 중에 새로고침하거나 다시 연결하면 서버가 같은 확인을 그때 남은 시간으로 다시 보낸다.
  it('같은 확인을 새 남은 시간과 함께 다시 받으면 그 값부터 다시 센다', () => {
    fakeClock();
    const view = render(
      <ToolConfirmationDialog
        threadId="room-1"
        confirmation={pending({ expiresInMs: 120_000 })}
      />,
    );
    advance(5_000);
    expect(screen.getByText(countdown(115))).toBeTruthy();

    view.rerender(
      <ToolConfirmationDialog
        threadId="room-1"
        confirmation={pending({ expiresInMs: 20_000 })}
      />,
    );
    expect(screen.getByText(countdown(20))).toBeTruthy();
    advance(1_000);
    expect(screen.getByText(countdown(19))).toBeTruthy();
  });

  // 알림이 오는 데 걸린 만큼 화면이 서버보다 조금 먼저 0이 될 수 있다 — 늦었는지는 서버가 판단한다.
  it('남은 시간이 0으로 보여도 만들기를 막지 않고 서버에 보낸다', () => {
    decide.mockResolvedValue();
    render(
      <ToolConfirmationDialog
        threadId="room-1"
        confirmation={pending({ expiresInMs: 0 })}
      />,
    );

    expect(
      screen.getByText('시간 안에 답하지 않으면 만들지 않습니다.'),
    ).toBeTruthy();
    expect(screen.queryByText(/지났/)).toBeNull();
    const create = screen.getByRole('button', {
      name: '만들기',
    }) as HTMLButtonElement;
    expect(create.disabled).toBe(false);

    fireEvent.click(create);
    expect(decide).toHaveBeenCalledWith('room-1', 'confirm-1', true);
  });

  it('정말 늦었으면 서버의 답(404)으로 알린다', async () => {
    decide.mockRejectedValueOnce(
      new ToolConfirmationError(
        '이미 끝났거나 시간이 지난 확인 요청이에요.',
        404,
      ),
    );
    render(
      <ToolConfirmationDialog
        threadId="room-1"
        confirmation={pending({ expiresInMs: 0 })}
      />,
    );

    fireEvent.click(screen.getByRole('button', { name: '만들기' }));

    expect((await screen.findByRole('alert')).textContent).toBe(
      '이미 끝났거나 시간이 지난 확인 요청이에요.',
    );
  });
});
