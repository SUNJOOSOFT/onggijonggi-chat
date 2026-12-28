'use client';

/********************************************************
 파일명 : speaker-panel.tsx (components/collab)
 설 명 : 협업방의 대화 상대 목록 — 부를 수 있는 에이전트와 참여자(접속 중·오프라인)를 한곳에 보이고, 참여자 관리(초대·
 제거·나가기·소유권 위임·초대 취소)도 여기서 한다. 예전에는 관리가 헤더의 별도 서랍(ParticipantsSheet)에 있었다.
 넓은 화면에서는 대화 왼쪽의 고정 열(SpeakerColumn)이고, 좁아지면 헤더 버튼으로 여는 왼쪽 서랍(SpeakerDrawer)이다.
 두 모양이 같은 SpeakerList를 그린다.

 이 파일의 컴포넌트는 요청을 하지 않는다. 참여자 명단은 방 입장 때 이미 읽는 조회(use-thread-approvals)의
 결과를, 접속자는 웹소켓 presence 프레임을 받아 쓴다 — 열 때마다 명단을 다시 읽으면 폭을 줄였다 키울 때
 요청이 늘고(분당 요청 한도) 화면 전환 중에 목록이 깜박인다. 관리 동작의 상태(확인 대기·초대 검색)는 열과 서랍이
 함께 쓰도록 방에 하나만 둔 manager(use-participant-manager)가 갖는다.

 에이전트는 방에 상주하지 않는다. 멘션해서 부를 때만 그 역할로 답하므로 목록에는 "부르기"만 있고 접속 표시가 없다.
 항목을 누르면 입력창 앞머리에 멘션이 들어간다(onCall).

 서랍은 제거·위임·나가기를 고르면 먼저 닫는다 — 확인 대화상자가 서랍 밖에 떠서, 서랍이 열린 채면 포커스가 옮겨 가며
 닫혀 버린다.
 *********************************************************/

import { MoreHorizontal, Users, X } from 'lucide-react';
import { useEffect, useId, useRef, useState } from 'react';

import { Button } from '@/components/ui/button';
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import { Input } from '@/components/ui/input';
import {
  Sheet,
  SheetContent,
  SheetDescription,
  SheetHeader,
  SheetTitle,
  SheetTrigger,
} from '@/components/ui/sheet';
import type { ThreadParticipant } from '@/lib/api/collab';
import { useCallableAgents } from '@/lib/collab/agent-roles';
import type { AgentInfo } from '@/lib/collab/agents';
import type { RosterStatus } from '@/lib/collab/use-thread-approvals';
import type { PresenceParticipant } from '@/lib/transport/frames';
import { cn } from '@/lib/utils';
import { agentStyle } from './agent-style';
import type { ParticipantManager } from './use-participant-manager';

/** 참여자 한 줄. 명단(REST)과 접속자(WS)를 subject로 합친 값이다. */
export interface SpeakerEntry {
  subject: string;
  displayName: string;
  online: boolean;
  self: boolean;
  /** member: 참가 중 / pending: 대기 초대 / noAccess: 참가자지만 워크스페이스를 볼 수 없다. */
  status: 'member' | 'pending' | 'noAccess';
  /** 명단의 원본 행. 명단을 아직 못 읽어 접속 프레임으로만 아는 사람은 null이다(관리 동작을 달지 않는다). */
  person: ThreadParticipant | null;
}

/**
 * 명단과 접속자를 합친다. 명단은 REST라 접속 프레임보다 늦게 올 수 있어, 명단에 없는 접속자도 빼지 않고 붙인다
 * (명단이 도착하면 같은 subject가 한 줄로 합쳐진다). 접속 중인 사람을 위에, 대기 초대를 맨 아래에 둔다.
 */
export function mergeSpeakers(
  roster: ThreadParticipant[],
  presence: PresenceParticipant[],
): SpeakerEntry[] {
  const online = new Set(presence.map((p) => p.subject));
  const entries = new Map<string, SpeakerEntry>();
  for (const person of roster) {
    entries.set(person.subject, {
      subject: person.subject,
      displayName: person.displayName,
      online: online.has(person.subject),
      self: person.self,
      status: person.pending
        ? 'pending'
        : person.workspaceAccess
          ? 'member'
          : 'noAccess',
      person,
    });
  }
  for (const person of presence) {
    if (!entries.has(person.subject)) {
      entries.set(person.subject, {
        subject: person.subject,
        displayName: person.displayName,
        online: true,
        self: false,
        status: 'member',
        person: null,
      });
    }
  }
  const rank = (entry: SpeakerEntry) =>
    entry.status === 'pending' ? 2 : entry.online ? 0 : 1;
  // 같은 순위 안에서는 서버 명단 순서(초대 대기·역할·subject 순)를 지킨다 — 목록이 접속할 때마다 뒤섞이지 않게.
  return [...entries.values()]
    .map((entry, index) => ({ entry, index }))
    .sort((a, b) => rank(a.entry) - rank(b.entry) || a.index - b.index)
    .map(({ entry }) => entry);
}

