'use client';

/********************************************************
 파일명 : tool-confirmation-dialog.tsx (components)
 설 명 : AI가 파일을 만들거나 방 문서로 등록하기 직전에 요청자에게 한 번 묻는 모달(이슈 #435). 1:1과 협업방이 함께
 쓴다. 요청자(confirmation.mine)인 화면만 띄운다.

 답하면 서버가 기다림을 풀고 tool.confirmation으로 결과를 알린다 — 그 알림이 방 상태의 확인을 지워 모달이
 닫힌다. 그래서 여기서 직접 닫지 않는다. 답하지 않고 닫는 길은 두지 않는다 — 닫아도 AI는 시간이 다 될 때까지
 기다리므로, 만들지 않으려면 "만들지 않기"를 누르게 한다. 시간이 지나면 서버가 실행하지 않고 모달도 닫힌다.

 남은 시간은 서버가 보낸 순간의 남은 시간(expiresInMs)에서 받은 뒤 흐른 시간을 빼서 센다. PC 시계의 "시각"은 쓰지
 않으므로(performance.now는 흐른 시간만 잰다) PC 시계가 몇 분 틀려도 남은 초가 맞다. 방에 다시 들어와 같은 확인을 다시
 받으면 서버가 그때 남은 시간을 보내므로, 그 값으로 다시 센다.
 남은 초는 안내일 뿐이고 늦었는지는 서버가 판단한다 — 알림이 오는 데 걸린 만큼 화면이 조금 먼저 0이 될 수 있어,
 0이어도 "만들기"를 막지 않는다. 정말 늦었으면 서버가 404로 답해 그 문구를 보인다.
 *********************************************************/

import { useEffect, useState } from 'react';

import {
  AlertDialog,
  AlertDialogContent,
  AlertDialogDescription,
  AlertDialogHeader,
  AlertDialogTitle,
} from '@/components/ui/alert-dialog';
import { Button } from '@/components/ui/button';
import { decideToolConfirmation } from '@/lib/api/tool-confirmations';
import type { RoomConfirmation } from '@/lib/chat/room-state';
import { withoutDisguising } from '@/lib/chat/visible-text';

/** 무엇을 하려는지 한 문장. 대상(제목·파일 이름)이 없으면 일반 문장이다. */
export function confirmationQuestion(
  kind: string,
  target: string | null,
): string {
  const name = target ? `「${withoutDisguising(target)}」` : null;
  switch (kind) {
    case 'DOCUMENT_CREATE':
      return name
        ? `새 문서 ${name}을(를) 만들어 방에 등록할까요?`
        : '새 문서를 만들어 방에 등록할까요?';
    case 'DOCUMENT_REVISE':
      return name
        ? `${name}의 개정본을 만들어 방 문서로 등록할까요?`
        : '개정본을 만들어 방 문서로 등록할까요?';
    default:
      return 'AI가 파일을 만들어 방에 등록하려고 합니다. 진행할까요?';
  }
}

/**
 * 남은 초 — 받을 때 남은 시간에서 받은 뒤 흐른 시간을 뺀다. 안내용이라 버튼을 막는 데 쓰지 않는다.
 * 음수로 보이지 않게 0에서 멈추고, 흐른 시간이 아직 반영되기 전(음수)이면 0으로 본다.
 */
function secondsLeft(expiresInMs: number, elapsedMs: number): number {
  return Math.max(0, Math.ceil((expiresInMs - Math.max(0, elapsedMs)) / 1000));
}

export function ToolConfirmationDialog({
  threadId,
  confirmation,
}: {
  threadId: string;
  /** 내가 답할 확인. null이면 닫혀 있다. */
  confirmation: RoomConfirmation | null;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const confirmationId = confirmation?.confirmationId ?? null;

  // 스톱워치 — 확인을 받은 때(started.at)와 지금(now). 새 확인이나 같은 확인의 새 남은 시간(방에 다시 들어옴)을 받으면
  // 다시 시작한다. 그리는 자리에서 바로 잡는다 — 효과에서 잡으면 받은 직후 한 번은 앞 확인의 시각으로 그려 남은 초가 튄다.
  const countdownKey =
    confirmation === null
      ? null
      : `${confirmation.confirmationId}:${confirmation.expiresInMs}`;
  const [started, setStarted] = useState(() => ({
    key: countdownKey,
    at: performance.now(),
  }));
  const [now, setNow] = useState(() => started.at);
  if (started.key !== countdownKey) {
    const at = performance.now();
    setStarted({ key: countdownKey, at });
    setNow(at);
  }

  // 다른 확인이 오면 앞 확인의 상태를 남기지 않는다.
  // biome-ignore lint/correctness/useExhaustiveDependencies: 확인이 바뀔 때만 비운다
  useEffect(() => {
    setBusy(false);
    setError(null);
  }, [confirmationId]);

  useEffect(() => {
    if (confirmationId === null) return;
    const timer = setInterval(() => setNow(performance.now()), 1000);
    return () => clearInterval(timer);
  }, [confirmationId]);

  async function decide(confirmed: boolean) {
    if (confirmation === null || busy) return;
    setBusy(true);
    setError(null);
    try {
      await decideToolConfirmation(
        threadId,
        confirmation.confirmationId,
        confirmed,
      );
      // 닫는 것은 서버의 결과 알림이 한다 — 그 사이 버튼을 다시 누르지 않게 busy를 그대로 둔다.
    } catch (cause) {
      setError(
        cause instanceof Error ? cause.message : '요청을 처리하지 못했어요.',
      );
      setBusy(false);
    }
  }

  const left = confirmation
    ? secondsLeft(confirmation.expiresInMs, now - started.at)
    : 0;

  return (
    <AlertDialog open={confirmation !== null}>
      <AlertDialogContent>
        <AlertDialogHeader>
          <AlertDialogTitle>AI 작업 확인</AlertDialogTitle>
          <AlertDialogDescription>
            {confirmation
              ? confirmationQuestion(confirmation.kind, confirmation.target)
              : ''}
          </AlertDialogDescription>
        </AlertDialogHeader>

        <p className="text-xs text-muted-foreground">
          {/* 0이어도 "지났다"고 하지 않는다 — 알림이 오는 데 걸린 만큼 화면이 먼저 0이 될 수 있고, 판단은 서버가 한다. */}
          {left > 0
            ? `${left}초 안에 답하지 않으면 만들지 않습니다.`
            : '시간 안에 답하지 않으면 만들지 않습니다.'}
        </p>

        {error && (
          <p role="alert" className="text-sm text-destructive">
            {error}
          </p>
        )}

        <div className="flex justify-end gap-2">
          <Button
            variant="outline"
            disabled={busy}
            onClick={() => decide(false)}
          >
            만들지 않기
          </Button>
          <Button disabled={busy} onClick={() => decide(true)}>
            만들기
          </Button>
        </div>
      </AlertDialogContent>
    </AlertDialog>
  );
}
