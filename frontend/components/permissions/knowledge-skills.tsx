'use client';

/********************************************************
 파일명 : knowledge-skills.tsx (components/permissions)
 설 명 : 전문가 지식 관리 화면의 [스킬] 탭(이슈 #540). 고른 조직에 붙은 스킬을 보고, 만들고, 고치고, 되돌리고, 켜고 끄고, 옮기고,
 삭제한다. 글을 쓰는 동안에는 편집 화면이 목록 자리를 대신한다. 목록이 다시 읽혀도, 스킬이 다른 조직으로 옮겨져도, 조직이
 비활성이 돼도 쓰던 글은 남는다.
 *********************************************************/

import {
  type ReactNode,
  useCallback,
  useEffect,
  useId,
  useRef,
  useState,
} from 'react';

import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Textarea } from '@/components/ui/textarea';
import type { AgentTenant } from '@/lib/api/agents';
import { friendlyMessageForCode } from '@/lib/api/errors';
import type {
  KnowledgeMark,
  KnowledgeNode,
  KnowledgeNodes,
} from '@/lib/api/knowledge';
import {
  type KnowledgeSkill,
  type SkillLimits,
  type SkillText,
  type SkillVersion,
  changeSkillAgents,
  createKnowledgeSkill,
  deleteKnowledgeSkill,
  listKnowledgeSkills,
  listSkillHistory,
  listSkillVersions,
  moveKnowledgeSkill,
  restoreKnowledgeSkill,
  saveKnowledgeSkill,
  setKnowledgeSkillEnabled,
} from '@/lib/api/knowledge-skills';
import { RbacApiError } from '@/lib/api/rbac-management';
import { markLabels } from '@/lib/knowledge/documents';
import { cn } from '@/lib/utils';
import {
  Count,
  type MarkDirty,
  countOf,
  tidy,
  useReportDirty,
} from './agent-instructions-admin';
import {
  ActionDialog,
  type AttachedItem,
  DeleteDialog,
  MarksDialog,
  MarksField,
  MoveDialog,
  useCommonCheck,
} from './knowledge-document-dialogs';
import { KnowledgeHistory, personOf, timeOf } from './knowledge-history';
import { NodeScreen, NodeSection } from './knowledge-node-screen';
import { nodePath } from './knowledge-node-tree';
import { messageOf } from './management-controls';
import { useKnowledgeList } from './use-knowledge-list';
import { useResend } from './use-resend';

interface LeaveGuard {
  onDirty: MarkDirty;
  /** 저장하지 않은 글이 있으면 묻는다. 떠나도 되면 true다. */
  mayLeave: () => boolean;
}

export function KnowledgeSkills({
  tenant,
  ...guard
}: LeaveGuard & { tenant: AgentTenant }) {
  return (
    <NodeScreen
      tenant={tenant}
      noun="스킬"
      intro="보고서 형식이나 검토 순서처럼 AI가 따를 업무 절차를 조직에 붙입니다. 붙인 조직과 그 하위 조직의 협업방에서 AI가 필요할 때 불러옵니다."
      mayLeaveNode={guard.mayLeave}
    >
      {(node, tree, reloadTree) => (
        <NodeSkills
          key={node.id}
          tenant={tenant}
          tree={tree}
          node={node}
          reloadTree={reloadTree}
          {...guard}
        />
      )}
    </NodeScreen>
  );
}

type OpenDialog =
  | { kind: 'agents' | 'move' | 'delete'; skill: KnowledgeSkill }
  | {
      kind: 'restore';
      skill: KnowledgeSkill;
      target: SkillVersion;
      /** 이력에서 본 지금 버전. */
      current: number;
    };

/** 화면과 창에 보일 이름. AI가 부르는 이름은 회사에서 하나뿐이라 함께 보인다. */
const titleOf = ({ label, name }: KnowledgeSkill) => `${label} (${name})`;
const attached = (skill: KnowledgeSkill): AttachedItem => ({
  noun: '스킬',
  title: titleOf(skill),
  nodeId: skill.nodeId,
  agents: skill.agents,
});

