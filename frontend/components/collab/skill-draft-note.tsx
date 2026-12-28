/********************************************************
 파일명 : skill-draft-note.tsx (components/collab)
 설 명 : 답변이 만든 스킬 초안의 확인 문구(이슈 #540). 모델이 쓴 글이 아니라 서버가 저장한 값으로 그린다. 승인하는 화면의 링크는 그
 화면을 열 수 있는 플랫폼 관리자에게만 보인다.
 *********************************************************/

import Link from 'next/link';
import { useEffect, useState } from 'react';

import { listAgentTenants } from '@/lib/api/agents';
import { withoutDisguising } from '@/lib/chat/visible-text';
import type { SkillDraft } from '@/lib/transport/frames';

/** 한꺼번에 그려지는 초안들이 요청을 나눠 쓴다. 답이 오면 비워, 권한이 바뀐 뒤 다시 들어오면 새로 묻는다. */
let asking: Promise<boolean> | null = null;
function askPlatformAdmin(): Promise<boolean> {
  asking ??= listAgentTenants()
    .then(
      () => true,
      () => false,
    )
    .finally(() => {
      asking = null;
    });
  return asking;
}

/** 플랫폼 관리자만 읽을 수 있는 API로 묻는다(app-sidebar.tsx와 같은 판정). */
function usePlatformAdmin(needed: boolean): boolean {
  const [admin, setAdmin] = useState(false);
  useEffect(() => {
    if (!needed) return;
    let alive = true;
    void askPlatformAdmin().then((value) => {
      if (alive) setAdmin(value);
    });
    return () => {
      alive = false;
    };
  }, [needed]);
  return admin;
}

export function SkillDraftNote({ draft }: { draft: SkillDraft }) {
  const admin = usePlatformAdmin(draft.waiting);
  return (
    <p className="mt-1 break-words text-xs text-muted-foreground">
      {draft.waiting
        ? '스킬 초안을 만들었어요. 관리자가 승인하면 쓰입니다'
        : '관리자가 확인을 마친 스킬 초안이에요'}
      {`: '${withoutDisguising(draft.label)}'`}
      {draft.waiting && admin && (
        <>
          {' '}
          <Link
            href={`/admin/knowledge?tab=skills&tenant=${encodeURIComponent(draft.tenantKey)}`}
            className="underline underline-offset-2"
          >
            스킬 관리에서 보기
          </Link>
        </>
      )}
    </p>
  );
}
