/********************************************************
 파일명 : knowledge-skills.ts (lib/api)
 설 명 : 조직 스킬 관리(/admin/knowledge의 [스킬] 탭, 이슈 #540)의 BFF 호출. PLATFORM_ADMIN만 부른다(아니면 403).
 requestId는 재전송을 가리는 값이라, 응답을 못 받아 다시 보낼 때는 같은 값을 쓴다.
 *********************************************************/

import {
  type KnowledgeAttention,
  type KnowledgeEvent,
  type KnowledgeGradeChange,
  type KnowledgeGrading,
  type KnowledgeMark,
  knowledgePath,
} from './knowledge';
import { rbacRequest } from './rbac-management';
import type { Grade } from './thread-documents';

/** 관리자가 고치는 글. */
export interface SkillText {
  /** 화면과 AI에게 보이는 이름. */
  label: string;
  /** AI가 언제 쓸지 고르는 근거. 한 줄이다. */
  description: string;
  body: string;
}

export interface KnowledgeSkill extends SkillText {
  id: string;
  nodeId: string;
  /** AI가 스킬을 부르는 이름. 만든 뒤에는 바뀌지 않는다. */
  name: string;
  agents: KnowledgeMark[];
  /** 초안(DRAFT)은 조직의 목록에 없고 fetchSkillReview가 회사 전체에서 모아 준다. */
  status: 'ACTIVE' | 'DISABLED' | 'DRAFT';
  /** 제품 기본 스킬과 이름이 같아 쓰이지 않는다. */
  shadowed: boolean;
  /** 보안 등급. blocked가 있으면 사용 중이어도 답변에 쓰이지 않는다. */
  grading: KnowledgeGrading;
  version: number;
  updatedAt: string;
}

/** 글자 수 상한. 본문의 상한은 배포마다 다를 수 있다. */
export interface SkillLimits {
  nameMaxLength: number;
  labelMaxLength: number;
  descriptionMaxLength: number;
  bodyMaxLength: number;
}

export interface KnowledgeSkills extends SkillLimits {
  skills: KnowledgeSkill[];
}

export interface SkillVersion extends SkillText {
  version: number;
  /** 되돌리기로 만든 버전이면 글을 가져온 버전. */
  restoredFrom: number | null;
  userName: string | null;
  createdAt: string;
}

/** 회사 전체에서 관리자가 볼 것. */
export interface SkillReview {
  /** 승인을 기다리는 초안. 오래된 것부터다. */
  drafts: SkillDraftItem[];
  /** 등급을 확인할 스킬. */
  attention: SkillAttention[];
}

export interface SkillDraftItem {
  id: string;
  nodeId: string;
  nodeName: string;
  /** 조직이 꺼졌으면 다른 조직으로 옮겨야 승인할 수 있다. */
  nodeActive: boolean;
  label: string;
  createdAt: string;
}

export interface SkillAttention {
  skillId: string;
  nodeId: string;
  label: string;
  kind: KnowledgeAttention['kind'];
}

export interface SkillDraftDetail {
  skill: KnowledgeSkill;
  nodeName: string;
  /** SkillDraftItem과 같다. 목록을 읽은 뒤에 옮겨졌거나 꺼졌을 수 있어 여기 것을 쓴다. */
  nodeActive: boolean;
  /** 초안을 만든 답변이 본 자료의 등급. 추천일 뿐이다. */
  suggestedGrade: Grade | null;
  /** 초안이 나온 방. 보는 관리자가 들어갈 수 있는 방일 때만 title이 있다. */
  room: { state: 'VISIBLE' | 'HIDDEN' | 'DELETED'; title: string | null };
  /** 초안을 부탁한 사람. 이름을 찾지 못했으면 null이다. */
  userName: string | null;
  createdAt: string;
}

/** 재전송 식별자와, 관리자가 보고 고친 버전. */
interface VersionedRequest {
  requestId: string;
  expectedVersion: number;
}

const key = encodeURIComponent;
const skillsPath = (tenantKey: string) => `${knowledgePath(tenantKey)}/skills`;
const skillPath = (tenantKey: string, id: string) =>
  `${skillsPath(tenantKey)}/${key(id)}`;

export const listKnowledgeSkills = (tenantKey: string, nodeId: string) =>
  rbacRequest<KnowledgeSkills>(
    `${skillsPath(tenantKey)}?nodeId=${key(nodeId)}`,
  );