const refusal = (reason: unknown) =>
  messageOf(
    reason,
    '저장됐는지 확인하지 못했어요. 연결을 확인하고 다시 시도해 주세요.',
  );

/**
 * 같은 요청을 다시 보내면 서버는 저장하지 않고 스킬의 지금 상태로 답한다. 그사이 다른 관리자가 또 바꿨으면 보낸 값과 다르므로,
 * 바꿨다고 알리지 않고 상태가 바뀌었다고 알린다.
 */
function assertApplied(applied: boolean) {
  if (!applied)
    throw new RbacApiError(
      409,
      friendlyMessageForCode('SKILL_STATE_CONFLICT'),
      'SKILL_STATE_CONFLICT',
    );
}
const isVersionConflict = (reason: unknown) =>
  reason instanceof RbacApiError && reason.code === 'SKILL_VERSION_CONFLICT';

/** 조직 하나의 목록. 조직마다 key가 달라, 늦게 온 응답이 다른 조직의 목록으로 보이지 않는다. */
function NodeSkills({
  tenant,
  tree,
  node,
  reloadTree,
  onDirty,
  mayLeave,
}: LeaveGuard & {
  tenant: AgentTenant;
  tree: KnowledgeNodes;
  node: KnowledgeNode;
  reloadTree: () => Promise<void>;
}) {
  const [dialog, setDialog] = useState<OpenDialog | null>(null);
  /** 마지막으로 본 스킬(새로 만들면 null)과 상한. 목록에서 빠지거나 목록을 못 읽게 돼도 쓰던 글을 치우지 않으려고 따로 둔다. */
  const [editing, setEditing] = useState<{
    skill: KnowledgeSkill | null;
    limits: SkillLimits;
  } | null>(null);
  const send = useResend();
  const {
    list,
    listError,
    busy,
    failure,
    notice,
    refreshAll,
    clear,
    change,
    section,
    returnTo,
  } = useKnowledgeList({
    read: useCallback(
      () => listKnowledgeSkills(tenant.key, node.id),
      [tenant.key, node.id],
    ),
    unread: '스킬 목록을 불러오지 못했어요.',
    refusal,
    onChanged: closeAll,
    reloadTree,
  });
  // 편집 화면은 목록 자리를 대신하므로, 닫히면 연 버튼이 새로 그려져 초점이 갈 곳이 없다.
  const wasEditing = useRef(false);
  useEffect(() => {
    if (wasEditing.current && editing === null) section.current?.focus();
    wasEditing.current = editing !== null;
  }, [editing, section]);

  function closeAll() {
    setDialog(null);
    setEditing(null);
  }
  function close() {
    closeAll();
    clear();
  }
  /** 다른 관리자가 먼저 저장했으면 그 글을 편집 화면에 넘긴다. 다른 조직으로 옮겨졌으면 이 조직의 목록에는 없다. */
  async function showLatest(skill: KnowledgeSkill) {
    const [latest] = await listSkillVersions(tenant.key, skill.id);
    if (latest)
      setEditing(
        (current) =>
          current && {
            ...current,
            skill: { ...skill, ...pick(latest), version: latest.version },
          },
      );
  }
  function open(next: OpenDialog) {
    clear();
    setDialog(next);
  }

  if (editing) {
    const { limits } = editing;
    const listed = list?.skills.find(({ id }) => id === editing.skill?.id);
    const skill =
      listed && editing.skill && listed.version >= editing.skill.version
        ? listed
        : editing.skill;
    const editor = {
      tenantName: tenant.name,
      nodes: tree.nodes,
      node,
      limits,
      busy,
      failure,
      onDirty,
      onSettled: clear,
      onClose: () => {
        if (mayLeave()) close();
      },
    };
    return skill ? (
      <SkillEditor
        {...editor}
        skill={skill}
        onSave={(text, expectedVersion) =>
          void change(
            text.label,
            async () => {
              try {
                await send(
                  JSON.stringify(['save', skill.id, expectedVersion, text]),
                  (requestId) =>
                    saveKnowledgeSkill(tenant.key, skill.id, {
                      requestId,
                      expectedVersion,
                      ...text,
                    }),
                );
              } catch (reason) {
                // 새 글을 못 읽어도 저장하지 못한 이유는 그대로 알린다.
                if (isVersionConflict(reason))
                  await showLatest(skill).catch(() => {});
                throw reason;
              }
            },
            `"${text.label}"을(를) 저장했어요.${
              skill.status === 'ACTIVE' && !skill.shadowed
                ? ' 다음 답변부터 쓰입니다.'
                : ''
            }`,
          )
        }
      />
    ) : (
      <SkillCreator
        {...editor}
        onCreate={(values) =>
          void change(
            values.label,
            () =>
              send(JSON.stringify(['create', values]), (requestId) =>
                createKnowledgeSkill(tenant.key, {
                  requestId,
                  nodeId: node.id,
                  ...values,
                }),
              ),
            `"${values.label}"을(를) 만들었어요. 다음 답변부터 쓰입니다.`,
          )
        }
      />
    );
  }

  const common = {
    tenantName: tenant.name,
    busy,
    failure,
    onClose: close,
    returnTo,
  };
  return (
    <NodeSection
      noun="스킬"
      node={node}
      nodes={tree.nodes}
      action={
        <Button
          size="sm"
          disabled={busy || list === null}
          onClick={() => {
            if (!list) return;
            clear();
            setEditing({ skill: null, limits: list });
          }}
        >
          스킬 만들기
        </Button>
      }
      busy={busy}
      onRefresh={refreshAll}
      listError={listError}
      failure={dialog === null ? failure : ''}
      notice={notice}
      size={list?.skills.length}
      ref={section}
    >
      <ul className="flex flex-col gap-3">
        {list?.skills.map((skill) => (
          <SkillItem
            key={skill.id}
            tenantKey={tenant.key}
            nodes={tree.nodes}
            skill={skill}
            busy={busy}
            onEdit={() => {
              clear();
              setEditing({ skill, limits: list });
            }}
            onOpen={(kind) => open({ kind, skill })}
            onRestore={(target, current) =>
              open({ kind: 'restore', skill, target, current })
            }
            onEnable={(enabled) =>
              void change(
                skill.label,
                async () => {
                  const saved = await send(
                    `enabled:${skill.id}:${skill.updatedAt}:${enabled}`,
                    (requestId) =>
                      setKnowledgeSkillEnabled(
                        tenant.key,
                        skill.id,
                        requestId,
                        enabled,
                      ),
                  );
                  assertApplied((saved.status === 'ACTIVE') === enabled);
                },
                enabled
                  ? `"${skill.label}"을(를) 다시 사용합니다.`
                  : `"${skill.label}"을(를) 사용 안 함으로 바꿨어요. 다음 답변부터 쓰이지 않습니다.`,
              )
            }
          />
        ))}
      </ul>
      {dialog?.kind === 'agents' && (
        <MarksDialog
          {...common}
          item={attached(dialog.skill)}
          onChange={(agents) =>
            void change(
              dialog.skill.label,
              async () => {
                const saved = await send(
                  `agents:${dialog.skill.id}:${dialog.skill.updatedAt}:${agents.join()}`,
                  (requestId) =>
                    changeSkillAgents(
                      tenant.key,
                      dialog.skill.id,
                      requestId,
                      agents,
                    ),
                );
                assertApplied(
                  [...saved.agents].sort().join() === [...agents].sort().join(),
                );
              },
              `"${dialog.skill.label}"의 전문가 표시를 바꿨어요.`,
            )
          }
        />
      )}
      {dialog?.kind === 'move' && (
        <MoveDialog
          {...common}
          nodes={tree.nodes}
          item={attached(dialog.skill)}
          onMove={(nodeId) =>
            void change(
              dialog.skill.label,
              async () => {
                const saved = await send(
                  `move:${dialog.skill.id}:${dialog.skill.updatedAt}:${nodeId}`,
                  (requestId) =>
                    moveKnowledgeSkill(
                      tenant.key,
                      dialog.skill.id,
                      requestId,
                      nodeId,
                    ),
                );
                assertApplied(saved.nodeId === nodeId);
              },
              `"${dialog.skill.label}"을(를) ${nodePath(tree.nodes, nodeId)}(으)로 옮겼어요.`,
              true,
            )
          }
        />
      )}
      {dialog?.kind === 'delete' && (
        <DeleteDialog
          {...common}
          nodes={tree.nodes}
          item={attached(dialog.skill)}
          onDelete={() =>
            void change(
              dialog.skill.label,
              () =>
                send(`delete:${dialog.skill.id}`, (requestId) =>
                  deleteKnowledgeSkill(tenant.key, dialog.skill.id, requestId),
                ),
              `"${dialog.skill.label}"을(를) 삭제했어요.`,
              true,
            )
          }
        />
      )}
      {dialog?.kind === 'restore' && (
        <ActionDialog
          {...common}
          title={`v${dialog.target.version}의 글로 되돌릴까요?`}
          target={[
            ['회사', tenant.name],
            ['스킬', titleOf(dialog.skill)],
          ]}
          submitLabel="되돌리기"
          onSubmit={() =>
            void change(
              dialog.skill.label,
              async () => {
                try {
                  await send(
                    `restore:${dialog.skill.id}:${dialog.current}:${dialog.target.version}`,
                    (requestId) =>
                      restoreKnowledgeSkill(tenant.key, dialog.skill.id, {
                        requestId,
                        expectedVersion: dialog.current,
                        version: dialog.target.version,
                      }),
                  );
                } catch (reason) {
                  // 창이 든 버전은 옛것이라 다시 눌러도 거절된다. 닫고 새 이력에서 고르게 한다.
                  if (isVersionConflict(reason)) setDialog(null);
                  throw reason;
                }
              },
              `"${dialog.target.label}"을(를) v${dialog.target.version}의 글로 되돌렸어요.`,
            )
          }
        >
          <p className="text-sm">
            그 글로 새 버전을 만듭니다. 지금까지의 버전은 그대로 남습니다.
          </p>
        </ActionDialog>
      )}
    </NodeSection>
  );
}

