/********************************************************
 파일명 : collab.ts (lib/api)
 설 명 : 협업 채널 목록 조회(이슈 #19). 401 재시도·429 백오프는 authFetch(http.ts)가 맡는다.

 1:1 채팅의 이력 조회(server-history.ts)와 달리 클라이언트에서 부른다. 목업 모드에서 이 경로를
 서버가 부르면 Next가 자기 자신에게 HTTP 요청을 보내는 꼴이기 때문이다 — config.ts의 폴백
 덕에 동작은 하지만 같은 프로세스를 한 바퀴 돌 이유가 없다. 처음에는 서버에서 불렀다가
 "Failed to parse URL from /api/collab/threads"로 죽는 것을 보고 옮겼다.
 *********************************************************/

import {
  COLLAB_THREADS_PATH,
  type HistoryPaging,
  WORKSPACES_PATH,
  bffUrl,
  collabThreadMessagesPath,
} from './config';
import { authFetch } from './http';
import type { ThreadMessageItem } from './thread-history';

/** 같은 목록을 이 시간 안에 다시 요청하면 새로 부르지 않고 직전 응답을 쓴다. */
const LIST_CACHE_MS = 5_000;

const listCache = new Map<string, { at: number; promise: Promise<unknown> }>();

/**
 * 목록 조회를 공유한다 — 진행 중이거나 막 끝난 같은 조회가 있으면 그 결과를 돌려준다. 사이드바가 폭 전환
 * 때마다 다시 그려지며 같은 목록을 연달아 부르던 것(요청 한도 429의 원인 중 하나)을 줄인다.
 * 실패한 조회는 남기지 않아 다음 호출이 다시 시도한다.
 */
function sharedList<T>(key: string, load: () => Promise<T>): Promise<T> {
  const cached = listCache.get(key);
  if (cached && Date.now() - cached.at < LIST_CACHE_MS) {
    return cached.promise as Promise<T>;
  }
  const promise = load();
  listCache.set(key, { at: Date.now(), promise });
  promise.catch(() => {
    if (listCache.get(key)?.promise === promise) listCache.delete(key);
  });
  return promise;
}

/** 방이나 참여자를 바꾼 뒤에는 공유해 둔 목록을 버려 다음 조회가 최신을 읽게 한다. */
function invalidateCollabLists() {
  listCache.clear();
}

/**
 * GET /api/collab/threads 응답 항목. 어떤 방을 내려줄지 고르는 것은 서버 몫이라 프론트는 걸러진
 * 목록을 표시만 한다. 참여자 이름을 함께 주는 것은 제목만으로 방을 가려내기 어렵기 때문이고,
 * 스키마 확정은 #14·#16이 가져간다.
 */
export interface CollabThreadSummary {
  id: string;
  title: string;
  participants: string[];
  /** 방이 놓인 워크스페이스. 워크스페이스 트리가 없는 배포의 방은 null이다. */
  workspaceId: string | null;
  workspaceName: string | null;
  /** 방의 상태. ACTIVE가 아니면 메시지를 보낼 수 없다(이슈 #547). 옛 서버는 보내지 않는다. */
  status?: 'ACTIVE' | 'LOCKED' | 'ARCHIVED';
}

/**
 * GET /api/workspaces 항목. 서버가 내가 볼 수 있는 것만 트리 순서(common 먼저, 부모 다음 자식)로 준다.
 * 맨 앞은 ROOT이고 이름은 고객사(Tenant) 이름이다 — 방을 둘 수 없다. parentId는 목록 안에서 가장 가까운 조상이고
 * ROOT만 null이다. depth는 실제 트리에서 ROOT 아래 몇 단인지다.
 */
export interface Workspace {
  id: string;
  parentId: string | null;
  name: string;
  kind: 'ROOT' | 'COMMON' | 'ORG' | 'WORK';
  depth: number;
}

