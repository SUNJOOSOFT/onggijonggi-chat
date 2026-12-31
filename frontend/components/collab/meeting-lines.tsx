'use client';

/********************************************************
 파일명 : meeting-lines.tsx (components/collab)
 설 명 : 회의 기록(이슈 #620)의 줄을 보이고 고치는 부품. 읽는 모습은 창과 목록이 함께 쓴다.
 *********************************************************/

import { type ReactNode, useId } from 'react';

import { Count } from '@/components/permissions/agent-instructions-admin';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import type {
  Meeting,
  MeetingLine,
  MeetingLineKind,
  MeetingLineRef,
  MeetingLineText,
} from '@/lib/api/meetings';
import { formatClockTime, formatDayLabel } from '@/lib/chat/message-time';
import { withoutDisguising } from '@/lib/chat/visible-text';
import { agentInfo } from '@/lib/collab/agents';
import { cn } from '@/lib/utils';
import {
  EXPERTS,
  type Experts,
  type FormLine,
  NAME_LIMIT,
} from './meeting-form';
import { inUse, isPastAsked, memoryLabel, pastOf } from './meeting-tasks';
import { TextField, oneLine } from './room-memories';

const KINDS: Record<MeetingLineKind, string> = {
  DECIDED: '정한 것',
  OPEN: '아직 안 정함',
  TODO: '할 일',
};
const NOBODY = '맡을 전문가 없음';

/** 12-22. */
export const shortDay = (date: string) => date.slice(5, 10);

function expertsLabel(agents: Experts): string {
  if (agents === null) return '아직 고르지 않음';
  return EXPERTS.filter((key) => agents.includes(key))
    .map((key) => agentInfo(key).label)
    .join(' · ');
}

/** 맡은 전문가: FIN · LAW. 맡을 사람이 없으면 그 말만 둔다. */
export const expertsText = (agents: Experts, name = '맡은 전문가') =>
  agents?.length === 0 ? NOBODY : `${name}: ${expertsLabel(agents)}`;

/** 날이 바뀌지 않았으면 뒤의 날짜는 뺀다. */
export function rangeLabel({ range }: Pick<Meeting, 'range'>): string {
  const [from, to] = [range.firstAt, range.lastAt].map((at) => ({
    day: formatDayLabel(at),
    time: formatClockTime(at),
  }));
  return `${from.day} ${from.time} ~ ${to.day === from.day ? '' : `${to.day} `}${to.time}`;
}

/** 종류는 사람이 바꿀 수 있어, 서버가 준 관계 대신 지금 종류로 정한다. 할 일은 이어지지 않는다. */
export function previousText(
  previous: { date: string; kind: MeetingLineKind; overlap: boolean } | null,
  kind: MeetingLineKind,
): string | null {
  if (!previous || previous.kind === 'TODO' || kind === 'TODO') return null;
  const day = shortDay(previous.date);
  if (previous.kind === 'OPEN')
    return `${day} 회의에서 이어짐${kind === 'DECIDED' ? ' · 이번에 정해짐' : ''}`;
  if (kind === 'OPEN')
    return `${day}에 정한 것을 다시 이야기함. 정한 것은 그대로`;
  return previous.overlap ? '앞서 남긴 것에 이어짐' : `${day}에 정한 것이 바뀜`;
}

export function laterText(later: MeetingLine['later']): string | null {
  if (!later) return null;
  const day = shortDay(later.date);
  switch (later.relation) {
    case 'SETTLED':
      return `${day}에 정함`;
    case 'CHANGED':
      return later.overlap ? `${day}에 다시 남김` : `${day}에 바뀜`;
    case 'CONTINUED':
      return `${day}에 이어서 이야기함`;
    default:
      return `${day}에 다시 이야기함`;
  }
}

