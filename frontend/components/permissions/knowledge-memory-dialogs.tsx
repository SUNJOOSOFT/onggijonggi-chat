/********************************************************
 파일명 : knowledge-memory-dialogs.tsx (components/permissions)
 설 명 : 기억을 바꾸는 창(이슈 #542) — 승인(고치거나 옮겨서도), 반려, 고치기, 취소, 완전 삭제. 실패하면 창과 입력을 그대로 두어 다시
 보낼 수 있다. 옮기기와 전문가 바꾸기는 서류철의 창(knowledge-document-dialogs.tsx)을 쓴다.
 *********************************************************/

import { type ReactNode, useState } from 'react';

import { TextField, fits, oneLine } from '@/components/collab/room-memories';
import type { KnowledgeNode } from '@/lib/api/knowledge';
import type {
  KnowledgeMemory,
  MemoryApproval,
} from '@/lib/api/knowledge-memories';
import { withoutDisguising } from '@/lib/chat/visible-text';
import { markLabels, timeOf, whoUses } from '@/lib/knowledge/documents';

import { ActionDialog } from './knowledge-document-dialogs';
import { NodeTree } from './knowledge-node-tree';

export interface MemoryDialogProps {
  tenantName: string;
  memory: KnowledgeMemory;
  busy: boolean;
  failure: string;
  onClose: () => void;
  returnTo: (opener: HTMLElement | null) => HTMLElement | null;
}

const targetOf = ({
  tenantName,
  memory,
}: MemoryDialogProps): [string, string][] => [
  ['회사', tenantName],
  ['조직', memory.nodeName],
  ['기억', withoutDisguising(memory.fact)],
];

const Note = ({ children }: { children: ReactNode }) => (
  <p className="text-sm text-muted-foreground">{children}</p>
);

/** 모든 협업방에서 쓰이는 조직에는 기억을 둘 수 없다(서버와 같은 기준). */
export const attachable = (nodes: readonly KnowledgeNode[]) =>
  nodes.filter(({ common }) => !common);

/** 앞날부터 적용되는 사실인가. */
export const startsLater = ({ startsAt }: KnowledgeMemory) =>
  Date.parse(startsAt) > Date.now();

export function ApproveDialog({
  nodes,
  onApprove,
  ...dialog
}: MemoryDialogProps & {
  nodes: readonly KnowledgeNode[];
  onApprove: (approval: MemoryApproval) => void;
}) {
  const { memory, busy } = dialog;
  const [fact, setFact] = useState(memory.fact);
  const [nodeId, setNodeId] = useState(memory.nodeId);
  const [accepted, setAccepted] = useState(false);
  const moved = nodeId !== memory.nodeId;
  const replaced = memory.replaces && memory.previousNodeId === nodeId;
  const gone = memory.replaces && !replaced;
  /** 문장을 고치면 함께 쓰지 않고 새 문장으로 대체한다. */
  const sharing = memory.share && oneLine(fact) === memory.fact;
  const previous =
    memory.previousFact === null
      ? '(완전히 삭제된 기억)'
      : `"${withoutDisguising(memory.previousFact)}"`;
  return (
    <ActionDialog
      {...dialog}
      title="기억 승인"
      target={[...targetOf(dialog), ['전문가', markLabels(memory.agents)]]}
      submitLabel="승인"
      disabled={
        !fits(fact) || (!memory.nodeActive && !moved) || (gone && !accepted)
      }
      onSubmit={() =>
        onApprove({
          fact: oneLine(fact) === memory.fact ? null : oneLine(fact),
          nodeId: moved ? nodeId : null,
          withoutReplacing: gone,
          expectedAgents: memory.agents,
        })
      }
    >
      <TextField label="문장" value={fact} busy={busy} onChange={setFact} />
      <details open={!memory.nodeActive} className="text-sm">
        <summary className="cursor-pointer">다른 조직으로 옮겨 승인</summary>
        <div className="mt-2 max-h-52 overflow-y-auto rounded-lg border p-2">
          <NodeTree
            noun="기억"
            label="승인할 조직"
            nodes={attachable(nodes)}
            selected={nodeId}
            onSelect={(id) => {
              if (busy) return;
              setNodeId(id);
              setAccepted(false);
            }}
          />
        </div>
      </details>
      {!memory.nodeActive && !moved && (
        <p role="alert" className="text-sm text-destructive">
          지금은 비활성인 조직이라 그대로 승인할 수 없습니다. 옮길 조직을 골라
          주세요.
        </p>
      )}
      {startsLater(memory) && (
        <p className="text-sm">
          {timeOf(memory.startsAt)}부터 적용되는 사실입니다.
          {replaced && !sharing && ' 그때까지는 이전 기억도 함께 쓰입니다.'}
        </p>
      )}
      {replaced && sharing && (
        <Note>
          승인하면 이 기억을 {whoUses(memory.together ?? memory.agents)} 글과
          쓰인 기록은 그대로입니다.
        </Note>
      )}
      {replaced && !sharing && (
        <Note>
          승인하면 이전 기억 {previous}을(를) 대체합니다.{' '}
          {whoUses(memory.together ?? memory.agents)}
        </Note>
      )}
      {gone && (
        <label className="flex items-start gap-2 text-sm">
          <input
            type="checkbox"
            className="mt-1"
            checked={accepted}
            disabled={busy}
            onChange={(event) => setAccepted(event.target.checked)}
          />
          <span>
            {memory.share
              ? '함께 쓰려던 기억이 이미 끝났거나 다른 조직에 있습니다. 틀려서 끝났을 수 있으니 확인해 주세요. 새 기억으로 따로 확정합니다. '
              : `대체하려던 기억 ${previous}이(가) 이미 끝났거나 다른 조직에 있습니다. 아무것도 대체하지 않고 확정합니다. `}
            부탁한 대로 {whoUses(memory.agents)}
          </span>
        </label>
      )}
      <Note>
        승인하면 고른 조직과 하위 조직의 협업방에서 쓰입니다. 30초쯤 걸릴 수
        있습니다.
      </Note>
    </ActionDialog>
  );
}

