/********************************************************
 파일명 : knowledge.ts (lib/api)
 설 명 : 서류철 관리(/admin/knowledge의 [서류철] 탭, 이슈 #538)의 BFF 호출. PLATFORM_ADMIN만 부른다(아니면 403).
 requestId는 재전송을 가리는 값이라, 응답을 못 받아 다시 보낼 때는 같은 값을 쓴다.
 *********************************************************/

import type { AgentKey } from '@/lib/collab/agents';
import { rbacRequest } from './rbac-management';

/** 전문가 표시. common은 모든 답변에 쓰인다. */
export type KnowledgeMark = 'common' | AgentKey;

export interface KnowledgeNode {
  id: string;
  /** 맨 위에 보일 조직이면 null이다. */
  parentId: string | null;
  name: string;
  /** 여기 붙은 서류철은 모든 협업방에서 쓰인다. */
  common: boolean;
  /** 이 조직에 바로 붙은 서류철 수. 하위 조직의 것은 세지 않는다. */
  documentCount: number;
  /** 이 조직에 바로 붙은 스킬 수. 사용 안 함인 것도 센다. */
  skillCount: number;
}

export interface KnowledgeNodes {
  maxFileBytes: number;
  nodes: KnowledgeNode[];
}

export interface KnowledgeVersion {
  id: string;
  seq: number;
  fileName: string;
  fileSize: number;
  status: 'PROCESSING' | 'READY' | 'FAILED' | 'CANCELLED';
  /** 마지막 처리가 실패한 이유(코드). 쓰고 있는 버전은 다시 처리하다 실패해도 READY다. */
  error: string | null;
  /** 버전 목록에만 있다. 이름을 찾지 못했으면 null이다. */
  userName: string | null;
  createdAt: string;
}

export interface KnowledgeDocument {
  id: string;
  nodeId: string;
  title: string;
  agents: KnowledgeMark[];
  /** AI가 지금 버전에 붙인 카테고리. 아직 붙이지 않았거나 태깅을 끈 배포면 null이다. */
  category: string | null;
  /** 지금 쓰는 버전. 첫 처리가 끝나기 전에는 null이다. */
  current: KnowledgeVersion | null;
  /** 가장 최근에 올린 버전. */
  latest: KnowledgeVersion;
  createdAt: string;
  updatedAt: string;
}

/** 서류철이나 스킬의 변경 기록 한 줄. before·after에는 바뀐 속성만 있다. */
export interface KnowledgeEvent {
  seq: number;
  action: string;
  actorName: string | null;
  before: KnowledgeEventValues | null;
  after: KnowledgeEventValues | null;
  createdAt: string;
}
export interface KnowledgeEventValues {
  nodeId?: string;
  title?: string;
  agents?: KnowledgeMark[];
  version?: number;
  restoredFrom?: number;
}

const key = encodeURIComponent;
export const knowledgePath = (tenantKey: string) =>
  `/api/platform/knowledge/tenants/${key(tenantKey)}`;
const documentPath = (tenantKey: string, id: string) =>
  `${knowledgePath(tenantKey)}/documents/${key(id)}`;

/** 서버는 meta 조각을 JSON으로 읽는다. 문자열로 넣으면 형식이 없어 거절된다. */
function upload(meta: unknown, file: File) {
  const body = new FormData();
  body.append(
    'meta',
    new Blob([JSON.stringify(meta)], { type: 'application/json' }),
  );
  body.append('file', file);
  return body;
}

export const fetchKnowledgeNodes = (tenantKey: string) =>
  rbacRequest<KnowledgeNodes>(`${knowledgePath(tenantKey)}/nodes`);

export const listKnowledgeDocuments = (tenantKey: string, nodeId: string) =>
  rbacRequest<KnowledgeDocument[]>(
    `${knowledgePath(tenantKey)}/documents?nodeId=${key(nodeId)}`,
  );

export const registerKnowledgeDocument = (
  tenantKey: string,
  meta: {
    requestId: string;
    nodeId: string;
    title: string;
    agents: KnowledgeMark[];
  },
  file: File,
) =>
  rbacRequest<KnowledgeDocument>(
    `${knowledgePath(tenantKey)}/documents`,
    'POST',
    upload(meta, file),
  );

export const replaceKnowledgeDocument = (
  tenantKey: string,
  id: string,
  requestId: string,
  file: File,
) =>
  rbacRequest<KnowledgeDocument>(
    `${documentPath(tenantKey, id)}/versions`,
    'POST',
    upload({ requestId }, file),
  );

/** 보관된 원본으로 다시 처리한다. 두 번 보내면 두 번째는 처리 중이라 거절된다. */
export const reprocessKnowledgeVersion = (
  tenantKey: string,
  id: string,
  versionId: string,
) =>
  rbacRequest<void>(
    `${documentPath(tenantKey, id)}/versions/${key(versionId)}/reprocess`,
    'POST',
  );

export const changeKnowledgeAgents = (
  tenantKey: string,
  id: string,
  requestId: string,
  agents: KnowledgeMark[],
) =>
  rbacRequest<KnowledgeDocument>(
    `${documentPath(tenantKey, id)}/agents`,
    'PUT',
    { requestId, agents },
  );

export const moveKnowledgeDocument = (
  tenantKey: string,
  id: string,
  requestId: string,
  nodeId: string,
) =>
  rbacRequest<KnowledgeDocument>(`${documentPath(tenantKey, id)}/node`, 'PUT', {
    requestId,
    nodeId,
  });

export const deleteKnowledgeDocument = (
  tenantKey: string,
  id: string,
  requestId: string,
) =>
  rbacRequest<void>(
    `${documentPath(tenantKey, id)}?requestId=${key(requestId)}`,
    'DELETE',
  );

export const listKnowledgeVersions = (tenantKey: string, id: string) =>
  rbacRequest<KnowledgeVersion[]>(`${documentPath(tenantKey, id)}/versions`);

export const listKnowledgeHistory = (tenantKey: string, id: string) =>
  rbacRequest<KnowledgeEvent[]>(`${documentPath(tenantKey, id)}/history`);
