/** Thread 문서는 사용자 토큰으로 BFF만 호출한다. 재시도에도 등록·변경 식별자는 유지한다. */
import { bffUrl } from './config';
import { friendlyMessageForCode, parseErrorEnvelope } from './errors';
import { authFetch } from './http';

/** 보안 등급(백엔드 Grade, 이슈 #544). 화면 이름은 목록의 gradeNames에서 찾는다. */
export type Grade = 'NORMAL' | 'INTERNAL' | 'SECRET';
/** PENDING은 아직 판정되지 않은 것이다. */
export type DocumentGrade = Grade | 'PENDING';

export interface ThreadDocument {
  id: string;
  fileName: string;
  size: number;
  status: 'UPLOADING' | 'PENDING' | 'PROCESSING' | 'READY' | 'FAILED';
  pinned: boolean;
  own: boolean;
  canPin: boolean;
  canUnpin: boolean;
  canDelete: boolean;
  canReadOriginal: boolean;
  canReprocess: boolean;
  /** 최종 등급. AI 판정과 사람이 정한 등급으로 서버가 정한다. */
  grade: DocumentGrade;
  /** AI 판정(태깅이 꺼진 배포에서는 기본 등급). gradeReason은 이 판정의 이유다. */
  judgedGrade: DocumentGrade;
  gradeReason: string | null;
  /** 지금 내가 바꿀 수 있는 등급. 비어 있으면 바꿀 수 없다. */
  gradeTargets: Grade[];
  createdAt: string;
}
/** 처리 실패 문서를 보관된 원본으로 다시 처리하는 reprocess도 같은 요청 UUID 재시도 규칙을 따른다. */
export type ThreadDocumentAction = 'pin' | 'unpin' | 'delete' | 'reprocess';
/**
 * 이 방 메시지에 실려 보낸 채팅 첨부(백엔드 ThreadDocumentView.Attachment). 원본을 두기 전에 올린 첨부는
 * size가 null이고 내려받기·등록을 할 수 없다. 방 문서로 등록하면 첨부 id가 그 문서의 id가 된다.
 */
export interface ThreadAttachment {
  id: string;
  fileName: string;
  size: number | null;
  /** 보낸 사람의 Keycloak subject. 이름은 화면이 가진 참여자·메시지 작성자에서 찾는다. */
  senderSubject: string;
  own: boolean;
  canReadOriginal: boolean;
  canRegister: boolean;
  registered: boolean;
  createdAt: string;
}
/**
 * AI가 만든 문서 한 건(백엔드 ThreadOutputView). 저장소 위치는 내려오지 않고, 내려받기는 서버가 방 접근을 확인한 뒤 대신 읽는다.
 * 만든 사람은 Keycloak subject라 이름은 화면이 가진 참여자·메시지 작성자에서 찾는다.
 */
export interface ThreadOutput {
  id: string;
  fileName: string;
  fileKind: 'DOCX' | 'PDF' | 'MD';
  fileSize: number;
  authorSubject: string;
  createdAt: string;
  /** 만들 때 AI가 본 방 문서에서 물려받은 등급(이슈 #544). 등급을 남기기 전에 만든 출력은 null이다. */
  grade: DocumentGrade | null;
}
export interface ThreadDocumentsListing {
  threadStatus: string;
  canUpload: boolean;
  documents: ThreadDocument[];
  attachments: ThreadAttachment[];
  gradeNames: Record<Grade, string>;
}
/** expected·expectedJudged는 사용자가 보고 정한 값이다. 그사이 바뀌었으면 서버가 409로 답한다. */
export interface ThreadDocumentGradeChange {
  requestId: string;
  grade: Grade;
  expected: DocumentGrade;
  expectedJudged: DocumentGrade;
  reason: string | null;
}
const path = (thread: string) =>
  `/api/threads/${encodeURIComponent(thread)}/documents`;
const outputPath = (thread: string) =>
  `/api/threads/${encodeURIComponent(thread)}/outputs`;
const attachmentPath = (thread: string, file: string) =>
  `/api/threads/${encodeURIComponent(thread)}/attachments/${encodeURIComponent(file)}`;

/** 화면이 접근권 회수(401·403·404)와 일시 실패를 가를 수 있게 상태 코드를 싣는다. message는 사용자 문구다. */
export class ThreadDocumentError extends Error {
  constructor(
    message: string,
    readonly status?: number,
  ) {
    super(message);
  }
}

async function fetchDocument(
  url: string,
  init?: RequestInit,
): Promise<Response> {
  try {
    return await authFetch(url, init);
  } catch (cause) {
    if (cause instanceof TypeError)
      throw new ThreadDocumentError(
        '문서 서비스에 연결하지 못했어요. 잠시 후 다시 시도해 주세요.',
      );
    throw cause;
  }
}

