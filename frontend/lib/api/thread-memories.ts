/********************************************************
 파일명 : thread-memories.ts (lib/api)
 설 명 : 협업방에서 AI가 저장한 기억을 취소하고 출처를 읽거나(이슈 #541), 방에서 쓰이는 기억을 보고 틀렸다고 알리는(이슈 #542) REST
 클라이언트. 저장은 AI 도구로만 하고, 저장하거나 쓴 내용은 답변(WS·이력)에 실려 온다.
 *********************************************************/

import { bffUrl } from './config';
import { friendlyMessageForCode, parseErrorEnvelope } from './errors';
import { authFetch } from './http';
import type { KnowledgeMark } from './knowledge';
import type { SavedMemory } from '@/lib/transport/frames';

/** 기억이 나온 방. 볼 수 없는 방이면 제목과 id가 오지 않는다. */
export interface MemorySource {
  requester: string | null;
  roomState: 'VISIBLE' | 'HIDDEN' | 'DELETED';
  threadId: string | null;
  title: string | null;
}

/**
 * 기억을 취소한다. requestId는 재시도에도 그대로 쓴다. expectedStatus는 보고 있던 상태라, 그사이 달라졌으면 거절된다. 실패하면 사용자
 * 문구를 담은 Error를 던진다.
 */
export async function cancelThreadMemory(
  threadId: string,
  memoryId: string,
  requestId: string,
  expectedStatus: string,
): Promise<void> {
  await request(
    `${memoryPath(threadId, memoryId)}/cancel`,
    post({ requestId, expectedStatus }),
    '기억을 취소하지 못했어요. 잠시 후 다시 시도해 주세요.',
  );
}

/** 이 방의 답변에 쓰인 기억을 누가 어느 방에서 남겼는지 읽는다. 실패하면 사용자 문구를 담은 Error를 던진다. */
export async function fetchMemorySource(
  threadId: string,
  memoryId: string,
): Promise<MemorySource> {
  const response = await request(
    `${memoryPath(threadId, memoryId)}/source`,
    undefined,
    '누가 남겼는지 불러오지 못했어요.',
  );
  return response.json() as Promise<MemorySource>;
}

/** 이 방의 답변에 쓰일 수 있는 기억. */
export interface RoomMemory {
  id: string;
  /** 바꿀 때 보고 있던 조직으로 다시 보낸다. */
  nodeId: string;
  agents: KnowledgeMark[];
  nodeName: string;
  fact: string;
  savedOn: string;
  /** 아직 시작하지 않은 사실의 적용 시작일. */
  startsOn: string | null;
  /** 새 기억으로 대체돼 이날부터 쓰이지 않는다. */
  endsOn: string | null;
  /** 바꿀 때 보고 있던 상태로 다시 보낸다. */
  status: string;
  /**
   * 틀렸다고 할 때 바로 바꾸는가(DIRECT), 바로 거둘 수만 있고 고치려면 이의 요청을 남기는가(WITHDRAW, 기밀로 다루는 기억), 이의 요청만 남기는가(OBJECT).
   * 바꿀 수 없으면 null이다.
   */
  action: 'DIRECT' | 'WITHDRAW' | 'OBJECT' | null;
  /** 더 쓰지 않으면 다시 쓰이는 이전 기억의 문장. 바로 거둘 수 있을 때만 온다. */
  revives: string | null;
  /** 내가 남긴 이의 요청이 처리를 기다린다. */
  objected: boolean;
}

/** 내가 이 방에서 저장을 요청한 기억. fact가 null이면 완전히 삭제된 것이다. */
export interface MemoryRequest {
  id: string;
  agents: KnowledgeMark[];
  nodeName: string;
  fact: string | null;
  status: string;
  reason: string | null;
  savedOn: string;
  expiresOn: string | null;
  /** 승인되면 지금 쓰이는 이전 기억을 대체한다. 그 기억을 쓰던 전문가는 이어서 쓴다. */
  replaces: boolean;
  /** 있던 기억을 함께 쓰게 해 달라는 요청이다. agents는 더할 전문가다. */
  share: boolean;
}

/** 내가 이 방에서 남긴 이의 요청. */
export interface MemoryObjection {
  id: string;
  fact: string | null;
  reason: string | null;
  proposed: string | null;
  status: 'OPEN' | 'ACCEPTED' | 'REJECTED';
  answer: string | null;
  savedOn: string;
}

export interface RoomMemories {
  /** 이 방에서 기억을 남길 수 있다. */
  savable: boolean;
  memories: RoomMemory[];
  requests: MemoryRequest[];
  objections: MemoryObjection[];
}

/** 방에서 쓰이는 기억과 내가 남긴 요청을 읽는다. 실패하면 사용자 문구를 담은 Error를 던진다. */
export async function fetchRoomMemories(
  threadId: string,
): Promise<RoomMemories> {
  const response = await request(
    `/api/threads/${encodeURIComponent(threadId)}/memories`,
    undefined,
    '기억을 불러오지 못했어요.',
  );
  return response.json() as Promise<RoomMemories>;
}