const STATUS = {
  ACTIVE: {
    label: '사용 중',
    tone: 'bg-emerald-100 text-emerald-800 dark:bg-emerald-900/40 dark:text-emerald-300',
  },
  DISABLED: { label: '사용 안 함', tone: 'bg-muted text-muted-foreground' },
  DRAFT: {
    label: '초안',
    tone: 'bg-amber-100 text-amber-800 dark:bg-amber-900/40 dark:text-amber-300',
  },
};

function SkillItem({
  tenantKey,
  nodes,
  skill,
  busy,
  onEdit,
  onOpen,
  onRestore,
  onEnable,
}: {
  tenantKey: string;
  nodes: readonly KnowledgeNode[];
  skill: KnowledgeSkill;
  busy: boolean;
  onEdit: () => void;
  onOpen: (kind: 'agents' | 'move' | 'delete') => void;
  onRestore: (target: SkillVersion, current: number) => void;
  onEnable: (enabled: boolean) => void;
}) {
  const [open, setOpen] = useState(false);
  const status = STATUS[skill.status];
  const titleId = `knowledge-skill-${skill.id}`;
  const action = {
    size: 'sm',
    variant: 'outline',
    'aria-describedby': titleId,
    disabled: busy,
  } as const;
  return (
    <li className="flex flex-col gap-2 rounded-lg border p-3 text-sm">
      <p id={titleId} className="break-words font-medium">
        {skill.label}{' '}
        <code className="text-xs font-normal text-muted-foreground">
          {skill.name}
        </code>
      </p>
      <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs">
        <span
          className={cn('rounded-full px-2 py-0.5 font-medium', status.tone)}
        >
          {status.label}
        </span>
        <span>전문가: {markLabels(skill.agents)}</span>
        <span className="text-muted-foreground">
          v{skill.version} · {timeOf(skill.updatedAt)}
        </span>
      </div>
      {skill.shadowed && (
        <p className="text-destructive">
          제품 기본 스킬과 이름이 같아 쓰이지 않습니다. 쓰려면 다른 이름으로
          새로 만들어 주세요.
        </p>
      )}
      <p className="break-words text-muted-foreground">{skill.description}</p>
      <div className="flex flex-wrap gap-2">
        <Button {...action} onClick={onEdit}>
          고치기
        </Button>
        <Button {...action} onClick={() => onOpen('agents')}>
          전문가 표시
        </Button>
        <Button {...action} onClick={() => onOpen('move')}>
          옮기기
        </Button>
        {skill.status !== 'DRAFT' && (
          <Button
            {...action}
            onClick={() => onEnable(skill.status === 'DISABLED')}
          >
            {skill.status === 'DISABLED' ? '다시 사용' : '사용 안 함'}
          </Button>
        )}
        <Button {...action} onClick={() => onOpen('delete')}>
          삭제
        </Button>
        <Button
          {...action}
          variant="ghost"
          disabled={false}
          aria-expanded={open}
          onClick={() => setOpen((value) => !value)}
        >
          {open ? '버전과 이력 닫기' : '버전과 이력'}
        </Button>
      </div>
      {open && (
        <KnowledgeHistory
          load={() =>
            Promise.all([
              listSkillVersions(tenantKey, skill.id),
              listSkillHistory(tenantKey, skill.id),
            ])
          }
          revision={`${skill.updatedAt},${skill.version}`}
          nodes={nodes}
        >
          {(versions) =>
            versions.map((version, index) => (
              <li key={version.version} className="flex flex-col gap-1">
                <div className="flex flex-wrap items-center gap-2">
                  <span>
                    v{version.version} · {personOf(version.userName)} ·{' '}
                    {timeOf(version.createdAt)}
                    {version.restoredFrom !== null &&
                      ` · v${version.restoredFrom}에서 되돌림`}
                    {index === 0 && ' · 지금 쓰는 글'}
                  </span>
                  {index > 0 && (
                    <Button
                      {...action}
                      className="h-7"
                      aria-label={`v${version.version}의 글로 되돌리기`}
                      // 서버는 새 버전부터 준다.
                      onClick={() => onRestore(version, versions[0].version)}
                    >
                      되돌리기
                    </Button>
                  )}
                </div>
                <SkillTextView {...version} />
              </li>
            ))
          }
        </KnowledgeHistory>
      )}
    </li>
  );
}