/** 볼 수 있는 워크스페이스. 비어 있으면 워크스페이스 없이 방을 만든다(권한 기능이 꺼진 배포). */
export function fetchWorkspaces(): Promise<Workspace[]> {
  return sharedList('workspaces', async () => {
    const res = await authFetch(bffUrl(WORKSPACES_PATH));
    if (!res.ok) {
      throw new Error(await res.text());
    }
    return res.json() as Promise<Workspace[]>;
  });
}

/** POST /api/collab/threads 성공 응답. 생성 직후 방으로 이동하는 데 id만 필요하다. */
export interface CreateCollabThreadResponse {
  id: string;
}

/** 참여 중인 협업 채널 목록. 실패하면 예외를 던져 호출부가 안내하게 한다. */
export function fetchCollabThreads(): Promise<CollabThreadSummary[]> {
  return sharedList('threads', async () => {
    const res = await authFetch(bffUrl(COLLAB_THREADS_PATH));
    if (!res.ok) {
      throw new Error(await res.text());
    }
    return res.json() as Promise<CollabThreadSummary[]>;
  });
}

/**
 * 협업방을 만들고 새 방 UUID를 돌려준다. 제목 검증은 서버가 최종 책임진다.
 * workspaceId는 방을 둘 워크스페이스다. 권한 기능이 켜진 배포에서는 필수이고, 없으면 본문에서 뺀다.
 *
 * idempotencyKey를 넘기면(이슈 #149) 응답 유실 뒤 같은 키로 재시도해도 방이 두 번 만들어지지
 * 않는다 — 호출부가 재시도 사이에 같은 값을 재사용해야 의미가 있고, 이 함수는 값을 생성하지
 * 않는다(무엇이 "같은 시도"인지는 화면의 재시도 흐름이 정할 몫이다).
 */
export async function createCollabThread(
  title: string,
  workspaceId?: string,
  idempotencyKey?: string,
): Promise<CreateCollabThreadResponse> {
  const res = await authFetch(bffUrl(COLLAB_THREADS_PATH), {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      ...(idempotencyKey ? { 'Idempotency-Key': idempotencyKey } : {}),
    },
    body: JSON.stringify(workspaceId ? { title, workspaceId } : { title }),
  });
  if (!res.ok) {
    throw new Error(await res.text());
  }
  invalidateCollabLists();
  return res.json() as Promise<CreateCollabThreadResponse>;
}

/**
 * GET .../participants 응답 항목(이슈 #23). displayName은 서버가 Keycloak Admin API로 미리
 * 해석해 내려준다 — 클라이언트는 subject로 Keycloak을 다시 조회하지 않는다.
 */
export interface ThreadParticipant {
  subject: string;
  role: 'OWNER' | 'MEMBER';
  self: boolean;
  displayName: string;
  /**
   * 아직 참가가 아니라 대기 초대인지(이슈 #172). 초대해도 명단에 아무것도 뜨지 않아 조용한
   * 실패와 구분되지 않던 것을 없앤다. 서버가 참가자 아래로 모아서 내려준다.
   */
  pending: boolean;
  /**
   * 그 방의 워크스페이스를 지금 볼 수 있는지. 참가자여도 false면 방에 들어오지 못한다. 권한을 잃는
   * 것은 참가 기록을 바꾸지 않아 대화 흐름에 퇴장 줄이 남지 않으므로, 명단이 "권한 없음"으로 알린다.
   */
  workspaceAccess: boolean;
}

/** 초대 후보 검색 결과(이슈 #172). 사람은 displayName만 보고 고르고, subject는 화면이 되돌려 준다. */
export interface InviteCandidate {
  subject: string;
  displayName: string;
}

/** 스레드의 ACTIVE 참여자 목록. 실패하면 예외를 던져 호출부(Sheet)가 안내하게 한다. */
export async function fetchThreadParticipants(
  threadId: string,
): Promise<ThreadParticipant[]> {
  const res = await authFetch(
    bffUrl(`${COLLAB_THREADS_PATH}/${threadId}/participants`),
  );
  if (!res.ok) {
    throw new Error(await res.text());
  }
  return res.json() as Promise<ThreadParticipant[]>;
}

