/********************************************************
 파일명 : meetings.ts (lib/api)
 설 명 : 협업방의 회의 기록(이슈 #620) REST 클라이언트. 회의록 답변 하나에 기록 하나가 있고, 초안이면 draft에, 남긴 기록이면 lines에 줄이 온다.
 *********************************************************/

import { bffUrl } from './config';
import { friendlyMessageForCode, parseErrorEnvelope } from './errors';
import { authFetch } from './http';
import type { KnowledgeMark } from './knowledge';

export type MeetingStatus =
  | 'DRAFTING'
  | 'DRAFTED'
  | 'FAILED'
  | 'SAVED'
  | 'DELETED';
/** 정한 것, 아직 안 정함, 할 일. */
export type MeetingLineKind = 'DECIDED' | 'OPEN' | 'TODO';
/** 지난 줄과의 관계. 정해짐, 바뀜, 이어짐, 다시 이야기함(지난 결정은 아직 유효). */
export type MeetingRelation = 'SETTLED' | 'CHANGED' | 'CONTINUED' | 'REOPENED';

/** 줄의 글. 보낼 때와 받을 때 같다. 날짜는 YYYY-MM-DD다. */
export interface MeetingLineText {
  topic: string;
  kind: MeetingLineKind;
  text: string;
  reason: string | null;
  /** 이야기했지만 고르지 않은 안. */
  rejected: { text: string; reason: string | null }[];
  /** 언제부터. 정한 것에만 있다. */
  since: string | null;
  /** 담당과 기한. 할 일에만 있다. */
  owner: string | null;
  due: string | null;
  /** 맡은 전문가의 키. null은 아직 고르지 않음(초안에만 온다), 비어 있으면 맡을 전문가 없음. */
  agents: string[] | null;
}

/**
 * 승인을 기다림, 확정됨, 확정된 뒤 바뀜, 이 방에서 볼 수 없는 조직으로 옮겨짐, 요청을 거둠, 승인 기한이 지남, 반려됨, 확정된 뒤 끝남.
 */
export type MeetingMemoryState =
  | 'WAITING'
  | 'CONFIRMED'
  | 'CHANGED'
  | 'ELSEWHERE'
  | 'WITHDRAWN'
  | 'EXPIRED'
  | 'REJECTED'
  | 'CANCELLED';

/** 줄에서 보낸 기억의 지금 상태. */
export interface MeetingMemory {
  /** 지금 쓰이는 기억. 대체됐으면 뒤를 이은 것이다. */
  id: string;
  state: MeetingMemoryState;
  /** 지금 문장. ELSEWHERE면 null이다. */
  text: string | null;
  /** 지금 이 기억을 쓰는 전문가. 승인을 기다리면 부탁한 전문가다. */
  agents: KnowledgeMark[];
  /** 아직 시작하지 않았으면 시작일. */
  startsOn: string | null;
  /** 거두거나 취소할 때 보고 있던 상태로 보낸다. */
  status: string;
  /** 있던 기억을 함께 쓰는 것이거나 그 요청이다. */
  share: boolean;
  cancellable: boolean;
  replaceable: boolean;
  resendable: boolean;
}

/** 이미 남긴 줄. */
export interface MeetingLineRef extends MeetingLineText {
  lineId: string;
  /** 그 줄이 든 기록. */
  meetingId: string;
  date: string;
  /** 그 줄에서 보낸 기억의 지금. */
  memory: MeetingMemory | null;
}

export interface MeetingDraftLine extends MeetingLineText {
  /** 이 초안 안에서만 쓰는 이름. 초안을 다시 읽어도 같다. */
  key: string;
  /** SAME이면 이미 남긴 줄이다. */
  match: 'NEW' | 'SAME';
  /** 이미 남겼지만 글이 달라졌다. */
  changed: boolean;
  saved: MeetingLineRef | null;
  /** 이어지는 지난 줄. overlap은 두 줄이 같은 메시지에서 나옴 — 같은 이야기를 다시 적은 것일 수 있다. */
  previous:
    | (MeetingLineRef & { relation: MeetingRelation; overlap: boolean })
    | null;
  /** 이어지지는 않지만 같은 대화에서 나온 지난 줄. */
  near: MeetingLineRef | null;
}