export const fetchSkillReview = (tenantKey: string) =>
  rbacRequest<SkillReview>(`${skillsPath(tenantKey)}/review`);

export const fetchSkillDraft = (tenantKey: string, id: string) =>
  rbacRequest<SkillDraftDetail>(`${skillPath(tenantKey, id)}/draft`);

/** 고친 글과 고른 등급을 함께 저장하고 바로 쓴다. 초안이 expectedNodeId에 없으면 서버가 거절한다. */
export const approveSkillDraft = (
  tenantKey: string,
  id: string,
  values: VersionedRequest &
    SkillText & { expectedNodeId: string; grade: Grade },
) =>
  rbacRequest<KnowledgeSkill>(
    `${skillPath(tenantKey, id)}/approve`,
    'POST',
    values,
  );

export const rejectSkillDraft = (
  tenantKey: string,
  id: string,
  requestId: string,
  reason: string,
) =>
  rbacRequest<void>(`${skillPath(tenantKey, id)}/reject`, 'POST', {
    requestId,
    reason,
  });

/** version은 관리자가 보고 있던 버전이다. */
export const changeSkillGrade = (
  tenantKey: string,
  id: string,
  requestId: string,
  change: Omit<KnowledgeGradeChange, 'versionId'> & { version: number },
) =>
  rbacRequest<KnowledgeSkill>(`${skillPath(tenantKey, id)}/grade`, 'PUT', {
    requestId,
    ...change,
  });

/** name을 비우면 서버가 만든다. */
export const createKnowledgeSkill = (
  tenantKey: string,
  values: SkillText & {
    requestId: string;
    nodeId: string;
    name: string;
    agents: KnowledgeMark[];
    grade: Grade;
  },
) => rbacRequest<KnowledgeSkill>(skillsPath(tenantKey), 'POST', values);

/** 저장하거나 되돌려 만든 버전과, 저장한 뒤의 스킬. 그사이 옮겨졌거나 판정이 달라졌을 수 있어 알릴 말은 skill로 정한다. */
export interface SavedSkill {
  version: number;
  skill: KnowledgeSkill;
}

export const saveKnowledgeSkill = (
  tenantKey: string,
  id: string,
  values: VersionedRequest & SkillText,
) =>
  rbacRequest<SavedSkill>(`${skillPath(tenantKey, id)}/content`, 'PUT', values);

/** version의 글로 새 버전을 만든다. */
export const restoreKnowledgeSkill = (
  tenantKey: string,
  id: string,
  values: VersionedRequest & { version: number },
) =>
  rbacRequest<SavedSkill>(
    `${skillPath(tenantKey, id)}/restore`,
    'POST',
    values,
  );

export const changeSkillAgents = (
  tenantKey: string,
  id: string,
  requestId: string,
  agents: KnowledgeMark[],
) =>
  rbacRequest<KnowledgeSkill>(`${skillPath(tenantKey, id)}/agents`, 'PUT', {
    requestId,
    agents,
  });

/** expectedStatus를 주면 지금도 그 상태일 때만 옮긴다. */
export const moveKnowledgeSkill = (
  tenantKey: string,
  id: string,
  requestId: string,
  nodeId: string,
  expectedStatus?: KnowledgeSkill['status'],
) =>
  rbacRequest<KnowledgeSkill>(`${skillPath(tenantKey, id)}/node`, 'PUT', {
    requestId,
    nodeId,
    expectedStatus,
  });

export const setKnowledgeSkillEnabled = (
  tenantKey: string,
  id: string,
  requestId: string,
  enabled: boolean,
) =>
  rbacRequest<KnowledgeSkill>(`${skillPath(tenantKey, id)}/enabled`, 'PUT', {
    requestId,
    enabled,
  });

export const deleteKnowledgeSkill = (
  tenantKey: string,
  id: string,
  requestId: string,
) =>
  rbacRequest<void>(
    `${skillPath(tenantKey, id)}?requestId=${key(requestId)}`,
    'DELETE',
  );

export const listSkillVersions = (tenantKey: string, id: string) =>
  rbacRequest<SkillVersion[]>(`${skillPath(tenantKey, id)}/versions`);

export const listSkillHistory = (tenantKey: string, id: string) =>
  rbacRequest<KnowledgeEvent[]>(`${skillPath(tenantKey, id)}/history`);
