/********************************************************
 파일명 : audit.ts (lib/knowledge)
 설 명 : 지식 감사 화면(이슈 #546)이 기록의 값을 사람 말로 바꾸는 규칙. 종류 · 동작 · 칸은 뒤 기능이 늘리므로, 모르는 값은 그대로
 보인다. 순수 함수만 둔다.
 *********************************************************/

import type {
  AuditChange,
  AuditOptions,
  AuditRevertState,
  AuditSignal,
} from '@/lib/api/knowledge-audit';
import { MARKS, markLabel } from './documents';

/** 거르기에 나오는 순서. */
export const KINDS: Readonly<Record<string, string>> = {
  INSTRUCTION: '지침',
  FOLDER: '서류철',
  SKILL: '스킬',
  MEMORY: '기억',
  GRADE: '등급',
};

const ACTIONS: Readonly<Record<string, string>> = {
  SAVED: '저장',
  RESTORED: '이전 버전으로 되돌림',
  ROLE_CHANGED: '역할 설명 변경',
  REGISTERED: '등록',
  VERSION_REPLACED: '새 버전 올림',
  AGENTS_CHANGED: '전문가 표시 변경',
  NODE_MOVED: '옮김',
  DELETED: '삭제',
  RAISED: '올림',
  LOWERED: '낮춤',
  PICKED: '고름',
  ACCEPTED: 'AI 판정을 받아들임',
  CREATED: '만듦',
  DRAFTED: '초안을 만듦',
  APPROVED: '초안을 승인함',
  REJECTED: '초안을 반려함',
  ENABLED: '다시 사용',
  DISABLED: '사용 안 함으로 바꿈',
  CONFIRMED: '확정',
  REPLACED: '다른 기억으로 대체',
  CANCELLED: '취소',
  EXPIRED: '기한이 지나 만료',
  OBJECTED: '이의 요청이 들어옴',
  OBJECTION_ACCEPTED: '이의 요청을 받아들임',
  OBJECTION_REJECTED: '이의 요청을 받아들이지 않음',
  REVIEWED: '확인함',
};

/** 스킬과 기억의 상태. */
const STATUSES: Readonly<Record<string, string>> = {
  DRAFT: '초안',
  ACTIVE: '사용 중',
  DISABLED: '사용 안 함',
  CANDIDATE: '승인 대기',
  CONFIRMED: '확정',
  REPLACED: '대체됨',
  REJECTED: '반려됨',
  CANCELLED: '취소됨',
  EXPIRED: '만료됨',
};

const SOURCES: Readonly<Record<string, string>> = {
  ETL: '문서 처리',
  SCHEDULE: '예약 작업',
  IMPORT: '설치 파일',
};

export const SIGNALS: Readonly<Record<AuditSignal, string>> = {
  WIDE_SCOPE: '범위가 넓음',
  BURST: '짧은 시간에 많이 바꿈',
  GRADE_LOWERED: '등급을 낮춤',
  WIDELY_USED: '기억이 많이 쓰임',
  OBJECTION_OPEN: '이의 요청이 열려 있음',
};

const BREAKS: Readonly<Record<string, string>> = {
  RECORD_MISSING: '기록이 빠졌음',
  RECORD_CHANGED: '기록의 내용이 바뀌었음',
  LINK_BROKEN: '앞 기록과 이어지지 않음',
  TAIL_MISMATCH: '마지막 기록이 저장된 값과 다름',
};

const REFUSALS: Readonly<
  Record<Exclude<AuditRevertState, 'AVAILABLE' | 'NONE'>, string>
