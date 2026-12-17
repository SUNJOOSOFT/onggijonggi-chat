'use client';

/********************************************************
 파일명 : collapsible-answer.tsx
 설 명 : 긴 AI 답변을 앞부분만 보이게 접고 "더 보기"로 펼친다(이슈 #480).
 스트리밍 중인 답변은 접지 않는다 — 글이 늘어나는 도중에 접히면 읽던 자리가 흔들린다.
 끝난 뒤에 높이를 재서 기준을 넘으면 접는다. 사용자가 펼친 답변은 그대로 둔다.
 *********************************************************/

import { ChevronDown, ChevronUp } from 'lucide-react';
import { type ReactNode, useLayoutEffect, useRef, useState } from 'react';

/** 접었을 때 보이는 높이(20rem). */
const COLLAPSED_MAX_PX = 320;
/** 기준을 조금 넘는 답변은 접지 않는다 — "더 보기"를 눌러 봐야 몇 줄 더 나오는 답변은 접는 쪽이 번거롭다. */
const OVERFLOW_SLACK_PX = 96;

/** 아래쪽이 점점 옅어지게 한다. 말풍선 배경색에 상관없이 쓰려고 색을 덧칠하지 않고 마스크를 쓴다. */
const FADE_MASK = 'linear-gradient(to bottom, black 70%, transparent)';

export function CollapsibleAnswer({
  streaming = false,
  children,
}: {
  /** 답변이 아직 흐르는 중이면 true. 이 동안에는 접지 않는다. */
  streaming?: boolean;
  children: ReactNode;
}) {
  const bodyRef = useRef<HTMLDivElement>(null);
  const [tall, setTall] = useState(false);
  const [expanded, setExpanded] = useState(false);

  // 접어 둔 상태에서도 scrollHeight는 전체 높이를 돌려주므로, 접힌 채로 다시 재도 기준이 흔들리지 않는다.
  // streaming이 끝나는 순간에도 한 번 더 잰다.
  // biome-ignore lint/correctness/useExhaustiveDependencies: streaming은 재측정 신호로만 쓴다.
  useLayoutEffect(() => {
    const element = bodyRef.current;
    if (element === null) return;
    const measure = () =>
      setTall(element.scrollHeight > COLLAPSED_MAX_PX + OVERFLOW_SLACK_PX);
    measure();
    if (typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver(measure);
    observer.observe(element);
    return () => observer.disconnect();
  }, [streaming]);

  const collapsed = tall && !expanded && !streaming;

  return (
    <div className="flex flex-col gap-1">
      <div
        ref={bodyRef}
        data-collapsed={collapsed ? 'true' : undefined}
        className={collapsed ? 'overflow-hidden' : undefined}
        style={
          collapsed
            ? {
                maxHeight: COLLAPSED_MAX_PX,
                maskImage: FADE_MASK,
                WebkitMaskImage: FADE_MASK,
              }
            : undefined
        }
      >
        {children}
      </div>
      {tall && !streaming && (
        <button
          type="button"
          aria-expanded={!collapsed}
          className="inline-flex items-center gap-1 self-start rounded-md border border-border bg-background px-2.5 py-1 text-sm font-medium text-foreground shadow-sm hover:bg-muted"
          onClick={() => setExpanded((value) => !value)}
        >
          {collapsed ? (
            <ChevronDown className="size-4" aria-hidden="true" />
          ) : (
            <ChevronUp className="size-4" aria-hidden="true" />
          )}
          {collapsed ? '더 보기' : '접기'}
        </button>
      )}
    </div>
  );
}