function AgentRow({
  agent,
  onCall,
  disabled,
}: {
  agent: AgentInfo;
  onCall: (mention: string) => void;
  disabled: boolean;
}) {
  return (
    <li>
      <button
        type="button"
        // disabled 대신 aria-disabled — 포커스가 있던 항목이 연결이 끊겨 꺼져도 포커스를 잃지 않게.
        onClick={() => {
          if (!disabled) onCall(agent.mention);
        }}
        aria-disabled={disabled}
        className="flex w-full items-center gap-2 rounded-md px-2 py-1.5 text-left hover:bg-muted focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring aria-disabled:cursor-not-allowed aria-disabled:opacity-50 aria-disabled:hover:bg-transparent"
        aria-label={`${agent.label} 부르기 — ${agent.role}`}
      >
        <span
          className={cn(
            'inline-flex min-w-10 shrink-0 justify-center rounded px-1.5 py-0.5 text-xs font-semibold',
            agentStyle(agent.key).badge,
          )}
        >
          {agent.label}
        </span>
        <span className="min-w-0 truncate text-xs text-muted-foreground">
          {agent.role}
        </span>
      </button>
    </li>
  );
}

/** 이 사람에게 내가 할 수 있는 관리 동작. 초대 취소·나가기는 본인과 소유자, 제거·위임은 소유자만 한다. */
function rowActions(
  entry: SpeakerEntry,
  manager: ParticipantManager,
  /** 확인 대화상자를 닫은 뒤 돌아올 자리(이 줄의 메뉴 버튼). */
  menuButton: () => HTMLElement | null,
): { label: string; run: () => void }[] {
  const person = entry.person;
  if (!person) return [];
  const request = (kind: 'remove' | 'transfer') =>
    manager.request({ kind, target: person, returnFocus: menuButton() });
  const owner = manager.callerRole === 'OWNER';
  if (person.pending) {
    return owner
      ? [{ label: '초대 취소', run: () => void manager.revoke(person) }]
      : [];
  }
  if (person.self) {
    return [
      {
        label: '나가기',
        run: () => request('remove'),
      },
    ];
  }
  return owner
    ? [
        {
          label: '제거',
          run: () => request('remove'),
        },
        {
          label: '소유권 위임',
          run: () => request('transfer'),
        },
      ]
    : [];
}

function PersonRow({
  entry,
  manager,
}: {
  entry: SpeakerEntry;
  manager: ParticipantManager;
}) {
  const faded = !entry.online;
  const menuButtonRef = useRef<HTMLButtonElement>(null);
  const actions = rowActions(entry, manager, () => menuButtonRef.current);
  return (
    <li
      title={entry.subject}
      className={cn(
        'flex items-center gap-2 px-2 py-1 text-sm',
        faded && 'text-muted-foreground',
      )}
    >
      <span
        aria-hidden="true"
        className={cn(
          'size-2 shrink-0 rounded-full',
          entry.online ? 'bg-emerald-500' : 'bg-muted-foreground/40',
        )}
      />
      <span className="min-w-0 truncate">
        {entry.displayName}
        {entry.self && ' (나)'}
      </span>
      <span className="sr-only">{entry.online ? '접속 중' : '오프라인'}</span>
      <span className="ml-auto flex shrink-0 items-center gap-1">
        {entry.person?.role === 'OWNER' && !entry.person.pending && (
          <span className="text-[11px]">소유자</span>
        )}
        {entry.status === 'pending' && (
          <span className="text-[11px]">초대 대기</span>
        )}
        {entry.status === 'noAccess' && (
          <span
            className="text-[11px] text-destructive"
            title="워크스페이스 권한이 없어 이 방에 들어올 수 없습니다"
          >
            권한 없음
          </span>
        )}
        {actions.length > 0 && (
          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <Button
                type="button"
                variant="ghost"
                className="size-6 p-0"
                ref={menuButtonRef}
                aria-label={`${entry.displayName} 관리`}
                disabled={manager.busy}
              >
                <MoreHorizontal className="size-4" />
              </Button>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="end">
              {actions.map((action) => (
                <DropdownMenuItem key={action.label} onSelect={action.run}>
                  {action.label}
                </DropdownMenuItem>
              ))}
            </DropdownMenuContent>
          </DropdownMenu>
        )}
      </span>
    </li>
  );
}

