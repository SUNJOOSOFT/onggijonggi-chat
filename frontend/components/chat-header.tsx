'use client';

/********************************************************
 파일명 : chat-header.tsx
 설 명 : 채팅 화면 상단 헤더. 사이드바 토글·(좁은 화면/접힘 상태에서만 보이는) 새 대화 버튼·모델
 선택기·라이트/다크 토글을 한 줄에 배치한다.
 *********************************************************/

import { useRouter } from 'next/navigation';
import { memo, useEffect, useRef, useState } from 'react';
import { useWindowSize } from 'usehooks-ts';

import { ModelSelector } from '@/components/model-selector';
import { SidebarToggle } from '@/components/sidebar-toggle';
import { ThemeToggle } from '@/components/theme-toggle';
import { ThreadDocumentsButton } from '@/components/thread-documents';
import { Button } from '@/components/ui/button';
import { useRateLimit } from '@/lib/api/rate-limit';
import { PencilEditIcon, PlusIcon } from './icons';
import { useSidebar } from './ui/sidebar';
import { Tooltip, TooltipContent, TooltipTrigger } from './ui/tooltip';

/** 헤더의 대화 제목. editable이면 눌러서 그 자리에서 바꿀 수 있다 — Enter·포커스 이탈은 저장, Esc는 취소. */
function EditableTitle({
  title,
  editable,
  onRename,
}: {
  title: string;
  editable: boolean;
  onRename?: (title: string) => void;
}) {
  const [editing, setEditing] = useState(false);
  const [draft, setDraft] = useState(title);
  const inputRef = useRef<HTMLInputElement>(null);
  // 이번 편집이 이미 끝났는지(저장했거나 Esc로 취소했다). 입력칸이 사라질 때 blur가 뒤따르기도 하고 안 따르기도 해서,
  // blur가 그 결과를 되돌리게 두지 않고 편집을 시작할 때마다 새로 내린다 — 남은 표시가 다음 편집의 저장을 막거나,
  // Enter 저장 뒤의 blur가 한 번 더 저장하지 않게 한다.
  const finishedRef = useRef(false);
  // 요청 한도(429)에 걸려 있는 동안은 저장이 반드시 실패하므로 편집을 시작하지 못하게 잠근다(이슈 #442).
  const limited = useRateLimit().limitedUntil !== null;

  useEffect(() => {
    if (editing) {
      inputRef.current?.focus();
      inputRef.current?.select();
    }
  }, [editing]);

  if (!editable || onRename === undefined) {
    return (
      <h1 className="min-w-0 truncate text-sm font-semibold" title={title}>
        {title}
      </h1>
    );
  }

  const commit = () => {
    if (finishedRef.current) return;
    finishedRef.current = true;
    setEditing(false);
    const trimmed = draft.trim();
    if (trimmed !== '' && trimmed !== title) onRename(trimmed);
  };

  if (editing) {
    return (
      <input
        ref={inputRef}
        aria-label="대화 제목"
        value={draft}
        className="min-w-0 max-w-sm flex-1 rounded border bg-background px-2 py-0.5 text-sm font-semibold"
        onChange={(event) => setDraft(event.target.value)}
        onBlur={commit}
        onKeyDown={(event) => {
          // 한글 IME 조합 중의 Enter는 글자를 확정하는 키다 — 저장으로 가로채지 않는다.
          if (event.key === 'Enter' && !event.nativeEvent.isComposing) {
            event.preventDefault();
            commit();
          } else if (event.key === 'Escape') {
            finishedRef.current = true;
            setEditing(false);
          }
        }}
      />
    );
  }

  return (
    <h1 className="min-w-0 flex-1 text-sm font-semibold">
      <button
        type="button"
        className="group/title -ml-1 inline-flex max-w-full items-center gap-1.5 rounded px-1 text-left hover:bg-accent disabled:cursor-not-allowed disabled:hover:bg-transparent"
        title={
          limited
            ? '요청이 많아 잠시 뒤 제목을 바꿀 수 있어요.'
            : '대화 제목 바꾸기'
        }
        disabled={limited}
        onClick={() => {
          finishedRef.current = false;
          setDraft(title);
          setEditing(true);
        }}
      >
        <span className="truncate">{title}</span>
        <span className="shrink-0 text-muted-foreground opacity-0 transition-opacity group-hover/title:opacity-100">
          <PencilEditIcon size={12} />
        </span>
      </button>
    </h1>
  );
}

/** 사이드바가 닫혀 있거나 좁은 화면(<768px)일 때만 "New Chat" 버튼을 노출한다
 * (열려 있으면 그 안의 새 대화 버튼과 중복이라 숨김). */
function PureChatHeader({
  availableModels,
  selectedModelId,
  onModelChange,
  title,
  canRename = false,
  onRename,
  showDocuments = false,
}: {
  availableModels: string[];
  selectedModelId: string;
  onModelChange: (modelId: string) => void;
  /** 대화 제목. 협업방 헤더처럼 테마 토글 오른쪽에 보인다. */
  title: string;
  /** 제목을 바꿀 수 있는 대화인지. 아직 서버에 방이 없는 새 대화는 false다. */
  canRename?: boolean;
  onRename?: (title: string) => void;
  /** 좁은 화면의 방 문서 버튼. ThreadDocumentsProvider 안에서만 켠다(넓은 화면은 오른쪽 패널). */
  showDocuments?: boolean;
}) {
  const router = useRouter();
  const { open } = useSidebar();

  const { width: windowWidth } = useWindowSize();

  return (
    <header className="flex sticky top-0 items-center gap-2 border-b bg-background px-2 py-1.5 h-[49px]">
      <SidebarToggle />
      <ThemeToggle />
      <EditableTitle title={title} editable={canRename} onRename={onRename} />

      <div className="ml-auto flex items-center gap-2">
        {(!open || windowWidth < 768) && (
          <Tooltip>
            <TooltipTrigger asChild>
              <Button
                variant="outline"
                className="md:px-2 px-2 md:h-fit"
                onClick={() => {
                  router.push('/');
                  router.refresh();
                }}
              >
                <PlusIcon />
                <span className="sr-only sm:not-sr-only md:sr-only">
                  New Chat
                </span>
              </Button>
            </TooltipTrigger>
            <TooltipContent>New Chat</TooltipContent>
          </Tooltip>
        )}

        <ModelSelector
          availableModels={availableModels}
          selectedModelId={selectedModelId}
          onModelChange={onModelChange}
        />
      </div>

      {showDocuments && <ThreadDocumentsButton className="md:hidden" />}
    </header>
  );
}

export const ChatHeader = memo(PureChatHeader);
