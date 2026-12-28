/********************************************************
 파일명 : knowledge-skill-drafts.tsx (components/permissions)
 설 명 : 협업방에서 만든 스킬 초안을 고쳐 승인하거나 반려하는 화면(이슈 #540). 승인하면 고친 글과 고른 등급을 함께 저장하고 바로 쓴다.
 꺼진 조직의 초안도 반려하거나 옮길 수 있어야 해서, 조직을 고르지 않고 연다.
 *********************************************************/

import {
  type ReactNode,
  useCallback,
  useEffect,
  useId,
  useRef,
  useState,
} from 'react';
import { toast } from 'sonner';

import { Button } from '@/components/ui/button';
import { Textarea } from '@/components/ui/textarea';
import type { AgentTenant } from '@/lib/api/agents';
import { friendlyMessageForCode } from '@/lib/api/errors';
import type { KnowledgeNode, KnowledgeNodes } from '@/lib/api/knowledge';
import {
  type KnowledgeSkill,
  type SkillDraftDetail,
  type SkillDraftItem,
  type SkillLimits,
  type SkillText,
  approveSkillDraft,
  fetchSkillDraft,
  listKnowledgeSkills,
  moveKnowledgeSkill,
  rejectSkillDraft,
} from '@/lib/api/knowledge-skills';
import { RbacApiError } from '@/lib/api/rbac-management';
import type { Grade } from '@/lib/api/thread-documents';
import { markLabels, timeOf } from '@/lib/knowledge/documents';
import { type MarkDirty, useReportDirty } from './agent-instructions-admin';
import {
  ActionDialog,
  GradeField,
  MoveDialog,
  Note,
  useCommonCheck,
} from './knowledge-document-dialogs';
import { nodePath } from './knowledge-node-tree';
import {
  EditorFrame,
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
import { useResend } from './use-resend';

interface ReviewProps {
  tenant: AgentTenant;
  tree: KnowledgeNodes;
  item: SkillDraftItem;
  onDirty: MarkDirty;
  /** 처리하지 않고 닫는다. */
  onClose: () => void;
  /** 승인했거나 반려했다. */
  onDone: (notice: string) => void;
  /** 초안을 옮겼거나, 서버가 거절해 목록이 달라졌을 수 있거나, 트리에 없는 조직이다. 트리와 목록을 다시 읽는다. */
  onChanged: () => void;
}

/** 이미 처리한 초안이면 서버가 상태 충돌로 답한다. */
const draftRefusal = (reason: unknown) =>
  reason instanceof RbacApiError && reason.code === 'SKILL_STATE_CONFLICT'
    ? '다른 관리자가 먼저 승인했거나 반려한 초안이에요. 닫고 목록을 확인해 주세요.'
    : refusal(reason);

/** 초안이 있는 조직. 꺼졌거나 그사이 새로 생긴 조직은 트리에 없어 서버가 준 이름으로 보인다. */
export const draftPlace = (
  nodes: readonly KnowledgeNode[],
  id: string,
  name: string,
) => (nodes.some((node) => node.id === id) ? nodePath(nodes, id) : name);

export function DraftReview(props: ReviewProps) {
  const { tenant, item, onClose } = props;
  const [loaded, setLoaded] = useState<{
    draft: SkillDraftDetail;
    limits: SkillLimits;
  } | null>(null);
  const [error, setError] = useState('');
  const load = useCallback(async () => {
    setError('');
    try {
      const [draft, limits] = await Promise.all([
        fetchSkillDraft(tenant.key, item.id),
        // 글자 수 상한은 조직의 목록이 준다. 꺼진 조직이어도 읽힌다.
        listKnowledgeSkills(tenant.key, item.nodeId),
      ]);
      setLoaded({ draft, limits });
    } catch (reason) {
      setError(
        reason instanceof RbacApiError && reason.code === 'SKILL_STATE_CONFLICT'
          ? draftRefusal(reason)
          : messageOf(reason, '초안을 불러오지 못했어요.'),
      );
    }
  }, [tenant.key, item.id, item.nodeId]);
  // 옮기면 목록의 조직이 바뀐다. 그때 다시 읽으면 고치던 글이 사라지므로 처음 한 번만 읽는다.
  const started = useRef(false);
  useEffect(() => {
    if (started.current) return;
    started.current = true;
    void load();
  }, [load]);

  if (loaded) return <DraftEditor {...props} {...loaded} />;
  if (!error) return <p className="text-sm">초안을 불러오는 중…</p>;
  return (
    <div role="alert" className="flex flex-wrap items-center gap-2 text-sm">
      {error}
      <Button size="sm" variant="outline" onClick={onClose}>
        닫기
      </Button>
      <Button size="sm" onClick={() => void load()}>
        다시 조회
      </Button>
    </div>
  );
}

const roomLabel = ({ state, title }: SkillDraftDetail['room']) =>
  state === 'DELETED'
    ? '삭제된 방'
    : state === 'HIDDEN'
      ? '볼 수 없는 방'
      : (title ?? '제목 없는 방');

function DraftEditor({
  tenant,
  tree,
  item,
  draft,
  limits,
  onDirty,
  onClose,
  onDone,
  onChanged,
}: ReviewProps & { draft: SkillDraftDetail; limits: SkillLimits }) {
  const [skill, setSkill] = useState<KnowledgeSkill>(draft.skill);
  const [home, setHome] = useState({
    name: draft.nodeName,
    active: draft.nodeActive,
  });
  const [text, setText] = useState<SkillText>(() => pick(draft.skill));
  const [grade, setGrade] = useState<Grade | null>(null);
  const [dialog, setDialog] = useState<'reject' | 'move' | null>(null);
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState('');
  const [notice, setNotice] = useState('');
  const send = useResend();
  const mounted = useRef(false);
  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);
  useReportDirty(onDirty, 'skill', !sameText(text, draft.skill));

  const names = tree.gradeNames;
  const listed = tree.nodes.find(({ id }) => id === skill.nodeId);
  /** 승인할 수 있는 조직. 꺼졌거나, 모든 협업방에서 쓰이는 조직인지 아직 모르면 없다. */
  const node = home.active ? listed : undefined;
  const place = draftPlace(tree.nodes, skill.nodeId, home.name);
  const unlisted = home.active && !listed ? skill.nodeId : null;
  // 화면을 연 뒤에 생긴 조직이다. 다시 읽어도 없으면 되풀이하지 않는다.
  const asked = useRef<string | null>(null);
  useEffect(() => {
    if (unlisted === null || asked.current === unlisted) return;
    asked.current = unlisted;
    onChanged();
  }, [unlisted, onChanged]);
  const secretInCommon = node?.common === true && grade === 'SECRET';
  const about: [string, string][] = [
    ['회사', tenant.name],
    ['조직', place],
    ['스킬', text.label.trim()],
  ];
  const common = useCommonCheck('스킬', about, '승인');

  /** 초안을 읽거나 바꾼 차례. 바꾸기 전에 읽기 시작한 답이 늦게 와서 바꾼 결과를 덮지 않게 한다. */
  const sequence = useRef(0);
  /** 지금 어느 조직에 있는지 다시 읽는다. 못 읽었거나 이미 처리됐거나 늦었으면 null이고 보이던 것은 그대로다. */
  async function reread(): Promise<KnowledgeSkill | null> {
    const mine = ++sequence.current;
    try {
      const now = await fetchSkillDraft(tenant.key, item.id);
      if (mine !== sequence.current) return null;
      // 글이 바뀌었으면 보지 않은 글을 덮게 되므로, 버전은 고치기 시작한 것을 그대로 둔다.
      setSkill((seen) => ({ ...now.skill, version: seen.version }));
      setHome({ name: now.nodeName, active: now.nodeActive });
      return now.skill;
    } catch {
      return null;
    }
  }

  /** done은 실패한 뒤 다시 읽은 초안이 이미 바라던 모습인지 본다. */
  async function run(
    action: () => Promise<void>,
    done: (now: KnowledgeSkill) => boolean = () => false,
  ) {
    ++sequence.current;
    setBusy(true);
    setFailure('');
    setNotice('');
    try {
      await action();
    } catch (reason) {
      const message = draftRefusal(reason);
      setFailure(message);
      onChanged();
      // 답이 오기 전에 화면을 떠났으면 여기 적어도 보이지 않는다.
      if (!mounted.current) toast.error(`"${item.label}": ${message}`);
      else {
        const now = await reread();
        if (now && done(now)) setFailure('');
      }
    } finally {
      setBusy(false);
    }
  }

  const approve = (picked: Grade) => {
    const values = {
      expectedNodeId: skill.nodeId,
      expectedVersion: skill.version,
      grade: picked,
      ...tidyText(text),
    };
    return run(async () => {
      const saved = await send(
        JSON.stringify(['approve', values]),
        (requestId) =>
          approveSkillDraft(tenant.key, skill.id, { requestId, ...values }),
      );
      // 재전송의 답이면 그사이 다른 관리자가 옮긴 뒤일 수 있다.
      const where =
        saved.nodeId === skill.nodeId
          ? place
          : nodePath(tree.nodes, saved.nodeId);
      onDone(
        `"${saved.label}"을(를) 승인했어요. ${where}에 붙였습니다.${usageNote(saved)}`,
      );
    });
  };
  const reject = (reason: string) =>
    run(async () => {
      await send(JSON.stringify(['reject', reason]), (requestId) =>
        rejectSkillDraft(tenant.key, skill.id, requestId, reason),
      );
      onDone(`"${item.label}" 초안을 반려했어요.`);
    });
  const move = (nodeId: string) => {
    const target = nodePath(tree.nodes, nodeId);
    return run(
      async () => {
        const saved = await send(
          `move:${skill.updatedAt}:${nodeId}`,
          (requestId) =>
            moveKnowledgeSkill(
              tenant.key,
              skill.id,
              requestId,
              nodeId,
              'DRAFT',
            ),
        );
        // 재전송이면 옮긴 때가 아니라 지금의 모습이 온다.
        assertApplied(saved.status === 'DRAFT');
        if (saved.nodeId !== nodeId)
          throw new RbacApiError(
            409,
            friendlyMessageForCode('SKILL_DRAFT_MOVED'),
            'SKILL_DRAFT_MOVED',
          );
        setSkill((seen) => ({ ...saved, version: seen.version }));
        setHome({ name: target, active: true });
        setDialog(null);
        setNotice(`${target}(으)로 옮겼어요.`);
        onChanged();
      },
      // 응답을 잃은 내 이동이 들어갔거나 다른 관리자가 같은 곳으로 옮겼다.
      (now) => {
        if (now.nodeId !== nodeId) return false;
        setDialog(null);
        setNotice(`초안이 이미 ${target}에 있어요.`);
        return true;
      },
    );
  };

  function open(next: 'reject' | 'move') {
    setFailure('');
    setNotice('');
    setDialog(next);
  }
  const shared = {
    tenantName: tenant.name,
    busy,
    failure,
    onClose: () => {
      setDialog(null);
      setFailure('');
    },
  };
  return (
    <EditorFrame
      title={`스킬 초안 확인 — ${item.label}`}
      submitLabel="승인"
      extra={
        <>
          <Button
            size="sm"
            variant="outline"
            disabled={busy}
            onClick={() => open('move')}
          >
            옮기기
          </Button>
          <Button
            size="sm"
            variant="destructive"
            disabled={busy}
            onClick={() => open('reject')}
          >
            반려
          </Button>
        </>
      }
      disabled={
        !node || grade === null || secretInCommon || !ready(text, limits)
      }
      busy={busy}
      failure={dialog === null ? failure : ''}
      onClose={onClose}
      onSubmit={() => {
        if (node && grade) common.ask(node.common, () => void approve(grade));
      }}
    >
      <dl className="grid grid-cols-[auto_1fr] gap-x-3 gap-y-1 text-sm">
        <Row name="조직">{place}</Row>
        <Row name="전문가">{markLabels(skill.agents)}</Row>
        <Row name="나온 방">{roomLabel(draft.room)}</Row>
        <Row name="부탁한 사람">
          {draft.userName ?? '이름을 알 수 없는 사람'} ·{' '}
          {timeOf(draft.createdAt)}
        </Row>
      </dl>
      {unlisted !== null && (
        <div role="status" className="flex items-center gap-2 text-sm">
          새로 생긴 조직이라 조직 목록을 다시 읽어야 승인할 수 있습니다.
          <Button
            size="sm"
            variant="outline"
            disabled={busy}
            onClick={() => {
              onChanged();
              // 그사이 꺼졌을 수도 있다.
              void reread();
            }}
          >
            다시 조회
          </Button>
        </div>
      )}
      {!home.active && (
        <p role="alert" className="text-sm text-destructive">
          이 조직은 꺼져 있어 승인할 수 없습니다. 다른 조직으로 옮기거나 반려해
          주세요.
        </p>
      )}
      {notice && (
        <p role="status" className="text-sm">
          {notice}
        </p>
      )}
      <TextFields text={text} limits={limits} busy={busy} onChange={setText} />
      <GradeField
        names={names}
        value={grade}
        busy={busy}
        unavailable={(each) => node?.common === true && each === 'SECRET'}
        onChange={setGrade}
      >
        {draft.suggestedGrade && (
          <Note>
            이 초안을 만든 답변이 본 자료로는 {names[draft.suggestedGrade]}
            을(를) 추천합니다.
          </Note>
        )}
        {grade === null && <Note>등급을 골라야 승인할 수 있습니다.</Note>}
        {node?.common && <Note>{commonGradeNote(names)}</Note>}
      </GradeField>
      {common.dialog}
      {dialog === 'move' && (
        <MoveDialog
          {...shared}
          nodes={tree.nodes}
          item={{
            noun: '스킬',
            title: titleOf(skill),
            nodeId: skill.nodeId,
            place,
            agents: skill.agents,
            secret: grade === 'SECRET',
          }}
          onMove={(nodeId) => void move(nodeId)}
        />
      )}
      {dialog === 'reject' && (
        <RejectDialog
          {...shared}
          target={about}
          onReject={(reason) => void reject(reason)}
        />
      )}
    </EditorFrame>
  );
}

