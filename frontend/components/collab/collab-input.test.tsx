// @vitest-environment jsdom
/********************************************************
 파일명 : collab-input.test.tsx (components/collab)
 설 명 : 협업방 입력창의 안내 줄이 다른 사람의 입력 중 표시와 자리를 나누는 규칙과, 입력할 때 입력 중
 여부를 알리는 것을 본다.
 *********************************************************/

import { TYPING_RESEND_MS } from '@/lib/chat/typing';
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
} from '@testing-library/react';
import { createRef } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { CollabInput, type CollabInputHandle } from './collab-input';

vi.mock('sonner', () => ({ toast: { error: vi.fn() } }));
// 업로드가 끝나지 않은 채로 둔다 — 올라가는 동안의 알림만 본다.
vi.mock('@/lib/api/attachments', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/lib/api/attachments')>()),
  uploadAttachment: () => new Promise(() => {}),
}));

afterEach(cleanup);

const HINT = '참여자에게만 보입니다.';

function renderInput(props: Partial<Parameters<typeof CollabInput>[0]> = {}) {
  return render(<CollabInput canSend onSend={() => true} {...props} />);
}

describe('CollabInput — 입력 중 표시', () => {
  it('누가 입력 중이면 안내 대신 그 문구를 보인다', () => {
    renderInput({ typingLabel: '전도연 과장 님이 입력 중…' });

    expect(screen.getByText('전도연 과장 님이 입력 중…')).toBeTruthy();
    expect(screen.queryByText(HINT, { exact: false })).toBeNull();
  });

  it('아무도 입력하지 않으면 원래 안내를 보인다', () => {
    renderInput({ typingLabel: null });

    expect(screen.getByText(HINT, { exact: false })).toBeTruthy();
  });

  it('내가 AI를 부르는 중에도 입력 중 표시를 AI 안내 옆에 함께 보인다', () => {
    renderInput({ typingLabel: '전도연 과장 님이 입력 중…' });

    fireEvent.change(screen.getByLabelText('협업방 메시지 입력'), {
      target: { value: '@AI 요약해줘' },
    });

    expect(screen.getByText('AI가 이 메시지에 답합니다.')).toBeTruthy();
    expect(screen.getByText('전도연 과장 님이 입력 중…')).toBeTruthy();
    expect(screen.queryByText(HINT, { exact: false })).toBeNull();
  });

  it('입력창에 글자가 있는지를 입력할 때마다 알린다', () => {
    const onTyping = vi.fn();
    renderInput({ onTyping });
    const textarea = screen.getByLabelText('협업방 메시지 입력');

    fireEvent.change(textarea, { target: { value: '안녕' } });
    fireEvent.change(textarea, { target: { value: '  ' } });

    expect(onTyping.mock.calls).toEqual([[true], [false]]);
  });

  it('첨부가 올라가는 동안은 키를 누르지 않아도 입력 중으로 다시 알린다', () => {
    vi.useFakeTimers();
    try {
      const onTyping = vi.fn();
      const { container } = renderInput({ onTyping });
      const input = container.querySelector(
        'input[type="file"]',
      ) as HTMLInputElement;

      fireEvent.change(input, {
        target: { files: [new File(['x'], '근로기준법.pdf')] },
      });
      expect(onTyping.mock.calls).toEqual([[true]]);

      vi.advanceTimersByTime(TYPING_RESEND_MS);
      expect(onTyping.mock.calls).toEqual([[true], [true]]);

      // 올라가는 중에는 글자를 지워도 멈췄다고 알리지 않는다.
      const textarea = screen.getByLabelText('협업방 메시지 입력');
      fireEvent.change(textarea, { target: { value: '' } });
      expect(onTyping).toHaveBeenLastCalledWith(true);
    } finally {
      vi.useRealTimers();
    }
  });
});

