'use client';

/********************************************************
 파일명 : knowledge-audit-changes.tsx (components/permissions)
 설 명 : 지식 감사 화면(이슈 #546)의 [최근 바뀐 것] 탭. 위험 신호가 있는데 아무도 확인하지 않은 변경을 "먼저 볼 것"으로 앞에 모으고,
 그 아래에 모든 변경을 새것부터 보인다. 거르기는 서버가 하고 두 목록에 함께 걸린다.
 *********************************************************/

import {
  type MutableRefObject,
  useCallback,
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
} from 'react';

import { Button } from '@/components/ui/button';
import {
  type AuditChange,
  type AuditFilter,
  fetchAuditChanges,
} from '@/lib/api/knowledge-audit';
import {
  KINDS,
  SIGNALS,
  actionLabel,
  actorLabel,
  changedFields,
  nodeLabel,
  personName,
  targetLabel,
} from '@/lib/knowledge/audit';
import {
  type AuditNotice,
  AuditRecord,
  type AuditScope,
  AuditSection,
  timeOf,
} from './knowledge-audit-record';
import { AuditRevert } from './knowledge-audit-revert';
import { Section, fieldClass, messageOf } from './management-controls';

const NO_FILTER: AuditFilter = {
  kind: '',
  nodeId: '',
  actorId: '',
  from: '',
  to: '',
  system: false,
};

/** 이 화면에서 확인한 기록들. 순번으로 찾는다. */
type Reviewed = Map<number, AuditChange>;

/**
 * 확인한 것을 목록에 맞춘다. 확인하기 전에 떠난 조회가 늦게 와도 되돌아가지 않게, 오는 목록에도 쓴다. 서버가 이미 확인했다고 준 줄은
 * 더 새것이라 그대로 둔다.
 */
function settled(items: AuditChange[], reviewed: Reviewed, attention: boolean) {
  return attention
    ? items.filter(({ seq }) => !reviewed.has(seq))
    : items.map((item) =>
        item.review === 'REVIEWED' ? item : (reviewed.get(item.seq) ?? item),
      );
}

export function AuditChanges({
  reloadOptions,
  ...scope
}: AuditScope & { reloadOptions: () => void }) {
  const { tenantKey, options } = scope;
  const [filter, setFilter] = useState(NO_FILTER);
  const done = useRef<Reviewed>(new Map());
  const attention = useChanges(tenantKey, filter, true, done);
  const recent = useChanges(tenantKey, filter, false, done);
  const set = (change: Partial<AuditFilter>) =>
    setFilter((current) => ({ ...current, ...change }));

  /** 다시 읽지 않고 그 줄만 바꾼다. 이어 읽은 자리를 잃지 않는다. */
  function reviewed(change: AuditChange) {
    done.current.set(change.seq, change);
    attention.settle();
    recent.settle();
  }

  function reload() {
    attention.reload();
    recent.reload();
  }

  return (
    <>
      <div className="flex flex-wrap items-end gap-3 text-sm">
        <Choice
          label="종류"
          value={filter.kind}
          onChange={(kind) => set({ kind })}
          choices={Object.entries(KINDS)}
        />
        <Choice
          label="조직"
          value={filter.nodeId}
          onChange={(nodeId) => set({ nodeId })}
          choices={options.nodes.map(({ id }) => [
            id,
            nodeLabel(options.nodes, id),
          ])}
        />
        <Choice
          label="사람"
          value={filter.actorId}
          onChange={(actorId) => set({ actorId })}
          choices={options.people.map(({ id, name }) => [id, personName(name)])}
        />
        {(['from', 'to'] as const).map((side) => (
          <label key={side} className="flex flex-col gap-1">
            {side === 'from' ? '시작일' : '종료일'}
            <input
              type="date"
              className={fieldClass}
              value={filter[side]}
              onChange={(event) => set({ [side]: event.target.value })}
            />
          </label>
        ))}
        <label className="flex h-9 items-center gap-2">
          <input
            type="checkbox"
            checked={!filter.system}
            onChange={(event) => set({ system: !event.target.checked })}
          />
          시스템 변경 숨기기
        </label>
        <Button
          size="sm"
          variant="outline"
          className="h-9"
          onClick={() => {
            reloadOptions();
            reload();
          }}
        >
          새로고침
        </Button>
      </div>
      <Section title="먼저 볼 것">
        <p className="text-sm text-muted-foreground">
          최근 90일의 변경 가운데 위험 신호가 있고 아무도 확인하지 않은
          것입니다.
        </p>
        <ChangeList
          label="먼저 볼 것"
          empty="먼저 볼 것이 없습니다."
          list={attention}
          scope={scope}
          onReviewed={reviewed}
          reload={reload}
        />
      </Section>
      <Section title="모든 변경">
        <ChangeList
          label="모든 변경"
          empty="조건에 맞는 변경이 없습니다."
          list={recent}
          scope={scope}
          onReviewed={reviewed}
          reload={reload}
        />
      </Section>
    </>
  );
}

