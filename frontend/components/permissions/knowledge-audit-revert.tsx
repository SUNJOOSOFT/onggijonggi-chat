'use client';

/********************************************************
 파일명 : knowledge-audit-revert.tsx (components/permissions)
 설 명 : 지식 감사 화면(이슈 #546)의 [이 변경 되돌리기]. 플랫폼 관리자에게만 보인다. 되돌릴 수 있는지는 서버가 정해 기록에 싣고,
 없으면 단추 대신 이유를 보인다.
 *********************************************************/

import { useId, useState } from 'react';

import { Button } from '@/components/ui/button';
import { Textarea } from '@/components/ui/textarea';
import {
  type AuditChange,
  type AuditOptions,
  revertAuditChange,
} from '@/lib/api/knowledge-audit';
import {
  actionLabel,
  revertRefusal,
  revertedFields,
  targetLabel,
} from '@/lib/knowledge/audit';
import { ActionDialog } from './knowledge-document-dialogs';
import { messageOf } from './management-controls';
import { useResend } from './use-resend';

/** 기억의 변경을 되돌리면 생기는 일. */
const MEMORY_EFFECTS: Readonly<Record<string, string>> = {
  REPLACED:
    '이 기억을 다시 쓰고, 지금 대신 쓰는 기억은 쓰지 않습니다. 지금 대신 쓰는 기억에 열린 이의 요청은 받아들인 것으로 닫힙니다.',
  CANCELLED: '취소한 기억을 다시 씁니다.',
  RESTORED:
    '되살린 기억을 다시 취소합니다. 열린 이의 요청은 받아들인 것으로 닫힙니다.',
  NODE_MOVED: '앞 조직과 그 아래의 방에서 다시 씁니다.',
  AGENTS_CHANGED: '바꾸기 전의 전문가가 다시 씁니다.',
};

export function AuditRevert({
  tenantKey,
  change,
  options,
  label,
  onReverted,
  onStale,
}: {
  tenantKey: string;
  change: AuditChange;
  options: AuditOptions;
  /** 단추가 무엇에 대한 것인지(AuditRecord). */
  label: string;
  onReverted: () => void;
  /** 거절되거나 답을 못 받은 채 창을 닫았다. 보이는 목록이 지금과 다를 수 있다. */
  onStale: () => void;
}) {
  const [open, setOpen] = useState(false);
  const [reason, setReason] = useState('');
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState('');
  const resend = useResend();
  const reasonId = useId();

  const memory = change.kind === 'MEMORY';

  if (change.revert !== 'AVAILABLE') {
    const refusal = revertRefusal(change.revert);
    return (
      refusal && (
        <span className="text-xs text-muted-foreground">{refusal}</span>
      )
    );
  }

  async function submit() {
    setBusy(true);
    setFailure('');
    const why = memory ? undefined : reason.trim();
    try {
      await resend(why ?? '', (requestId) =>
        revertAuditChange(tenantKey, change.seq, requestId, why),
      );
      setOpen(false);
      onReverted();
    } catch (error) {
      setFailure(
        messageOf(
          error,
          '되돌렸는지 알 수 없어요. 연결을 확인하고 다시 눌러 주세요.',
        ),
      );
    } finally {
      setBusy(false);
    }
  }

  const text = ['SAVED', 'RESTORED'].includes(change.action);
  return (
    <>
      <Button
        size="sm"
        variant="outline"
        aria-label={`${label} 되돌리기`}
        onClick={() => {
          setFailure('');
          setOpen(true);
        }}
      >
        이 변경 되돌리기
      </Button>
      {open && (
        <ActionDialog
          title="이 변경을 되돌릴까요?"
          target={[
            ['무엇', targetLabel(change)],
            ['변경', `기록 ${change.seq}번 ${actionLabel(change)}`],
            ...revertedFields(change, options).map(
              ({ field, label }): [string, string] => [field, label],
            ),
          ]}
          submitLabel="되돌리기"
          disabled={!memory && !reason.trim()}
          busy={busy}
          failure={failure}
          onSubmit={() => void submit()}
          onClose={() => {
            setOpen(false);
            if (failure) onStale();
          }}
        >
          {change.kind === 'FOLDER' &&
            (text || change.action === 'VERSION_REPLACED') && (
              <p className="text-sm">
                앞 버전을 보관된 원본으로 다시 처리합니다. 끝날 때까지 지금
                버전을 씁니다.
              </p>
            )}
          {memory && (
            <p className="text-sm">
              {MEMORY_EFFECTS[change.action]} 기억의 글은 [기억] 탭에서 먼저
              확인해 주세요.
            </p>
          )}
          {!['FOLDER', 'MEMORY'].includes(change.kind) && text && (
            <p className="text-sm">앞 버전의 글로 새 버전을 만듭니다.</p>
          )}
          {memory ? (
            <p className="text-xs text-muted-foreground">
              되돌린 것도 새 기록으로 남습니다. 기억은 되돌린 이유를 기록에
              남기지 않아요.
            </p>
          ) : (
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
              <p className="text-xs text-muted-foreground">
                되돌린 것도 새 기록으로 남습니다. 이유는 변경 기록에 남고 지울
                수 없습니다.
              </p>
            </div>
          )}
        </ActionDialog>
      )}
    </>
  );
}
