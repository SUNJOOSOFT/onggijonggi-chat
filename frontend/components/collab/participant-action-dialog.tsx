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
import { PEOPLE_FOCUS_ATTR } from './speaker-panel';
import type { ParticipantManager } from './use-participant-manager';

/** 대화상자를 닫은 뒤 포커스를 둘 자리. 받지 못하는 것(사라졌거나·꺼졌거나·숨은 것)은 건너뛴다. */
function focusFirst(candidates: (HTMLElement | null | undefined)[]): boolean {
  for (const candidate of candidates) {
    if (!candidate?.isConnected) continue;
    candidate.focus();
    if (document.activeElement === candidate) return true;
  }
  return false;
}

export function ParticipantActionDialog({
  manager,
}: {
  manager: ParticipantManager;
}) {
  const { pending } = manager;
  // 닫히는 순간에는 pending이 이미 null이라, 열려 있던 동안의 돌아갈 자리를 따로 둔다.
  const returnFocusRef = useRef<HTMLElement | null>(null);
  // 확인으로 닫았는지. 확인한 동작은 명단을 바꾸므로(줄이 사라지거나 메뉴가 없어지고, 처리하는 동안 메뉴 버튼이 꺼진다)
  // 메뉴 버튼 대신 참여자 목록 구역으로 포커스를 둔다.
  const confirmedRef = useRef(false);
  useEffect(() => {
    if (pending) {
      returnFocusRef.current = pending.returnFocus ?? null;
      confirmedRef.current = false;
    }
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
          // 메뉴에서 연 대화상자는 스스로는 돌아갈 자리를 잃는다(열릴 때 포커스가 있던 메뉴 항목이 사라진다).
          // 취소면 그 줄의 메뉴 버튼으로, 확인이거나 그 버튼이 포커스를 받지 못하면 참여자 목록 구역으로 둔다.
          // 구역은 그 줄이 있던 목록을 먼저, 없으면(창이 넓어져 서랍이 닫힘 등) 지금 보이는 목록을 쓴다.
          const back = returnFocusRef.current;
          returnFocusRef.current = null;
          if (!back) return;
          event.preventDefault();
          const attr = `[${PEOPLE_FOCUS_ATTR}]`;
          focusFirst([
            confirmedRef.current ? null : back,
            back.closest<HTMLElement>(attr),
            ...document.querySelectorAll<HTMLElement>(attr),
          ]);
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
          <AlertDialogAction
            onClick={() => {
              confirmedRef.current = true;
              void manager.confirm();
            }}
          >
            확인
          </AlertDialogAction>
        </AlertDialogFooter>
      </AlertDialogContent>
    </AlertDialog>
  );
}