function SkillTextView({ label, description, body }: SkillText) {
  return (
    <div className="max-h-48 overflow-y-auto whitespace-pre-wrap break-words rounded bg-muted px-3 py-2">
      <p className="font-medium">{label}</p>
      <p className="text-muted-foreground">{description}</p>
      <p className="mt-2">{body}</p>
    </div>
  );
}

interface EditorProps {
  tenantName: string;
  nodes: readonly KnowledgeNode[];
  node: KnowledgeNode;
  limits: SkillLimits;
  busy: boolean;
  failure: string;
  onDirty: MarkDirty;
  /** 이미 풀린 실패의 말을 치운다. */
  onSettled: () => void;
  onClose: () => void;
}

const EMPTY: SkillText = { label: '', description: '', body: '' };

/** 서버가 저장하는 모양. */
const tidyText = ({ label, description, body }: SkillText): SkillText => ({
  label: tidy(label),
  description: tidy(description),
  body: tidy(body),
});
const sameText = (left: SkillText, right: SkillText) =>
  left.label === right.label &&
  left.description === right.description &&
  left.body === right.body;

/** 비었거나 상한을 넘은 칸이 있으면 보낼 수 없다. */
const ready = ({ label, description, body }: SkillText, limits: SkillLimits) =>
  [
    [countOf(label), limits.labelMaxLength],
    [countOf(description), limits.descriptionMaxLength],
    [countOf(body), limits.bodyMaxLength],
  ].every(([length, limit]) => length > 0 && length <= limit);

