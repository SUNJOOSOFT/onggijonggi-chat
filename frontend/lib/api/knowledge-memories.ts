/********************************************************
 파일명 : knowledge-memories.ts (lib/api)
 설 명 : 기억 관리(/admin/knowledge의 [기억] 탭, 이슈 #542)의 BFF 호출. PLATFORM_ADMIN만 부른다(아니면 403).
 requestId는 재전송을 가리는 값이라, 응답을 못 받아 다시 보낼 때는 같은 값을 쓴다.
 *********************************************************/

import {
  type KnowledgeEvent,
  type KnowledgeMark,
  knowledgePath,
} from './knowledge';
import { rbacRequest } from './rbac-management';
import type { DocumentGrade, Grade } from './thread-documents';
import type { MemorySource } from './thread-memories';

export type MemoryStatus =
  | 'CANDIDATE'
  | 'CONFIRMED'
  | 'REPLACED'
  | 'REJECTED'
  | 'CANCELLED'
  | 'EXPIRED';

export interface KnowledgeMemory {
  id: string;
  nodeId: string;
  nodeName: string;
  /** 꺼진 조직이면 그 조직으로는 승인할 수 없다. */
  nodeActive: boolean;
  agents: KnowledgeMark[];
  fact: string;
  status: MemoryStatus;
  /** 지금 답변에 쓰일 수 있다. 대체됐어도 endsAt까지는 쓰인다. */
  usable: boolean;
  /** 반려한 이유. */
  reason: string | null;
  userName: string | null;
  createdAt: string;
  approvedAt: string | null;
  startsAt: string;
  /** 새 기억으로 대체돼 쓰이지 않게 되는 때. */
  endsAt: string | null;
  expiresAt: string | null;
  /** 승인 기한이 7일 안이다. */
  expiring: boolean;
  /** 대체했거나 대체하려는 이전 기억이 있다. */
  replaces: boolean;
  /** 이전 기억의 문장. 완전 삭제됐으면 null이다. */
  previousFact: string | null;
  /** 이전 기억이 아직 쓰이면 그 조직. 같은 조직으로 확정해야 대체된다. */
  previousNodeId: string | null;
  /** 승인해서 이전 기억을 대체하면 이 기억을 쓸 전문가. 이전 기억이 없으면 null이다. */
  together: KnowledgeMark[] | null;
  /** 이전 기억을 대체하지 않고 agents도 함께 쓰게 해 달라는 요청이다. 승인되면 이전 기억을 together가 쓰고 이 기억은 끝난다. */
  share: boolean;
  /** 취소하면 이전 기억이 다시 쓰인다. */
  revives: boolean;
  /** 쓰인 답변 수. */
  uses: number;
  lastUsedAt: string | null;
  /** 저장할 때 정해져 바뀌지 않는 보안 등급. 등급이 생기기 전에 저장했으면 null이다. */
  grade: Grade | null;
}

export interface KnowledgeObjection {
  id: string;
  memory: KnowledgeMemory;
  /** 틀린 이유. 고칠 문장이 다른 곳에서 완전 삭제됐으면 null이다. */
  reason: string | null;
  /** 고칠 문장. 적지 않았으면 null이다. */
  proposed: string | null;
  userName: string | null;
  createdAt: string;
}

export interface WaitingMemories {
  candidates: KnowledgeMemory[];
  objections: KnowledgeObjection[];
}

export interface MemoryCounts {
  /** 승인 대기와 열린 이의 요청. */
  waiting: number;
  /** 조직에 바로 붙어 쓰이는 기억 수. 없는 조직은 빠진다. */
  nodes: Record<string, number>;
}

export interface SourceMessage {
  userName: string | null;
  /** 답한 전문가. 사람이 쓴 글이면 null이고, 기본 AI면 ai다. */
  agent: string | null;
  content: string;
  createdAt: string;
  /** 기억해 달라고 한 글이다. 회의 기록에서 왔으면 그것을 정한 글이고, 직접 쓴 것이면 회의록을 부탁한 글이다. */
  origin: boolean;
}

export interface MemoryOriginal {
  deleted: boolean;
  /** 회의 기록에서 보낸 기억이면 회의에서 나온 글인지, 사람이 회의 기록에 직접 쓴 것인지. 아니면 null이다. */
  meeting?: 'DISCUSSED' | 'WRITTEN' | null;
  messages: SourceMessage[];
}

