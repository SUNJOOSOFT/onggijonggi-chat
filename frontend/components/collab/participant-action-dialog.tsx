'use client';

/********************************************************
 파일명 : participant-action-dialog.tsx (components/collab)
 설 명 : 참여자 제거·나가기·소유권 위임의 확인 대화상자(이슈 #23). 위임은 되돌리려면 상대가 다시 위임해줘야 하는
 무거운 동작이라 나가기·제거와 같은 절차를 둔다. 방(CollabRoom)에 하나만 두고 대화 상대 목록의 열과 서랍이 함께 쓴다.
 *********************************************************/

import {
  AlertDialog,
  AlertDialogAction,
  AlertDialogCancel,
  AlertDialogContent,
  AlertDialogDescription,
  AlertDialogFooter,
  AlertDialogHeader,
  AlertDialogTitle,
} from '@/components/ui/alert-dialog';
import { useEffect, useRef } from 'react';
import type { ParticipantManager } from './use-participant-manager';

export function ParticipantActionDialog({
  manager,
}: {
  manager: ParticipantManager;
}) {
  const { pending } = manager;
  // 닫히는 순간에는 pending이 이미 null이라, 열려 있던 동안의 돌아갈 자리를 따로 둔다.
  const returnFocusRef = useRef<HTMLElement | null>(null);
  useEffect(() => {
    if (pending) returnFocusRef.current = pending.returnFocus ?? null;
  }, [pending]);
  return (
    <AlertDialog
      open={pending !== null}
      onOpenChange={(next) => {
        if (!next) manager.cancel();
      }}
    >
      <AlertDialogContent
        onCloseAutoFocus={(event) => {
          // 메뉴에서 연 대화상자는 스스로는 돌아갈 자리를 잃는다 — 그 줄의 메뉴 버튼으로 돌려준다. 제거해 그 줄이
          // 사라졌으면 기본 동작에 맡긴다.
          const back = returnFocusRef.current;
          returnFocusRef.current = null;
          if (back?.isConnected) {
            event.preventDefault();
            back.focus();
          }
        }}
      >
        <AlertDialogHeader>
          <AlertDialogTitle>
            {pending?.kind === 'transfer'
              ? '소유권을 넘길까요?'
              : pending?.target.self
                ? '이 방에서 나갈까요?'
                : '참여자를 제거할까요?'}
          </AlertDialogTitle>
          <AlertDialogDescription>
            {pending?.kind === 'transfer'
              ? `${pending.target.displayName}님에게 소유권을 넘깁니다. 되돌리려면 상대가 다시 위임해줘야 합니다.`
              : pending?.target.self
                ? '더 이상 이 방의 메시지를 볼 수 없게 됩니다.'
                : `${pending?.target.displayName}님을 이 방에서 제거합니다.`}
          </AlertDialogDescription>
        </AlertDialogHeader>
        <AlertDialogFooter>
          <AlertDialogCancel>취소</AlertDialogCancel>
          <AlertDialogAction onClick={() => void manager.confirm()}>
            확인
          </AlertDialogAction>
        </AlertDialogFooter>
      </AlertDialogContent>
    </AlertDialog>
  );
}
