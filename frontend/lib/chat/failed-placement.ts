/********************************************************
 파일명 : failed-placement.ts (lib/chat)
 설 명 : 전송 실패 메시지(이슈 #226)를 보낸 자리에 끼워 넣는다. 실패 항목은 서버가 받은 적이 없어
 seq가 없으므로, 실패한 시점에 화면에 있던 마지막 서버 메시지의 seq(afterSeq)를 자리표로 함께
 저장한다. 그 뒤에 온 메시지(재연결 후 새로 보낸 것, AI 답변)는 실패 항목 아래로 이어진다.
 자리표가 없는 항목(이력을 받기 전에 보낸 것, 이 값이 생기기 전에 저장된 것)은 맨 아래에 둔다 — 이력을 받으면
 부르는 쪽(chat.tsx)이 그 끝을 자리로 준다.
 *********************************************************/

export interface PlacedFailure {
  /** 실패한 시점에 화면에 있던 마지막 서버 메시지의 seq. 빈 대화였으면 0. 모르면 비우고, 맨 아래에 놓인다. */
  afterSeq?: number;
}

/**
 * 서버 메시지(seq 오름차순)와 실패 항목(생긴 순서)을 한 줄로 합친다.
 * 각 실패 항목은 자기 afterSeq보다 큰 seq의 첫 서버 메시지 바로 앞에 놓이고, 같은 자리의 실패끼리는
 * 생긴 순서를 지킨다. afterSeq가 없거나 모든 서버 메시지보다 크면 맨 아래로 간다.
 */
export function placeFailedMessages<
  M extends { seq: number },
  F extends PlacedFailure,
>(
  messages: readonly M[],
  failures: readonly F[],
): Array<{ kind: 'message'; message: M } | { kind: 'failed'; failed: F }> {
  const placed: Array<
    { kind: 'message'; message: M } | { kind: 'failed'; failed: F }
  > = [];
  const pending = [...failures];
  for (const message of messages) {
    for (let i = 0; i < pending.length; ) {
      const after = pending[i].afterSeq;
      if (after !== undefined && after < message.seq) {
        placed.push({ kind: 'failed', failed: pending[i] });
        pending.splice(i, 1);
      } else {
        i += 1;
      }
    }
    placed.push({ kind: 'message', message });
  }
  for (const failed of pending) placed.push({ kind: 'failed', failed });
  return placed;
}