describe('CollabInput — 에이전트 멘션(#357)', () => {
  it('에이전트 버튼을 누르면 입력 앞머리에 그 멘션을 넣는다', () => {
    renderInput();
    const textarea = screen.getByLabelText(
      '협업방 메시지 입력',
    ) as HTMLTextAreaElement;
    fireEvent.change(textarea, { target: { value: '비용 검토' } });

    fireEvent.click(screen.getByLabelText('FIN 부르기 — 재무 분석'));

    expect(textarea.value).toBe('@FIN 비용 검토');
    expect(
      screen.getByText('FIN 에이전트가 이 메시지에 답합니다.'),
    ).toBeTruthy();
  });

  it('@AI가 있을 때 전문가를 고르면 그 전문가로 바꾼다', () => {
    renderInput();
    const textarea = screen.getByLabelText(
      '협업방 메시지 입력',
    ) as HTMLTextAreaElement;
    fireEvent.change(textarea, { target: { value: '@AI 이 조항은?' } });

    fireEvent.click(screen.getByLabelText('LAW 부르기 — 법률·노무 검토'));

    expect(textarea.value).toBe('@LAW 이 조항은?');
    expect(
      screen.getByText('LAW 에이전트가 이 메시지에 답합니다.'),
    ).toBeTruthy();
  });

  it('전문가 버튼을 이어 누르면 멘션이 쌓이고 답하는 차례를 알린다(이슈 #548)', () => {
    renderInput();
    const textarea = screen.getByLabelText(
      '협업방 메시지 입력',
    ) as HTMLTextAreaElement;
    fireEvent.change(textarea, { target: { value: '비용 검토' } });

    fireEvent.click(screen.getByLabelText('SOL 부르기 — 종합·일반 업무'));
    fireEvent.click(screen.getByLabelText('FIN 부르기 — 재무 분석'));

    expect(textarea.value).toBe('@SOL @FIN 비용 검토');
    expect(screen.getByText('SOL → FIN 차례로 답합니다.')).toBeTruthy();

    fireEvent.click(screen.getByLabelText('FIN 부르기 — 재무 분석'));
    expect(textarea.value).toBe('@SOL @FIN 비용 검토');

    fireEvent.click(
      screen.getByLabelText('AI 부르기 — 기본 AI (역할 구분 없음)'),
    );
    expect(textarea.value).toBe('@AI 비용 검토');
    expect(screen.getByText('AI가 이 메시지에 답합니다.')).toBeTruthy();
  });

  it('손으로 쓴 @FIN도 AI를 부르는 것으로 안내한다', () => {
    renderInput();

    fireEvent.change(screen.getByLabelText('협업방 메시지 입력'), {
      target: { value: '@FIN 예산 봐줘' },
    });

    expect(
      screen.getByText('FIN 에이전트가 이 메시지에 답합니다.'),
    ).toBeTruthy();
    expect(screen.queryByText(HINT, { exact: false })).toBeNull();
  });

  it('@AI를 전문가와 섞어 쓰면 서버가 거절한다고 미리 알린다(이슈 #548)', () => {
    renderInput();

    fireEvent.change(screen.getByLabelText('협업방 메시지 입력'), {
      target: { value: '@FIN @AI 같이 봐줘' },
    });

    const warning = screen.getByText(
      '@AI는 다른 전문가와 함께 부를 수 없어요.',
    );
    expect(warning.className).toContain('text-destructive');
  });

  it('바깥에서 ref로 멘션을 넣을 수 있다', () => {
    const handle = createRef<CollabInputHandle>();
    renderInput({ handleRef: handle });
    const textarea = screen.getByLabelText(
      '협업방 메시지 입력',
    ) as HTMLTextAreaElement;

    act(() => handle.current?.insertMention('@SOL'));

    expect(textarea.value).toBe('@SOL ');
    expect(document.activeElement).toBe(textarea);
  });
});