function Choice({
  label,
  value,
  onChange,
  choices,
}: {
  label: string;
  value: string;
  onChange: (value: string) => void;
  choices: readonly (readonly [string, string])[];
}) {
  return (
    <label className="flex flex-col gap-1">
      {label}
      <select
        className={`${fieldClass} max-w-56`}
        value={value}
        onChange={(event) => onChange(event.target.value)}
      >
        <option value="">전체</option>
        {choices.map(([key, name]) => (
          <option key={key} value={key}>
            {name}
          </option>
        ))}
      </select>
    </label>
  );
}

interface ChangePages {
  /** 아직 읽지 못했으면 null이다. */
  items: AuditChange[] | null;
  more: boolean;
  busy: boolean;
  error: string;
  reload: () => void;
  readMore: () => void;
  /** 확인한 것을 지금 보이는 목록에 맞춘다. */
  settle: () => void;
}

/** 거르기가 바뀌면 처음부터 다시 읽고, 늦게 온 앞 거르기의 답은 버린다. */
function useChanges(
  tenantKey: string,
  filter: AuditFilter,
  attention: boolean,
  done: MutableRefObject<Reviewed>,
): ChangePages {
  const [items, setItems] = useState<AuditChange[] | null>(null);
  const [next, setNext] = useState<number | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const sequence = useRef(0);

  const read = useCallback(
    async (before?: number) => {
      const request = ++sequence.current;
      setBusy(true);
      setError('');
      if (before === undefined) {
        setItems(null);
        setNext(null);
      }
      try {
        const page = await fetchAuditChanges(
          tenantKey,
          filter,
          attention,
          before,
        );
        if (request !== sequence.current) return;
        setItems((current) => [
          ...(current ?? []),
          ...settled(page.items, done.current, attention),
        ]);
        setNext(page.next);
      } catch (reason) {
        if (request === sequence.current)
          setError(messageOf(reason, '변경을 불러오지 못했어요.'));
      } finally {
        if (request === sequence.current) setBusy(false);
      }
    },
    [tenantKey, filter, attention, done],
  );
  useEffect(() => {
    void read();
    return () => {
      ++sequence.current;
    };
  }, [read]);

  return {
    items,
    more: next !== null,
    busy,
    error,
    reload: () => void read(),
    readMore: () => void read(next ?? undefined),
    settle: () =>
      setItems(
        (current) => current && settled(current, done.current, attention),
      ),
  };
}