/** 틀린 기억을 바로 거두거나(fact가 null) 그 문장으로 바꾼다. memory는 보고 있던 것이라, 그사이 상태나 조직, 권한이 달라졌으면 거절된다. */
export async function correctThreadMemory(
  threadId: string,
  memory: Pick<RoomMemory, 'id' | 'status' | 'nodeId'>,
  requestId: string,
  fact: string | null,
): Promise<void> {
  await request(
    `${memoryPath(threadId, memory.id)}/correct`,
    post({
      requestId,
      expectedStatus: memory.status,
      expectedNodeId: memory.nodeId,
      fact,
    }),
    CHANGE_FAILED,
    NOT_ALLOWED,
  );
}

/** 이 기억을 쓰는 전문가를 바꾼다. expectedAgents는 보고 있던 전문가라, 그사이 달라졌으면 거절된다. */
export async function changeThreadMemoryAgents(
  threadId: string,
  memoryId: string,
  requestId: string,
  expectedAgents: readonly KnowledgeMark[],
  agents: readonly KnowledgeMark[],
): Promise<void> {
  await request(
    `${memoryPath(threadId, memoryId)}/agents`,
    { ...post({ requestId, expectedAgents, agents }), method: 'PUT' },
    CHANGE_FAILED,
    NOT_ALLOWED,
  );
}

/** 틀렸다고 알린다. proposed는 고칠 문장이다. 처리될 때까지 기억은 그대로 쓰인다. */
export async function objectToThreadMemory(
  threadId: string,
  memoryId: string,
  requestId: string,
  reason: string,
  proposed: string | null,
): Promise<void> {
  await request(
    `${memoryPath(threadId, memoryId)}/objections`,
    post({ requestId, reason, fact: proposed }),
    CHANGE_FAILED,
  );
}

/** 있던 기억을 함께 쓰거나(SHARE), 새 문장으로 바꾸거나(REPLACE), 따로 남긴다(KEEP). */
export type MemoryChoiceKind = 'SHARE' | 'REPLACE' | 'KEEP';

/**
 * 비슷한 기억을 어떻게 할지 고른 것을 보낸다. memoryId는 고른 기억이고, 따로 남기면 null이다. 새로 생긴 기억이나 요청을 돌려주고, 바로 함께
 * 쓰게 됐으면 null이다. 답변이 막 끝나 아직 저장되는 중이면 두 번까지 다시 보낸다. 같은 것을 다시 보내도 한 번만 된다.
 */
export async function chooseMemory(
  threadId: string,
  messageId: string,
  choice: {
    ordinal: number;
    choice: MemoryChoiceKind;
    memoryId: string | null;
  },
): Promise<SavedMemory | null> {
  for (let retries = 2; ; retries--) {
    try {
      const response = await request(
        `/api/threads/${encodeURIComponent(threadId)}/messages/${encodeURIComponent(messageId)}/memory-choice`,
        post(choice),
        CHANGE_FAILED,
      );
      return ((await response.json()) as { memory: SavedMemory | null }).memory;
    } catch (cause) {
      // 요청 키가 답변마다 하나라, 다른 탭이나 앞선 시도에서 이미 다른 것을 골랐다.
      if (
        cause instanceof MemoryRequestError &&
        cause.code === 'IDEMPOTENCY_KEY_CONFLICT'
      )
        throw new Error(
          '이미 고른 것이 있어요. 새로고침하면 고른 결과가 보여요.',
        );
      if (
        retries === 0 ||
        !(cause instanceof MemoryRequestError) ||
        cause.code !== 'MEMORY_ANSWER_PENDING'
      )
        throw cause;
      await new Promise((resolve) => setTimeout(resolve, 1000));
    }
  }
}

/** 서버가 거절했다. code는 서버가 준 오류 코드다. */
class MemoryRequestError extends Error {
  constructor(
    message: string,
    readonly code?: string,
  ) {
    super(message);
  }
}

const CHANGE_FAILED =
  '반영됐는지 확인하지 못했어요. 잠시 후 다시 시도해 주세요.';

const NOT_ALLOWED =
  '이 조직의 기억을 바꿀 권한이 바뀌었어요. 창을 닫고 새로 읽은 목록에서 다시 확인해 주세요.';

const post = (body: unknown): RequestInit => ({
  method: 'POST',
  headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify(body),
});

function memoryPath(threadId: string, memoryId: string): string {
  return `/api/threads/${encodeURIComponent(threadId)}/memories/${encodeURIComponent(memoryId)}`;
}

async function request(
  path: string,
  init: RequestInit | undefined,
  failed: string,
  forbidden?: string,
): Promise<Response> {
  let response: Response;
  try {
    response = await authFetch(bffUrl(path), init);
  } catch (cause) {
    if (cause instanceof TypeError)
      throw new Error('서버에 연결하지 못했어요. 잠시 후 다시 시도해 주세요.');
    throw cause;
  }
  if (response.ok) return response;
  if (response.status === 403 && forbidden) throw new Error(forbidden);
  const envelope = parseErrorEnvelope(await response.text().catch(() => ''));
  throw new MemoryRequestError(
    envelope?.code ? friendlyMessageForCode(envelope.code) : failed,
    envelope?.code,
  );
}
