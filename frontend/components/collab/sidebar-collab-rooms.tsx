'use client';

/********************************************************
 파일명 : sidebar-collab-rooms.tsx (components/collab)
 설 명 : 왼쪽 사이드바에 협업방 목록을 워크스페이스 트리로 붙인다. 방을 옮길 때마다 "협업 채널" 화면으로
 돌아가 트리에서 다시 찾지 않아도 되게 하려는 것이다. 보기·이동만 하고, 방 만들기는 "협업 채널" 화면에서 한다.
 지금 보는 방은 강조한다. 목록은 화면을 옮길 때마다 다시 불러 새로 만든 방이 보이게 하고, 방 목록을 못 불러오면
 아무것도 그리지 않고(협업 채널 링크는 그대로 있다), 워크스페이스가 없거나 못 불러오면 방을 평면으로 그린다.
 방마다 안 읽은 메시지 수를 붙이고(이슈 #236), 접은 폴더에는 그 안의 합을 붙인다.
 *********************************************************/

import { ChevronDown, ChevronRight, Folder, MessageCircle } from 'lucide-react';
import Link from 'next/link';
import { usePathname } from 'next/navigation';
import { useEffect, useState } from 'react';

import {
  SidebarMenu,
  SidebarMenuButton,
  SidebarMenuItem,
  useSidebar,
} from '@/components/ui/sidebar';
import {
  type CollabThreadSummary,
  type Workspace,
  fetchCollabThreads,
  fetchWorkspaces,
} from '@/lib/api/collab';
import { useRateLimitRecovery } from '@/lib/api/rate-limit';
import { useUnreadCounts } from '@/lib/collab/use-unread-counts';

import { type WorkspaceTreeNode, buildWorkspaceTree } from './workspace-tree';

const MAX_SHOWN = 99;

function UnreadBadge({ count }: { count: number }) {
  if (count === 0) return null;
  return (
    <span className="ml-auto shrink-0 rounded-full bg-red-600 px-1.5 text-xs font-medium tabular-nums text-white">
      <span className="sr-only">안 읽은 메시지 </span>
      {count > MAX_SHOWN ? `${MAX_SHOWN}+` : count}
    </span>
  );
}

export function SidebarCollabRooms() {
  const pathname = usePathname();
  const { setOpenMobile } = useSidebar();
  const [threads, setThreads] = useState<CollabThreadSummary[]>([]);
  const [workspaces, setWorkspaces] = useState<Workspace[]>([]);
  const [collapsed, setCollapsed] = useState<Set<string>>(new Set());
  // 요청 한도(429)로 못 읽었으면 풀린 뒤 다시 읽는다(이슈 #442).
  const rateLimitRecovery = useRateLimitRecovery();

  // biome-ignore lint/correctness/useExhaustiveDependencies: 화면을 옮길 때마다 다시 불러 새 방이 보이게 한다. 한도가 풀릴 때도 다시 읽는다.
  useEffect(() => {
    let alive = true;
    // 방 목록과 워크스페이스는 따로 받는다. 워크스페이스만 못 받거나 비어 있어도 방은 평면으로 보인다
    // (협업 채널 화면과 같은 규칙). 방 목록을 못 받으면 아무것도 바꾸지 않는다.
    Promise.allSettled([fetchCollabThreads(), fetchWorkspaces()]).then(
      ([threadResult, workspaceResult]) => {
        if (!alive || threadResult.status !== 'fulfilled') return;
        setThreads(threadResult.value);
        setWorkspaces(
          workspaceResult.status === 'fulfilled' ? workspaceResult.value : [],
        );
      },
    );
    return () => {
      alive = false;
    };
  }, [pathname, rateLimitRecovery]);

  const unread = useUnreadCounts(pathname);

  if (threads.length === 0) return null;
  const { roots, unplaced } = buildWorkspaceTree(workspaces, threads);

  function toggle(id: string) {
    setCollapsed((previous) => {
      const next = new Set(previous);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  }

  /** 지금 보는 방은 읽는 중이라 세지 않는다. */
  function unreadOf(thread: CollabThreadSummary): number {
    return pathname === `/collab/${thread.id}`
      ? 0
      : (unread.get(thread.id) ?? 0);
  }

  function unreadIn(item: WorkspaceTreeNode): number {
    return (
      item.threads.reduce((sum, thread) => sum + unreadOf(thread), 0) +
      item.children.reduce((sum, child) => sum + unreadIn(child), 0)
    );
  }

  function room(thread: CollabThreadSummary) {
    return (
      <SidebarMenuItem key={thread.id}>
        <SidebarMenuButton
          asChild
          isActive={pathname === `/collab/${thread.id}`}
          aria-current={
            pathname === `/collab/${thread.id}` ? 'page' : undefined
          }
          size="sm"
        >
          <Link
            href={`/collab/${thread.id}`}
            onClick={() => setOpenMobile(false)}
            title={`참여자 ${thread.participants.join(', ')}`}
          >
            <MessageCircle className="size-4 shrink-0 text-muted-foreground" />
            <span className="truncate">{thread.title}</span>
            <UnreadBadge count={unreadOf(thread)} />
          </Link>
        </SidebarMenuButton>
      </SidebarMenuItem>
    );
  }

  function node(item: WorkspaceTreeNode): React.ReactNode {
    // ROOT는 고객사 이름이라 폴더로 그리지 않고 그 아래만 이어 그린다.
    if (item.workspace.kind === 'ROOT') {
      return [...item.threads.map(room), ...item.children.map(node)];
    }
    const id = item.workspace.id;
    const open = !collapsed.has(id);
    return (
      <SidebarMenuItem key={id}>
        <SidebarMenuButton
          aria-expanded={open}
          onClick={() => toggle(id)}
          size="sm"
          type="button"
        >
          {open ? (
            <ChevronDown className="size-4 shrink-0 text-muted-foreground" />
          ) : (
            <ChevronRight className="size-4 shrink-0 text-muted-foreground" />
          )}
          <Folder className="size-4 shrink-0 text-muted-foreground" />
          <span className="truncate">{item.workspace.name}</span>
          {!open && <UnreadBadge count={unreadIn(item)} />}
        </SidebarMenuButton>
        {/* 방 아이콘이 폴더 아이콘과 같은 세로줄에, 안내선이 펼침 화살표 아래에 오게 들여쓴다. */}
        {open && (
          <SidebarMenu className="ml-4 w-auto border-l pl-[7px]">
            {item.threads.map(room)}
            {item.children.map(node)}
          </SidebarMenu>
        )}
      </SidebarMenuItem>
    );
  }

  return (
    <SidebarMenu className="mt-1">
      {roots.map(node)}
      {unplaced.map(room)}
    </SidebarMenu>
  );
}
