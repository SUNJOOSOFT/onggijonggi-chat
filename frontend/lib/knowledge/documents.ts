/********************************************************
 파일명 : documents.ts (lib/knowledge)
 설 명 : 서류철 관리 화면(이슈 #538)이 서버 값을 사람 말로 바꾸는 규칙 — 처리 상태와 실패 이유, 등급(이슈 #545), 카테고리로 추천하는 전문가,
 보내기 전에 하는 파일 확인. 순수 함수만 둔다.
 *********************************************************/

import { friendlyMessageForCode } from '@/lib/api/errors';
import type {
  KnowledgeDocument,
  KnowledgeGrading,
  KnowledgeMark,
  KnowledgeVersion,
} from '@/lib/api/knowledge';
import type { DocumentGrade, Grade } from '@/lib/api/thread-documents';
import { agentInfo } from '@/lib/collab/agents';

/** 화면에 나열하는 순서. 서버가 돌려주는 순서와 같다. */
export const MARKS: readonly KnowledgeMark[] = ['common', 'sol', 'fin', 'law'];

export const markLabel = (mark: KnowledgeMark) =>
  mark === 'common' ? '공통' : agentInfo(mark).label;
export const markLabels = (marks: readonly KnowledgeMark[]) =>
  MARKS.filter((mark) => marks.includes(mark))
    .map(markLabel)
    .join(' · ');

/** 이 기억을 누가 쓰게 되는지 한 문장으로. */
export function whoUses(marks: readonly KnowledgeMark[]): string {
  if (marks.includes('common')) return '모든 전문가가 씁니다.';
  if (marks.length === 1) return `${markLabels(marks)}만 씁니다.`;
  return `${markLabels(marks)}${marks.includes('law') ? '가' : '이'} 함께 씁니다.`;
}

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
  const { current, latest, grading } = document;
  const used = grading.blocked === null;
  const other = current !== null && current.id !== latest.id;
  // 버전 교체를 되돌리면 앞 버전을 처리한다.
  const reverting = other && latest.seq < current.seq;
  const failures = (other ? [latest, current] : [latest])
    .filter(
      ({ status, error }) =>
        status === 'FAILED' || (status === 'READY' && error !== null),
    )
    .map((version) => ({
      version,
      reason: failureReason(version.error),
      keeps:
        current === null || !used
          ? null
          : version.id === current.id
            ? `다시 처리하지 못했지만 이 버전(v${current.seq})을 계속 씁니다.`
            : `${reverting ? '지금' : '이전'} 버전(v${current.seq})을 계속 씁니다.`,
    }));
  if (current === null)
    return latest.status === 'FAILED'
      ? { label: '처리 실패', tone: 'failed', failures }
      : { label: '처리 중', tone: 'working', failures };
  const label = [
    `${used ? '사용 중' : '검색 안 됨'}(v${current.seq})`,
    current.status === 'PROCESSING' && '다시 처리 중',
    other &&
      `${reverting ? '이전' : '새'} 버전 ${latest.status === 'PROCESSING' ? '처리 중' : '처리 실패'}(v${latest.seq})`,
  ].filter(Boolean);
  return {
    label: label.join(' · '),
    tone: isProcessing(document) || !used ? 'working' : 'using',
    failures,
  };
}

/** 낮은 등급부터. */
export const GRADES: readonly Grade[] = ['NORMAL', 'INTERNAL', 'SECRET'];

/** 검색에서 빠진 이유와 풀 방법. 첫 처리가 끝나기 전의 판정 대기는 처리 상태가 이미 알린다. */
export function blockedReason(
  { current, grading: { blocked } }: KnowledgeDocument,
  names: Record<Grade, string>,
): string | null {
  switch (blocked) {
    case 'NOT_PICKED':
      return '등급을 골라 주세요. 고를 때까지 검색되지 않습니다.';
    case 'SECRET_IN_COMMON':
      return `모든 협업방에서 쓰이는 조직의 ${names.SECRET} 문서라 검색되지 않습니다. 다른 조직으로 옮기면 다시 쓰입니다.`;
    case 'JUDGING':
      return current && '등급 판정 중이라 아직 검색되지 않습니다.';
    default:
      return null;
  }
}

/** 지금 아는 등급. 최종 등급이 없으면 고른 등급이나 AI 판정이다(서버의 KnowledgeGrade.known). */
export function knownGrade({
  grade,
  picked,
  judged,
}: KnowledgeGrading): Grade | null {
  if (grade !== 'PENDING') return grade;
  return picked ?? (judged === 'PENDING' ? null : judged);
}

/** 이 등급을 고르면 낮추는 것인가. 이유가 있어야 한다. */
export function isLowering(grading: KnowledgeGrading, target: Grade): boolean {
  const known = knownGrade(grading);
  return known !== null && GRADES.indexOf(target) < GRADES.indexOf(known);
}

/** 이미 고른 등급이라 다시 골라도 바뀌는 것이 없는가. AI가 더 높게 판정했으면 낮추는 것이라 바뀐다. */
export const isUnchanged = (
  { grade, picked }: KnowledgeGrading,
  target: Grade,
) => picked === target && (grade === 'PENDING' || grade === picked);

/** 지금 버전의 AI 판정 한 줄. 판정하지 않는 배포이거나 아직 처리 중이면 null이다. */
export const describeJudgment = (
  { current, grading }: KnowledgeDocument,
  names: Record<Grade, string>,
) => (current === null ? null : judgmentOf(grading, names));

/** 서류철의 지금 버전이나 스킬의 AI 판정 한 줄. 판정하지 않는 배포면 null이다. */
export function judgmentOf(
  { judged, reason, error, nextAt }: KnowledgeGrading,
  names: Record<Grade, string>,
): string | null {
  if (judged === null) return null;
  if (judged !== 'PENDING')
    return `AI 판정: ${names[judged]}${reason ? ` — ${reason}` : ''}`;
  if (error === null) return 'AI 판정: 기다리는 중';
  const why =
    error === 'GRADE_MISSING'
      ? 'AI가 등급을 답하지 않았어요.'
      : `AI가 등급을 판정하지 못했어요. (${error})`;
  return `AI 판정: 실패 — ${why}${nextAt ? ` 다음 시도: ${timeOf(nextAt)}` : ''}`;
}

/** 변경 기록의 등급. 판정 전이었으면 고른 등급이다. */
export function recordedGrade(
  values: { grade?: DocumentGrade; picked?: Grade } | null,
  names: Record<Grade, string>,
): string {
  const grade = values?.grade === 'PENDING' ? values.picked : values?.grade;
  return grade ? names[grade] : '정하지 않음';
}

export const timeOf = (value: string) =>
  new Date(value).toLocaleString('ko-KR');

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
