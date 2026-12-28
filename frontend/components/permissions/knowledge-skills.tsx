'use client';

/********************************************************
 파일명 : knowledge-skills.tsx (components/permissions)
 설 명 : 전문가 지식 관리 화면의 [스킬] 탭(이슈 #540). 고른 조직에 붙은 스킬을 보고, 만들고, 고치고, 되돌리고, 켜고 끄고, 옮기고,
 삭제한다. 글을 쓰는 동안에는 편집 화면이 목록 자리를 대신한다. 목록이 다시 읽혀도, 스킬이 다른 조직으로 옮겨져도, 조직이
 비활성이 돼도 쓰던 글은 남는다. 협업방에서 만든 초안과 등급을 확인할 스킬은 회사 전체에서 모아 탭 위에 둔다.
 *********************************************************/

import {
  useCallback,
  useEffect,
  useId,
  useMemo,
  useRef,
  useState,
} from 'react';

import { GradeTag } from '@/components/grade-chip';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import type { AgentTenant } from '@/lib/api/agents';
import type {
  KnowledgeGradeChange,
  KnowledgeMark,
  KnowledgeNode,
  KnowledgeNodes,
} from '@/lib/api/knowledge';
import {
  type KnowledgeSkill,
  type SkillAttention,
  type SkillDraftItem,
  type SkillLimits,
  type KnowledgeSkills as SkillList,
  type SkillReview,
  type SkillText,
  type SkillVersion,
  changeSkillAgents,
  changeSkillGrade,
  createKnowledgeSkill,
  deleteKnowledgeSkill,
  fetchSkillReview,
  listKnowledgeSkills,
  listSkillHistory,
  listSkillVersions,
  moveKnowledgeSkill,
  restoreKnowledgeSkill,
  saveKnowledgeSkill,
  setKnowledgeSkillEnabled,
} from '@/lib/api/knowledge-skills';
import { RbacApiError } from '@/lib/api/rbac-management';
import type { Grade } from '@/lib/api/thread-documents';
import {
  judgmentOf,
  knownGrade,
  markLabels,
  timeOf,
} from '@/lib/knowledge/documents';
import { cn } from '@/lib/utils';
import {
  Count,
  type MarkDirty,
  countOf,
  useReportDirty,
} from './agent-instructions-admin';
import { AttentionList } from './knowledge-attention';
import {
  ActionDialog,
  type AttachedItem,
  DeleteDialog,
  GradeDialog,
  GradeField,
  MarksDialog,
  MarksField,
  MoveDialog,
  Note,
  useCommonCheck,
} from './knowledge-document-dialogs';
import { KnowledgeHistory, personOf } from './knowledge-history';
import { NodeScreen, NodeSection } from './knowledge-node-screen';
import { nodePath } from './knowledge-node-tree';
import { DraftReview, draftPlace } from './knowledge-skill-drafts';
import {
  EditorFrame,
  type EditorProps,
  SkillTextView,
  TextFields,
  assertApplied,
  commonGradeNote,
  pick,
  ready,
  refusal,
  sameText,
  tidyText,
  titleOf,
  usageNote,
} from './knowledge-skill-editor';
import { messageOf } from './management-controls';
import { useKnowledgeList, usePoll } from './use-knowledge-list';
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
  /** 확인할 것에서 눌러 온 스킬. visit은 누를 때마다 달라, 이미 보던 조직이어도 목록을 새로 읽는다. */
  const [target, setTarget] = useState({ visit: 0, skillId: '' });
  const [draft, setDraft] = useState<SkillDraftItem | null>(null);
  const [notice, setNotice] = useState('');
  const { review, reviewError, reloadReview } = useSkillReview(tenant.key);
  const needed = useMemo(
    () =>
      review
        ? [
            ...review.drafts.filter((it) => it.nodeActive),
            ...review.attention,
          ].map(({ nodeId }) => nodeId)
        : [],
    [review],
  );
  // 초안 화면은 탭 전체를 대신하므로, 닫히면 연 버튼이 새로 그려져 초점이 갈 곳이 없다.
  const top = useRef<HTMLDivElement>(null);
  const wasOpen = useRef(false);
  useEffect(() => {
    if (wasOpen.current && draft === null) top.current?.focus();
    wasOpen.current = draft !== null;
  }, [draft]);

  return (
    <NodeScreen
      tenant={tenant}
      noun="스킬"
      intro="보고서 형식이나 검토 순서처럼 AI가 따를 업무 절차를 조직에 붙입니다. 붙인 조직과 그 하위 조직의 협업방에서 AI가 필요할 때 불러옵니다."
      mayLeaveNode={guard.mayLeave}
      needed={needed}
      onPick={() => {
        setNotice('');
        setTarget(({ visit }) => ({ visit, skillId: '' }));
      }}
      above={(tree, select) => (
        <div
          ref={top}
          tabIndex={-1}
          className="flex flex-col gap-2 focus:outline-none"
        >
          {notice && (
            <p role="status" className="text-sm">
              {notice}
            </p>
          )}
          {reviewError && (
            <div role="alert" className="text-sm">
              {reviewError}{' '}
              <Button size="sm" onClick={() => void reloadReview()}>
                다시 조회
              </Button>
            </div>
          )}
          <AttentionList
            label="승인을 기다리는 초안"
            items={review?.drafts ?? []}
            describe={({
              id,
              label,
              nodeId,
              nodeName,
              nodeActive,
              createdAt,
            }) => ({
              id,
              title: label,
              note: `${draftPlace(tree.nodes, nodeId, nodeName)}${nodeActive ? '' : '(꺼진 조직)'} · ${timeOf(createdAt)}`,
            })}
            onOpen={(item) => {
              if (!guard.mayLeave()) return;
              setNotice('');
              // 닫으면 조직의 목록을 다시 그린다. 남겨 두면 앞서 눌러 온 스킬로 초점이 간다.
              setTarget(({ visit }) => ({ visit, skillId: '' }));
              setDraft(item);
            }}
          />
          <AttentionList
            label="확인할 것"
            items={review?.attention ?? []}
            describe={({ skillId, label, nodeId, kind }) => ({
              id: skillId,
              title: label,
              note: `${nodePath(tree.nodes, nodeId)} · ${attentionReason(kind, tree.gradeNames)}`,
            })}
            onOpen={({ skillId, nodeId }) => {
              if (!guard.mayLeave()) return;
              setNotice('');
              select(nodeId);
              setTarget(({ visit }) => ({ visit: visit + 1, skillId }));
            }}
          />
        </div>
      )}
      instead={
        draft === null
          ? undefined
          : (tree, reloadTree) => (
              <DraftReview
                key={draft.id}
                tenant={tenant}
                tree={tree}
                item={draft}
                onDirty={guard.onDirty}
                onClose={() => {
                  if (!guard.mayLeave()) return;
                  setDraft(null);
                  // 이미 처리된 초안을 열었던 것이면 목록에서 빠져야 한다.
                  void reloadReview();
                }}
                onDone={(done) => {
                  setNotice(done);
                  setDraft(null);
                  void reloadTree();
                  void reloadReview();
                }}
                onChanged={() => {
                  void reloadTree();
                  void reloadReview();
                }}
              />
            )
      }
    >
      {(node, tree, reloadTree) => (
        <NodeSkills
          key={`${node.id}:${target.visit}`}
          tenant={tenant}
          tree={tree}
          node={node}
          targetId={target.skillId}
          reloadTree={reloadTree}
          reloadReview={reloadReview}
          {...guard}
        />
      )}
    </NodeScreen>
  );
}

