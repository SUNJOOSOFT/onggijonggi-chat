/********************************************************
 파일명 : rename-session.ts (lib/chat)
 설 명 : 1:1 대화의 이름 바꾸기(이슈 #509). 사이드바와 대화 머리글이 같은 경로를 쓴다.
 화면(스토어)을 먼저 바꿔 바로 보이게 하고 서버에 저장한다. 저장이 실패하면 서버가 마지막으로 받아들인 이름으로
 되돌린다 — 직접 바꾼 제목은 서버 목록이 덮어쓰지 않아서(titleCustomized), 되돌리지 않으면 서버와 계속 어긋난다.

 저장이 겹칠 수 있다(머리글과 사이드바에서 연달아 바꾸기 등). 그래서 제목을 비교하지 않고 시도에 순번을 매긴다.
 대화마다 진행 중인 저장이 모두 끝났을 때, 마지막 시도가 실패했으면 성공한 시도 중 가장 나중 것(없으면 처음
 이름)으로 되돌린다. 둘 다 실패하면 처음 이름으로, 앞의 것만 성공했으면 그 이름으로 돌아간다.
 *********************************************************/

import { toast } from 'sonner';

import { renameSessionOnServer } from '@/lib/api/chat';
import { resolveChatError } from '@/lib/api/errors';
import {
  type ChatSession,
  useChatSessionsStore,
} from '@/lib/store/chat-sessions';

type Saved = Pick<ChatSession, 'title' | 'titleCustomized'>;

interface Attempts {
  /** 가장 나중에 보낸 시도의 순번과 그 제목. */
  latest: { seq: number; title: string; failed: boolean };
  /** 끝나지 않은 시도 수. */
  inFlight: number;
  /** 서버가 받아들였다고 확인된 이름과 그 시도의 순번(처음 이름은 0). */
  confirmed: Saved & { seq: number };
}

const attemptsById = new Map<string, Attempts>();
let nextSeq = 1;

export function renameChatSession(id: string, title: string): void {
  const before = useChatSessionsStore
    .getState()
    .sessions.find((session) => session.id === id);
  if (!before) return;
  useChatSessionsStore.getState().renameSession(id, title);
  const after = useChatSessionsStore
    .getState()
    .sessions.find((session) => session.id === id);
  // 빈 제목은 스토어가 무시한다 — 바뀐 게 없으면 서버에도 보내지 않는다.
  if (
    !after ||
    (after.title === before.title &&
      after.titleCustomized === before.titleCustomized)
  ) {
    return;
  }

  const seq = nextSeq++;
  const attempts: Attempts = attemptsById.get(id) ?? {
    latest: { seq: 0, title: before.title, failed: false },
    inFlight: 0,
    confirmed: {
      title: before.title,
      titleCustomized: before.titleCustomized,
      seq: 0,
    },
  };
  attempts.latest = { seq, title: after.title, failed: false };
  attempts.inFlight += 1;
  attemptsById.set(id, attempts);

  renameSessionOnServer(id, after.title)
    .then(
      () => {
        if (seq > attempts.confirmed.seq) {
          attempts.confirmed = {
            title: after.title,
            titleCustomized: true,
            seq,
          };
        }
      },
      (cause: Error) => {
        // 서버에 없는 대화(첫 메시지가 전송 실패로만 남은 새 대화)는 로컬 이름이 전부라 받아들인 것으로 본다.
        if (resolveChatError(cause).code === 'NOT_FOUND') {
          if (seq > attempts.confirmed.seq) {
            attempts.confirmed = {
              title: after.title,
              titleCustomized: true,
              seq,
            };
          }
          return;
        }
        if (seq === attempts.latest.seq) attempts.latest.failed = true;
      },
    )
    .finally(() => {
      attempts.inFlight -= 1;
      if (attempts.inFlight > 0) return;
      attemptsById.delete(id);
      if (!attempts.latest.failed) return;
      const exists = useChatSessionsStore
        .getState()
        .sessions.some((session) => session.id === id);
      if (!exists) return; // 그사이 지워진 대화다.
      const { seq: _seq, ...saved } = attempts.confirmed;
      useChatSessionsStore
        .getState()
        .revertRename(id, attempts.latest.title, saved);
      toast.error(
        '이름을 저장하지 못해 이전 이름으로 되돌렸어요. 다시 시도해 주세요.',
      );
    });
}
