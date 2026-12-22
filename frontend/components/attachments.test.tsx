// @vitest-environment jsdom

/********************************************************
 파일명 : attachments.test.tsx (components)
 설 명 : 첨부 버튼은 요청 한도에 걸려 있는 동안 잠긴다(이슈 #509) — 고른 뒤 올리기가 실패하면 다시 골라야 해서다.
 *********************************************************/

import { act, cleanup, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';

import { notifyRateLimited, resetRateLimitForTest } from '@/lib/api/rate-limit';
import { AttachButton } from './attachments';

afterEach(() => {
  cleanup();
  resetRateLimitForTest();
});

describe('AttachButton', () => {
  it('한도에 걸려 있는 동안은 잠그고 까닭을 알리며, 풀리면 다시 누를 수 있다', async () => {
    render(<AttachButton onPick={() => {}} />);
    const button = () =>
      screen.getByRole('button', { name: '파일 첨부' }) as HTMLButtonElement;
    expect(button().disabled).toBe(false);

    act(() => notifyRateLimited('0', 'write'));
    expect(button().disabled).toBe(true);
    expect(button().title).toBe('요청이 많아 잠시 뒤 첨부할 수 있어요.');

    await waitFor(() => expect(button().disabled).toBe(false), {
      timeout: 3000,
    });
  });

  it('읽는 요청만 한도에 걸렸으면 잠그지 않는다 — 첨부는 서버가 받는다(이슈 #552)', () => {
    render(<AttachButton onPick={() => {}} />);
    act(() => notifyRateLimited('30', 'read'));
    expect(
      (screen.getByRole('button', { name: '파일 첨부' }) as HTMLButtonElement)
        .disabled,
    ).toBe(false);
  });

  it('바깥에서 끈 것(연결 끊김 등)은 한도와 상관없이 지킨다', () => {
    render(<AttachButton onPick={() => {}} disabled />);
    expect(
      (screen.getByRole('button', { name: '파일 첨부' }) as HTMLButtonElement)
        .disabled,
    ).toBe(true);
  });
});