/** 참가자 초대. OWNER만 호출할 수 있고, 이미 참가 중인 사람을 다시 초대해도 성공이다(멱등). */
export async function inviteParticipant(
  threadId: string,
  subject: string,
): Promise<void> {
  const res = await authFetch(
    bffUrl(`${COLLAB_THREADS_PATH}/${threadId}/participants`),
    {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ subject }),
    },
  );
  // 성공은 204라 읽을 바디가 없다 — res.ok만으로 판단한다.
  if (!res.ok) {
    throw new Error(await res.text());
  }
  invalidateCollabLists();
}

/** 참가자 제거. subject가 호출자 자신이면 자진탈퇴, 아니면 OWNER의 타인 제거로 서버가 가른다. */
export async function removeParticipant(
  threadId: string,
  subject: string,
): Promise<void> {
  const res = await authFetch(
    bffUrl(
      `${COLLAB_THREADS_PATH}/${threadId}/participants/${encodeURIComponent(subject)}`,
    ),
    { method: 'DELETE' },
  );
  if (!res.ok) {
    throw new Error(await res.text());
  }
  invalidateCollabLists();
}

/** 소유권 위임. OWNER만 호출할 수 있고, 대상은 그 스레드의 ACTIVE MEMBER여야 한다. */
export async function transferOwnership(
  threadId: string,
  subject: string,
): Promise<void> {
  const res = await authFetch(
    bffUrl(`${COLLAB_THREADS_PATH}/${threadId}/owner`),
    {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ subject }),
    },
  );
  if (!res.ok) {
    throw new Error(await res.text());
  }
  invalidateCollabLists();
}

/**
 * 초대할 사람을 이름으로 찾는다(이슈 #172). OWNER만 부를 수 있다.
 *
 * 두 글자 미만이면 서버가 빈 목록으로 답한다 — 글자를 지워 가는 도중의 상태이지 오류가 아니다.
 * 이미 참가 중이거나 이미 부른 사람은 서버가 걸러서 내려주므로 화면은 받은 대로 보여주면 된다.
 */
export async function searchInviteCandidates(
  threadId: string,
  query: string,
): Promise<InviteCandidate[]> {
  const res = await authFetch(
    bffUrl(
      `${COLLAB_THREADS_PATH}/${threadId}/participants/candidates?q=${encodeURIComponent(query)}`,
    ),
  );
  if (!res.ok) {
    throw new Error(await res.text());
  }
  return res.json() as Promise<InviteCandidate[]>;
}

/** 대기 초대를 거둔다(이슈 #172). OWNER만 호출할 수 있고, 대기 중이 아니면 404다. */
export async function revokeInvitation(
  threadId: string,
  subject: string,
): Promise<void> {
  const res = await authFetch(
    bffUrl(
      `${COLLAB_THREADS_PATH}/${threadId}/invitations/${encodeURIComponent(subject)}`,
    ),
    { method: 'DELETE' },
  );
  if (!res.ok) {
    throw new Error(await res.text());
  }
  invalidateCollabLists();
}

/**
 * 방의 과거 대화. 실패하면 예외를 던져 호출부가 정한다 — 이력을 못 얻었다고 방을 못 열 이유는 없다.
 *
 * afterSeq를 주면 그 seq보다 큰 것만 받는다(이슈 #190). 방 진입 때는 생략해 전부 받고, 재접속
 * 때는 마지막으로 받은 seq를 넘겨 끊긴 동안의 것만 따라잡는다.
 */
export async function fetchCollabMessages(
  threadId: string,
  afterSeq?: number,
  paging?: HistoryPaging,
): Promise<ThreadMessageItem[]> {
  const res = await authFetch(
    bffUrl(collabThreadMessagesPath(threadId, afterSeq, paging)),
  );
  if (!res.ok) {
    throw new Error(await res.text());
  }
  return res.json() as Promise<ThreadMessageItem[]>;
}