> = {
  CHANGED: '그 뒤에 다시 바뀌어 되돌릴 수 없습니다.',
  PROCESSING: '문서를 처리하는 중이라 지금은 되돌릴 수 없습니다.',
  UNUSED: '처리에 실패해 쓰이지 않은 변경이라 되돌릴 것이 없습니다.',
  PREVIOUS_FAILED:
    '앞 버전을 처리하지 못했습니다. 관리 화면에서 다시 처리해 주세요.',
  PREVIOUS_UNUSED: '앞 버전이 쓰인 적이 없어 되돌릴 수 없습니다.',
  VERSION_UNKNOWN:
    '어느 버전의 등급인지 기록에 없어 되돌릴 수 없습니다. 관리 화면에서 바꿔 주세요.',
  FIRST: '처음 정한 것이라 되돌릴 앞 값이 없습니다.',
  CREATED: '처음 만든 기록은 되돌릴 수 없습니다. 관리 화면에서 삭제해 주세요.',
  DELETED: '삭제되어 되돌릴 수 없습니다.',
  DRAFT: '스킬 초안의 기록은 되돌릴 수 없습니다.',
  ROOM: '방 문서의 등급은 그 방에서 바꿉니다.',
  TOGETHER:
    '다른 기억과 함께 바뀐 기록입니다. 대체를 되돌리려면 대체된 기억의 “다른 기억으로 대체” 기록에서 되돌려 주세요.',
  OBJECTION_CLOSED:
    '기억을 취소하거나 대체하면서 닫힌 이의 요청입니다. 같은 기억의 “취소” 또는 “다른 기억으로 대체” 기록에서 되돌려 주세요.',
  REVIVED:
    '이 기억을 대체했던 기억이 취소되거나 삭제되어 다시 쓰인 기록입니다. 이 기억이 틀렸으면 [기억] 탭에서 고치거나 취소해 주세요.',
  REQUEST:
    '승인되지 않고 끝난 요청이라 되돌릴 수 없습니다. 필요하면 방에서 다시 저장을 요청해 주세요.',
  MEMORY:
    '저장, 승인, 이의 요청의 기록은 되돌릴 수 없습니다. 틀린 기억은 [기억] 탭에서 고치거나 취소해 주세요.',
  SUCCEEDED:
    '이 기억과 이어진 다른 기억이 쓰이고 있어 되돌릴 수 없습니다. 이 기억이 맞으면 [기억] 탭에서 그 기억을 고치거나 먼저 취소해 주세요.',
  NODE_CLOSED: '되돌릴 조직이 비활성이라 기억을 둘 수 없습니다.',
  UNSUPPORTED: '여기서 되돌릴 수 없는 변경입니다.',
};

const known = (names: Readonly<Record<string, string>>, value: string) =>
  Object.hasOwn(names, value) ? names[value] : value;

export const kindLabel = (kind: string) => known(KINDS, kind);
export const breakLabel = (kind: string) => known(BREAKS, kind);

/** 되돌리는 단추 대신 보일 이유. 보일 것이 없으면 null이다. */
export const revertRefusal = (state: AuditRevertState): string | null =>
  state === 'AVAILABLE' || state === 'NONE'
    ? null
    : (REFUSALS[state] ?? REFUSALS.UNSUPPORTED);

export const personName = (name: string | null) =>
  name ?? '이름을 알 수 없는 사람';
export const actorLabel = ({
  actorName,
  source,
}: Pick<AuditChange, 'actorName' | 'source'>) =>
  source === null ? personName(actorName) : `시스템(${known(SOURCES, source)})`;

export const markName = (value: string) =>
  MARKS.find((mark) => mark === value)
    ? markLabel(value as (typeof MARKS)[number])
    : value;

/** 무엇을 바꿨나. 등급은 서류철과 스킬의 것만 이름이 온다. 방 문서와 기억은 방 참여자만 볼 수 있어 종류만 보인다. */
export function targetLabel({
  kind,
  title,
  gradeOf,
}: { kind: string; title: string | null; gradeOf?: string | null }) {
  if (kind === 'GRADE')
    return title === null
      ? '방 문서의 등급'
      : `${kindLabel(gradeOf ?? 'FOLDER')} "${title}"의 등급`;
  if (title === null) return kindLabel(kind);
  return kind === 'INSTRUCTION'
    ? `${markName(title)} 지침`
    : `${kindLabel(kind)} "${title}"`;
}

export function actionLabel({
  kind,
  action,
  after,
}: Pick<AuditChange, 'kind' | 'action' | 'after'>) {
  // 새 기억을 취소하면 대체됐던 기억이 되살아난다. 버전은 없다.
  if (kind === 'MEMORY' && action === 'RESTORED') return '다시 확정';
  if (kind === 'MEMORY' && action === 'REJECTED') return '저장 요청을 반려함';
  const label = known(ACTIONS, action);
  return action === 'REVIEWED' && typeof after?.reviewedSeq === 'number'
    ? `${label}(기록 ${after.reviewedSeq}번)`
    : label;
}

/** 맨 위 조직부터 이어 쓴 이름. */
export function nodeLabel(nodes: AuditOptions['nodes'], id: string): string {
  const node = nodes.find((candidate) => candidate.id === id);
  if (!node) return '알 수 없는 조직';
  const name = node.active ? node.name : `${node.name}(비활성)`;
  return node.parentId === null
    ? name
    : `${nodeLabel(nodes, node.parentId)} › ${name}`;
}