/** checked가 false면 끝까지 확인하지 못했다. 비었어도 없다는 뜻이 아니다. */
export interface SimilarMemories {
  checked: boolean;
  memories: KnowledgeMemory[];
}
export interface RelatedDocuments {
  checked: boolean;
  documents: {
    documentId: string;
    title: string;
    version: number;
    nodeName: string;
    loc: string | null;
    content: string;
  }[];
}

/** 기억의 등급이 어디서 왔는지. 저장하기 전에 그 답변이 본 것이다. */
export interface MemoryGrounds {
  documents: {
    kind: 'THREAD_DOCUMENT' | 'KNOWLEDGE_DOCUMENT';
    /** 삭제된 문서면 null이다. */
    title: string | null;
    /** 저장할 때의 등급. */
    saved: DocumentGrade;
    /** 지금 등급. 알 수 없으면 null이다. */
    now: DocumentGrade | null;
  }[];
  /** 이름을 보일 수 없거나 등급만 세는 것. grade는 저장할 때의 등급 가운데 가장 높은 것이다. */
  others: {
    kind: 'HIDDEN_DOCUMENT' | 'MEMORY' | 'SKILL';
    count: number;
    grade: DocumentGrade;
    /** 지금 등급 가운데 가장 높은 것. HIDDEN_DOCUMENT에만 있다. */
    now: DocumentGrade | null;
  }[];
  /** 기억의 등급이 위에 적힌 것들의 저장할 때 등급보다 높은가. 어느 것 때문인지는 모른다. */
  raised: boolean;
}

export interface MemoryUses {
  /** 모두 센 수. answers에는 최근 것만 있다. */
  total: number;
  answers: (Omit<MemorySource, 'requester'> & {
    usedAt: string;
    agent: string | null;
  })[];
}

/** 기억의 변경 기록. before·after에는 바뀐 속성만 있고 문장은 없다. */
export type MemoryEvent = Omit<KnowledgeEvent, 'before' | 'after'> & {
  before: MemoryEventValues | null;
  after: MemoryEventValues | null;
};
export interface MemoryEventValues {
  status?: MemoryStatus;
  nodeId?: string;
  replaces?: string;
  withoutReplacing?: boolean;
  /** 함께 쓰기로 승인된 요청이면 함께 쓰는 기억. */
  sharedWith?: string;
  grade?: Grade;
  /** 이 기억을 쓰는 전문가. */
  agents?: KnowledgeMark[];
  /** 지식 감사 화면에서 되돌린 기록의 순번(이슈 #546). */
  revertedSeq?: number;
  /** 회의 기록에서 보냈다. */
  meeting?: boolean;
}

export interface MemoryHistory {
  /** 대체로 이어진 기억. 오래된 것부터다. */
  lineage: {
    id: string;
    agents: KnowledgeMark[];
    fact: string | null;
    status: MemoryStatus;
    usable: boolean;
    startsAt: string;
    endsAt: string | null;
    expiresAt: string | null;
  }[];
  events: MemoryEvent[];
}

const key = encodeURIComponent;
const memoriesPath = (tenantKey: string) =>
  `${knowledgePath(tenantKey)}/memories`;
const memoryPath = (tenantKey: string, id: string) =>
  `${memoriesPath(tenantKey)}/${key(id)}`;

export const listConfirmedMemories = (tenantKey: string, nodeId: string) =>
  rbacRequest<KnowledgeMemory[]>(
    `${memoriesPath(tenantKey)}?nodeId=${key(nodeId)}`,
  );
export const countMemories = (tenantKey: string) =>
  rbacRequest<MemoryCounts>(`${memoriesPath(tenantKey)}/counts`);
export const listWaitingMemories = (tenantKey: string) =>
  rbacRequest<WaitingMemories>(`${memoriesPath(tenantKey)}/waiting`);
export const listStaleMemories = (tenantKey: string) =>
  rbacRequest<KnowledgeMemory[]>(`${memoriesPath(tenantKey)}/stale`);
/** before 다음부터 한 쪽을 읽는다. */
export const listEndedMemories = (tenantKey: string, before?: string) =>
  rbacRequest<KnowledgeMemory[]>(
    `${memoriesPath(tenantKey)}/ended${before ? `?before=${key(before)}` : ''}`,
  );

