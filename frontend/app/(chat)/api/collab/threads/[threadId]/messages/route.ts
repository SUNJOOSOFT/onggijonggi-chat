/********************************************************
 파일명 : route.ts (app/(chat)/api/collab/threads/[threadId]/messages)
 설 명 : [MOCK] 방 진입 시 과거 대화 조회 목업(이슈 #190). 실 BFF 설정 시 우회된다.

 목업엔 메시지 저장소가 없다 — mocks/ws-server.ts는 받은 프레임을 방송만 하고 남기지 않는다.
 그래서 "이력이 실제로 화면에 붙는가"를 눈으로 보려는 용도로 고정 배열을 돌려준다. 같은 이유로
 방마다 다르게 꾸미지 않는다(participants 목업과 같은 결).

 seq를 0·1·2로 촘촘히 두지 않고 띄엄띄엄 둔 것은 의도적이다. 서버가 seq를 블록으로 예약해
 쓰지 않은 번호가 구멍으로 남는데, 클라이언트가 그 구멍을 "아직 안 온 메시지"로 오해하면
 안 된다 — 목업이 그 상황을 기본값으로 보여준다.
 *********************************************************/

import { isMockMode } from '@/lib/api/config';
import type { ThreadMessageItem } from '@/lib/api/thread-history';
import { sharedMeetingsMock } from '@/mocks/meetings';

const MESSAGES: ThreadMessageItem[] = [
  {
    id: 'mock-msg-1',
    seq: 0,
    athKind: 'HUMAN',
    status: 'COMPLETE',
    content: '지난번 계약서 검토 어디까지 됐나요?',
    authorSubject: 'mock-member',
    authorDisplayName: '동료 목업 사용자',
    createdAt: '2026-09-10T01:00:00Z',
    completedAt: '2026-09-10T01:00:00Z',
    attachments: [],
  },
  {
    id: 'mock-msg-2',
    seq: 3,
    athKind: 'HUMAN',
    status: 'COMPLETE',
    content: '@AI 3조만 요약해줘',
    authorSubject: 'mock-owner',
    authorDisplayName: '나',
    createdAt: '2026-09-10T01:01:00Z',
    completedAt: '2026-09-10T01:01:00Z',
    attachments: [],
  },
  {
    id: 'mock-msg-3',
    seq: 4,
    athKind: 'AGENT',
    status: 'COMPLETE',
    content: '「목업 이력」 3조는 지급 조건을 다룹니다.',
    authorSubject: null,
    authorDisplayName: null,
    createdAt: '2026-09-10T01:01:02Z',
    completedAt: '2026-09-10T01:01:09Z',
    attachments: [],
  },
  {
    id: 'mock-msg-4',
    seq: 6,
    athKind: 'HUMAN',
    status: 'COMPLETE',
    content: '@SOL 회의록 정리해서 알려줘',
    authorSubject: 'mock-owner',
    authorDisplayName: '나',
    createdAt: '2026-12-29T01:18:00Z',
    completedAt: '2026-12-29T01:18:00Z',
    attachments: [],
  },
  {
    id: 'mock-msg-5',
    seq: 7,
    athKind: 'AGENT',
    status: 'COMPLETE',
    content:
      '「목업 이력」 일시: 2026년 12월 29일\n\n- 외주 용역비 승인 기준을 바꾸기로 함\n- 옛 자료를 옮기는 범위는 아직 정하지 않음',
    authorSubject: null,
    authorDisplayName: null,
    createdAt: '2026-12-29T01:18:02Z',
    completedAt: '2026-12-29T01:18:20Z',
    attachments: [],
    agent: 'sol',
    minutes: true,
  },
];

export async function GET(
  _request: Request,
  { params }: { params: Promise<{ threadId: string }> },
) {
  if (!isMockMode()) {
    return new Response('Mock disabled: real BFF is configured', {
      status: 404,
    });
  }

  const { threadId } = await params;
  return Response.json(
    MESSAGES.map((message) =>
      message.minutes
        ? {
            ...message,
            meeting: sharedMeetingsMock().refOf(threadId, message.id),
          }
        : message,
    ),
  );
}
