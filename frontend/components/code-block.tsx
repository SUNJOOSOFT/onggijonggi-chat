'use client';

/********************************************************
 파일명 : code-block.tsx
 설 명 : markdown.tsx가 렌더링하는 코드 조각을 인라인과 블록으로 구분해 스타일링한다.
 블록 코드는 markdown.tsx의 pre 오버라이드가 DOM 요소 없이 감싸(블록임만 알린다) 이중 래핑을 피한다.
 블록 코드에는 오른쪽 위에 그 블록의 코드만 복사하는 버튼이 붙는다(이슈 #482). 인라인 코드에는 붙지 않는다.
 *********************************************************/

import { Check, Copy } from 'lucide-react';
import {
  type HTMLAttributes,
  type ReactNode,
  useEffect,
  useRef,
  useState,
} from 'react';
import type { ExtraProps } from 'react-markdown';
import { toast } from 'sonner';

import { cn } from '@/lib/utils';

type CodeBlockProps<T extends boolean> = {
  children: ReactNode;
  className?: string;
  inline?: T;
} & ExtraProps &
  (T extends true
    ? HTMLAttributes<HTMLElement>
    : HTMLAttributes<HTMLPreElement>);

/** 복사됨 표시를 보이는 시간. */
const COPIED_MS = 1500;

/** 렌더 트리에서 글자만 뽑는다. react-markdown은 코드를 문자열 조각으로 주지만, 중첩 요소가 와도 깨지지 않게 한다. */
function textOf(node: ReactNode): string {
  if (typeof node === 'string' || typeof node === 'number') return String(node);
  if (Array.isArray(node)) return node.map(textOf).join('');
  if (node !== null && typeof node === 'object' && 'props' in node) {
    return textOf((node.props as { children?: ReactNode }).children);
  }
  return '';
}

/** 코드를 클립보드에 복사하고 잠깐 "복사됨"으로 바뀌는 버튼. 클립보드를 못 쓰면(HTTPS가 아닌 주소 등) 상태는 그대로 두고 알린다. */
function CopyCodeButton({ code }: { code: string }) {
  const [copied, setCopied] = useState(false);
  const timer = useRef<ReturnType<typeof setTimeout> | null>(null);

  useEffect(
    () => () => {
      if (timer.current !== null) clearTimeout(timer.current);
    },
    [],
  );

  const copy = async () => {
    try {
      await navigator.clipboard.writeText(code);
    } catch {
      toast.error(
        '코드를 복사하지 못했습니다. 브라우저가 클립보드를 막았을 수 있습니다.',
      );
      return;
    }
    setCopied(true);
    if (timer.current !== null) clearTimeout(timer.current);
    timer.current = setTimeout(() => setCopied(false), COPIED_MS);
  };

  return (
    <button
      type="button"
      aria-label={copied ? '복사됨' : '코드 복사'}
      className="absolute right-2 top-2 inline-flex items-center gap-1 rounded-md border border-zinc-200 bg-white/80 px-2 py-1 text-xs text-zinc-700 shadow-sm hover:bg-zinc-100 dark:border-zinc-600 dark:bg-zinc-800/80 dark:text-zinc-200 dark:hover:bg-zinc-700"
      onClick={copy}
    >
      {copied ? (
        <Check className="size-3.5" aria-hidden="true" />
      ) : (
        <Copy className="size-3.5" aria-hidden="true" />
      )}
      {copied ? '복사됨' : '복사'}
    </button>
  );
}

/** inline이 true면 배경색만 있는 짧은 <code>로, false면 스크롤 가능한 <pre><code> 블록으로 렌더링한다. */
export function CodeBlock<T extends boolean>({
  node,
  inline,
  className,
  children,
  ...props
}: CodeBlockProps<T>) {
  if (inline) {
    return (
      <code
        className={cn(
          'text-sm bg-zinc-100 dark:bg-zinc-800 py-0.5 px-1 rounded-md',
          className,
        )}
        {...props}
      >
        {children}
      </code>
    );
  } else {
    // 마크다운은 코드 블록 끝에 줄바꿈 하나를 붙여 준다 — 복사본에는 넣지 않는다.
    const code = textOf(children).replace(/\n$/, '');
    return (
      <div className="not-prose relative flex flex-col">
        <pre
          {...props}
          className={`text-sm w-full overflow-x-auto dark:bg-zinc-900 p-4 pt-10 border border-zinc-200 dark:border-zinc-700 rounded-xl dark:text-zinc-50 text-zinc-900`}
        >
          <code className="whitespace-pre-wrap break-words">{children}</code>
        </pre>
        <CopyCodeButton code={code} />
      </div>
    );
  }
}