export interface MeetingLine extends MeetingLineText {
  id: string;
  /** 그 이야기가 나온 날. 직접 쓴 줄은 회의 날이다. */
  date: string;
  /** 사람이 직접 씀. */
  written: boolean;
  /** 지금 답변에 쓰이는 줄. 뒤의 줄이 대신했거나 닫혔으면 false다. */
  current: boolean;
  previous: {
    lineId: string;
    date: string;
    topic: string;
    kind: MeetingLineKind;
    relation: MeetingRelation;
    overlap: boolean;
  } | null;
  later: {
    lineId: string;
    date: string;
    relation: MeetingRelation;
    overlap: boolean;
  } | null;
  /** 사람이 닫음. */
  closed: { by: string | null; at: string } | null;
  /** 이 줄에서 보낸 기억의 지금. 보낸 적이 없으면 null이다. */
  memory: MeetingMemory | null;
}

export interface Meeting {
  id: string;
  /** 회의록 답변의 메시지 id. */
  answerId: string;
  status: MeetingStatus;
  /** 남기거나 지울 때 그대로 돌려보낸다. 그사이 바뀌었으면 거절된다. */
  version: number;
  /** 초안을 남길 때 돌려보낸다. 이 방의 다른 기록이 그사이 바뀌었으면 거절된다. */
  basis: number;
  /** 초안을 만드는 중일 때만 있다. total이 0이면 차례를 기다린다. */
  progress: { done: number; total: number } | null;
  /** 너무 길어 초안에 담지 못한 앞부분의 메시지 수. */
  skipped: number;
  range: {
    firstAt: string;
    lastAt: string;
    messages: number;
    /** 회의록이 읽지 못했다고 밝힌 부분. */
    unread: string | null;
  };
  /** PENDING은 등급이 아직 정해지지 않은 첨부가 있음. */
  grade: 'NORMAL' | 'INTERNAL' | 'SECRET' | 'PENDING';
  /** 이 방에서 기억을 남길 수 있는가. */
  memorySavable: boolean;
  savedBy: string | null;
  savedAt: string | null;
  /** 남긴 뒤 고친 적이 없으면 null이다. */
  updatedBy: string | null;
  updatedAt: string | null;
  deletedBy: string | null;
  deletedAt: string | null;
  /** 보는 사람이 지울 수 있는가. */
  deletable: boolean;
  draft: MeetingDraftLine[];
  lines: MeetingLine[];
}

/** 보낼 줄. 초안의 줄이면 key, 남긴 줄이면 id가 있고, 둘 다 없으면 직접 쓴 줄이다. */
export interface MeetingSaveLine extends MeetingLineText {
  key?: string;
  id?: string;
  /** false면 지난 줄에 잇지 않는다. */
  linked?: boolean;
  /** 사람이 닫았는가. 보내지 않으면 그대로다. */
  closed?: boolean;
}

/** 이미 남긴 줄(lineId)을 초안의 줄(key)로 바꾼다. */
export interface MeetingReplacement extends MeetingLineText {
  key: string;
  lineId: string;
}

/** 보낸 것이 전부다. 빠진 줄은 없어진다. */
export interface MeetingSave {
  version: number;
  basis?: number;
  lines: MeetingSaveLine[];
  replacements: MeetingReplacement[];
}

/** 서버가 거절했다. code는 서버가 준 오류 코드다. */
export class MeetingError extends Error {
  constructor(
    message: string,
    readonly status: number,
    readonly code?: string,
  ) {
    super(message);
  }
}

const RETRY_MS = 1000;

/** 답변의 회의 기록을 연다. 없으면 초안을 만들기 시작하고, 있으면 있는 것을 받는다. 실패하면 사용자 문구를 담은 Error를 던진다(아래 모두 같다). */
export async function startMeeting(
  threadId: string,
  answerId: string,
): Promise<Meeting> {
  for (let retries = 2; ; retries--) {
    try {
      return await json(meetingsPath(threadId), body('POST', { answerId }));
    } catch (cause) {
      // 답변의 끝은 저장보다 먼저 보인다. 바로 누르면 아직 저장되는 중일 수 있다.
      if (
        retries === 0 ||
        !(cause instanceof MeetingError) ||
        cause.code !== 'MEETING_ANSWER_PENDING'
      )
        throw cause;
      await new Promise((resolve) => setTimeout(resolve, RETRY_MS));
    }
  }
}