const FIELDS: Readonly<Record<string, string>> = {
  nodeId: '조직',
  title: '제목',
  agents: '전문가 표시',
  agent: '지침 칸',
  version: '버전',
  baseVersion: '제품 기본판',
  restoredFrom: '글을 가져온 버전',
  role: '역할 설명',
  grade: '등급',
  picked: '고른 등급',
  of: '대상',
  name: '이름',
  label: '보이는 이름',
  description: '설명',
  status: '상태',
  validFrom: '유효 시작',
  validUntil: '유효 종료',
  replaces: '대체한 기억',
  replacedBy: '대신하는 기억',
  sharedWith: '함께 쓰는 기억',
  meeting: '어디서',
  withoutReplacing: '이전 기억',
  purged: '기억의 글',
  proposed: '제안한 문장',
  revertedSeq: '되돌린 기록',
};
/** 다른 말로 이미 보이거나 사람이 읽을 수 없는 칸. */
const HIDDEN = [
  'reviewedSeq',
  'textVisible',
  'objection',
  'objectionId',
  'reasonHash',
  'sharedFrom',
  'lineId',
];
/** 참과 거짓으로 남는 칸의 말. */
const FLAGS: Readonly<Record<string, readonly [yes: string, no: string]>> = {
  withoutReplacing: ['대체하지 않음', '대체함'],
  purged: ['완전히 지움', '남아 있음'],
  proposed: ['있음', '없음'],
  meeting: ['회의 기록에서', '말로 저장'],
};

function valueLabel(
  field: string,
  value: unknown,
  { nodes, gradeNames }: AuditOptions,
): string {
  if (field === 'role' && value === null) return '기본 설명';
  if (value === null) return '없음';
  if (typeof value === 'boolean' && Object.hasOwn(FLAGS, field))
    return FLAGS[field][value ? 0 : 1];
  if (typeof value === 'string')
    switch (field) {
      case 'nodeId':
        return nodeLabel(nodes, value);
      case 'agent':
        return markName(value);
      case 'baseVersion':
      case 'replaces':
      case 'replacedBy':
      case 'sharedWith':
        return value.slice(0, 8);
      case 'status':
        return known(STATUSES, value);
      case 'validFrom':
      case 'validUntil':
        return new Date(value).toLocaleString('ko-KR');
      case 'picked':
        return known(gradeNames, value);
      case 'grade':
        return value === 'PENDING' ? '판정 전' : known(gradeNames, value);
      case 'of':
        return known(
          {
            THREAD_DOCUMENT: '방 문서',
            KNOWLEDGE_DOCUMENT: '서류철',
            KNOWLEDGE_SKILL: '스킬',
          },
          value,
        );
      default:
        return value;
    }
  if (typeof value === 'number' && ['version', 'restoredFrom'].includes(field))
    return `v${value}`;
  if (field === 'revertedSeq') return `${value}번`;
  if (
    field === 'agents' &&
    Array.isArray(value) &&
    value.every((each) => typeof each === 'string')
  )
    return value.map(markName).join(' · ');
  return typeof value === 'object' ? JSON.stringify(value) : String(value);
}

/** 바뀐 칸들. 앞뒤가 같은 칸은 빼고, 한쪽에만 있으면 그쪽만 보인다. */
export function changedFields(
  { before, after }: Pick<AuditChange, 'before' | 'after'>,
  options: AuditOptions,
): { field: string; label: string }[] {
  const fields = new Set([
    ...Object.keys(before ?? {}),
    ...Object.keys(after ?? {}),
  ]);
  /** 함께 쓰기는 아무 기억도 대체하지 않는다. */
  const share = after?.sharedWith !== undefined;
  return [...fields]
    .filter((field) => !HIDDEN.includes(field))
    .filter((field) => !(share && field === 'replaces'))
    .flatMap((field) => {
      const [old, now] = [before, after].map((values) =>
        values && Object.hasOwn(values, field)
          ? share && field === 'status' && values[field] === 'REPLACED'
            ? '함께 쓰기로 함'
            : valueLabel(field, values[field], options)
          : undefined,
      );
      if (old === now) return [];
      const change = [old, now].filter((value) => value !== undefined);
      return [{ field: known(FIELDS, field), label: change.join(' → ') }];
    });
}

/**
 * 되돌리면 바뀔 칸들. 바꾼 뒤에만 있는 칸은 돌아갈 값이 없어 뺀다. 지침의 기본판도 뺀다 — 되돌린 글에는 지금 제품의 것이 적힌다.
 */
export function revertedFields(
  { before, after }: Pick<AuditChange, 'before' | 'after'>,
  options: AuditOptions,
) {
  const { baseVersion: _, ...previous } = before ?? {};
  const now = Object.entries(after ?? {}).filter(([field]) =>
    Object.hasOwn(previous, field),
  );
  return changedFields(
    { before: Object.fromEntries(now), after: previous },
    options,
  );
}