const Row = ({ name, children }: { name: string; children: ReactNode }) => (
  <div className="contents">
    <dt className="text-muted-foreground">{name}</dt>
    <dd className="min-w-0 break-words">{children}</dd>
  </div>
);

function RejectDialog({
  target,
  busy,
  failure,
  onReject,
  onClose,
}: {
  target: [string, string][];
  busy: boolean;
  failure: string;
  onReject: (reason: string) => void;
  onClose: () => void;
}) {
  const [reason, setReason] = useState('');
  const reasonId = useId();
  return (
    <ActionDialog
      title="초안을 반려할까요?"
      target={target}
      submitLabel="반려"
      destructive
      disabled={reason.trim() === ''}
      busy={busy}
      failure={failure}
      onSubmit={() => onReject(reason.trim())}
      onClose={onClose}
    >
      <p className="text-sm">반려한 초안은 되살릴 수 없습니다.</p>
      <div className="flex flex-col gap-1 text-sm">
        <label htmlFor={reasonId}>이유(필수)</label>
        <Textarea
          id={reasonId}
          value={reason}
          maxLength={500}
          required
          disabled={busy}
          onChange={(event) => setReason(event.target.value)}
        />
        <Note>이유는 변경 기록에 남고 지울 수 없습니다.</Note>
      </div>
    </ActionDialog>
  );
}