export function LineText({
  line,
}: {
  line: Pick<
    MeetingLineText,
    'kind' | 'text' | 'reason' | 'rejected' | 'since' | 'owner' | 'due'
  >;
}) {
  const { kind, reason, rejected } = line;
  const text =
    kind === 'TODO'
      ? [line.owner, line.text, line.due && `${line.due}까지`]
          .filter(Boolean)
          .join(' · ')
      : line.text;
  return (
    <div className="min-w-0 text-sm [overflow-wrap:anywhere]">
      <p>
        <span className="mr-2 text-xs font-medium text-muted-foreground">
          {KINDS[kind]}
        </span>
        {withoutDisguising(text)}
      </p>
      <div className="flex flex-col text-xs text-muted-foreground">
        {kind === 'DECIDED' && line.since && <p>언제부터: {line.since}</p>}
        {reason && <p>이유: {withoutDisguising(reason)}</p>}
        {rejected
          .filter((each) => each.text)
          .map((each, index) => (
            // biome-ignore lint/suspicious/noArrayIndexKey: 안에는 id가 없고 같은 글이 있을 수 있다
            <p key={index}>
              고르지 않은 안: {withoutDisguising(each.text)}
              {each.reason && ` (${withoutDisguising(each.reason)})`}
            </p>
          ))}
      </div>
    </div>
  );
}

/** 아직 고르지 않았으면 색과 글로 알린다. */
export function ExpertsField({
  id,
  legend,
  value,
  onChange,
}: {
  id: string;
  legend: string;
  value: Experts;
  onChange: (value: Experts) => void;
}) {
  const hint = useId();
  const box = (
    label: string,
    checked: boolean,
    next: (on: boolean) => Experts,
  ) => (
    <label key={label} className="flex items-center gap-1.5 py-1">
      <input
        type="checkbox"
        checked={checked}
        onChange={(event) => onChange(next(event.target.checked))}
      />
      {label}
    </label>
  );
  return (
    <fieldset
      id={id}
      aria-describedby={value === null ? hint : undefined}
      className={cn(
        'min-w-0 rounded-md text-sm',
        value === null &&
          'bg-amber-100 p-2 text-amber-900 dark:bg-amber-500/20 dark:text-amber-200',
      )}
    >
      <legend className="sr-only">{legend}</legend>
      <div className="flex flex-wrap items-center gap-x-4">
        <span aria-hidden="true" className="text-xs">
          {legend}
        </span>
        {EXPERTS.map((key) =>
          box(agentInfo(key).label, value?.includes(key) ?? false, (on) => {
            const chosen = EXPERTS.filter((each) =>
              each === key ? on : value?.includes(each),
            );
            return chosen.length > 0 ? chosen : null;
          }),
        )}
        {box(NOBODY, value?.length === 0, (on) => (on ? [] : null))}
      </div>
      {value === null && (
        <p id={hint} className="text-xs font-medium">
          맡을 전문가를 골라 주세요.
        </p>
      )}
    </fieldset>
  );
}

/** 안건 이름이나 담당을 적는 짧은 칸. */
export function ShortField({
  id,
  label,
  value,
  onChange,
}: {
  /** 칸을 감싼 자리의 id. */
  id: string;
  label: string;
  value: string;
  onChange: (value: string) => void;
}) {
  const input = useId();
  return (
    <div id={id} className="flex min-w-0 flex-col gap-1 text-sm">
      <div className="flex justify-between gap-2">
        <label htmlFor={input}>{label}</label>
        <span className="text-xs">
          <Count
            length={Array.from(oneLine(value)).length}
            limit={NAME_LIMIT}
          />
        </span>
      </div>
      <Input
        id={input}
        value={value}
        onChange={(event) => onChange(event.target.value)}
      />
    </div>
  );
}

function DateField({
  label,
  value,
  onChange,
}: {
  label: string;
  value: string;
  onChange: (value: string) => void;
}) {
  const id = useId();
  return (
    <div className="flex min-w-0 flex-col gap-1 text-sm">
      <label htmlFor={id}>{label}</label>
      <Input
        id={id}
        type="date"
        // 연도를 두 자리만 적은 날짜도 잘못된 칸이 된다. 창이 남기기 전에 본다.
        min="2000-01-01"
        max="9999-12-31"
        value={value}
        onChange={(event) => onChange(event.target.value)}
      />
    </div>
  );
}

