// @vitest-environment jsdom

import { cleanup, render } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';

import { Markdown } from './markdown';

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

  it('다시 그려도(스트리밍 조각) 같은 강조가 나온다 — 돌려쓰는 변환 함수가 앞 렌더의 상태를 남기지 않는다', () => {
    const first = render(<Markdown>{GO}</Markdown>).container.innerHTML;
    cleanup();
    const { container, rerender } = render(
      <Markdown>{'```go\npackage'}</Markdown>,
    );
    rerender(<Markdown>{GO}</Markdown>);
    expect(container.innerHTML).toBe(first);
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

  it('언어를 적지 않은 블록에도 복사 버튼이 붙고, 인라인 코드에는 붙지 않는다(이슈 #482)', () => {
    const { container } = render(
      <Markdown>{'`npm run dev`로 띄운다\n\n```\nplain text\n```'}</Markdown>,
    );
    expect(container.querySelectorAll('button')).toHaveLength(1);
    expect(container.querySelector('pre')?.textContent).toContain('plain text');
  });

  it('인라인 코드에는 강조가 붙지 않는다', () => {
    const { container } = render(<Markdown>{'`go build`로 만든다'}</Markdown>);
    expect(container.querySelectorAll('[class*="hljs-"]')).toHaveLength(0);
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
