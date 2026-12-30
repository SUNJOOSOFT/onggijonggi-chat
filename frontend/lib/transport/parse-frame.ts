/********************************************************
 파일명 : parse-frame.ts (lib/transport)
 설 명 : 서버가 보낸 원시 JSON(unknown)을 WsFrame으로 검증·변환한다. 미지 type이나 스키마가
 안 맞는 프레임은 예외를 던지지 않고 null로 조용히 흘려보낸다 —
 프레임 하나가 깨졌다고 어댑터 전체(스트림 소비)가 죽으면 안 되기 때문이다. 호출부(frame-router.ts
 또는 그 소비자)가 null을 로그로 남길지는 그쪽 책임으로 남긴다.
 *********************************************************/

import { z } from 'zod';
import type { WsFrame } from './frames';

/** 방 문서 근거·웹 출처(이슈 #401)·방 대화 출처(이슈 #531)·저장된 기억(이슈 #541)을 함께 받는다. 웹 출처는 docId·chunkId·loc가 null이고, kind가 없던
 * 과거 근거도 통과해야 한다 — 하나라도 어긋나면 chat.answer 프레임 전체가 버려진다. zod는 모르는 키를
 * 버리므로 새 필드는 여기 적어야 화면까지 간다. */
const citationSchema = z.object({
  kind: z.string().optional(),
  docId: z.string().nullable().optional(),
  title: z.string(),
  snippet: z.string(),
  score: z.number(),
  /** 같은 문서에서 청크 여러 개가 근거로 쓰이면 docId가 같아지므로, 화면이 항목을 구분하는
   * 키로 쓴다. 위치가 없던 과거 메시지의 citations에는 없을 수 있다(이슈 #352). */
  chunkId: z.string().nullable().optional(),
  /** 위치가 없던 과거 메시지의 citations에는 없을 수 있다(이슈 #352). */
  loc: z.string().nullable().optional(),
  url: z.string().nullable().optional(),
  query: z.string().nullable().optional(),
  read: z.boolean().nullable().optional(),
  msgId: z.string().nullable().optional(),
  grade: z.string().nullable().optional(),
  node: z.string().nullable().optional(),
  version: z.number().nullable().optional(),
  agent: z.string().nullable().optional(),
  agents: z.array(z.string()).nullable().optional(),
  savedOn: z.string().nullable().optional(),
});

/** 이슈 #10 코멘트에서 확정된 통합 답변 패킷 — chat.token/chat.done/(제안했던)chat.citation을
 * 흡수한다. citations는 이 패킷에 아무것도 안 실려 있으면 빈 배열로 온다(옵셔널이 아니다 —
 * 서버가 항상 필드를 채워 보낸다는 게 확정 스펙의 전제). */
const chatAnswerFrameSchema = z.object({
  type: z.literal('chat.answer'),
  threadId: z.string(),
  msgId: z.string(),
  turnId: z.string().nullable(),
  model: z.string(),
  seq: z.number(),
  delta: z.string(),
  citations: z.array(citationSchema),
  restrictedResultsOmitted: z.boolean(),
  status: z.union([
    z.literal('streaming'),
    z.literal('done'),
    z.literal('cancelled'),
    z.literal('denied'),
    z.literal('failed'),
  ]),
  groundingNotice: z.union([
    z.literal('no_evidence'),
    z.literal('unavailable'),
    z.null(),
  ]),
  agent: z.union([
    z.literal('sol'),
    z.literal('fin'),
    z.literal('law'),
    z.null(),
  ]),
  // 이슈 #413 — 옛 서버는 보내지 않는다. 모르는 키는 zod가 버리므로 여기 적어야 화면까지 간다.
  offset: z.number().nullable().optional(),
  content: z.string().nullable().optional(),
  mine: z.boolean().nullable().optional(),
  // 이슈 #486 — 옛 서버는 보내지 않는다. 모르는 키는 zod가 버리므로 여기 적어야 화면까지 간다.
  askedMsgId: z.string().nullable().optional(),
  // 이슈 #417 — 옛 서버·1:1은 보내지 않거나 null이다.
  createdAt: z.string().nullable().optional(),
  // 이슈 #541 — 옛 서버는 보내지 않는다.
  memories: z
    .array(
      z.object({
        id: z.string(),
        agent: z.string(),
        agents: z.array(z.string()).optional(),
        nodeName: z.string(),
        fact: z.string(),
        status: z.string(),
        secret: z.boolean().optional(),
        cancellable: z.boolean(),
        share: z.boolean().optional(),
      }),
    )
    .optional(),
  nothingSaved: z.boolean().optional(),
  // 이슈 #617 — 옛 서버는 보내지 않는다.
  memoryChoices: z
    .array(
      z.object({
        ordinal: z.number(),
        fact: z.string(),
        marks: z.array(z.string()),
        startsOn: z.string().nullable(),
        memories: z.array(
          z.object({
            id: z.string(),
            fact: z.string(),
            agents: z.array(z.string()),
            savedOn: z.string(),
            startsOn: z.string().nullable(),
            together: z.array(z.string()),
          }),
        ),
        shared: z.boolean(),
        choosable: z.boolean(),
      }),
    )
    .optional(),
  // 이슈 #540 — 옛 서버는 보내지 않는다.
  skillDraft: z
    .object({
      id: z.string(),
      tenantKey: z.string(),
      label: z.string(),
      waiting: z.boolean(),
    })
    .nullable()
    .optional(),
  nothingDrafted: z.boolean().optional(),
  // 모르는 값이면 안내만 버린다 — 답변까지 버리지 않는다.
  webNotice: z
    .union([z.literal('failed'), z.literal('not_searched'), z.null()])
    .optional()
    .catch(null),
  // 이슈 #544 — 옛 서버는 보내지 않는다.
  stoppedSecret: z.boolean().optional(),
  // 이슈 #619 — 옛 서버는 보내지 않는다.
  minutes: z.boolean().optional(),
});