export function SmallButton({
  className,
  ...props
}: React.ComponentProps<typeof Button>) {
  return (
    <Button
      type="button"
      size="sm"
      variant="outline"
      className={cn('h-7 px-2 text-xs aria-disabled:opacity-50', className)}
      {...props}
    />
  );
}

export const Note = ({ children }: { children: ReactNode }) => (
  <p className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
    {children}
  </p>
);

/** 폼의 줄 하나. 접으면 읽는 모습, 펴면 고치는 칸이다. */
export function LineEditor({
  line,
  topicAgents,
  savable,
  onChange,
  onOpen,
}: {
  line: FormLine;
  topicAgents: Experts;
  /** 이 방에서 기억을 남길 수 있는가. */
  savable: boolean;
  onChange: (line: FormLine) => void;
  /** 펴고 접는 것은 고친 것이 아니다. */
  onOpen: (open: boolean) => void;
}) {
  const kindName = useId();
  const set = (change: Partial<FormLine>) => onChange({ ...line, ...change });
  const name = withoutDisguising(oneLine(line.text)) || '새 줄';
  const base = line.base;
  const previous = previousText(base?.previous ?? null, line.kind);
  const past =
    base?.previous && 'text' in base.previous
      ? (base.previous as MeetingLineRef).text
      : null;
  const near = base && 'near' in base ? base.near : null;
  const later = laterText(base && 'later' in base ? base.later : null);
  const closed = base && 'closed' in base && base.closed !== null;
  const memory = base && 'memory' in base ? base.memory : null;
  const current = !(base && 'current' in base) || base.current;

  return (
    <li className="flex min-w-0 flex-col gap-2">
      {line.removed ? (
        <p className="text-sm text-muted-foreground [overflow-wrap:anywhere]">
          뺐어요: {name}
        </p>
      ) : (
        <>
          {!line.open && <LineText line={line} />}
          {closed && (
            <Note>
              닫은 안건이에요. 답변에 쓰려면 [회의 기록]에서 다시 열어 주세요.
            </Note>
          )}
          {later && <Note>{later}</Note>}
          {previous && (
            <div className="flex flex-wrap items-center gap-2">
              <div className="min-w-0 flex-1">
                <Note>
                  {line.linked ? previous : '이어지지 않는 새 이야기로 남겨요.'}
                </Note>
                {line.linked && past && (
                  <Note>지난 글: {withoutDisguising(past)}</Note>
                )}
              </div>
              <SmallButton
                aria-label={`${line.linked ? '잇지 않기' : '다시 잇기'}: ${name}`}
                onClick={() => set({ linked: !line.linked })}
              >
                {line.linked ? '잇지 않기' : '다시 잇기'}
              </SmallButton>
            </div>
          )}
          {near && (
            <Note>
              {shortDay(near.date)}에 남긴 것과 같은 대화에서 나왔어요.
            </Note>
          )}
          {memory && <Note>{memoryLabel(memory)}</Note>}
          {savable &&
            line.kind === 'DECIDED' &&
            current &&
            !inUse(memory) &&
            (isPastAsked(pastOf(line)?.memory ?? null) ? (
              <Note>
                지난 결정에서 보낸 기억이 있어요. 남긴 뒤에 그 기억도 바꿀지
                물어봐요.
              </Note>
            ) : (
              <label className="flex items-center gap-1.5 text-sm">
                <input
                  type="checkbox"
                  aria-label={`다른 방에서도 쓰는 기억으로 남기기: ${name}`}
                  checked={line.remember}
                  onChange={(event) => set({ remember: event.target.checked })}
                />
                다른 방에서도 쓰는 기억으로 남기기
              </label>
            ))}
          {!line.open && line.own !== undefined && (
            <Note>{expertsText(line.own, '이 줄을 맡은 전문가')}</Note>
          )}
          {line.open && (
            <LineFields
              line={line}
              kindName={kindName}
              topicAgents={topicAgents}
              set={set}
            />
          )}
        </>
      )}
      {/* 빼도 같은 단추가 남아 초점을 잃지 않는다. */}
      <div className="flex flex-wrap gap-2">
        {!line.removed && (
          <SmallButton
            aria-expanded={line.open}
            aria-label={`${line.open ? '접기' : '고치기'}: ${name}`}
            onClick={() => onOpen(!line.open)}
          >
            {line.open ? '접기' : '고치기'}
          </SmallButton>
        )}
        <SmallButton
          aria-label={`${line.removed ? '되돌리기' : '빼기'}: ${name}`}
          onClick={() => set({ removed: !line.removed })}
        >
          {line.removed ? '되돌리기' : '빼기'}
        </SmallButton>
      </div>
    </li>
  );
}

