'use client';

/********************************************************
 파일명 : grade-chip.tsx
 설 명 : 방 문서의 보안 등급 칩(이슈 #544). 최종 등급을 배포가 정한 이름으로 보이고, 마우스를 올리거나 초점을 두면
 AI 판정과 이유를 보인다. 최종 등급은 사람이 정했을 수 있어 이유가 어느 판정을 설명하는지 함께 적는다.
 *********************************************************/

import {
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
} from '@/components/ui/tooltip';
import type {
  DocumentGrade,
  Grade,
  ThreadDocument,
} from '@/lib/api/thread-documents';
import { cn } from '@/lib/utils';

const tones: Record<DocumentGrade, string> = {
  NORMAL: 'bg-muted text-muted-foreground',
  INTERNAL:
    'bg-amber-100 text-amber-800 dark:bg-amber-900/40 dark:text-amber-300',
  SECRET: 'bg-destructive/10 text-destructive',
  PENDING: 'border border-dashed text-muted-foreground',
};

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
              'cursor-default rounded-full px-2 py-0.5 font-medium focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring',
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