/** 후보를 반려하거나 이의 요청을 받아들이지 않는다. */
export function RejectDialog({
  title,
  onReject,
  ...dialog
}: MemoryDialogProps & {
  title: string;
  onReject: (reason: string) => void;
}) {
  const [reason, setReason] = useState('');
  return (
    <ActionDialog
      {...dialog}
      title={title}
      target={targetOf(dialog)}
      submitLabel="보내기"
      disabled={!fits(reason)}
      onSubmit={() => onReject(oneLine(reason))}
    >
      <TextField
        label="이유"
        value={reason}
        busy={dialog.busy}
        onChange={setReason}
      />
      <Note>요청한 사람이 방의 기억 목록에서 이 이유를 봅니다.</Note>
    </ActionDialog>
  );
}

export function ReplaceMemoryDialog({
  proposed,
  onReplace,
  ...dialog
}: MemoryDialogProps & {
  /** 이의 요청이 제안한 문장. */
  proposed: string | null;
  onReplace: (fact: string) => void;
}) {
  const { memory } = dialog;
  const [fact, setFact] = useState(proposed ?? memory.fact);
  return (
    <ActionDialog
      {...dialog}
      title="기억 고치기"
      target={targetOf(dialog)}
      submitLabel="고치기"
      disabled={!fits(fact) || oneLine(fact) === memory.fact}
      onSubmit={() => onReplace(oneLine(fact))}
    >
      <TextField
        label="고친 문장"
        value={fact}
        busy={dialog.busy}
        onChange={setFact}
      />
      <Note>
        고친 문장이 새 기억이 되고 지금 기억은 이력에 남습니다. 열려 있는 이의
        요청은 받아들인 것으로 끝납니다.
      </Note>
    </ActionDialog>
  );
}

const Revives = ({ memory }: { memory: KnowledgeMemory }) =>
  memory.revives && (
    <p className="text-sm">
      이 기억이 대체했던 "{withoutDisguising(memory.previousFact ?? '')}"이(가)
      다시 쓰입니다.
    </p>
  );

export function CancelDialog({
  onCancel,
  ...dialog
}: MemoryDialogProps & { onCancel: () => void }) {
  return (
    <ActionDialog
      {...dialog}
      title="기억 취소"
      target={targetOf(dialog)}
      submitLabel="기억 취소"
      destructive
      onSubmit={onCancel}
    >
      <Revives memory={dialog.memory} />
      <Note>
        다음 답변부터 쓰이지 않습니다. 문장은 [끝난 기억]에 남고, 열려 있는 이의
        요청은 받아들인 것으로 끝납니다.
      </Note>
    </ActionDialog>
  );
}

export function PurgeDialog({
  onPurge,
  ...dialog
}: MemoryDialogProps & { onPurge: () => void }) {
  return (
    <ActionDialog
      {...dialog}
      title="기억 완전 삭제"
      target={targetOf(dialog)}
      submitLabel="완전 삭제"
      destructive
      onSubmit={onPurge}
    >
      <p className="text-sm font-medium text-destructive">
        되돌릴 수 없습니다.
      </p>
      {dialog.memory.usable && dialog.memory.endsAt && (
        <p className="text-sm">
          {timeOf(dialog.memory.endsAt)}까지 답변에 쓰이는 기억입니다. 지우면
          바로 쓰이지 않습니다.
        </p>
      )}
      <Revives memory={dialog.memory} />
      <ul className="list-disc pl-5 text-sm text-muted-foreground">
        <li>
          문장과 반려 이유, 이의 요청의 글을 지웁니다. 다른 기억에 남긴 이의
          요청도 이 문장(승인하면서 고쳤으면 고치기 전 문장도)으로 고쳐 달라고
          했으면 글을 지웁니다.
        </li>
        <li>검색에서도 빠집니다. 30초쯤 걸릴 수 있습니다.</li>
        <li>
          이미 나간 답변의 근거에 인용된 문장과 원래 대화의 글은 그대로
          남습니다.
        </li>
        <li>누가 언제 지웠는지는 변경 기록에 남습니다.</li>
      </ul>
    </ActionDialog>
  );
}
