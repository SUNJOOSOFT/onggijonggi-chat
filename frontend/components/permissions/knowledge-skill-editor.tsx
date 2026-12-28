/********************************************************
 파일명 : knowledge-skill-editor.tsx (components/permissions)
 설 명 : 스킬의 글을 쓰는 화면의 조각(이슈 #540). 만들기 · 고치기(knowledge-skills.tsx)와 초안 승인(knowledge-skill-drafts.tsx)이 함께
 쓴다.
 *********************************************************/

import { type ReactNode, useEffect, useId, useRef } from 'react';

import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Textarea } from '@/components/ui/textarea';
import { friendlyMessageForCode } from '@/lib/api/errors';
import type { KnowledgeNode } from '@/lib/api/knowledge';
import type {
  KnowledgeSkill,
  SkillLimits,
  SkillText,
} from '@/lib/api/knowledge-skills';
import { RbacApiError } from '@/lib/api/rbac-management';
import type { Grade } from '@/lib/api/thread-documents';
import {
  Count,
  type MarkDirty,
  countOf,
  tidy,
} from './agent-instructions-admin';
import { messageOf } from './management-controls';

/** 화면과 창에 보일 이름. AI가 부르는 이름은 회사에서 하나뿐이라 함께 보인다. */
export const titleOf = ({ label, name }: KnowledgeSkill) =>
  `${label} (${name})`;
export const refusal = (reason: unknown) =>
  messageOf(
    reason,
    '저장됐는지 확인하지 못했어요. 연결을 확인하고 다시 시도해 주세요.',
  );

/**
 * 같은 요청을 다시 보내면 서버는 저장하지 않고 스킬의 지금 상태로 답한다. 그사이 다른 관리자가 또 바꿨으면 보낸 값과 다르므로,
 * 바꿨다고 알리지 않고 상태가 바뀌었다고 알린다.
 */
export function assertApplied(applied: boolean) {
  if (!applied)
    throw new RbacApiError(
      409,
      friendlyMessageForCode('SKILL_STATE_CONFLICT'),
      'SKILL_STATE_CONFLICT',
    );
}
export function SkillTextView({ label, description, body }: SkillText) {
  return (
    <div className="max-h-48 overflow-y-auto whitespace-pre-wrap break-words rounded bg-muted px-3 py-2">
      <p className="font-medium">{label}</p>
      <p className="text-muted-foreground">{description}</p>
      <p className="mt-2">{body}</p>
    </div>
  );
}

export interface EditorProps {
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

/** 서버가 저장하는 모양. */
export const tidyText = ({
  label,
  description,
  body,
}: SkillText): SkillText => ({
  label: tidy(label),
  description: tidy(description),
  body: tidy(body),
});
export const sameText = (left: SkillText, right: SkillText) =>
  left.label === right.label &&
  left.description === right.description &&
  left.body === right.body;

/** 비었거나 상한을 넘은 칸이 있으면 보낼 수 없다. */
export const ready = (
  { label, description, body }: SkillText,
  limits: SkillLimits,
) =>
  [
    [countOf(label), limits.labelMaxLength],
    [countOf(description), limits.descriptionMaxLength],
    [countOf(body), limits.bodyMaxLength],
  ].every(([length, limit]) => length > 0 && length <= limit);

export const pick = ({ label, description, body }: SkillText): SkillText => ({
  label,
  description,
  body,
});

export function EditorFrame({
  title,
  submitLabel,
  extra,
  disabled,
  busy,
  failure,
  onSubmit,
  onClose,
  children,
}: Pick<EditorProps, 'busy' | 'failure' | 'onClose'> & {
  title: string;
  submitLabel: string;
  /** 닫기와 저장 사이에 두는 버튼. */
  extra?: ReactNode;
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
      <div className="flex flex-wrap justify-end gap-2">
        <Button size="sm" variant="outline" disabled={busy} onClick={onClose}>
          닫기
        </Button>
        {extra}
        <Button size="sm" disabled={busy || disabled} onClick={onSubmit}>
          {busy ? '보내는 중…' : submitLabel}
        </Button>
      </div>
    </section>
  );
}

export function TextFields({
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
/** 저장하고 나서 언제부터 쓰이는지. 앞말에 이어 붙인다. */
export function usageNote({
  status,
  shadowed,
  grading: { blocked },
}: Pick<KnowledgeSkill, 'status' | 'shadowed' | 'grading'>): string {
  if (status !== 'ACTIVE' || shadowed) return '';
  switch (blocked) {
    case null:
      return ' 다음 답변부터 쓰입니다.';
    case 'JUDGING':
      return ' AI의 등급 판정이 끝나야 쓰입니다.';
    case 'NOT_PICKED':
      return ' 등급을 고를 때까지 쓰이지 않습니다.';
    case 'SECRET_IN_COMMON':
      return ' 모든 협업방에서 쓰이는 조직에서는 이 등급의 스킬이 쓰이지 않습니다. 다른 조직으로 옮기면 쓰입니다.';
  }
}

/** 모든 협업방에서 쓰이는 조직의 등급 안내. */
export const commonGradeNote = (names: Record<Grade, string>) =>
  `모든 협업방에서 쓰이는 조직에는 ${names.SECRET} 스킬을 둘 수 없습니다.`;