interface NewSkill extends SkillText {
  name: string;
  agents: KnowledgeMark[];
}

function SkillCreator({
  onCreate,
  ...editor
}: EditorProps & { onCreate: (values: NewSkill) => void }) {
  const { tenantName, nodes, node, limits, busy, onDirty } = editor;
  const [name, setName] = useState('');
  const [text, setText] = useState(EMPTY);
  const [marks, setMarks] = useState<KnowledgeMark[]>(['common']);
  const place = nodePath(nodes, node.id);
  const common = useCommonCheck(
    '스킬',
    [
      ['회사', tenantName],
      ['조직', place],
      ['스킬', text.label.trim()],
    ],
    '만들기',
  );
  const nameId = useId();
  useReportDirty(onDirty, 'skill', name !== '' || !sameText(text, EMPTY));
  return (
    <EditorFrame
      {...editor}
      title={`스킬 만들기 — ${place}`}
      submitLabel="만들기"
      disabled={
        !ready(text, limits) ||
        countOf(name) > limits.nameMaxLength ||
        marks.length === 0
      }
      onSubmit={() =>
        common.ask(node.common, () =>
          onCreate({ name: name.trim(), agents: marks, ...tidyText(text) }),
        )
      }
    >
      <TextFields text={text} limits={limits} busy={busy} onChange={setText} />
      <MarksField marks={marks} busy={busy} onChange={setMarks} />
      <div className="flex flex-col gap-1 text-sm">
        <div className="flex items-center gap-2">
          <label htmlFor={nameId}>AI가 부르는 이름(선택)</label>
          <Count length={countOf(name)} limit={limits.nameMaxLength} />
        </div>
        <Input
          id={nameId}
          value={name}
          readOnly={busy}
          placeholder="budget-review"
          onChange={(event) => setName(event.target.value)}
        />
        <p className="text-xs text-muted-foreground">
          영문 소문자와 숫자를 붙임표(-)로 이어 적습니다. 비우면 자동으로
          만들고, 만든 뒤에는 바꿀 수 없습니다.
        </p>
      </div>
      {common.dialog}
    </EditorFrame>
  );
}

