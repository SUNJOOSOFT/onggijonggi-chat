// @vitest-environment jsdom

// 진입 이력을 못 읽었을 때 빈 대화처럼 보이지 않는지 본다(이슈 #442).
import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import { Messages } from './messages';

afterEach(cleanup);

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
