// @vitest-environment jsdom

// 1:1 헤더의 대화 제목 — 보여 주고, 눌러서 바꾸고, 바꿀 수 없는 대화는 글자로만 둔다.
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
} from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ChatHeader } from './chat-header';
import { notifyRateLimited, resetRateLimitForTest } from '@/lib/api/rate-limit';

vi.mock('next/navigation', () => ({
  useRouter: () => ({ push: vi.fn(), refresh: vi.fn() }),
}));
vi.mock('usehooks-ts', () => ({ useWindowSize: () => ({ width: 1280 }) }));
vi.mock('./ui/sidebar', () => ({ useSidebar: () => ({ open: true }) }));
vi.mock('@/components/model-selector', () => ({
  ModelSelector: () => <span>model</span>,
}));
vi.mock('@/components/sidebar-toggle', () => ({ SidebarToggle: () => null }));
vi.mock('@/components/theme-toggle', () => ({ ThemeToggle: () => null }));
vi.mock('@/components/thread-documents', () => ({
  ThreadDocumentsButton: () => null,
}));

afterEach(() => {
  cleanup();
  resetRateLimitForTest();
});

const renderHeader = (props: {
  canRename?: boolean;
  onRename?: (title: string) => void;
}) =>
  render(
    <ChatHeader
      availableModels={['m']}
      selectedModelId="m"
      onModelChange={() => undefined}
      title="주간 보고"
      {...props}
    />,
  );

describe('ChatHeader 대화 제목', () => {
  it('바꿀 수 없는 대화는 제목을 글자로만 보인다', () => {
    renderHeader({ canRename: false });

    expect(screen.getByText('주간 보고')).toBeTruthy();
    expect(screen.queryByTitle('대화 제목 바꾸기')).toBeNull();
  });

  it('제목을 눌러 새 이름을 Enter로 저장한다', () => {
    const onRename = vi.fn();
    renderHeader({ canRename: true, onRename });

    fireEvent.click(screen.getByTitle('대화 제목 바꾸기'));
    const input = screen.getByLabelText('대화 제목');
    fireEvent.change(input, { target: { value: '  월간 보고 ' } });
    fireEvent.keyDown(input, { key: 'Enter' });

    expect(onRename).toHaveBeenCalledWith('월간 보고');
  });

  it('Esc로 닫으면 저장하지 않는다', () => {
    const onRename = vi.fn();
    renderHeader({ canRename: true, onRename });

    fireEvent.click(screen.getByTitle('대화 제목 바꾸기'));
    const input = screen.getByLabelText('대화 제목');
    fireEvent.change(input, { target: { value: '다른 이름' } });
    fireEvent.keyDown(input, { key: 'Escape' });
    fireEvent.blur(input);

    expect(onRename).not.toHaveBeenCalled();
  });

  it('비우거나 그대로면 저장하지 않는다', () => {
    const onRename = vi.fn();
    renderHeader({ canRename: true, onRename });

    fireEvent.click(screen.getByTitle('대화 제목 바꾸기'));
    const input = screen.getByLabelText('대화 제목');
    fireEvent.change(input, { target: { value: '   ' } });
    fireEvent.keyDown(input, { key: 'Enter' });

    expect(onRename).not.toHaveBeenCalled();
  });
  it('Esc 뒤에 blur가 오지 않아도 다음 편집의 저장은 그대로 된다', () => {
    const onRename = vi.fn();
    renderHeader({ canRename: true, onRename });

    fireEvent.click(screen.getByTitle('대화 제목 바꾸기'));
    fireEvent.keyDown(screen.getByLabelText('대화 제목'), { key: 'Escape' });

    fireEvent.click(screen.getByTitle('대화 제목 바꾸기'));
    const input = screen.getByLabelText('대화 제목');
    fireEvent.change(input, { target: { value: '월간 보고' } });
    fireEvent.keyDown(input, { key: 'Enter' });

    expect(onRename).toHaveBeenCalledTimes(1);
    expect(onRename).toHaveBeenCalledWith('월간 보고');
  });

  it('Enter로 저장한 뒤 blur가 따라와도 한 번만 저장한다', () => {
    const onRename = vi.fn();
    renderHeader({ canRename: true, onRename });

    fireEvent.click(screen.getByTitle('대화 제목 바꾸기'));
    const input = screen.getByLabelText('대화 제목');
    fireEvent.change(input, { target: { value: '월간 보고' } });
    fireEvent.keyDown(input, { key: 'Enter' });
    fireEvent.blur(input);

    expect(onRename).toHaveBeenCalledTimes(1);
  });
});

describe('요청 한도에 걸려 있는 동안(이슈 #442)', () => {
  it('제목 바꾸기를 잠근다 — 저장이 반드시 실패하므로', () => {
    renderHeader({ canRename: true, onRename: vi.fn() });
    act(() => notifyRateLimited('30', 'write'));

    const button = screen.getByRole('button', { name: /주간 보고/ });
    expect((button as HTMLButtonElement).disabled).toBe(true);
    fireEvent.click(button);
    expect(screen.queryByRole('textbox', { name: '대화 제목' })).toBeNull();
  });
});