function SkillEditor({
  skill,
  onSave,
  ...editor
}: EditorProps & {
  /** 목록에서 가장 최근에 읽은 것. */
  skill: KnowledgeSkill;
  onSave: (text: SkillText, expectedVersion: number) => void;
}) {
  // 지금 쓰는 글이 어느 버전을 고친 것인지. 쓰던 글이 있으면 서버의 버전이 올라가도 그대로 둔다.
  const [base, setBase] = useState(skill);
  const [text, setText] = useState<SkillText>(() => pick(skill));
  const [message, setMessage] = useState('');
  const dirty = !sameText(text, base);
  const behind = skill.version > base.version;
  // 잃을 글이 없거나, 응답을 잃은 내 저장이 이미 들어가 있으면 새 버전을 받는다. effect로 미루면 그 직전에 친 글을 덮을 수 있다.
  if (behind && (!dirty || sameText(tidyText(text), skill))) {
    setBase(skill);
    setText(pick(skill));
    if (dirty) setMessage(`지금 저장된 글과 같아요(v${skill.version}).`);
  }
  useReportDirty(editor.onDirty, 'skill', dirty);
  return (
    <EditorFrame
      {...editor}
      // 저장이 이미 들어가 있으면 앞 요청의 실패는 풀린 일이다.
      failure={message ? '' : editor.failure}
      title={`스킬 고치기 — ${titleOf(base)}`}
      submitLabel="저장"
      disabled={!dirty || behind || !ready(text, editor.limits)}
      onSubmit={() => {
        setMessage('');
        onSave(tidyText(text), base.version);
      }}
    >
      <TextFields
        text={text}
        limits={editor.limits}
        busy={editor.busy}
        onChange={(next) => {
          setText(next);
          if (message) {
            setMessage('');
            editor.onSettled();
          }
        }}
      />
      {message && (
        <p role="status" className="text-sm">
          {message}
        </p>
      )}
      {dirty && behind && (
        <div role="alert" className="flex flex-col gap-2 text-sm">
          <p>
            다른 관리자가 먼저 저장했어요(v{skill.version}). 쓰던 글은 그대로
            두었습니다. 아래 글을 확인한 뒤 이어서 쓰면, 그 위에 새 버전으로
            저장됩니다.
          </p>
          <SkillTextView {...skill} />
          <Button
            size="sm"
            variant="outline"
            className="w-fit"
            onClick={() => {
              setBase(skill);
              editor.onSettled();
            }}
          >
            v{skill.version} 위에 이어서 쓰기
          </Button>
        </div>
      )}
    </EditorFrame>
  );
}

