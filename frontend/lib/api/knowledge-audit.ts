/********************************************************
 파일명 : knowledge-audit.ts (lib/api)
 설 명 : 지식 감사 화면(/admin/knowledge-audit, 이슈 #546)의 BFF 호출. 플랫폼 관리자와 지식 감사자만 부른다(아니면 403).
 [확인함]은 서버가 재전송을 가리므로 다시 보내도 하나만 남는다.
 *********************************************************/

import { knowledgePath } from './knowledge';
import { rbacDownload, rbacRequest } from './rbac-management';
import type { Grade } from './thread-documents';

export interface AuditTenants {
  /** 고칠 수도 있는 사람(플랫폼 관리자)인가. */
  manages: boolean;
  tenants: { key: string; name: string }[];
}

export interface AuditNode {
  id: string;
  parentId: string | null;
  name: string;
  active: boolean;
}

export interface AuditOptions {
  /** 꺼진 조직도 지난 기록에 나와 함께 온다. */
  nodes: AuditNode[];
  /** 기록을 남긴 사람들. 이름을 찾지 못했으면 null이다. */
  people: { id: string; name: string | null }[];
  gradeNames: Record<Grade, string>;
}

export type AuditSignal =
  | 'WIDE_SCOPE'
  | 'BURST'
  | 'GRADE_LOWERED'
  | 'WIDELY_USED'
  | 'OBJECTION_OPEN';
/**
 * 내가 [확인함]을 누를 수 있는가. OWN은 내가 한 변경, MANAGER는 글을 볼 수 있는 플랫폼 관리자만 확인하는 것(재확인할 기억), NONE은 확인
 * 기록이다.
 */
export type AuditReviewState =
  | 'REVIEWABLE'
  | 'OWN'
  | 'REVIEWED'
  | 'MANAGER'
  | 'NONE';

/** 되돌릴 수 있는가, 없으면 그 이유. NONE은 확인 기록이다. */
export type AuditRevertState =
  | 'AVAILABLE'
  | 'CHANGED'
  | 'PROCESSING'
  | 'UNUSED'
  | 'PREVIOUS_FAILED'
  | 'PREVIOUS_UNUSED'
  | 'VERSION_UNKNOWN'
  | 'FIRST'
  | 'CREATED'
  | 'DELETED'
  | 'DRAFT'
  | 'ROOM'
  | 'TOGETHER'
  | 'OBJECTION_CLOSED'
  | 'REVIVED'
  | 'REQUEST'
  | 'MEMORY'
  | 'SUCCEEDED'
  | 'NODE_CLOSED'
  | 'UNSUPPORTED'
  | 'NONE';

/** 관리 화면의 [기억] 탭에서 그 기억이 있는 보기. */
export type AuditMemoryPlace = 'WAITING' | 'CONFIRMED' | 'ENDED';

/** 기록 한 줄. 종류와 동작은 뒤 기능이 늘리므로 모르는 값이 올 수 있다. */
export interface AuditChange {
  seq: number;
  kind: string;
  /** 서류철의 제목, 지침 칸의 이름, 스킬의 보이는 이름. 방 문서와 기억, 모르는 종류는 null이다. */
  title: string | null;
  /** 등급의 기록이면 무엇의 등급인지(FOLDER, SKILL). 방 문서면 null이다. */
  gradeOf: string | null;
  nodeId: string | null;
  action: string;
  actorName: string | null;
  /** 시스템 변경의 출처. 사람이 바꿨으면 null이다. */
  source: string | null;
  /** 관리자가 서류철이나 스킬의 등급을 바꾸거나, 스킬 초안을 반려하거나, 다른 변경을 되돌리며 쓴 이유. */
  reason: string | null;
  /** 이유가 있지만 방 안의 글일 수 있어 오지 않았는가. */
  reasonHidden: boolean;
  before: Record<string, unknown> | null;
  after: Record<string, unknown> | null;
  createdAt: string;
  signals: AuditSignal[];
  reviews: { name: string | null; at: string }[];
  review: AuditReviewState;
  openable: boolean;
  revert: AuditRevertState;
  /** 기억이 아니거나 완전 삭제했으면 null이다. */
  memoryPlace: AuditMemoryPlace | null;
}

export interface AuditChanges {
  items: AuditChange[];
  /** 있으면 before로 넘겨 이어 읽는다. */
  next: number | null;
}

/** 빈 값은 거르지 않는다. */
export interface AuditFilter {
  kind: string;
  nodeId: string;
  actorId: string;
  /** 날짜(YYYY-MM-DD). 보는 사람의 시간대로 그날의 처음부터 끝까지다. */
  from: string;
  to: string;
  system: boolean;
}