describe('CollabInput — 다른 전문가에게 넘겨주기(이슈 #547)', () => {
  const CHIP = 'FIN 답변 이어서';
  const REMOVE = { name: 'FIN 답변 연결 지우기' };

  function renderHandoff(onSend = vi.fn(() => true)) {
    const handle = createRef<CollabInputHandle>();
    renderInput({ handleRef: handle, onSend });
    const textarea = screen.getByLabelText(
      '협업방 메시지 입력',
    ) as HTMLTextAreaElement;
    return {
      onSend,
      textarea,
      start: (msgId: string, target: 'sol' | 'law') =>
        act(() =>
          handle.current?.startHandoff({ msgId, agent: 'fin' }, target),
        ),
      send: () =>
        fireEvent.click(screen.getByRole('button', { name: '메시지 보내기' })),
    };
  }

  it('글과 연결 칩을 채우고 포커스를 입력창에 둔다. 보내면 앞 답변의 id를 함께 넘기고 둘 다 비운다', () => {
    const { onSend, textarea, start, send } = renderHandoff();
    expect(screen.getByRole('status').textContent).toBe('');

    start('a1', 'law');

    expect(textarea.value).toBe(
      '@LAW 위 FIN 답변을 법률 관점에서 검토해 주세요',
    );
    expect(screen.getByText(CHIP)).toBeTruthy();
    expect(document.activeElement).toBe(textarea);
    // 늘 있던 자리의 글이 바뀌어야 화면 읽기 프로그램이 읽는다.
    expect(screen.getByRole('status').textContent).toBe(
      'FIN 답변을 이어서 묻도록 연결했습니다.',
    );
    expect(onSend).not.toHaveBeenCalled();

    send();
    expect(onSend).toHaveBeenCalledExactlyOnceWith(
      '@LAW 위 FIN 답변을 법률 관점에서 검토해 주세요',
      [],
      'a1',
    );
    expect(textarea.value).toBe('');
    expect(screen.queryByText(CHIP)).toBeNull();

    // 다음 메시지까지 따라가지 않는다.
    fireEvent.change(textarea, { target: { value: '다른 말' } });
    send();
    expect(onSend).toHaveBeenLastCalledWith('다른 말', [], undefined);
  });

  it('칩을 지우면 글은 그대로 두고 일반 멘션으로 보낸다. 포커스는 입력창으로 돌아온다', () => {
    const { onSend, textarea, start, send } = renderHandoff();
    start('a1', 'law');

    const remove = screen.getByRole('button', REMOVE);
    remove.focus();
    fireEvent.click(remove);

    expect(screen.queryByText(CHIP)).toBeNull();
    expect(document.activeElement).toBe(textarea);
    send();
    expect(onSend).toHaveBeenCalledExactlyOnceWith(
      '@LAW 위 FIN 답변을 법률 관점에서 검토해 주세요',
      [],
      undefined,
    );
  });

  it('다른 답변의 버튼을 이어 누르면 채운 글과 연결만 바뀌고, 덧붙인 글은 남는다', () => {
    const { onSend, textarea, start, send } = renderHandoff();
    start('a1', 'law');
    fireEvent.change(textarea, {
      target: { value: `${textarea.value}. 특히 위약금` },
    });

    start('a2', 'sol');
    send();

    expect(onSend).toHaveBeenCalledExactlyOnceWith(
      '@SOL 위 FIN 답변을 종합 관점에서 검토해 주세요. 특히 위약금',
      [],
      'a2',
    );
  });

  it('다른 전문가를 더하거나 멘션을 지워도 연결은 남는다', () => {
    const { onSend, textarea, start, send } = renderHandoff();
    start('a1', 'law');
    fireEvent.click(screen.getByLabelText('SOL 부르기 — 종합·일반 업무'));
    expect(textarea.value).toBe(
      '@LAW @SOL 위 FIN 답변을 법률 관점에서 검토해 주세요',
    );
    expect(screen.getByText(CHIP)).toBeTruthy();

    fireEvent.change(textarea, { target: { value: '참고만 하세요' } });
    send();
    expect(onSend).toHaveBeenCalledExactlyOnceWith('참고만 하세요', [], 'a1');
  });

  it('끊겨서 보내지 못하면 글과 연결을 모두 남긴다', () => {
    const { onSend, textarea, start, send } = renderHandoff(vi.fn(() => false));
    start('a1', 'law');
    send();

    expect(onSend).toHaveBeenCalledTimes(1);
    expect(textarea.value).toContain('위 FIN 답변을');
    expect(screen.getByText(CHIP)).toBeTruthy();
  });
});
