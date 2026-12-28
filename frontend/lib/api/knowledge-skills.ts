/********************************************************
 파일명 : knowledge-skills.ts (lib/api)
 설 명 : 조직 스킬 관리(/admin/knowledge의 [스킬] 탭, 이슈 #540)의 BFF 호출. PLATFORM_ADMIN만 부른다(아니면 403).
 requestId는 재전송을 가리는 값이라, 응답을 못 받아 다시 보낼 때는 같은 값을 쓴다.
 *********************************************************/

import {
  type KnowledgeEvent,
  type KnowledgeMark,
  knowledgePath,
} from './knowledge';
import { rbacRequest } from './rbac-management';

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
  /** 초안(DRAFT)은 아직 만드는 길이 없다. */
  status: 'ACTIVE' | 'DISABLED' | 'DRAFT';
  /** 제품 기본 스킬과 이름이 같아 쓰이지 않는다. */
  shadowed: boolean;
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

/** name을 비우면 서버가 만든다. */
export const createKnowledgeSkill = (
  tenantKey: string,
  values: SkillText & {
    requestId: string;
    nodeId: string;
    name: string;
    agents: KnowledgeMark[];
  },
) => rbacRequest<KnowledgeSkill>(skillsPath(tenantKey), 'POST', values);

export const saveKnowledgeSkill = (
  tenantKey: string,
  id: string,
  values: VersionedRequest & SkillText,
) =>
  rbacRequest<{ version: number }>(
    `${skillPath(tenantKey, id)}/content`,
    'PUT',
    values,
  );

/** version의 글로 새 버전을 만든다. */
export const restoreKnowledgeSkill = (
  tenantKey: string,
  id: string,
  values: VersionedRequest & { version: number },
) =>
  rbacRequest<{ version: number }>(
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

export const moveKnowledgeSkill = (
  tenantKey: string,
  id: string,
  requestId: string,
  nodeId: string,
) =>
  rbacRequest<KnowledgeSkill>(`${skillPath(tenantKey, id)}/node`, 'PUT', {
    requestId,
    nodeId,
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