// 실 BFF는 에러 봉투의 code로 문구를 고른다. 봉투가 없는 응답(목업·프록시)만 상태 코드로 고른다.
async function checked(response: Response): Promise<Response> {
  if (response.ok) return response;
  const envelope = parseErrorEnvelope(await response.text().catch(() => ''));
  if (envelope?.code)
    throw new ThreadDocumentError(
      friendlyMessageForCode(envelope.code),
      response.status,
    );
  const messages: Record<number, string> = {
    400: '파일과 입력값을 확인해 주세요.',
    401: '세션이 만료되었어요. 다시 로그인해 주세요.',
    403: '이 문서를 변경할 권한이 없어요.',
    404: '방이나 문서에 접근할 수 없어요.',
    409: '방이나 문서 상태가 방금 바뀌었어요. 목록을 새로고침한 뒤 다시 시도해 주세요.',
    413: '파일은 10MB까지 등록할 수 있어요.',
    415: 'TXT·MD·CSV·PDF·DOCX 파일만 등록할 수 있어요.',
    503: '문서 저장소에 연결하지 못했어요. 잠시 후 다시 시도해 주세요.',
  };
  throw new ThreadDocumentError(
    messages[response.status] ?? '문서 요청을 처리하지 못했어요.',
    response.status,
  );
}

/** 프록시가 HTML 200을 돌려주는 등 본문이 JSON이 아니면 파서의 영문 오류 대신 고정 문구를 보인다. */
async function json<T>(response: Response): Promise<T> {
  try {
    return (await response.json()) as T;
  } catch {
    throw new ThreadDocumentError(
      '문서 서비스 응답을 읽지 못했어요. 잠시 후 다시 시도해 주세요.',
    );
  }
}
export async function listThreadDocuments(
  thread: string,
  signal?: AbortSignal,
): Promise<ThreadDocumentsListing> {
  const response = await checked(
    await fetchDocument(bffUrl(path(thread)), { signal, cache: 'no-store' }),
  );
  return json<ThreadDocumentsListing>(response);
}
export async function uploadThreadDocument(
  thread: string,
  id: string,
  file: File,
): Promise<ThreadDocument> {
  const body = new FormData();
  body.append('file', file);
  const response = await checked(
    await fetchDocument(bffUrl(`${path(thread)}?documentId=${id}`), {
      method: 'POST',
      body,
    }),
  );
  return json<ThreadDocument>(response);
}
export async function changeThreadDocument(
  thread: string,
  id: string,
  action: ThreadDocumentAction,
  requestId: string,
): Promise<void> {
  const base = `${path(thread)}/${encodeURIComponent(id)}`;
  if (action === 'reprocess') {
    await checked(
      await fetchDocument(bffUrl(`${base}/reprocess`), {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ requestId }),
      }),
    );
    return;
  }
  await checked(
    await fetchDocument(
      bffUrl(
        action === 'delete' ? `${base}?requestId=${requestId}` : `${base}/pin`,
      ),
      action === 'delete'
        ? { method: 'DELETE' }
        : {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ requestId, pinned: action === 'pin' }),
          },
    ),
  );
}
export async function changeThreadDocumentGrade(
  thread: string,
  id: string,
  change: ThreadDocumentGradeChange,
): Promise<void> {
  await checked(
    await fetchDocument(
      bffUrl(`${path(thread)}/${encodeURIComponent(id)}/grade`),
      {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(change),
      },
    ),
  );
}
export async function downloadThreadDocument(thread: string, id: string) {
  const response = await checked(
    await fetchDocument(
      bffUrl(`${path(thread)}/${encodeURIComponent(id)}/original`),
      { cache: 'no-store' },
    ),
  );
  return response.blob();
}
export async function downloadThreadAttachment(thread: string, file: string) {
  const response = await checked(
    await fetchDocument(bffUrl(`${attachmentPath(thread, file)}/original`), {
      cache: 'no-store',
    }),
  );
  return response.blob();
}
/** 첨부 id가 문서 id가 되므로 다시 보내도 문서는 하나만 생긴다. */
export async function registerThreadAttachment(
  thread: string,
  file: string,
): Promise<ThreadDocument> {
  const response = await checked(
    await fetchDocument(bffUrl(`${attachmentPath(thread, file)}/register`), {
      method: 'POST',
    }),
  );
  return json<ThreadDocument>(response);
}
/** 방의 출력(AI가 만든 문서)을 최신순으로 읽는다. 방 문서 목록과 따로 조회한다. */
export async function listThreadOutputs(
  thread: string,
  signal?: AbortSignal,
): Promise<ThreadOutput[]> {
  const response = await checked(
    await fetchDocument(bffUrl(outputPath(thread)), {
      signal,
      cache: 'no-store',
    }),
  );
  return json<ThreadOutput[]>(response);
}
export async function downloadThreadOutput(thread: string, id: string) {
  const response = await checked(
    await fetchDocument(
      bffUrl(`${outputPath(thread)}/${encodeURIComponent(id)}/download`),
      { cache: 'no-store' },
    ),
  );
  return response.blob();
}