const pick = ({ label, description, body }: SkillText): SkillText => ({
  label,
  description,
  body,
});

function EditorFrame({
  title,
  submitLabel,
  disabled,
  busy,
  failure,
  onSubmit,
  onClose,
  children,
}: Pick<EditorProps, 'busy' | 'failure' | 'onClose'> & {
  title: string;
  submitLabel: string;
  disabled: boolean;
  onSubmit: () => void;
  children: ReactNode;
}) {
  // 이 화면을 연 버튼은 목록과 함께 사라진다.
  const heading = useRef<HTMLHeadingElement>(null);
  useEffect(() => heading.current?.focus(), []);
  return (
    <section aria-label={title} className="flex min-w-0 flex-col gap-4">
      <h2
        ref={heading}
        tabIndex={-1}
        className="break-words text-base font-semibold focus:outline-none"
      >
        {title}
      </h2>
      <p className="rounded-lg bg-muted px-4 py-3 text-sm">
        근거 · 출처 · 웹 · 보안 규칙은 스킬로 바꿀 수 없습니다.
      </p>
      {children}
      {failure && (
        <p role="alert" className="text-sm text-destructive">
          {failure}
        </p>
      )}
      <div className="flex justify-end gap-2">
        <Button size="sm" variant="outline" disabled={busy} onClick={onClose}>
          닫기
        </Button>
        <Button size="sm" disabled={busy || disabled} onClick={onSubmit}>
          {busy ? '보내는 중…' : submitLabel}
        </Button>
      </div>
    </section>
  );
}

function TextFields({
  text,
  limits,
  busy,
  onChange,
}: {
  text: SkillText;
  limits: SkillLimits;
  busy: boolean;
  onChange: (text: SkillText) => void;
}) {
  const id = useId();
  return (
    <>
      <div className="flex flex-col gap-1 text-sm">
        <div className="flex items-center gap-2">
          <label htmlFor={`${id}-label`}>보이는 이름</label>
          <Count length={countOf(text.label)} limit={limits.labelMaxLength} />
        </div>
        <Input
          id={`${id}-label`}
          value={text.label}
          readOnly={busy}
          onChange={(event) => onChange({ ...text, label: event.target.value })}
        />
      </div>
      <div className="flex flex-col gap-1 text-sm">
        <div className="flex items-center gap-2">
          <label htmlFor={`${id}-description`}>설명</label>
          <Count
            length={countOf(text.description)}
            limit={limits.descriptionMaxLength}
          />
        </div>
        <Textarea
          id={`${id}-description`}
          value={text.description}
          readOnly={busy}
          onChange={(event) =>
            onChange({
              ...text,
              // 도구 목록에 한 줄로 들어간다. 서버도 줄바꿈을 받지 않는다.
              description: event.target.value.replace(/[\r\n]+/g, ' '),
            })
          }
        />
        <p className="text-xs text-muted-foreground">
          AI가 이 설명을 보고 언제 쓸지 고릅니다. 어떤 요청에 쓰는지 한 줄로
          적어 주세요.
        </p>
      </div>
      <div className="flex flex-col gap-1 text-sm">
        <div className="flex items-center gap-2">
          <label htmlFor={`${id}-body`}>본문</label>
          <Count length={countOf(text.body)} limit={limits.bodyMaxLength} />
        </div>
        <Textarea
          id={`${id}-body`}
          className="min-h-64"
          value={text.body}
          readOnly={busy}
          onChange={(event) => onChange({ ...text, body: event.target.value })}
        />
      </div>
    </>
  );
}