export const readMemorySource = (tenantKey: string, id: string) =>
  rbacRequest<MemoryOriginal>(`${memoryPath(tenantKey, id)}/source`);
export const listSimilarMemories = (tenantKey: string, id: string) =>
  rbacRequest<SimilarMemories>(`${memoryPath(tenantKey, id)}/similar`);
export const listRelatedDocuments = (tenantKey: string, id: string) =>
  rbacRequest<RelatedDocuments>(`${memoryPath(tenantKey, id)}/documents`);
export const listMemoryGrounds = (tenantKey: string, id: string) =>
  rbacRequest<MemoryGrounds>(`${memoryPath(tenantKey, id)}/grounds`);
export const listMemoryUses = (tenantKey: string, id: string) =>
  rbacRequest<MemoryUses>(`${memoryPath(tenantKey, id)}/uses`);
export const listMemoryHistory = (tenantKey: string, id: string) =>
  rbacRequest<MemoryHistory>(`${memoryPath(tenantKey, id)}/history`);

/** fact와 nodeId는 고치거나 옮겨 승인할 때만 넣는다. */
export interface MemoryApproval {
  fact: string | null;
  nodeId: string | null;
  /** 대체하려던 기억이 이미 끝난 것을 알고 확정한다. */
  withoutReplacing: boolean;
  /** 보고 있던 전문가. 그사이 바뀌었으면 거절된다. */
  expectedAgents: KnowledgeMark[];
}
export const approveMemory = (
  tenantKey: string,
  id: string,
  requestId: string,
  approval: MemoryApproval,
) =>
  rbacRequest<void>(`${memoryPath(tenantKey, id)}/approve`, 'POST', {
    requestId,
    ...approval,
  });

export const rejectMemory = (
  tenantKey: string,
  id: string,
  requestId: string,
  reason: string,
) =>
  rbacRequest<void>(`${memoryPath(tenantKey, id)}/reject`, 'POST', {
    requestId,
    reason,
  });

/** 고친 문장의 새 기억으로 바꾼다. objectionId는 보고 처리하는 이의 요청이다. 그사이 다른 조직으로 옮겨졌으면 거절된다. */
export const replaceMemory = (
  tenantKey: string,
  id: string,
  requestId: string,
  expectedNodeId: string,
  fact: string,
  objectionId: string | null,
) =>
  rbacRequest<void>(`${memoryPath(tenantKey, id)}/replace`, 'POST', {
    requestId,
    expectedNodeId,
    fact,
    objectionId,
  });

export const cancelMemory = (
  tenantKey: string,
  id: string,
  requestId: string,
  expectedNodeId: string,
  objectionId: string | null,
) =>
  rbacRequest<void>(`${memoryPath(tenantKey, id)}/cancel`, 'POST', {
    requestId,
    expectedNodeId,
    objectionId,
  });

export const moveMemory = (
  tenantKey: string,
  id: string,
  requestId: string,
  nodeId: string,
  expectedNodeId: string,
) =>
  rbacRequest<void>(`${memoryPath(tenantKey, id)}/node`, 'PUT', {
    requestId,
    nodeId,
    expectedNodeId,
  });

/** 이 기억을 쓰는 전문가를 바꾼다. expectedAgents는 보고 있던 전문가다. */
export const changeMemoryAgents = (
  tenantKey: string,
  id: string,
  requestId: string,
  expectedAgents: readonly KnowledgeMark[],
  agents: readonly KnowledgeMark[],
) =>
  rbacRequest<void>(`${memoryPath(tenantKey, id)}/agents`, 'PUT', {
    requestId,
    expectedAgents,
    agents,
  });

/** 문장까지 지운다. 되돌릴 수 없다. */
export const purgeMemory = (
  tenantKey: string,
  id: string,
  requestId: string,
  expectedStatus: MemoryStatus,
) =>
  rbacRequest<void>(`${memoryPath(tenantKey, id)}/purge`, 'POST', {
    requestId,
    expectedStatus,
  });

export const rejectObjection = (
  tenantKey: string,
  objectionId: string,
  requestId: string,
  reason: string,
) =>
  rbacRequest<void>(
    `${memoriesPath(tenantKey)}/objections/${key(objectionId)}/reject`,
    'POST',
    { requestId, reason },
  );