export const readMeeting = (threadId: string, id: string): Promise<Meeting> =>
  json(meetingsPath(threadId, id));

/** 남긴 기록과 지운 기록. 최근 회의부터 온다. */
export async function listMeetings(threadId: string): Promise<Meeting[]> {
  const { meetings } = await json<{ meetings: Meeting[] }>(
    meetingsPath(threadId),
  );
  return meetings;
}

/** 만들지 못한 초안을 처음부터 다시 만든다. */
export const redraftMeeting = (
  threadId: string,
  id: string,
): Promise<Meeting> =>
  json(`${meetingsPath(threadId, id)}/draft`, { method: 'POST' });

/** 초안을 기록으로 남기거나, 남긴 기록을 고친다. */
export const saveMeeting = (
  threadId: string,
  id: string,
  save: MeetingSave,
): Promise<Meeting> => json(meetingsPath(threadId, id), body('PUT', save));

export async function deleteMeeting(
  threadId: string,
  id: string,
  version: number,
): Promise<void> {
  await request(`${meetingsPath(threadId, id)}?version=${version}`, {
    method: 'DELETE',
  });
}

export interface MeetingMemorySend {
  fact: string;
  agents: KnowledgeMark[];
  /** 비슷한 기억을 어떻게 할지 고른 것. 셋 가운데 하나만 넣는다. 바꿀 기억, 함께 쓸 기억, 따로 남기기. */
  replaces: string | null;
  share: string | null;
  keepBoth: boolean;
}

/** 보내려는 문장과 비슷한, 이미 있는 기억. */
export interface SimilarMemory {
  id: string;
  text: string;
  savedOn: string;
  startsOn: string | null;
  agents: KnowledgeMark[];
  /** 함께 쓰거나 바꾸면 이 기억을 쓸 전문가. */
  together: KnowledgeMark[];
  /** 아직 승인을 기다린다. */
  waiting: boolean;
}

/** line이 null이면 저장하지 않았고, similar에서 고르게 한 뒤 다시 보낸다. */
export interface MeetingMemorySent {
  line: MeetingLine | null;
  similar: SimilarMemory[];
  /** false면 비슷한 기억이 있는지 확인하지 못했다. */
  similarityChecked: boolean;
}

/** 정한 줄 하나를 기억으로 보낸다. requestId는 응답을 못 받아 다시 보낼 때도 그대로 쓴다. */
export async function sendMeetingMemory(
  threadId: string,
  meetingId: string,
  lineId: string,
  requestId: string,
  send: MeetingMemorySend,
): Promise<MeetingMemorySent> {
  try {
    return await json(
      `${meetingsPath(threadId, meetingId)}/lines/${encodeURIComponent(lineId)}/memory`,
      body('POST', { requestId, ...send }),
    );
  } catch (cause) {
    // 이 코드의 문구는 조직을 고르는 관리 화면의 것이다.
    if (
      cause instanceof MeetingError &&
      cause.code === 'MEMORY_NODE_NOT_ATTACHABLE'
    )
      throw new MeetingError(
        '이 방에서는 기억으로 남길 수 없어요.',
        cause.status,
        cause.code,
      );
    throw cause;
  }
}

const meetingsPath = (threadId: string, id?: string) =>
  `/api/threads/${encodeURIComponent(threadId)}/meetings${id === undefined ? '' : `/${encodeURIComponent(id)}`}`;

const body = (method: string, value: unknown): RequestInit => ({
  method,
  headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify(value),
});

const json = async <T>(path: string, init?: RequestInit): Promise<T> =>
  (await request(path, init)).json() as Promise<T>;

async function request(path: string, init?: RequestInit): Promise<Response> {
  let response: Response;
  try {
    response = await authFetch(bffUrl(path), init);
  } catch (cause) {
    if (cause instanceof TypeError)
      throw new Error('서버에 연결하지 못했어요. 잠시 후 다시 시도해 주세요.');
    throw cause;
  }
  if (response.ok) return response;
  const code = parseErrorEnvelope(await response.text().catch(() => ''))?.code;
  throw new MeetingError(friendlyMessageForCode(code), response.status, code);
}