/** 소유자만 보이는 초대 검색. 두 글자 이상부터 찾고, 고른 사람은 대기 초대로 들어간다. */
function InviteSearch({ manager }: { manager: ParticipantManager }) {
  const inputId = useId();
  const inputRef = useRef<HTMLInputElement>(null);
  const { query, setQuery, candidates, searching, submit } = manager.invite;
  const trimmed = query.trim();
  return (
    <div className="flex flex-col gap-1.5 border-t pt-3">
      <label htmlFor={inputId} className="px-2 text-xs font-semibold">
        사람 초대
      </label>
      <div className="relative">
        <Input
          ref={inputRef}
          id={inputId}
          aria-label="사람 초대"
          placeholder="이름이나 이메일로 검색"
          value={query}
          disabled={manager.busy}
          onChange={(event) => setQuery(event.target.value)}
          className="h-8 pr-8 text-sm"
        />
        {/* 한 번에 지우고 바로 다시 쓸 수 있게 지운 뒤 입력창에 포커스를 돌려준다. */}
        {query !== '' && (
          <button
            type="button"
            aria-label="검색어 지우기"
            disabled={manager.busy}
            onClick={() => {
              setQuery('');
              inputRef.current?.focus();
            }}
            className="absolute right-1.5 top-1/2 flex size-5 -translate-y-1/2 items-center justify-center rounded-full text-muted-foreground hover:bg-muted hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
          >
            <X className="size-3.5" />
          </button>
        )}
      </div>
      {/* 두 글자 미만은 검색하지 않는다 — 안내가 없으면 고장으로 읽힌다. */}
      {trimmed.length > 0 && trimmed.length < 2 && (
        <p className="px-2 text-xs text-muted-foreground">
          두 글자 이상 입력하세요.
        </p>
      )}
      {searching && (
        <p className="px-2 text-xs text-muted-foreground">찾는 중…</p>
      )}
      {!searching && trimmed.length >= 2 && candidates.length === 0 && (
        <p className="px-2 text-xs text-muted-foreground">
          찾는 사람이 없어요. 이미 방에 있거나 초대한 사람은 결과에 나오지
          않아요.
        </p>
      )}
      {candidates.length > 0 && (
        <ul className="flex flex-col">
          {candidates.map((candidate) => (
            <li
              key={candidate.subject}
              className="flex items-center justify-between gap-2 px-2 py-1 text-sm"
            >
              <span className="min-w-0 truncate">{candidate.displayName}</span>
              <Button
                type="button"
                size="sm"
                className="h-6 px-2 text-xs"
                disabled={manager.busy}
                onClick={() => void submit(candidate)}
              >
                초대
              </Button>
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}

interface SpeakerListProps {
  roster: ThreadParticipant[];
  rosterStatus: RosterStatus;
  /** 명단을 못 읽은 까닭(사용자에게 보일 문구). */
  rosterError?: string | null;
  onReloadRoster: () => void;
  presence: PresenceParticipant[];
  manager: ParticipantManager;
  /** 에이전트를 눌렀을 때. 멘션 표기를 넘긴다. */
  onCall: (mention: string) => void;
  /** 에이전트를 부를 수 있는지. 연결이 끊긴 동안은 입력창의 에이전트 버튼처럼 끈다. */
  canCall?: boolean;
}

/** 열과 서랍이 함께 쓰는 본문. */
export function SpeakerList({
  roster,
  rosterStatus,
  rosterError,
  onReloadRoster,
  presence,
  manager,
  onCall,
  canCall = true,
}: SpeakerListProps) {
  const agents = useCallableAgents();
  const people = mergeSpeakers(roster, presence);
  const onlineCount = people.filter((entry) => entry.online).length;
  return (
    <div className="flex flex-col gap-4">
      <section aria-label="에이전트">
        <h3 className="px-2 pb-1 text-xs font-semibold text-muted-foreground">
          에이전트
        </h3>
        <ul className="flex flex-col">
          {agents.map((agent) => (
            <AgentRow
              key={agent.key}
              agent={agent}
              onCall={onCall}
              disabled={!canCall}
            />
          ))}
        </ul>
      </section>
      {/* 확인 대화상자를 닫은 뒤 포커스를 받는 자리(PEOPLE_FOCUS_ATTR). 메뉴 버튼이 사라지거나 꺼져 있을 때 쓴다. */}
      <section
        aria-label="참여자"
        tabIndex={-1}
        {...{ [PEOPLE_FOCUS_ATTR]: '' }}
        className="flex flex-col gap-1 focus-visible:outline-none"
      >
        <h3 className="px-2 pb-1 text-xs font-semibold text-muted-foreground">
          참여자 {people.length}명 · 접속 {onlineCount}
        </h3>
        {rosterStatus === 'loading' && roster.length === 0 && (
          <p className="px-2 text-xs text-muted-foreground">
            명단을 불러오는 중…
          </p>
        )}
        {rosterStatus === 'error' && (
          <div className="flex flex-col items-start gap-1 px-2 text-xs">
            <p className="text-muted-foreground">
              명단을 불러오지 못했어요.{rosterError ? ` ${rosterError}` : ''}
            </p>
            <Button
              type="button"
              variant="outline"
              className="h-6 px-2 text-xs"
              onClick={onReloadRoster}
            >
              다시 시도
            </Button>
          </div>
        )}
        <ul className="flex flex-col">
          {people.map((entry) => (
            <PersonRow key={entry.subject} entry={entry} manager={manager} />
          ))}
        </ul>
        {manager.callerRole === 'OWNER' && <InviteSearch manager={manager} />}
      </section>
    </div>
  );
}

/** 참여자 목록 구역의 표식. 확인 대화상자가 닫힌 뒤 포커스를 둘 자리를 찾는다(participant-action-dialog). */
export const PEOPLE_FOCUS_ATTR = 'data-speaker-people';

/** 고정 열이 보이는 너비. SpeakerColumn의 min-[1440px] 와 같은 값이다. */
const WIDE_QUERY = '(min-width: 1440px)';

/** 넓은 화면의 고정 열. 대화 왼쪽에 놓는다. */
export function SpeakerColumn(props: SpeakerListProps) {
  return (
    <aside
      aria-label="대화 상대 목록"
      className="hidden w-56 shrink-0 overflow-y-auto border-r p-3 min-[1440px]:block"
    >
      <SpeakerList {...props} />
    </aside>
  );
}

/**
 * 좁은 화면의 서랍. 바깥을 누르면 닫히고, 열림 상태를 기억하지 않는다.
 * 에이전트를 고르면 닫고 입력창으로 포커스를 돌려준다 — Sheet가 닫히며 트리거로 포커스를 되돌리면 입력창이
 * 포커스를 잃으므로 그 복귀는 막는다. 창이 넓어져 고정 열이 나타나도 닫는다(트리거가 숨으므로 이때도 입력창으로).
 * 제거·위임·나가기의 확인 대화상자는 서랍을 연 채 위에 띄운다 — 서랍을 먼저 닫으면 대화상자를 닫을 때
 * 돌아갈 자리(서랍 안의 메뉴 버튼)가 사라져 포커스를 잃는다.
 */
export function SpeakerDrawer({
  roster,
  rosterStatus,
  rosterError,
  onReloadRoster,
  presence,
  manager,
  onCall,
  canCall,
  onAfterClose,
}: SpeakerListProps & {
  /** 서랍이 닫힌 직후(에이전트를 골라 닫았거나 창이 넓어져 닫은 경우만). 입력창에 포커스를 돌려줄 때 쓴다. */
  onAfterClose?: () => void;
}) {
  const [open, setOpen] = useState(false);
  const [focusInput, setFocusInput] = useState(false);
  // 창이 넓어져 고정 열이 나타나면 서랍은 필요 없다. 열어 둔 채면 같은 목록이 두 번 보이고 뒤가 막힌다.
  useEffect(() => {
    if (!open || typeof window.matchMedia !== 'function') return;
    const wide = window.matchMedia(WIDE_QUERY);
    const closeIfWide = () => {
      if (!wide.matches) return;
      setFocusInput(true);
      setOpen(false);
    };
    closeIfWide();
    wide.addEventListener('change', closeIfWide);
    return () => wide.removeEventListener('change', closeIfWide);
  }, [open]);
  return (
    <Sheet
      open={open}
      onOpenChange={(next) => {
        setOpen(next);
        if (next) setFocusInput(false);
      }}
    >
      <SheetTrigger asChild>
        <Button
          type="button"
          variant="ghost"
          className="h-7 gap-1 px-2 text-xs min-[1440px]:hidden"
          aria-label="대화 상대 열기"
        >
          <Users className="size-4" />
          <span className="hidden sm:inline">대화 상대</span>
        </Button>
      </SheetTrigger>
      <SheetContent
        side="left"
        className="flex w-72 flex-col gap-4"
        onCloseAutoFocus={(event) => {
          if (focusInput) {
            event.preventDefault();
            onAfterClose?.();
          }
        }}
      >
        <SheetHeader className="text-left">
          <SheetTitle>대화 상대</SheetTitle>
          <SheetDescription>
            부를 수 있는 에이전트와 참여자입니다.
          </SheetDescription>
        </SheetHeader>
        <div className="min-h-0 flex-1 overflow-y-auto">
          <SpeakerList
            roster={roster}
            rosterStatus={rosterStatus}
            rosterError={rosterError}
            onReloadRoster={onReloadRoster}
            presence={presence}
            manager={manager}
            canCall={canCall}
            onCall={(mention) => {
              setFocusInput(true);
              onCall(mention);
              setOpen(false);
            }}
          />
        </div>
      </SheetContent>
    </Sheet>
  );
}