function ChangeList({
  label,
  empty,
  list,
  scope,
  onReviewed,
  reload,
}: {
  label: string;
  empty: string;
  list: ChangePages;
  scope: AuditScope;
  onReviewed: (change: AuditChange) => void;
  /** 두 목록을 다시 읽는다. */
  reload: () => void;
}) {
  const [notice, setNotice] = useState<AuditNotice | null>(null);
  const rows = useRef<HTMLUListElement>(null);
  /** [더 보기]를 누를 때의 마지막 순번. 읽고 있지 않으면 null이다. */
  const last = useRef<number | null>(null);
  const { items, more, busy } = list;
  // 마지막 쪽이면 누른 단추가 사라진다. 초점을 잃었으면 새로 온 첫 줄로, 새 줄이 없으면 목록으로 옮긴다.
  useLayoutEffect(() => {
    if (busy || last.current === null) return;
    const seen = last.current;
    last.current = null;
    if (more || !items || document.activeElement !== document.body) return;
    const row =
      rows.current?.children[items.findIndex(({ seq }) => seq < seen)];
    ((row as HTMLElement | undefined) ?? rows.current)?.focus();
  }, [items, more, busy]);

  function readMore() {
    if (busy) return;
    last.current = items?.at(-1)?.seq ?? Number.POSITIVE_INFINITY;
    list.readMore();
  }

  return (
    <AuditSection label={label} notice={notice}>
      {list.items?.length === 0 && !list.more && (
        <p className="text-sm">{empty}</p>
      )}
      <ul
        ref={rows}
        tabIndex={-1}
        aria-label={label}
        className="flex flex-col gap-3 focus:outline-none"
      >
        {list.items?.map((change) => (
          <ChangeItem
            key={change.seq}
            change={change}
            scope={scope}
            onReviewed={(reviewed) => {
              setNotice({
                text: `확인했다고 남겼어요: 기록 ${reviewed.seq}번`,
              });
              onReviewed(reviewed);
            }}
            onReverted={() => {
              setNotice({ text: `되돌렸어요: 기록 ${change.seq}번` });
              reload();
            }}
            onStale={() => {
              setNotice({ text: '목록을 다시 읽었어요.' });
              reload();
            }}
          />
        ))}
      </ul>
      {list.error && (
        <div role="alert" className="text-sm">
          {list.error}{' '}
          {list.items === null && (
            <Button size="sm" onClick={list.reload}>
              다시 조회
            </Button>
          )}
        </div>
      )}
      {list.busy && <p className="text-sm">불러오는 중…</p>}
      {/* 읽는 동안과 실패한 뒤에도 남긴다. 사라지면 초점이 문서 맨 앞으로 간다. */}
      {list.more && (
        <Button
          size="sm"
          variant="outline"
          className="self-start aria-disabled:opacity-50"
          aria-disabled={list.busy}
          onClick={readMore}
        >
          더 보기
        </Button>
      )}
    </AuditSection>
  );
}

function ChangeItem({
  change,
  scope,
  onReviewed,
  onReverted,
  onStale,
}: {
  change: AuditChange;
  scope: AuditScope;
  onReviewed: (change: AuditChange) => void;
  onReverted: () => void;
  onStale: () => void;
}) {
  const { options } = scope;
  const what = `${targetLabel(change)} ${actionLabel(change)}`;
  const label = `기록 ${change.seq}번 ${what}`;
  return (
    <AuditRecord
      scope={scope}
      record={change}
      label={label}
      onReviewed={onReviewed}
      actions={
        scope.manages && (
          <AuditRevert
            tenantKey={scope.tenantKey}
            change={change}
            options={options}
            label={label}
            onReverted={onReverted}
            onStale={onStale}
          />
        )
      }
    >
      <p className="break-words font-medium">{what}</p>
      <p className="text-xs text-muted-foreground">
        {change.seq}번 · {timeOf(change.createdAt)} · {actorLabel(change)}
        {change.nodeId && ` · ${nodeLabel(options.nodes, change.nodeId)}`}
      </p>
      {change.signals.length > 0 && (
        <p className="flex flex-wrap gap-2">
          {change.signals.map((signal) => (
            <span
              key={signal}
              className="rounded-full bg-amber-100 px-2 py-0.5 text-xs font-medium text-amber-800 dark:bg-amber-900/40 dark:text-amber-300"
            >
              {SIGNALS[signal] ?? signal}
            </span>
          ))}
        </p>
      )}
      <dl className="flex flex-col gap-1">
        {changedFields(change, options).map(({ field, label }) => (
          <div key={field} className="flex gap-2">
            <dt className="shrink-0 text-muted-foreground">{field}</dt>
            <dd className="min-w-0 break-words">{label}</dd>
          </div>
        ))}
        {(change.reason || change.reasonHidden) && (
          <div className="flex gap-2">
            <dt className="shrink-0 text-muted-foreground">이유</dt>
            <dd className="min-w-0 break-words">
              {change.reason ?? '방 안의 글이라 보이지 않습니다.'}
            </dd>
          </div>
        )}
      </dl>
      {change.reviews.length > 0 && (
        <p className="text-xs">
          확인한 사람:{' '}
          {change.reviews
            .map(({ name, at }) => `${personName(name)}(${timeOf(at)})`)
            .join(', ')}
        </p>
      )}
    </AuditRecord>
  );
}