export interface AuditVersion {
  version: number;
  before: boolean;
  after: boolean;
  /** 등급을 바꿀 때 쓰던 버전. */
  graded: boolean;
  current: boolean;
  /** 지침과 스킬의 글. 서류철이면 null이다. */
  text: string | null;
  file: { id: string; name: string; size: number } | null;
}
export interface AuditContent {
  deleted: boolean;
  versions: AuditVersion[];
}

export interface AuditRecheckItem {
  seq: number;
  kind: string;
  /** 기억이면 null이고 대신 memory가 있다. */
  title: string | null;
  nodeId: string | null;
  checkedAt: string;
  changedBy: string | null;
  /** 사람이 바꾼 적이 없으면 처음 들어온 출처다. */
  source: string | null;
  review: AuditReviewState;
  /** 기억의 글 대신 보일 것. uses는 쓰인 답변의 수다. */
  memory: { agents: string[]; savedAt: string; uses: number } | null;
}

export interface AuditVerification {
  running: boolean;
  /** 검사한 적이 없으면 null이다. */
  checkedAt: string | null;
  lastSeq: number;
  breakCount: number;
  breaks: { seq: number; kind: string }[];
}

const key = encodeURIComponent;
const TENANTS_PATH = '/api/platform/knowledge-audit/tenants';
const tenantPath = (tenantKey: string) => `${TENANTS_PATH}/${key(tenantKey)}`;
const changePath = (tenantKey: string, seq: number) =>
  `${tenantPath(tenantKey)}/changes/${seq}`;

/** 사이드바가 관리 메뉴를 보일지도 이것으로 정한다. 일반 사용자는 403이다. */
export const fetchAuditTenants = () => rbacRequest<AuditTenants>(TENANTS_PATH);

export const fetchAuditOptions = (tenantKey: string) =>
  rbacRequest<AuditOptions>(`${tenantPath(tenantKey)}/options`);

/** days일 뒤, 보는 사람 시간대의 자정. */
function midnight(date: string, days = 0) {
  const [year, month, day] = date.split('-').map(Number);
  return new Date(year, month - 1, day + days).toISOString();
}

export function fetchAuditChanges(
  tenantKey: string,
  filter: AuditFilter,
  attention: boolean,
  before?: number,
) {
  const query = new URLSearchParams();
  if (attention) query.set('attention', 'true');
  if (filter.kind) query.set('kind', filter.kind);
  if (filter.nodeId) query.set('nodeId', filter.nodeId);
  if (filter.actorId) query.set('actorId', filter.actorId);
  if (filter.from) query.set('from', midnight(filter.from));
  // 서버는 to를 빼고 센다. 고른 날의 끝까지 보이려면 다음 날 자정을 보낸다.
  if (filter.to) query.set('to', midnight(filter.to, 1));
  if (filter.system) query.set('system', 'true');
  if (before !== undefined) query.set('before', String(before));
  return rbacRequest<AuditChanges>(`${tenantPath(tenantKey)}/changes?${query}`);
}

export const fetchAuditContent = (tenantKey: string, seq: number) =>
  rbacRequest<AuditContent>(`${changePath(tenantKey, seq)}/content`);

export const downloadAuditOriginal = (
  tenantKey: string,
  seq: number,
  versionId: string,
) =>
  rbacDownload(
    `${changePath(tenantKey, seq)}/versions/${key(versionId)}/original`,
  );

export const reviewAuditChange = (tenantKey: string, seq: number) =>
  rbacRequest<AuditChange>(`${changePath(tenantKey, seq)}/review`, 'POST');

/** 플랫폼 관리자만 할 수 있어 감사 경로 밖에 있다. 답을 못 받아 다시 보낼 때는 같은 requestId를 쓴다. 기억은 이유를 보내지 않는다. */
export const revertAuditChange = (
  tenantKey: string,
  seq: number,
  requestId: string,
  reason?: string,
) =>
  rbacRequest<void>(
    `${knowledgePath(tenantKey)}/changes/${seq}/revert`,
    'POST',
    { requestId, reason },
  );

export const fetchAuditRecheck = (tenantKey: string) =>
  rbacRequest<{ total: number; items: AuditRecheckItem[] }>(
    `${tenantPath(tenantKey)}/recheck`,
  );

export const fetchAuditVerification = (tenantKey: string) =>
  rbacRequest<AuditVerification>(`${tenantPath(tenantKey)}/verification`);

/** 검사는 서버의 배경에서 돈다. 이미 도는 중이면 새로 돌지 않는다. */
export const startAuditVerification = (tenantKey: string) =>
  rbacRequest<AuditVerification>(
    `${tenantPath(tenantKey)}/verification`,
    'POST',
  );
