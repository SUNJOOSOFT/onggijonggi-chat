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
import type { ParticipantManager } from './use-participant-manager';

export function ParticipantActionDialog({
  manager,
}: {
  manager: ParticipantManager;
}) {
  const { pending } = manager;
  return (
    <AlertDialog
      open={pending !== null}
      onOpenChange={(next) => {
        if (!next) manager.cancel();
      }}
    >
      <AlertDialogContent>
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