const chatMessageFrameSchema = z.object({
  type: z.literal('chat.message'),
  threadId: z.string(),
  msgId: z.string(),
  clientMsgId: z.string().nullable(),
  turnId: z.string().nullable(),
  seq: z.number(),
  from: z.string(),
  fromDisplayName: z.string(),
  content: z.string(),
  attachments: z.array(z.object({ id: z.string(), fileName: z.string() })),
  // 이슈 #486 — 옛 서버는 보내지 않는다. 모르는 키는 zod가 버리므로 여기 적어야 화면까지 간다.
  askable: z.boolean().optional(),
  createdAt: z.string().nullable().optional(),
  // 이슈 #547 — 옛 서버는 보내지 않는다.
  handoff: z
    .object({
      msgId: z.string(),
      agent: z.union([z.literal('sol'), z.literal('fin'), z.literal('law')]),
    })
    .nullish(),
});

/** 사람 하나를 가리키는 값(이슈 #130). presence 계열이 공유한다. */
const presenceParticipantSchema = z.object({
  subject: z.string(),
  displayName: z.string(),
});

const presenceJoinFrameSchema = presenceParticipantSchema.extend({
  type: z.literal('presence.join'),
  threadId: z.string(),
});

const presenceLeaveFrameSchema = presenceParticipantSchema.extend({
  type: z.literal('presence.leave'),
  threadId: z.string(),
});

const presenceSnapshotFrameSchema = z.object({
  type: z.literal('presence.snapshot'),
  threadId: z.string(),
  participants: z.array(presenceParticipantSchema),
});

/**
 * 알림 프레임(#29). severity만 union으로 좁히지 않고 무엇이 와도 받아 warning으로 접는다 —
 * 좁히면 서버가 새 severity를 추가한 순간 프론트를 배포하기 전까지 알림이 통째로 사라지는데,
 * 위험 알림에서는 그쪽이 더 위험하다(이슈 #29 확정). 필드가 아예 없는 경우도 같게 다룬다.
 */
const systemNoticeFrameSchema = z.object({
  type: z.literal('system.notice'),
  threadId: z.string().nullable(),
  severity: z
    .unknown()
    .transform((value) => (value === 'info' ? 'info' : 'warning')),
  code: z.string(),
  message: z.string(),
  traceId: z.string(),
});

/**
 * 참여자 명단 변경 통지(#129·#172). action을 union으로 좁히지 않고 무엇이 와도 문자열로
 * 받는다 — 화면은 어느 액션이든 "명단을 다시 불러와"로 쓰고 입퇴장 줄만 INVITED·REMOVED로
 * 가르는데, 좁혀 두면 서버가 새 액션을 추가한 순간 프론트를 배포하기 전까지 통지가 통째로
 * 사라진다. system.notice의 severity와 같은 판단이다.
 */
const participantChangedFrameSchema = z.object({
  type: z.literal('participant.changed'),
  threadId: z.string(),
  action: z.string(),
  subject: z.string(),
  displayName: z.string(),
  // 입퇴장 줄이 없는 변경은 null이다. 필드가 없던 서버와도 맞물리도록 없으면 null로 받는다.
  msgId: z
    .string()
    .nullish()
    .transform((value) => value ?? null),
  seq: z
    .number()
    .nullish()
    .transform((value) => value ?? null),
  createdAt: z.string().nullable().optional(),
});