const attentionReason = (
  kind: SkillAttention['kind'],
  names: Record<Grade, string>,
) =>
  ({
    NOT_PICKED: '등급을 골라 주세요',
    SECRET_IN_COMMON: `${names.SECRET} 스킬이라 이 조직에서 쓰이지 않습니다`,
    RAISED: 'AI가 고른 등급보다 높게 판정했습니다',
  })[kind];

/** 회사 전체에서 관리자가 볼 초안과 등급. */
function useSkillReview(tenantKey: string) {
  const [review, setReview] = useState<SkillReview | null>(null);
  const [reviewError, setReviewError] = useState('');
  const sequence = useRef(0);
  const reloadReview = useCallback(async () => {
    const request = ++sequence.current;
    try {
      const result = await fetchSkillReview(tenantKey);
      if (request !== sequence.current) return;
      setReview(result);
      setReviewError('');
    } catch (reason) {
      if (request === sequence.current)
        setReviewError(
          messageOf(reason, '확인할 스킬과 초안을 불러오지 못했어요.'),
        );
    }
  }, [tenantKey]);
  useEffect(() => {
    void reloadReview();
    return () => {
      ++sequence.current;
    };
  }, [reloadReview]);
  return { review, reviewError, reloadReview };
}

type OpenDialog =
  | { kind: 'agents' | 'grade' | 'move' | 'delete'; skill: KnowledgeSkill }
  | {
      kind: 'restore';
      skill: KnowledgeSkill;
      target: SkillVersion;
      /** 이력에서 본 지금 버전. */
      current: number;
    };

