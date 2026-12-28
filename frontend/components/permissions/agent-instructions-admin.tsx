'use client';

/********************************************************
 파일명 : agent-instructions-admin.tsx (components/permissions)
 설 명 : 전문가 지식 관리 화면의 [지침] 탭(이슈 #535). 고른 회사의 칸 넷(공통·SOL·FIN·LAW)의 지침을 고치고, 이력을 보고,
 이전 버전으로 되돌린다. 전문가 칸은 화면에 보이는 역할 설명도 바꾼다.

 저장은 "보고 고친 버전"을 함께 보내, 그사이 다른 관리자가 저장했으면 서버가 거절한다(409). 칸마다 그 버전을 따로 들고 있어서,
 다른 칸을 저장하며 목록을 다시 읽어도 쓰던 글이 남의 저장을 모르고 덮지 않는다. 응답을 못 받은 저장은 같은 requestId로 다시
 보낸다.
 *********************************************************/

import { useCallback, useEffect, useRef, useState } from 'react';

import {
  AlertDialog,
  AlertDialogAction,
  AlertDialogCancel,
  AlertDialogContent,
  AlertDialogDescription,
  AlertDialogFooter,
  AlertDialogHeader,
  AlertDialogTitle,
} from '@/components/ui/alert-dialog';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Textarea } from '@/components/ui/textarea';
import {
  type AgentInstructionsOverview,
  type InstructionRequest,
  type InstructionSlot,
  type InstructionVersion,
  fetchAgentInstructions,
  fetchInstructionVersions,
  restoreInstruction,
  saveAgentRole,
  saveInstruction,
} from '@/lib/api/agents';
import { RbacApiError } from '@/lib/api/rbac-management';
import { agentInfo } from '@/lib/collab/agents';
import { cn } from '@/lib/utils';
import { Section, messageOf } from './management-controls';
import { useResend } from './use-resend';

const RELOAD_FAILED =
  '저장했어요. 다만 최신 정보를 불러오지 못했어요. 새로고침해 주세요.';

export function AgentInstructions({
  tenantKey,
  onDirty,
}: { tenantKey: string; onDirty: MarkDirty }) {
  const [overview, setOverview] = useState<AgentInstructionsOverview | null>(
    null,
  );
  const [error, setError] = useState('');
  const sequence = useRef(0);
  const reload = useCallback(async () => {
    const request = ++sequence.current;
    const result = await fetchAgentInstructions(tenantKey);
    if (request === sequence.current) setOverview(result);
  }, [tenantKey]);
  const load = useCallback(() => {
    setError('');
    reload().catch((reason) =>
      setError(messageOf(reason, '지침을 불러오지 못했어요.')),
    );
  }, [reload]);
  useEffect(() => {
    load();
    return () => {
      ++sequence.current;
    };
  }, [load]);

  if (overview === null)
    return error ? (
      <div role="alert">
        {error} <Button onClick={load}>다시 조회</Button>
      </div>
    ) : (
      <p>지침을 불러오는 중…</p>
    );
  return (
    <>
      <div className="flex flex-col gap-1 rounded-lg bg-muted px-4 py-3 text-sm">
        <p>
          회사 정보, 사내 용어, 보고 형식을 AI에 알려 주는 글입니다. 저장하면
          다음 답변부터 쓰입니다.
        </p>
        <p>근거 · 출처 · 웹 · 보안 규칙은 바꿀 수 없습니다.</p>
      </div>
      {overview.slots.map((slot) => {
        const expert = slot.key === 'common' ? null : agentInfo(slot.key);
        return (
          <Section
            key={slot.key}
            title={
              expert
                ? `${expert.label} — 협업방에서 ${expert.mention} 전문가를 부를 때만`
                : '공통 — 1:1을 포함한 모든 채팅 답변'
            }
          >
            {expert && (
              <RoleEditor
                tenantKey={tenantKey}
                slot={slot}
                label={expert.label}
                limit={overview.roleMaxLength}
                onDirty={onDirty}
                reload={reload}
              />
            )}
            <InstructionEditor
              tenantKey={tenantKey}
              slot={slot}
              label={expert?.label ?? '공통'}
              limit={overview.maxLength}
              onDirty={onDirty}
              reload={reload}
            />
          </Section>
        );
      })}
    </>
  );
}

interface EditorProps {
  tenantKey: string;
  slot: InstructionSlot;
  label: string;
  limit: number;
  onDirty: MarkDirty;
  /** 네 칸을 다시 읽는다. 실패하면 던지고, 보이던 값은 그대로다. */
  reload: () => Promise<void>;
}