/** 승인 요청의 생성·처리(이슈 #407). event를 좁히지 않는 이유는 participant.changed의 action과 같다. */
const approvalChangedFrameSchema = z.object({
  type: z.literal('approval.changed'),
  threadId: z.string(),
  approvalId: z.string(),
  event: z.string(),
  requesterSubject: z.string(),
  requesterDisplayName: z.string(),
  targetSubject: z.string(),
  targetDisplayName: z.string(),
  // 승인 줄을 남기지 못한 사건은 null이다.
  msgId: z
    .string()
    .nullish()
    .transform((value) => value ?? null),
  seq: z
    .number()
    .nullish()
    .transform((value) => value ?? null),
  // 원글 id와 반려 사유(이슈 #416). 이 필드가 없던 서버와도 맞물리도록 없으면 null로 읽는다.
  originMsgId: z
    .string()
    .nullish()
    .transform((value) => value ?? null),
  reason: z
    .string()
    .nullish()
    .transform((value) => value ?? null),
  createdAt: z.string().nullable().optional(),
});

/** 시작 전 @AI 턴의 대기·취소(이슈 #160). agent·askedMsgId는 옛 서버가 보내지 않는다(이슈 #551). */
const chatQueuedFrameSchema = z.object({
  type: z.literal('chat.queued'),
  threadId: z.string(),
  turnId: z.string().nullable(),
  status: z.union([z.literal('queued'), z.literal('cancelled')]),
  agent: z
    .union([z.literal('sol'), z.literal('fin'), z.literal('law')])
    .nullish(),
  askedMsgId: z.string().nullish(),
});

/** 클라이언트 ping에 대한 응답(이슈 #160). 필드가 없다. */
const pongFrameSchema = z.object({
  type: z.literal('pong'),
});

/** 같은 방의 다른 사람이 입력 중인지. */
const chatTypingFrameSchema = presenceParticipantSchema.extend({
  type: z.literal('chat.typing'),
  threadId: z.string(),
  active: z.boolean(),
});

/** presence가 없는 방(DIRECT)의 구독 완료(이슈 #382). */
const roomSubscribedFrameSchema = z.object({
  type: z.literal('room.subscribed'),
  threadId: z.string(),
});

/** AI 턴의 도구 실행 시작·끝(이슈 #397). kind는 모르는 코드도 받는다 — 문구는 화면이 고르고 모르면 일반 문구다. */
const chatActivityFrameSchema = z.object({
  type: z.literal('chat.activity'),
  threadId: z.string(),
  msgId: z.string(),
  turnId: z.string().nullable(),
  kind: z.string(),
  target: z.string().nullable(),
  active: z.boolean(),
  agent: z.union([
    z.literal('sol'),
    z.literal('fin'),
    z.literal('law'),
    z.null(),
  ]),
  seq: z.number().nullish(),
});

/** 연결 수립 자체가 실패하는 경우처럼 특정 방에 속하지 않는 오류는 threadId가 null일 수
 * 있다(ErrorFrame.java 주석과 동일 계약). */
const wsErrorFrameSchema = z.object({
  type: z.literal('error'),
  threadId: z.string().nullable(),
  code: z.string(),
  message: z.string(),
  traceId: z.string(),
  clientMsgId: z.string().nullish(),
});

/** type 필드로 판별하는 유니온. 알려진 14개 타입 중 하나와 정확히 일치하지 않으면(미지 타입
 * 포함) 파싱이 실패한다 — parseFrame이 그 실패를 null로 흡수한다. frames.ts의 WsFrame 유니온에
 * 타입을 더하면 여기 스키마도 함께 더해야 한다 — 빠뜨리면 컴파일은 통과하고 그 프레임만
 * 조용히 버려진다. */
const wsFrameSchema = z.discriminatedUnion('type', [
  chatAnswerFrameSchema,
  chatMessageFrameSchema,
  presenceJoinFrameSchema,
  presenceLeaveFrameSchema,
  presenceSnapshotFrameSchema,
  participantChangedFrameSchema,
  systemNoticeFrameSchema,
  wsErrorFrameSchema,
  chatQueuedFrameSchema,
  pongFrameSchema,
  chatTypingFrameSchema,
  roomSubscribedFrameSchema,
  approvalChangedFrameSchema,
  chatActivityFrameSchema,
]);

/** 이미 JSON.parse된 값을 검증한다. 객체가 아니거나, type이 없거나, 알려지지 않은 type이거나,
 * 필드 스키마가 안 맞으면 null. */
export function parseFrame(raw: unknown): WsFrame | null {
  const result = wsFrameSchema.safeParse(raw);
  return result.success ? result.data : null;
}

/** WS 메시지(event.data)나 NDJSON 한 줄처럼 아직 파싱 전인 원문 문자열을 받는 편의 함수.
 * JSON 자체가 깨져 있어도(전송 중 잘림 등) 예외 대신 null을 반환한다. */
export function parseFrameFromText(text: string): WsFrame | null {
  let raw: unknown;
  try {
    raw = JSON.parse(text);
  } catch {
    return null;
  }
  return parseFrame(raw);
}
