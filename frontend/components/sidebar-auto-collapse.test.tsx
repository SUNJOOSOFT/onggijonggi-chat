// @vitest-environment jsdom

// 폭이 좁아지면 자동으로 접고, 다시 넓어지면 "자동으로 접은 경우에만" 원래대로 편다.
import { act, cleanup, render } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { SidebarAutoCollapse } from './sidebar-auto-collapse';

let sidebar: { open: boolean; setOpen: (open: boolean) => void };
vi.mock('@/components/ui/sidebar', () => ({
  useSidebar: () => sidebar,
}));

let narrow = false;
let listeners: Array<(event: { matches: boolean }) => void> = [];

/** 실제 앱의 컨텍스트처럼, 사이드바 상태가 바뀌면 SidebarAutoCollapse도 다시 그려지게 한다. */
function Harness({ initialOpen }: { initialOpen: boolean }) {
  const [open, setOpen] = useState(initialOpen);
  sidebar = { open, setOpen };
  return <SidebarAutoCollapse />;
}

function mount(initialOpen: boolean) {
  return render(<Harness initialOpen={initialOpen} />);
}

async function resize(nextNarrow: boolean) {
  narrow = nextNarrow;
  await act(async () => {
    for (const listener of listeners) listener({ matches: nextNarrow });
  });
}

/** 사용자가 사이드바를 직접 여닫는 것. */
async function userSets(open: boolean) {
  await act(async () => sidebar.setOpen(open));
}

beforeEach(() => {
  narrow = false;
  listeners = [];
  vi.stubGlobal(
    'matchMedia',
    vi.fn().mockImplementation(() => ({
      get matches() {
        return narrow;
      },
      addEventListener: (
        _: string,
        listener: (e: { matches: boolean }) => void,
      ) => listeners.push(listener),
      removeEventListener: vi.fn(),
    })),
  );
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

describe('SidebarAutoCollapse', () => {
  it('펼쳐 둔 채 좁아지면 접고, 다시 넓어지면 편다', async () => {
    mount(true);

    await resize(true);
    expect(sidebar.open).toBe(false);
    await resize(false);
    expect(sidebar.open).toBe(true);
  });

  it('직접 접어 둔 사이드바는 좁아졌다 넓어져도 접힌 채 둔다', async () => {
    mount(false);

    await resize(true);
    await resize(false);

    expect(sidebar.open).toBe(false);
  });

  it('좁은 동안 사용자가 직접 펴면 넓어져도 그 선택을 유지한다', async () => {
    mount(true);
    await resize(true);
    await userSets(true);

    await resize(false);
    expect(sidebar.open).toBe(true);
    // 이후 다시 좁아지면 새로 접는다.
    await resize(true);
    expect(sidebar.open).toBe(false);
  });

  it('좁은 동안 사용자가 직접 접은 것을 넓어졌다고 펴지 않는다', async () => {
    mount(true);
    await resize(true);
    await userSets(true);
    await userSets(false);

    await resize(false);

    expect(sidebar.open).toBe(false);
  });

  it('처음부터 좁은 화면이면 접은 채 시작하고, 넓어지면 편다', async () => {
    narrow = true;
    mount(true);
    await act(async () => undefined);
    expect(sidebar.open).toBe(false);

    await resize(false);
    expect(sidebar.open).toBe(true);
  });
});
