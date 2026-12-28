/********************************************************
 파일명 : agents.ts (lib/api)
 설 명 : AI 전문가의 회사 지침 관리(/admin/knowledge의 [지침] 탭, 이슈 #535)와 역할 설명 조회의 BFF 호출. 관리 API는 PLATFORM_ADMIN만 부르고
 (아니면 403), 역할 설명은 로그인한 사람 누구나 자기 회사 것을 읽는다. 저장·되돌리기는 requestId로 재전송을 가린다.
 *********************************************************/

import type { AgentKey } from '@/lib/collab/agents';
import { rbacRequest } from './rbac-management';

export interface AgentTenant {
  key: string;
  name: string;
}

/** 지침 칸 하나. version이 0이면 저장한 적이 없다. */
export interface InstructionSlot {
  key: 'common' | AgentKey;
  content: string;
  version: number;
  /** 저장한 사람의 이름. 이름을 찾지 못했으면 null이다. */
  savedBy: string | null;
  /** 설치 파일에서 들여온 글인지. */
  imported: boolean;
  savedAt: string | null;
  /** 저장한 뒤에 제품 기본판이 바뀌었는지. */
  baseChanged: boolean;
  /** 바꾼 역할 설명. null이면 defaultRole이 보인다. 공통 칸은 둘 다 null이다. */
  role: string | null;
  defaultRole: string | null;
}

export interface AgentInstructionsOverview {
  maxLength: number;
  roleMaxLength: number;
  slots: InstructionSlot[];
}

export interface InstructionVersion {
  version: number;
  content: string;
  savedBy: string | null;
  imported: boolean;
  savedAt: string;
  /** 되돌리기로 만든 버전이면 글을 가져온 버전. */
  restoredFrom: number | null;
}

/** 저장·되돌리기 한 번. 응답을 못 받아 다시 보낼 때는 같은 값을 그대로 쓴다. */
export interface InstructionRequest {
  requestId: string;
  /** 보고 고친 버전. 서버의 지금 버전과 다르면 409다. */
  expectedVersion: number;
}

const TENANTS_PATH = '/api/platform/agents/tenants';
const tenantPath = (tenantKey: string) =>
  `${TENANTS_PATH}/${encodeURIComponent(tenantKey)}`;

/** 플랫폼 관리자만 읽을 수 있고 권한 기능이 꺼진 배포에도 있어, 사이드바가 관리 메뉴를 보일지도 이것으로 정한다(이슈 #538). */
export const listAgentTenants = () => rbacRequest<AgentTenant[]>(TENANTS_PATH);

export const fetchAgentInstructions = (tenantKey: string) =>
  rbacRequest<AgentInstructionsOverview>(tenantPath(tenantKey));

export const fetchInstructionVersions = (tenantKey: string, slot: string) =>
  rbacRequest<InstructionVersion[]>(
    `${tenantPath(tenantKey)}/${slot}/instruction/versions`,
  );

export const saveInstruction = (
  tenantKey: string,
  slot: string,
  request: InstructionRequest,
  content: string,
) =>
  rbacRequest<{ version: number }>(
    `${tenantPath(tenantKey)}/${slot}/instruction`,
    'PUT',
    { ...request, content },
  );

export const restoreInstruction = (
  tenantKey: string,
  slot: string,
  request: InstructionRequest,
  version: number,
) =>
  rbacRequest<{ version: number }>(
    `${tenantPath(tenantKey)}/${slot}/instruction/restore`,
    'POST',
    { ...request, version },
  );

/** 빈 글이면 기본 설명으로 돌아간다. */
export const saveAgentRole = (
  tenantKey: string,
  slot: string,
  requestId: string,
  role: string,
) =>
  rbacRequest<void>(`${tenantPath(tenantKey)}/${slot}/role`, 'PUT', {
    requestId,
    role,
  });

/** 내 회사가 바꾼 역할 설명. 바꾸지 않은 전문가는 빠진다. */
export const fetchAgentRoles = () =>
  rbacRequest<{ key: string; role: string }[]>('/api/chat/agents');
