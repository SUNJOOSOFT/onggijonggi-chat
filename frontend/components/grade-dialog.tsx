'use client';

/********************************************************
 파일명 : grade-dialog.tsx
 설 명 : 방 문서의 보안 등급을 바꾸는 창(이슈 #544). doc은 창을 연 순간의 문서다 — 목록 폴링이 바꾼 값을 쓰면
 다시 보낸 요청이 다른 요청이 되고, 사용자가 보지 않은 판정을 확인한 것으로 남는다.
 실패해도 창을 남겨 같은 요청 UUID로 다시 보내고, 등급이나 이유를 바꾸면 새 UUID를 쓴다.
 *********************************************************/

import { useState } from 'react';
import { gradeName, judgement } from '@/components/grade-chip';
import {
  AlertDialog,
  AlertDialogCancel,
  AlertDialogContent,
  AlertDialogDescription,
  AlertDialogFooter,
  AlertDialogHeader,
  AlertDialogTitle,
} from '@/components/ui/alert-dialog';
import { Button } from '@/components/ui/button';
import { Textarea } from '@/components/ui/textarea';
import type {
  Grade,
  ThreadDocument,
  ThreadDocumentGradeChange,
} from '@/lib/api/thread-documents';

/** 서버의 순서와 같다. 판정 전은 기밀로 보고 견준다. */
const order = { NORMAL: 0, INTERNAL: 1, SECRET: 2, PENDING: 2 };

export function GradeDialog({
  doc,
  names,
  busy,
  error,
  onSubmit,
  onClose,
}: {
  doc: ThreadDocument;
  names: Record<Grade, string>;
  busy: boolean;
  error: string;
  onSubmit: (change: ThreadDocumentGradeChange) => void;
  onClose: () => void;
}) {
  const [grade, setGrade] = useState<Grade | null>(
    doc.gradeTargets.length === 1 ? doc.gradeTargets[0] : null,
  );
  const [reason, setReason] = useState('');
  const [requestId, setRequestId] = useState(() => crypto.randomUUID());
  const lowering = grade !== null && order[grade] < order[doc.grade];

  return (
    <AlertDialog
      open
      onOpenChange={(next) => {
        if (!next && !busy) onClose();
      }}
    >
      <AlertDialogContent>
        <AlertDialogHeader>
          <AlertDialogTitle>보안 등급 변경</AlertDialogTitle>
          <AlertDialogDescription className="break-all">
            {`"${doc.fileName}"의 지금 등급은 ${gradeName(doc.grade, names)}입니다. ${judgement(doc, names)}`}
          </AlertDialogDescription>
        </AlertDialogHeader>
        <form
          className="space-y-4 text-sm"
          onSubmit={(event) => {
            event.preventDefault();
            if (!grade || busy) return;
            onSubmit({
              requestId,
              grade,
              expected: doc.grade,
              expectedJudged: doc.judgedGrade,
              reason: reason.trim() || null,
            });
          }}
        >
          <fieldset disabled={busy} className="flex flex-wrap gap-4">
            <legend className="mb-2 font-medium">바꿀 등급</legend>
            {doc.gradeTargets.map((target) => (
              <label key={target} className="flex items-center gap-2">
                <input
                  type="radio"
                  name="grade"
                  checked={grade === target}
                  onChange={() => {
                    setGrade(target);
                    setRequestId(crypto.randomUUID());
                  }}
                />
                {names[target]}
              </label>
            ))}
          </fieldset>
          <div className="space-y-1">
            <label htmlFor="grade-reason" className="font-medium">
              이유{lowering ? '(필수)' : '(선택)'}
            </label>
            <Textarea
              id="grade-reason"
              value={reason}
              maxLength={500}
              required={lowering}
              disabled={busy}
              aria-describedby="grade-reason-note"
              onChange={(event) => {
                setReason(event.target.value);
                setRequestId(crypto.randomUUID());
              }}
            />
            <p id="grade-reason-note" className="text-xs text-muted-foreground">
              이유는 변경 기록에 남고 지울 수 없습니다.
            </p>
          </div>
          {error && (
            <p role="alert" className="text-destructive">
              {error}
            </p>
          )}
          <AlertDialogFooter>
            <AlertDialogCancel disabled={busy}>취소</AlertDialogCancel>
            <Button
              type="submit"
              disabled={busy || !grade || (lowering && !reason.trim())}
            >
              등급 바꾸기
            </Button>
          </AlertDialogFooter>
        </form>
      </AlertDialogContent>
    </AlertDialog>
  );
}
