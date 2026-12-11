// @vitest-environment jsdom

import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
} from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { Markdown } from './markdown';

const writeText = vi.fn();

beforeEach(() => {
  writeText.mockReset();
  writeText.mockResolvedValue(undefined);
  Object.defineProperty(navigator, 'clipboard', {
    configurable: true,
    value: { writeText },
  });
});

afterEach(cleanup);

const GO = [
  '```go',
  'package main',
  '',
  'func main() {',
  '\tprintln("hello, world") // 인사',
  '}',
  '```',
].join('\n');

describe('Markdown 코드 블록 문법 강조(이슈 #484)', () => {
  it('언어가 적힌 블록은 토큰에 색 클래스가 붙는다', () => {
    const { container } = render(<Markdown>{GO}</Markdown>);
    expect(container.querySelector('.hljs-keyword')?.textContent).toBe(
      'package',
    );
    expect(container.querySelector('.hljs-string')?.textContent).toContain(
      'hello, world',
    );
    expect(container.querySelector('.hljs-comment')?.textContent).toBe(
      '// 인사',
    );
  });

  it('복사 버튼은 색 입히기 전의 코드 글자 그대로 복사한다', async () => {
    render(<Markdown>{GO}</Markdown>);
    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: '코드 복사' }));
    });
    expect(writeText).toHaveBeenCalledWith(
      'package main\n\nfunc main() {\n\tprintln("hello, world") // 인사\n}',
    );
  });

  it('언어가 없거나 모르는 블록은 단색이고 오류 없이 그려진다', () => {
    const { container } = render(
      <Markdown>
        {'```\nplain text\n```\n\n```nosuchlang\nfoo bar\n```'}
      </Markdown>,
    );
    expect(container.querySelectorAll('[class*="hljs-"]')).toHaveLength(0);
    expect(container.textContent).toContain('plain text');
    expect(container.textContent).toContain('foo bar');
  });

  it('인라인 코드에는 강조도 복사 버튼도 붙지 않는다', () => {
    const { container } = render(<Markdown>{'`go build`로 만든다'}</Markdown>);
    expect(container.querySelectorAll('[class*="hljs-"]')).toHaveLength(0);
    expect(screen.queryByRole('button')).toBeNull();
  });

  it('강조를 넣어도 raw HTML과 위험한 링크는 그대로 막는다', () => {
    const { container } = render(
      <Markdown>
        {'<script>alert(1)</script>\n\n[x](javascript:alert(1))'}
      </Markdown>,
    );
    expect(container.querySelector('script')).toBeNull();
    expect(container.querySelector('a')?.getAttribute('href')).toBeNull();
  });
});