function LineFields({
  line,
  kindName,
  topicAgents,
  set,
}: {
  line: FormLine;
  kindName: string;
  topicAgents: Experts;
  set: (change: Partial<FormLine>) => void;
}) {
  const setRejected = (
    at: number,
    change: Partial<FormLine['rejected'][number]>,
  ) =>
    set({
      rejected: line.rejected.map((each, index) =>
        index === at ? { ...each, ...change } : each,
      ),
    });
  return (
    <div className="flex min-w-0 flex-col gap-3 rounded-md border p-3">
      <fieldset className="flex min-w-0 flex-wrap gap-x-4 text-sm">
        <legend className="mb-1">종류</legend>
        {(Object.keys(KINDS) as MeetingLineKind[]).map((kind) => (
          <label key={kind} className="flex items-center gap-1.5">
            <input
              type="radio"
              name={kindName}
              checked={line.kind === kind}
              onChange={() => set({ kind })}
            />
            {KINDS[kind]}
          </label>
        ))}
      </fieldset>
      <div id={`${line.id}:text`}>
        <TextField
          label="내용"
          value={line.text}
          busy={false}
          onChange={(text) => set({ text })}
        />
      </div>
      {line.kind === 'DECIDED' && (
        <DateField
          label="언제부터"
          value={line.since}
          onChange={(since) => set({ since })}
        />
      )}
      {line.kind === 'TODO' && (
        <>
          <ShortField
            id={`${line.id}:owner`}
            label="담당"
            value={line.owner}
            onChange={(owner) => set({ owner })}
          />
          <DateField
            label="기한"
            value={line.due}
            onChange={(due) => set({ due })}
          />
        </>
      )}
      <div id={`${line.id}:reason`}>
        <TextField
          label="이유"
          value={line.reason}
          busy={false}
          onChange={(reason) => set({ reason })}
        />
      </div>
      {line.rejected.length > 0 && (
        <fieldset
          id={`${line.id}:rejected`}
          className="flex min-w-0 flex-col gap-3"
        >
          <legend className="mb-1 text-sm">고르지 않은 안</legend>
          {line.rejected.map((each, index) => (
            // biome-ignore lint/suspicious/noArrayIndexKey: 안에는 id가 없고 칸의 값은 모두 폼에 있다
            <div key={index} className="flex flex-col gap-2 border-l-2 pl-3">
              <TextField
                label="안"
                value={each.text}
                busy={false}
                onChange={(text) => setRejected(index, { text })}
              />
              <TextField
                label="고르지 않은 이유"
                value={each.reason}
                busy={false}
                onChange={(reason) => setRejected(index, { reason })}
              />
              <SmallButton
                className="self-start"
                aria-label={`안 빼기: ${withoutDisguising(oneLine(each.text)) || '빈 안'}`}
                onClick={() =>
                  set({
                    rejected: line.rejected.filter((_, at) => at !== index),
                  })
                }
              >
                안 빼기
              </SmallButton>
            </div>
          ))}
        </fieldset>
      )}
      {line.own !== undefined && (
        <ExpertsField
          id={`${line.id}:experts`}
          legend="이 줄을 맡은 전문가"
          value={line.own}
          onChange={(own) => set({ own })}
        />
      )}
      {/* 눌러도 같은 단추가 남아 초점을 잃지 않는다. */}
      <SmallButton
        className="self-start"
        onClick={() =>
          set({ own: line.own === undefined ? topicAgents : undefined })
        }
      >
        {line.own === undefined
          ? '이 줄만 따로 고르기'
          : '안건의 전문가 따르기'}
      </SmallButton>
    </div>
  );
}