function InstructionEditor({
  tenantKey,
  slot,
  label,
  limit,
  onDirty,
  reload,
}: EditorProps) {
  // 지금 쓰는 글이 어느 버전을 고친 것인지. 쓰던 글이 있으면 서버의 버전이 올라가도 그대로 둔다.
  const [base, setBase] = useState({
    version: slot.version,
    content: slot.content,
  });
  const [draft, setDraft] = useState(slot.content);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('');
  /** message가 다른 관리자의 저장 때문에 거절된 말인지. */
  const [refused, setRefused] = useState(false);
  const [historyOpen, setHistoryOpen] = useState(false);
  const send = useResend();
  const dirty = draft !== base.content;
  const behind = slot.version > base.version;
  const length = countOf(draft);
  // 저장한 뒤 다시 읽기에 실패하면 slot이 더 낡았다.
  const latest = behind ? slot : base;

  // 새 버전은 잃을 글이 없을 때만 받는다. 쓰던 글을 손으로 지워 되돌렸거나, 응답을 잃은 내 저장이 이미 들어가 있는 때도 여기다.
  // effect로 미루면 그 직전에 친 글을 덮을 수 있어 렌더 중에 비교한다.
  if (behind && (!dirty || tidy(draft) === slot.content)) {
    setBase({ version: slot.version, content: slot.content });
    setDraft(slot.content);
    if (dirty) setMessage(`지금 저장된 글과 같아요(버전 ${slot.version}).`);
  }
  useReportDirty(onDirty, `${slot.key}/instruction`, dirty);

  async function change(
    what: string,
    content: string,
    expectedVersion: number,
    request: (values: InstructionRequest) => Promise<{ version: number }>,
    unanswered: string,
  ) {
    setBusy(true);
    setMessage('');
    setRefused(false);
    try {
      const { version } = await send(
        `${expectedVersion}:${what}`,
        (requestId) => request({ requestId, expectedVersion }),
      );
      setBase({ version, content });
      setDraft(content);
      setMessage(`저장했어요(버전 ${version}).`);
      await reload().catch(() => setMessage(RELOAD_FAILED));
    } catch (reason) {
      setMessage(messageOf(reason, unanswered));
      // 다른 관리자의 저장을 읽어 온다. 쓰던 글이 있으면 아래 안내(behind)가 나온다.
      if (reason instanceof RbacApiError && reason.status === 409) {
        setRefused(true);
        await reload().catch(() => undefined);
      }
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="flex flex-col gap-2">
      {slot.baseChanged && (
        <p role="status" className="rounded-lg border px-3 py-2 text-sm">
          기본판이 바뀌었어요, 추가 지침을 확인해 주세요. 그대로 두려면 같은
          글로 다시 저장하면 됩니다.
        </p>
      )}
      <Textarea
        aria-label={`${label} 지침`}
        className="min-h-40"
        value={draft}
        readOnly={busy}
        onChange={(event) => {
          setDraft(event.target.value);
          // 아래 안내가 가리고 있던 거절의 말이, 글을 되돌려 안내가 사라질 때 다시 나오지 않게 한다.
          if (behind) setMessage('');
        }}
      />
      <div className="flex flex-wrap items-center gap-2 text-sm">
        <Count length={length} limit={limit} />
        <span className="text-muted-foreground">
          {latest.version === 0
            ? '저장한 적이 없습니다.'
            : `버전 ${latest.version}${slot.version === latest.version ? ` · ${savedLine(slot)}` : ''}`}
        </span>
        <span className="flex-1" />
        {dirty && (
          <Button
            size="sm"
            variant="ghost"
            disabled={busy}
            onClick={() => {
              setBase({ version: latest.version, content: latest.content });
              setDraft(latest.content);
              setMessage('');
            }}
          >
            쓰던 글 버리기
          </Button>
        )}
        <Button
          size="sm"
          variant="outline"
          aria-expanded={historyOpen}
          onClick={() => setHistoryOpen((open) => !open)}
        >
          {historyOpen ? '이력 닫기' : '이력 보기'}
        </Button>
        <Button
          size="sm"
          // 기본판이 바뀐 칸은 같은 글로 다시 저장해 확인했다고 남긴다.
          disabled={
            busy || behind || length > limit || !(dirty || slot.baseChanged)
          }
          onClick={() =>
            void change(
              `save:${draft}`,
              tidy(draft),
              base.version,
              (values) => saveInstruction(tenantKey, slot.key, values, draft),
              '저장됐는지 확인하지 못했어요. 쓰던 글은 그대로 두었으니 다시 저장해 주세요.',
            )
          }
        >
          {busy ? '저장 중…' : '지침 저장'}
        </Button>
      </div>
      {length > limit && (
        <p role="alert" className="text-sm text-destructive">
          {limit.toLocaleString()}자를 넘어 저장할 수 없습니다. 글을 줄여
          주세요.
        </p>
      )}
      {/* 거절의 말은 새로고침하라고 하고 아래 안내는 이어서 쓰라고 한다. 안내가 나오면 안내만 보인다. 되돌리기의 실패는 그대로 보인다. */}
      {message && !(refused && dirty && behind) && (
        <p role="status" className="text-sm">
          {message}
        </p>
      )}
      {dirty && behind && (
        <div role="alert" className="flex flex-col gap-2 text-sm">
          <p>
            다른 관리자가 먼저 저장했어요(버전 {slot.version}). 쓰던 글은 그대로
            두었습니다. 이력에서 바뀐 글을 확인한 뒤 이어서 쓰면, 그 위에 새
            버전으로 저장됩니다.
          </p>
          <Button
            size="sm"
            variant="outline"
            className="w-fit"
            onClick={() => {
              setBase({ version: slot.version, content: slot.content });
              setMessage('');
              setHistoryOpen(true);
            }}
          >
            버전 {slot.version} 위에 이어서 쓰기
          </Button>
        </div>
      )}
      {historyOpen && (
        <History
          tenantKey={tenantKey}
          slotKey={slot.key}
          version={latest.version}
          busy={busy}
          losesDraft={dirty}
          onNewer={reload}
          onRestore={(target, current) =>
            void change(
              `restore:${target.version}`,
              target.content,
              current,
              (values) =>
                restoreInstruction(tenantKey, slot.key, values, target.version),
              '되돌렸는지 확인하지 못했어요. 이력에서 같은 버전을 다시 되돌려 주세요.',
            )
          }
        />
      )}
    </div>
  );
}

function History({
  tenantKey,
  slotKey,
  version: known,
  busy,
  losesDraft,
  onNewer,
  onRestore,
}: {
  tenantKey: string;
  slotKey: InstructionSlot['key'];
  /** 화면이 아는 지금 버전. 이보다 새 버전이 이력에 있으면 onNewer로 칸을 다시 읽는다. */
  version: number;
  busy: boolean;
  losesDraft: boolean;
  onNewer: () => Promise<void>;
  /** current는 이 이력에서 본 지금 버전이다. */
  onRestore: (target: InstructionVersion, current: number) => void;
}) {
  const [versions, setVersions] = useState<InstructionVersion[] | null>(null);
  const [error, setError] = useState('');
  const [target, setTarget] = useState<InstructionVersion | null>(null);
  useEffect(() => {
    let alive = true;
    setError('');
    fetchInstructionVersions(tenantKey, slotKey)
      .then((values) => {
        if (!alive) return;
        setVersions(values);
        if (values.length > 0 && values[0].version > known)
          onNewer().catch(() => undefined);
      })
      .catch((reason) => {
        if (alive) setError(messageOf(reason, '이력을 불러오지 못했어요.'));
      });
    return () => {
      alive = false;
    };
  }, [tenantKey, slotKey, known, onNewer]);

  if (error) return <p role="alert">{error}</p>;
  if (versions === null) return <p className="text-sm">이력을 불러오는 중…</p>;
  if (versions.length === 0)
    return <p className="text-sm">저장한 이력이 없습니다.</p>;
  // 서버는 새 버전부터 준다.
  const current = versions[0].version;
  return (
    <>
      <ol className="flex flex-col gap-3 rounded-lg border p-3 text-sm">
        {versions.map((version) => (
          <li key={version.version} className="flex flex-col gap-1">
            <div className="flex flex-wrap items-center gap-2">
              <span className="font-medium">버전 {version.version}</span>
              <span className="text-muted-foreground">
                {savedLine(version)}
                {version.restoredFrom !== null &&
                  ` · 버전 ${version.restoredFrom}에서 되돌림`}
              </span>
              {version.version === current ? (
                <span className="text-muted-foreground">지금 쓰는 글</span>
              ) : (
                <Button
                  size="sm"
                  variant="outline"
                  disabled={busy}
                  aria-label={`버전 ${version.version}의 글로 되돌리기`}
                  onClick={() => setTarget(version)}
                >
                  되돌리기
                </Button>
              )}
            </div>
            <p className="max-h-48 overflow-y-auto whitespace-pre-wrap break-words rounded bg-muted px-3 py-2">
              {version.content || '(비움)'}
            </p>
          </li>
        ))}
      </ol>
      <AlertDialog
        open={target !== null}
        onOpenChange={(open) => {
          if (!open) setTarget(null);
        }}
      >
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>
              버전 {target?.version}의 글로 되돌릴까요?
            </AlertDialogTitle>
            <AlertDialogDescription>
              그 글로 새 버전을 만듭니다. 지금까지의 이력은 그대로 남습니다.
              {losesDraft && ' 저장하지 않은 글은 사라집니다.'}
            </AlertDialogDescription>
          </AlertDialogHeader>
          <AlertDialogFooter>
            <AlertDialogCancel>취소</AlertDialogCancel>
            <AlertDialogAction
              onClick={() => {
                if (target) onRestore(target, current);
              }}
            >
              되돌리기
            </AlertDialogAction>
          </AlertDialogFooter>
        </AlertDialogContent>
      </AlertDialog>
    </>
  );
}

function RoleEditor({
  tenantKey,
  slot,
  label,
  limit,
  onDirty,
  reload,
}: EditorProps) {
  const saved = slot.role ?? '';
  const [base, setBase] = useState(saved);
  const [draft, setDraft] = useState(saved);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('');
  const send = useResend();
  const dirty = draft !== base;
  const length = countOf(draft);
  // 서버의 값이 몇 번째로 바뀐 것인지. 값만 보면, 바뀌었다가 원래대로 돌아온 것을 모르고 옛 요청을 다시 쓴다.
  const [revision, setRevision] = useState(0);
  // InstructionEditor와 같은 까닭으로 렌더 중에 비교한다.
  const [seen, setSeen] = useState(slot);
  if (seen !== slot) {
    setSeen(slot);
    if (seen.role !== slot.role) setRevision(revision + 1);
    setBase(saved);
    if (!dirty) setDraft(saved);
  }
  useReportDirty(onDirty, `${slot.key}/role`, dirty);

  async function save() {
    setBusy(true);
    setMessage('');
    try {
      // 역할 설명에는 버전이 없어, 무엇을 보고 고쳤는지까지 같을 때만 재전송으로 본다.
      await send(`${revision}:${draft}`, (requestId) =>
        saveAgentRole(tenantKey, slot.key, requestId, draft),
      );
      setBase(tidy(draft));
      setDraft(tidy(draft));
      setMessage('역할 설명을 저장했어요.');
      await reload().catch(() => setMessage(RELOAD_FAILED));
    } catch (reason) {
      setMessage(
        messageOf(reason, '저장됐는지 확인하지 못했어요. 다시 저장해 주세요.'),
      );
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="flex flex-col gap-1 text-sm">
      <div className="flex flex-wrap items-center gap-2">
        <Input
          aria-label={`${label} 역할 설명`}
          className="h-9 max-w-md"
          value={draft}
          placeholder={slot.defaultRole ?? ''}
          readOnly={busy}
          onChange={(event) => setDraft(event.target.value)}
        />
        <Count length={length} limit={limit} />
        <Button
          size="sm"
          disabled={busy || !dirty || length > limit}
          onClick={() => void save()}
        >
          {busy ? '저장 중…' : '역할 설명 저장'}
        </Button>
      </div>
      <p className="text-xs text-muted-foreground">
        협업방의 모든 사람에게 보이는 한 줄입니다. AI에는 보내지 않습니다.
        비우면 기본 설명({slot.defaultRole})이 보입니다.
      </p>
      {message && <p role="status">{message}</p>}
    </div>
  );
}

export function Count({ length, limit }: { length: number; limit: number }) {
  return (
    <span
      className={cn(
        'tabular-nums',
        length > limit ? 'text-destructive' : 'text-muted-foreground',
      )}
    >
      {length.toLocaleString()} / {limit.toLocaleString()}자
    </span>
  );
}

/** 서버가 저장하기 전에 다듬는 모양(AgentInstructionStore.normalize). 떼는 공백까지 같아야 글자 수가 맞는다. */
export const tidy = (text: string) => text.replaceAll('\r\n', '\n').trim();

/** 서버와 같이 다듬은 뒤 센다. 이모지도 한 글자다(코드 포인트). */
export const countOf = (text: string) => Array.from(tidy(text)).length;

function savedLine({
  savedBy,
  imported,
  savedAt,
}: Pick<InstructionSlot, 'savedBy' | 'imported' | 'savedAt'>) {
  const who = imported ? '설치 파일' : (savedBy ?? '이름을 알 수 없는 관리자');
  return savedAt
    ? `${who} · ${new Date(savedAt).toLocaleString('ko-KR')}`
    : who;
}

/** 저장하지 않은 글이 있는 칸을 화면 틀에 알린다. */
export type MarkDirty = (key: string, dirty: boolean) => void;

export function useReportDirty(
  onDirty: MarkDirty,
  key: string,
  dirty: boolean,
) {
  useEffect(() => {
    onDirty(key, dirty);
    return () => onDirty(key, false);
  }, [onDirty, key, dirty]);
}
