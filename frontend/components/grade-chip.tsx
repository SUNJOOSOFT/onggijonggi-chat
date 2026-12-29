'use client';

/********************************************************
 파일명 : grade-chip.tsx
 설 명 : 방 문서의 보안 등급 칩(이슈 #544). 최종 등급을 배포가 정한 이름으로 보이고, 마우스를 올리거나 초점을 두면
 AI 판정과 이유를 보인다. 최종 등급은 사람이 정했을 수 있어 이유가 어느 판정을 설명하는지 함께 적는다.
 근거·출력처럼 이유가 없는 곳의 칩(GradeTag)과 답변 아래 표시(AnswerGradeNote)도 여기 둔다. 이름과 문서 등급은 방 문서
 목록(ThreadDocumentsProvider)이 GradesContext로 내려 준다. 목록이 없거나 아직 못 읽었으면 기본 이름을 쓴다.
 *********************************************************/

import { createContext, useContext } from 'react';

import { LockIcon } from '@/components/icons';
import {
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
} from '@/components/ui/tooltip';
import type { Citation } from '@/lib/api/chat';
import type {
  DocumentGrade,
  Grade,
  ThreadDocument,
  ThreadDocumentsListing,
} from '@/lib/api/thread-documents';
import { citationGrade, topGrade } from '@/lib/chat/citations';
import { cn } from '@/lib/utils';

const tones: Record<DocumentGrade, string> = {
  NORMAL: 'bg-muted text-muted-foreground',
  INTERNAL:
    'bg-amber-100 text-amber-800 dark:bg-amber-900/40 dark:text-amber-300',
  SECRET: 'bg-destructive/10 text-destructive',
  PENDING: 'border border-dashed text-muted-foreground',
};

const chip = 'rounded-full px-2 py-0.5 font-medium';

type Grades = Pick<ThreadDocumentsListing, 'documents' | 'gradeNames'>;

export const NO_GRADES: Grades = {
  documents: [],
  gradeNames: { NORMAL: '일반', INTERNAL: '대외비', SECRET: '기밀' },
};

export const GradesContext = createContext(NO_GRADES);

export function gradeName(
  grade: DocumentGrade,
  names: Record<Grade, string>,
): string {
  return grade === 'PENDING' ? '등급 판정 전' : names[grade];
}

/** 태깅이 꺼진 배포의 기본 등급에는 이유가 없다. AI가 판정했다고 적지 않는다. */
export function judgement(
  doc: ThreadDocument,
  names: Record<Grade, string>,
): string {
  if (doc.judgedGrade === 'PENDING')
    return 'AI가 아직 등급을 판정하지 않았어요.';
  const name = gradeName(doc.judgedGrade, names);
  return doc.gradeReason
    ? `AI 판정: ${name} — ${doc.gradeReason}`
    : `기준 등급: ${name}`;
}

export function GradeChip({
  doc,
  names,
}: {
  doc: ThreadDocument;
  names: Record<Grade, string>;
}) {
  return (
    <TooltipProvider delayDuration={0}>
      <Tooltip>
        <TooltipTrigger asChild>
          <button
            type="button"
            className={cn(
              chip,
              'cursor-default focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring',
              tones[doc.grade],
            )}
          >
            {gradeName(doc.grade, names)}
          </button>
        </TooltipTrigger>
        <TooltipContent className="max-w-72 break-words text-xs">
          {judgement(doc, names)}
        </TooltipContent>
      </Tooltip>
    </TooltipProvider>
  );
}

export function GradeTag({ grade }: { grade: DocumentGrade }) {
  const { gradeNames } = useContext(GradesContext);
  return (
    <span className={cn(chip, 'whitespace-nowrap', tones[grade])}>
      {gradeName(grade, gradeNames)}
    </span>
  );
}

/** 방 문서·서류철·기억 근거의 등급. 일반이거나 모르면 아무것도 붙이지 않는다. */
export function CitationGrade({ citation }: { citation: Citation }) {
  const { documents } = useContext(GradesContext);
  const grade = citationGrade(citation, documents);
  return grade === null || grade === 'NORMAL' ? null : (
    <GradeTag grade={grade} />
  );
}

/**
 * 대외비 이상인 방 문서나 서류철, 기억을 근거로 쓴 답변 아래의 표시. 근거 목록을 펼치지 않아도 보인다.
 * stoppedSecret은 멈춘 답변에 저장된 등급이 기밀이라는 값이다 — 멈춘 답변은 근거가 없어 이것으로 정한다.
 */
export function AnswerGradeNote({
  citations,
  stoppedSecret,
}: { citations: Citation[]; stoppedSecret?: boolean }) {
  const { documents, gradeNames } = useContext(GradesContext);
  const grade = stoppedSecret ? 'SECRET' : topGrade(citations, documents);
  if (grade === null) return null;
  return (
    <p
      className={cn(
        chip,
        'flex w-fit items-center gap-1 text-xs',
        tones[grade],
      )}
    >
      <span aria-hidden="true" className="flex">
        <LockIcon size={12} />
      </span>
      {gradeNames[grade]} 근거 포함
    </p>
  );
}