const attached = (skill: KnowledgeSkill): AttachedItem => ({
  noun: '스킬',
  title: titleOf(skill),
  nodeId: skill.nodeId,
  agents: skill.agents,
  secret: knownGrade(skill.grading) === 'SECRET',
});

const isVersionConflict = (reason: unknown) =>
  reason instanceof RbacApiError && reason.code === 'SKILL_VERSION_CONFLICT';

/** 조직 하나의 목록. 조직마다 key가 달라, 늦게 온 응답이 다른 조직의 목록으로 보이지 않는다. */
function NodeSkills({
  tenant,
  tree,
  node,
  targetId,
  reloadTree,
  reloadReview,
  onDirty,
  mayLeave,
}: LeaveGuard & {
  tenant: AgentTenant;
  tree: KnowledgeNodes;
  node: KnowledgeNode;
  /** 처음 읽은 목록에서 초점을 둘 스킬. 없으면 빈 글자다. */
  targetId: string;
  reloadTree: () => Promise<void>;
  reloadReview: () => Promise<void>;
}) {
  const [dialog, setDialog] = useState<OpenDialog | null>(null);
  /** 마지막으로 본 스킬(새로 만들면 null)과 상한. 목록에서 빠지거나 목록을 못 읽게 돼도 쓰던 글을 치우지 않으려고 따로 둔다. */
  const [editing, setEditing] = useState<{
    skill: KnowledgeSkill | null;
    limits: SkillLimits;
  } | null>(null);
  const send = useResend();
  /** 지난번에 읽은 상태와 등급. 달라졌으면 "확인할 것"도 다시 읽는다. */
  const seen = useRef('');
  const {
    list,
    listError,
    busy,
    failure,
    notice,
    idle,
    refresh,
    refreshAll,
    clear,
    notify,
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
    onRead: useCallback(
      ({ skills }: SkillList) => {
        const now = JSON.stringify(
          skills.map(({ id, label, status, grading }) => [
            id,
            label,
            status,
            grading.grade,
            grading.picked,
            grading.blocked,
          ]),
        );
        if (seen.current !== now) void reloadReview();
        seen.current = now;
      },
      [reloadReview],
    ),
    onChanged: closeAll,
    reloadTree,
  });
  usePoll(
    list?.skills.some(({ grading }) => grading.judged === 'PENDING') === true,
    idle,
    refresh,
  );
  const loaded = list !== null;
  // biome-ignore lint/correctness/useExhaustiveDependencies: 처음 읽었을 때 한 번만 옮긴다.
  useEffect(() => {
    if (!loaded || targetId === '') return;
    const title = document.getElementById(`knowledge-skill-${targetId}`);
    if (title) {
      title.focus();
      return;
    }
    notify('그 스킬은 그사이 옮겨졌거나 삭제됐어요.');
    void reloadReview();
  }, [loaded, targetId]);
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

  const changeGrade = (
    target: KnowledgeSkill,
    { grade, ...values }: Omit<KnowledgeGradeChange, 'versionId'>,
  ) =>
    void change(
      target.label,
      async () => {
        const saved = await send(
          JSON.stringify(['grade', target.id, target.updatedAt, grade, values]),
          (requestId) =>
            changeSkillGrade(tenant.key, target.id, requestId, {
              grade,
              version: target.version,
              ...values,
            }),
        );
        assertApplied(saved.grading.picked === grade);
      },
      `"${target.label}"의 등급을 바꿨어요.`,
    );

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
                return await send(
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
            ({ skill: saved }) =>
              `"${text.label}"을(를) 저장했어요.${usageNote(saved)}`,
          )
        }
      />
    ) : (
      <SkillCreator
        {...editor}
        gradeNames={tree.gradeNames}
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
            (created) =>
              `"${values.label}"을(를) 만들었어요.${usageNote(created)}`,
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
      onRefresh={() => {
        refreshAll();
        void reloadReview();
      }}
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
            gradeNames={tree.gradeNames}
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
      {dialog?.kind === 'grade' && (
        <GradeDialog
          {...common}
          nodes={tree.nodes}
          item={attached(dialog.skill)}
          grading={dialog.skill.grading}
          judgment={judgmentOf(dialog.skill.grading, tree.gradeNames)}
          gradeNames={tree.gradeNames}
          onChange={(change) => changeGrade(dialog.skill, change)}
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

/** 등급 때문에 쓰이지 않거나 관리자가 할 일이 있으면 그 말. */
function gradeNotice(
  { picked, blocked }: KnowledgeSkill['grading'],
  names: Record<Grade, string>,
): string | null {
  if (picked === null)
    return blocked
      ? '등급을 골라 주세요. 고를 때까지 쓰이지 않습니다.'
      : '등급을 골라 주세요.';
  if (blocked === 'SECRET_IN_COMMON')
    return `모든 협업방에서 쓰이는 조직의 ${names.SECRET} 스킬이라 쓰이지 않습니다. 다른 조직으로 옮기면 다시 쓰입니다.`;
  return blocked === 'JUDGING'
    ? '등급 판정 중이라 아직 쓰이지 않습니다.'
    : null;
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
  gradeNames,
  skill,
  busy,
  onEdit,
  onOpen,
  onRestore,
  onEnable,
}: {
  tenantKey: string;
  nodes: readonly KnowledgeNode[];
  gradeNames: Record<Grade, string>;
  skill: KnowledgeSkill;
  busy: boolean;
  onEdit: () => void;
  onOpen: (kind: 'agents' | 'grade' | 'move' | 'delete') => void;
  onRestore: (target: SkillVersion, current: number) => void;
  onEnable: (enabled: boolean) => void;
}) {
  const [open, setOpen] = useState(false);
  const status = STATUS[skill.status];
  const { grade, picked } = skill.grading;
  const toCheck = gradeNotice(skill.grading, gradeNames);
  const judgment = judgmentOf(skill.grading, gradeNames);
  const titleId = `knowledge-skill-${skill.id}`;
  const action = {
    size: 'sm',
    variant: 'outline',
    'aria-describedby': titleId,
    disabled: busy,
  } as const;
  return (
    <li className="flex flex-col gap-2 rounded-lg border p-3 text-sm">
      <p
        id={titleId}
        tabIndex={-1}
        className="break-words font-medium focus:outline-none focus:ring-2 focus:ring-ring"
      >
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
        {picked && <GradeTag grade={grade} />}
        {picked && picked !== grade && (
          <span>고른 등급: {gradeNames[picked]}</span>
        )}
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
      {toCheck && <p>{toCheck}</p>}
      {judgment && (
        <p className="break-words text-xs text-muted-foreground">{judgment}</p>
      )}
      <p className="break-words text-muted-foreground">{skill.description}</p>
      <div className="flex flex-wrap gap-2">
        <Button {...action} onClick={onEdit}>
          고치기
        </Button>
        <Button {...action} onClick={() => onOpen('agents')}>
          전문가 표시
        </Button>
        <Button {...action} onClick={() => onOpen('grade')}>
          보안 등급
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
          revision={[skill.updatedAt, skill.version, grade, picked].join()}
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

const EMPTY: SkillText = { label: '', description: '', body: '' };

interface NewSkill extends SkillText {
  name: string;
  agents: KnowledgeMark[];
  grade: Grade;
}

function SkillCreator({
  gradeNames,
  onCreate,
  ...editor
}: EditorProps & {
  gradeNames: Record<Grade, string>;
  onCreate: (values: NewSkill) => void;
}) {
  const { tenantName, nodes, node, limits, busy, onDirty } = editor;
  const [name, setName] = useState('');
  const [text, setText] = useState(EMPTY);
  const [marks, setMarks] = useState<KnowledgeMark[]>(['common']);
  // 기본값을 두면 확인하지 않고 넘어간다.
  const [grade, setGrade] = useState<Grade | null>(null);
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
        marks.length === 0 ||
        grade === null
      }
      onSubmit={() => {
        if (grade)
          common.ask(node.common, () =>
            onCreate({
              name: name.trim(),
              agents: marks,
              grade,
              ...tidyText(text),
            }),
          );
      }}
    >
      <TextFields text={text} limits={limits} busy={busy} onChange={setText} />
      <MarksField marks={marks} busy={busy} onChange={setMarks} />
      <GradeField
        names={gradeNames}
        value={grade}
        busy={busy}
        unavailable={(each) => node.common && each === 'SECRET'}
        onChange={setGrade}
      >
        {grade === null && <Note>등급을 골라야 만들 수 있습니다.</Note>}
        {node.common && <Note>{commonGradeNote(gradeNames)}</Note>}
      </GradeField>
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
      // 아래 안내가 나오면 안내만 보인다. 거절의 말은 어떻게 이어 쓰는지 알리지 않는다.
      failure={message || (dirty && behind) ? '' : editor.failure}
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
          // 안내가 가리고 있던 거절의 말이, 글을 되돌려 안내가 사라질 때 다시 나오지 않게 한다.
          if (message || behind) {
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
