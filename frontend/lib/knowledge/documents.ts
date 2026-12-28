/********************************************************
 파일명 : documents.ts (lib/knowledge)
 설 명 : 서류철 관리 화면(이슈 #538)이 서버 값을 사람 말로 바꾸는 규칙 — 처리 상태와 실패 이유, 카테고리로 추천하는 전문가,
 보내기 전에 하는 파일 확인. 순수 함수만 둔다.
 *********************************************************/

import { friendlyMessageForCode } from '@/lib/api/errors';
import type {
  KnowledgeDocument,
  KnowledgeMark,
  KnowledgeVersion,
} from '@/lib/api/knowledge';
import { agentInfo } from '@/lib/collab/agents';

/** 화면에 나열하는 순서. 서버가 돌려주는 순서와 같다. */
export const MARKS: readonly KnowledgeMark[] = ['common', 'sol', 'fin', 'law'];

export const markLabel = (mark: KnowledgeMark) =>
  mark === 'common' ? '공통' : agentInfo(mark).label;
export const markLabels = (marks: readonly KnowledgeMark[]) =>
  MARKS.filter((mark) => marks.includes(mark))
    .map(markLabel)
    .join(' · ');

/** 카테고리를 보고 추천하는 표시(설계 #524). 배포에서 바꾼 이름처럼 여기 없는 카테고리면 추천하지 않는다. */
export const CATEGORY_MARKS: Readonly<Record<string, KnowledgeMark>> = {
  재무·회계: 'fin',
  법무·규정: 'law',
  인사·총무: 'common',
  보안·IT: 'common',
  영업·고객: 'common',
  기술·개발: 'common',
  기타: 'common',
  UNCLASSIFIED: 'common',
};

/** 지금 표시와 다른 추천이 있으면 그 표시. */
export function recommendedMark({
  category,
  agents,
}: Pick<KnowledgeDocument, 'category' | 'agents'>): KnowledgeMark | null {
  if (category === null || !Object.hasOwn(CATEGORY_MARKS, category))
    return null;
  const mark = CATEGORY_MARKS[category];
  return agents.length === 1 && agents[0] === mark ? null : mark;
}

export const categoryLabel = (category: string) =>
  category === 'UNCLASSIFIED' ? '분류 없음' : category;

/** 어느 버전이든 처리 중이면 새 버전이나 다시 처리를 받지 않는다(서버와 같은 기준). */
export const isProcessing = ({ current, latest }: KnowledgeDocument) =>
  latest.status === 'PROCESSING' || current?.status === 'PROCESSING';

/** 버전 교체는 문서의 updatedAt을 바꾸지 않는다. */
export const changedAt = ({ updatedAt, latest }: KnowledgeDocument) =>
  Date.parse(latest.createdAt) > Date.parse(updatedAt)
    ? latest.createdAt
    : updatedAt;

export interface KnowledgeFailure {
  version: KnowledgeVersion;
  reason: string;
  /** 실패했어도 계속 쓰이는 것이 있으면 그 안내. */
  keeps: string | null;
}

export function describeStatus(document: KnowledgeDocument): {
  label: string;
  tone: 'using' | 'working' | 'failed';
  failures: KnowledgeFailure[];
} {
  const { current, latest } = document;
  const newer = current !== null && current.id !== latest.id;
  const failures = (newer ? [latest, current] : [latest])
    .filter(
      ({ status, error }) =>
        status === 'FAILED' || (status === 'READY' && error !== null),
    )
    .map((version) => ({
      version,
      reason: failureReason(version.error),
      keeps:
        current === null
          ? null
          : version.id === current.id
            ? `다시 처리하지 못했지만 이 버전(v${current.seq})을 계속 씁니다.`
            : `이전 버전(v${current.seq})을 계속 씁니다.`,
    }));
  if (current === null)
    return latest.status === 'FAILED'
      ? { label: '처리 실패', tone: 'failed', failures }
      : { label: '처리 중', tone: 'working', failures };
  const label = [
    `사용 중(v${current.seq})`,
    current.status === 'PROCESSING' && '다시 처리 중',
    newer &&
      `새 버전 ${latest.status === 'PROCESSING' ? '처리 중' : '처리 실패'}(v${latest.seq})`,
  ].filter(Boolean);
  return {
    label: label.join(' · '),
    tone: isProcessing(document) ? 'working' : 'using',
    failures,
  };
}

/** 처리 실패 코드(ETL의 RunStore.DOCUMENT_FAULTS)의 사람 말. 파일 문제는 파일을 바꿔야 풀리고, 나머지는 다시 시도하면 풀릴 수 있다. */
const FAILURE_REASONS: Record<string, string> = {
  SOURCE_MISSING:
    '보관된 원본 파일을 찾지 못했어요. 새 버전으로 다시 올려 주세요.',
  UNREADABLE: friendlyMessageForCode('UNREADABLE_FILE'),
  UNSUPPORTED_FILE: friendlyMessageForCode('UNSUPPORTED_FILE'),
  UNSUPPORTED_ENCODING:
    '글자 인코딩을 알아볼 수 없어요. UTF-8로 저장해 다시 올려 주세요.',
  EMPTY_TEXT: friendlyMessageForCode('EMPTY_FILE_TEXT'),
  EMBEDDING_INPUT:
    '한 번에 처리할 수 있는 길이를 넘은 글이 있어요. 문서를 나눠 올려 주세요.',
};

/** 문구에 없는 코드는 관리자가 서버 로그에서 찾을 수 있게 함께 보인다. */
export function failureReason(code: string | null): string {
  if (code !== null && Object.hasOwn(FAILURE_REASONS, code))
    return FAILURE_REASONS[code];
  return `문서를 처리하지 못했어요. 잠시 후 다시 시도해 주세요.${code ? ` (${code})` : ''}`;
}

/** 서버의 ThreadDocumentService.EXTENSIONS와 같다. */
export const ACCEPTED_FILES = '.txt,.md,.csv,.pdf,.docx';
const NAME_LIMIT = 255;

export const tooLargeMessage = (maxBytes: number) =>
  `파일은 ${Math.floor((maxBytes / 1024 / 1024) * 10) / 10}MB까지 올릴 수 있어요.`;

/** 보내기 전에 아는 거절 이유. 서버도 같은 것을 다시 본다. */
export function fileProblem(file: File, maxBytes: number): string | null {
  const extension = file.name.slice(file.name.lastIndexOf('.')).toLowerCase();
  if (
    !file.name.includes('.') ||
    !ACCEPTED_FILES.split(',').includes(extension)
  )
    return friendlyMessageForCode('UNSUPPORTED_FILE');
  if (file.size === 0) return '빈 파일은 올릴 수 없어요.';
  if (file.size > maxBytes) return tooLargeMessage(maxBytes);
  // 방향 제어 문자는 확장자를 다르게 보이게 해 서버가 거절한다.
  if (
    file.name.length > NAME_LIMIT ||
    /[\p{Cc}\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]/u.test(file.name)
  )
    return '파일 이름이 너무 길거나 쓸 수 없는 문자가 있어요. 이름을 바꿔 주세요.';
  return null;
}

export function titleProblem(title: string): string | null {
  const text = title.trim();
  if (text === '') return '제목을 적어 주세요.';
  if (text.length > NAME_LIMIT) return `제목은 ${NAME_LIMIT}자까지예요.`;
  return /\p{Cc}/u.test(text) ? '제목에 쓸 수 없는 문자가 있어요.' : null;
}

/** 제목의 기본값 — 확장자를 뺀 파일 이름. */
export const titleOf = (file: File) => file.name.replace(/\.[^.]+$/, '');
