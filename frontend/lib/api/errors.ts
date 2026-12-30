/********************************************************
 파일명 : errors.ts (lib/api)
 설 명 : BFF 에러 모델. 서버의 공통 에러 봉투 {error:{code,message,traceId}}를 code 기준으로
 사용자 친화 문구에 매핑한다. 서버 message는 내부 상세를 담을 수 있어 노출하지 않고,
 CLIENT가 code로 자체 문구를 고른다. 순수 함수만 두어 단위 검증 가능하게 한다.
 *********************************************************/

/** 알려진 에러 코드 — EDGE·CORE 실측 기준. */
export type BffErrorCode =
  | 'VALIDATION_ERROR' // 400 CORE — @Valid 검증 실패
  | 'MALFORMED_REQUEST' // 400 CORE — JSON 파싱 실패
  | 'UNAUTHENTICATED' // 401 EDGE — Authorization 헤더 없음
  | 'TOKEN_EXPIRED' // 401 EDGE — 만료 토큰
  | 'TOKEN_INVALID' // 401 EDGE — 서명 불일치·형식 오류
  | 'FORBIDDEN' // 403 EDGE·CORE — role 불충분, 또는 방의 OWNER가 아님
  | 'NOT_FOUND' // 404 CORE — 없는 리소스, 또는 존재를 노출하지 않으려 404로 답한 남의 것
  | 'PARTICIPANT_STATE_CONFLICT' // 409 CORE — 참여자 상태 전제조건 위반(소유권 위임 전 탈퇴 등)
  | 'RATE_LIMITED' // 429 EDGE — 요청 한도 초과
  | 'IDEMPOTENCY_KEY_CONFLICT' // 409 CORE — 같은 Idempotency-Key에 이전과 다른 요청 내용
  | 'INVITEE_NO_WORKSPACE_ACCESS' // 409 CORE — 초대 대상이 그 방의 워크스페이스를 볼 수 없음
  | 'RBAC_STATE_CONFLICT' // 409 CORE — Workspace·부여 관리가 현재 권한 구성 때문에 거부됨(선언 리소스, 마지막 ADMIN 등)
  | 'WORKSPACE_HAS_KNOWLEDGE' // 409 CORE — 비활성화하려는 노드나 그 하위 노드에 서류철이나 확정된 기억이 붙어 있음(#536, #541)
  | 'WORKSPACE_HAS_SKILL' // 409 CORE — 비활성화하려는 노드나 그 하위 노드에 사용 중인 스킬이 붙어 있음(#540)
  | 'KNOWLEDGE_DUPLICATE_FILE' // 409 CORE — 그 조직에 내용이 같은 서류철이 이미 있음(#536)
  | 'KNOWLEDGE_PROCESSING' // 409 CORE — 처리 중인 서류철이라 새 버전이나 다시 처리를 받지 않음(#536)
  | 'KNOWLEDGE_NODE_NOT_ATTACHABLE' // 409 CORE — 비활성 조직이라 서류철을 붙일 수 없음(#536)
  | 'SKILL_VERSION_CONFLICT' // 409 CORE — 보고 고친 스킬 버전 뒤에 다른 관리자의 저장이 있음(#540)
  | 'SKILL_STATE_CONFLICT' // 409 CORE — 스킬이 이미 그 상태이거나 초안이라 바꿀 수 없음(#540)
  | 'SKILL_DRAFT_MOVED' // 409 CORE — 승인하려는 초안이 화면에서 본 조직에 있지 않음(#540)
  | 'SKILL_ALREADY_THERE' // 409 CORE — 옮기려는 조직에 이미 있음(#540)
  | 'SKILL_NAME_TAKEN' // 409 CORE — 회사에 이름이 같은 스킬이 있음(#540)
  | 'SKILL_NAME_RESERVED' // 409 CORE — 제품 기본 스킬의 이름임(#540)
  | 'SKILL_NODE_NOT_ATTACHABLE' // 409 CORE — 비활성 조직이라 스킬을 붙이거나 켤 수 없음(#540)
  | 'SKILL_NAME_INVALID' // 400 CORE — 스킬 이름이 규칙에 맞지 않음(#540)
  | 'SKILL_LABEL_INVALID' // 400 CORE — 스킬의 보이는 이름이 비었거나 길거나 한 줄이 아님(#540)
  | 'SKILL_DESCRIPTION_INVALID' // 400 CORE — 스킬 설명이 비었거나 길거나 한 줄이 아님(#540)
  | 'SKILL_BODY_INVALID' // 400 CORE — 스킬 본문이 비었거나 길거나 저장할 수 없는 문자가 있음(#540)
  | 'SKILL_SECRET_IN_COMMON' // 409 CORE — 모든 협업방에서 쓰이는 조직에 기밀 스킬을 두려 함(#540)
  | 'KNOWLEDGE_SECRET_IN_COMMON' // 409 CORE — 모든 협업방에서 쓰이는 조직에 기밀 서류철을 두려 함(#545)
  | 'KNOWLEDGE_REVERT_CHANGED' // 409 CORE — 되돌리려는 지식 변경 뒤에 다시 바뀜(#546)
  | 'KNOWLEDGE_REVERT_UNAVAILABLE' // 409 CORE — 등록이나 삭제처럼 되돌리는 길이 없는 지식 변경(#546)
  | 'INSTRUCTION_VERSION_CONFLICT' // 409 CORE — 보고 고친 지침 버전 뒤에 다른 관리자의 저장이 있음(#535)
  | 'INSTRUCTION_TOO_LONG' // 400 CORE — 지침이 글자 수 상한을 넘음(#535)
  | 'INSTRUCTION_INVALID_CHARACTER' // 400 CORE — 지침에 저장할 수 없는 문자(NUL)가 있음(#535)
  | 'AGENT_ROLE_INVALID' // 400 CORE — 전문가 역할 설명이 한 줄이 아니거나, 글자 수 상한을 넘거나, 제어 문자가 있음(#535)
  | 'MODEL_UNAVAILABLE' // 502 CORE — 게이트웨이가 모델 호출을 거절
  | 'AI_TURN_TIMEOUT' // WS CORE — AI 턴이 시간 제한(turn-timeout)을 넘겨 중단됨(이슈 #389)
  | 'AI_TOOL_CALL_NOT_EXECUTED' // WS CORE — 모델이 도구를 부르지 않고 호출문을 본문 글자로만 씀(이슈 #441)
  | 'MESSAGE_DELIVERY_FAILED' // WS — 방의 AI 작업이 닫혀(DB·방송 실패, 서버 종료) 시작하지 못한 AI 요청이 취소됨
  | 'MESSAGE_NOT_SENT' // WS — 서버가 받은 협업방 메시지를 방에 보이지 못함. 보낸 사람에게만 옴(이슈 #557)
  | 'THREAD_LOCKED' // WS — 잠기거나 보관된 방에 메시지를 보냄
  | 'UNSUPPORTED_FILE' // 400·415 CORE — 첨부·방 문서 형식이 txt·md·csv·pdf·docx가 아님(방 문서는 415)
  | 'FILE_TOO_LARGE' // 413 CORE — 첨부·방 문서가 크기 상한을 넘음
  | 'EMPTY_FILE_TEXT' // 422 CORE — 첨부에서 글자를 못 찾음(스캔 PDF 등)
  | 'UNREADABLE_FILE' // 422 CORE — 첨부가 손상됐거나 암호가 걸림
  | 'ALREADY_ASKED' // WS CORE — "AI에게 묻기"를 누른 메시지에 이미 AI 답변이 있거나 만드는 중(이슈 #486)
  | 'AI_MENTION_MIXED' // WS CORE — 한 메시지에서 `@AI`와 전문가를 함께 부름. 메시지는 방에 보이고 AI만 답하지 않음(이슈 #548)
  | 'TOO_MANY_AGENTS' // WS CORE — 한 메시지에서 부른 전문가가 서버 상한보다 많음. 메시지는 방에 보이고 AI만 답하지 않음(이슈 #548)
  | 'INVALID_ATTACHMENT' // 400·WS CORE — 발화에 실은 첨부가 없거나 이미 쓰였거나 개수 초과
  | 'DOCUMENT_STATE_CONFLICT' // 409 CORE — 방 문서가 잠긴 방·업로드 중·이미 그 상태라 지금은 바꿀 수 없음
  | 'MEMORY_STATE_CONFLICT' // 409 CORE — 이미 취소·대체됐거나 끝난 기억이라 바꿀 수 없음(#541)
  | 'MEMORY_NODE_NOT_ATTACHABLE' // 409 CORE — 비활성이거나 모든 협업방에서 쓰이는 조직이라 기억을 둘 수 없음(#542)
  | 'MEMORY_REPLACEMENT_GONE' // 409 CORE — 후보가 대체하려던 기억이 이미 끝났거나 다른 조직에 있음(#542)
  | 'MEMORY_OBJECTION_OPEN' // 409 CORE — 같은 기억에 내가 남긴 이의 요청이 아직 열려 있음(#542)
  | 'MEMORY_TEXT_INVALID' // 400 CORE — 기억의 문장이나 이유가 비었거나 길거나 쓸 수 없는 문자가 있음(#542)
  | 'MEMORY_ANSWER_PENDING' // 409 CORE — 비슷한 기억을 어떻게 할지 고른 답변이 아직 저장되는 중임(#617)
  | 'MEMORY_SHARE_WAITING' // 409 CORE — 같은 기억을 함께 쓰게 해 달라는 요청이 이미 승인을 기다림(#617)
  | 'MEETING_STATE_CONFLICT' // 409 CORE — 회의 기록이 그사이 바뀜(#620)
  | 'MEETING_ROOM_CLOSED' // 409 CORE — 잠기거나 보관된 방의 회의 기록(#620)
  | 'MEETING_NOT_MINUTES' // 409 CORE — 회의 기록을 만들 수 있는 회의록 답변이 아님(#620)
  | 'MEETING_ANSWER_PENDING' // 409 CORE — 회의록 답변이 아직 저장되는 중(#620)
  | 'MEETING_LINE_INVALID' // 400 CORE — 회의 기록의 줄이 비었거나 길거나 전문가를 고르지 않음(#620)
  | 'APPROVAL_ALREADY_PENDING' // 409 CORE — 같은 글에 처리 전인 승인 요청이 이미 있음(#423)
  | 'APPROVER_NOT_ALLOWED' // 409 CORE — 지정한 사람의 직급이 승인권자 규칙에 맞지 않음(#418)
  | 'APPROVER_CHECK_UNAVAILABLE' // 503 CORE — 직급을 읽지 못해 승인권자 규칙을 확인하지 못함(#418)
  | 'DOCUMENT_STORAGE_UNAVAILABLE' // 503 CORE — 방 문서 원본 저장소(문서 워커)에 저장·조회하지 못함
  | 'SERVICE_UNAVAILABLE' // 503 CORE·WS — 새 대화를 놓을 고객사(Tenant)를 정할 수 없음(서버 설정 문제)
  | 'REBUILD_IN_PROGRESS' // 409 CORE — 방 문서 일괄 재처리가 이미 진행 중(운영자 전용 API, 화면에서 부르지 않음)
  | 'KEYCLOAK_ADMIN_UNAVAILABLE'; // 503 CORE — BFF의 Keycloak 관리 클라이언트 설정 문제(토큰 발급 거부·역할 누락)

export interface BffErrorEnvelope {
  error: { code: string; message?: string; traceId?: string };
}

// 401 계열은 authFetch에서 리프레시·재로그인으로 먼저 처리되므로, 이 문구는 그 경로가
// 실패해 화면까지 온 경우의 안내다.
const FRIENDLY_BY_CODE: Record<string, string> = {
  VALIDATION_ERROR:
    '요청을 처리할 수 없어요. 입력을 확인하고 다시 시도해 주세요.',
  MALFORMED_REQUEST:
    '요청을 처리할 수 없어요. 입력을 확인하고 다시 시도해 주세요.',
  UNAUTHENTICATED: '세션이 만료되었어요. 다시 로그인해 주세요.',
  TOKEN_EXPIRED: '세션이 만료되었어요. 다시 로그인해 주세요.',
  TOKEN_INVALID: '세션이 만료되었어요. 다시 로그인해 주세요.',
  FORBIDDEN: '이 작업을 수행할 권한이 없어요.',
  // 없는 것과 남의 것을 구분하지 않는다(존재 비노출) — 문구도 어느 쪽인지 밝히지 않는다.
  NOT_FOUND: '요청한 항목을 찾을 수 없어요.',
  // 남이 먼저 바꿔놓은 상태(소유권이 넘어갔거나 이미 나간 사람)라 다시 불러오면 달라진다.
  PARTICIPANT_STATE_CONFLICT:
    '참여자 정보가 방금 바뀌었어요. 목록을 새로고침한 뒤 다시 시도해 주세요.',
  RATE_LIMITED: '요청이 너무 많아요. 잠시 후 다시 시도해 주세요.',
  // GENERIC_MESSAGE(재시도 유도)를 쓰면 안 된다 — 같은 키를 쓰는 한 재시도해도 계속 같은
  // 결과(409)라, 페이지를 새로고침해 새 시도로 인식되게 해야 실제로 풀린다.
  IDEMPOTENCY_KEY_CONFLICT:
    '같은 요청을 다른 내용으로 다시 보냈어요. 페이지를 새로고침한 뒤 다시 시도해 주세요.',
  // 다시 시도해도 같다 — 그 사람의 팀·직급 배정이 바뀌어야 풀린다.
  INVITEE_NO_WORKSPACE_ACCESS:
    '이 사람은 이 방의 워크스페이스를 볼 수 없어 초대할 수 없어요.',
  // 다시 시도해도 같다 — 배포 설정이 정한 리소스이거나, 마지막 관리자·남은 방·남은 배정을 먼저 정리해야 풀린다.
  RBAC_STATE_CONFLICT:
    '지금 권한 구성으로는 바꿀 수 없어요. 먼저 정리해야 할 항목이 있는지 확인해 주세요.',
  // 다시 시도해도 같다 — 서류철과 기억을 치워야 풀린다(#536, #541). 하위 조직에 붙은 것도 막는다.
  WORKSPACE_HAS_KNOWLEDGE:
    '이 조직이나 하위 조직에 서류철이나 확정된 기억이 붙어 있어 비활성화할 수 없어요. 서류철은 옮기거나 삭제해 주세요. 기억은 전문가 지식 관리의 [기억] 탭에서 취소하거나 다른 조직으로 옮겨 주세요.',
  // 다시 시도해도 같다 — 스킬을 치우거나 꺼야 풀린다(#540).
  WORKSPACE_HAS_SKILL:
    '이 조직이나 하위 조직에 사용 중인 스킬이 붙어 있어 비활성화할 수 없어요. 스킬을 사용 안 함으로 바꾸거나 다른 조직으로 옮기거나 삭제한 뒤 다시 시도해 주세요.',
  // 다시 시도해도 같다 — 다른 파일을 올리거나 다른 조직을 골라야 풀린다.
  KNOWLEDGE_DUPLICATE_FILE:
    '이 조직에 내용이 같은 파일이 이미 있어요. 등록된 서류철을 확인해 주세요.',
  KNOWLEDGE_PROCESSING:
    '이 문서를 처리하는 중이에요. 처리가 끝난 뒤 다시 시도해 주세요.',
  KNOWLEDGE_NODE_NOT_ATTACHABLE:
    '이 조직에는 서류철을 붙일 수 없어요. 비활성화됐는지 확인하고 다른 조직을 골라 주세요.',
  SKILL_VERSION_CONFLICT:
    '다른 관리자가 먼저 저장했어요. 바뀐 글을 확인한 뒤 다시 시도해 주세요.',
  SKILL_STATE_CONFLICT:
    '스킬 상태가 방금 바뀌었어요. 목록을 확인한 뒤 다시 시도해 주세요.',
  SKILL_DRAFT_MOVED:
    '초안이 그사이 다른 조직으로 옮겨졌어요. 지금 조직을 확인한 뒤 다시 시도해 주세요.',
  SKILL_ALREADY_THERE:
    '이미 그 조직에 있는 스킬이에요. 다른 조직을 골라 주세요.',
  // 이름은 회사 전체에서 겹치지 않아야 해, 지금 보는 조직의 목록에는 없을 수 있다.
  SKILL_NAME_TAKEN:
    '이름이 같은 스킬이 이미 있어요. 다른 조직에 있거나 사용 안 함인 것도 셉니다. 다른 이름을 적어 주세요.',
  SKILL_NAME_RESERVED:
    '제품 기본 스킬이 쓰는 이름이에요. 다른 이름을 적어 주세요.',
  SKILL_NODE_NOT_ATTACHABLE:
    '비활성인 조직에서는 스킬을 쓸 수 없어요. 다른 조직을 골라 주세요.',
  SKILL_NAME_INVALID:
    '이름은 영문 소문자와 숫자를 붙임표(-) 하나로 이어 적어 주세요.',
  SKILL_LABEL_INVALID:
    '보이는 이름은 줄바꿈이나 보이지 않는 문자 없이 한 줄로, 글자 수 상한 안에서 적어 주세요.',
  SKILL_DESCRIPTION_INVALID:
    '설명은 줄바꿈이나 보이지 않는 문자 없이 한 줄로, 글자 수 상한 안에서 적어 주세요.',
  SKILL_BODY_INVALID:
    '본문이 비었거나 글자 수 상한을 넘었거나 저장할 수 없는 문자가 있어요. 붙여 넣은 글을 확인해 주세요.',
  SKILL_SECRET_IN_COMMON:
    '모든 협업방에서 쓰이는 조직에는 기밀 스킬을 둘 수 없어요. 다른 조직이나 등급을 골라 주세요.',
  KNOWLEDGE_SECRET_IN_COMMON:
    '모든 협업방에서 쓰이는 조직에는 기밀 서류철을 둘 수 없어요. 다른 조직을 골라 주세요.',
  KNOWLEDGE_REVERT_CHANGED:
    '그 뒤에 다시 바뀌었습니다. 관리 화면에서 확인해 주세요.',
  KNOWLEDGE_REVERT_UNAVAILABLE:
    '되돌릴 수 없는 변경이에요. 새로고침해 지금 상태를 확인해 주세요.',
  INSTRUCTION_VERSION_CONFLICT:
    '다른 관리자가 먼저 저장했어요. 새로고침한 뒤 다시 저장해 주세요.',
  INSTRUCTION_TOO_LONG: '지침이 글자 수 상한을 넘어 저장하지 않았어요.',
  INSTRUCTION_INVALID_CHARACTER:
    '지침에 저장할 수 없는 문자가 있어요. 붙여 넣은 글을 확인해 주세요.',
  AGENT_ROLE_INVALID:
    '역할 설명은 줄바꿈이나 보이지 않는 문자 없이 한 줄로, 글자 수 상한 안에서 적어 주세요.',
  // 남이 먼저 바꿨거나 방이 잠겼다 — 다시 불러오면 지금 할 수 있는 작업이 보인다.
  DOCUMENT_STATE_CONFLICT:
    '방이나 문서 상태가 방금 바뀌었어요. 목록을 새로고침한 뒤 다시 시도해 주세요.',
  MEMORY_STATE_CONFLICT:
    '이미 바뀌었거나 끝난 기억이에요. 새로고침해 지금 상태를 확인해 주세요.',
  MEMORY_NODE_NOT_ATTACHABLE:
    '비활성이거나 모든 협업방에서 쓰이는 조직에는 기억을 둘 수 없어요. 다른 조직을 골라 주세요.',
  MEMORY_REPLACEMENT_GONE:
    '대체하거나 함께 쓰려던 기억이 이미 끝났거나 다른 조직에 있어요. 그래도 확정할지 골라 주세요.',
  MEMORY_OBJECTION_OPEN:
    '이 기억에 남긴 이의 요청이 아직 처리를 기다리고 있어요.',
  MEMORY_TEXT_INVALID:
    '글자나 숫자를 넣어 한 줄, 300자 안에서 적어 주세요. 보이지 않는 문자가 섞여 있으면 지워 주세요.',
  MEMORY_ANSWER_PENDING: '답변을 저장하는 중이에요. 잠시 뒤 다시 눌러 주세요.',
  // 다시 시도해도 같다 — 관리자가 그 요청을 처리해야 풀린다.
  MEMORY_SHARE_WAITING:
    '이미 함께 쓰기를 요청해 관리자 확인을 기다려요. 승인되면 함께 쓰여요.',
  MEETING_STATE_CONFLICT:
    '회의 기록이 그사이 바뀌었어요. 지금 기록을 확인한 뒤 다시 해 주세요.',
  MEETING_ROOM_CLOSED: '잠기거나 보관된 방이라 회의 기록을 바꿀 수 없어요.',
  MEETING_NOT_MINUTES:
    '이 답변으로는 회의 기록을 만들 수 없어요. 회의록을 다시 부탁해 주세요.',
  MEETING_ANSWER_PENDING: '답변을 저장하는 중이에요. 잠시 뒤 다시 눌러 주세요.',
  MEETING_LINE_INVALID:
    '빈 칸이나 너무 긴 글, 고르지 않은 전문가가 있는지 확인해 주세요.',
  // 다시 시도해도 같다 — 방이 다시 열려야 풀린다(이슈 #561).
  THREAD_LOCKED: '잠기거나 보관된 방이라 메시지를 보낼 수 없어요.',
  // 같은 글에 대기 중인 요청이 있다 — 그 요청이 승인이나 반려로 끝나야 다시 요청할 수 있어 새로고침만으로는 풀리지 않는다.
  APPROVAL_ALREADY_PENDING:
    '이 글에는 이미 승인 대기 중인 요청이 있어요. 처리가 끝난 뒤에 다시 요청해 주세요.',
  // 다시 시도해도 같다 — 다른 사람을 골라야 풀린다. 모달이 미리 막지만 고르는 사이 직급이 바뀌면 여기로 온다.
  APPROVER_NOT_ALLOWED:
    '이 사람에게는 승인을 요청할 수 없어요. 나보다 직급이 높은 사람을 골라 주세요.',
  APPROVER_CHECK_UNAVAILABLE:
    '승인할 수 있는 사람인지 확인하지 못했어요. 잠시 후 다시 시도해 주세요.',
  // 서버 설정 문제(SERVICE_UNAVAILABLE)와 달리 저장소가 돌아오면 같은 요청이 성공한다.
  DOCUMENT_STORAGE_UNAVAILABLE:
    '문서 저장소에 연결하지 못했어요. 잠시 후 다시 시도해 주세요.',
  // 메시지가 방에 보인 뒤에 취소되기도, 보이기 전에 취소되기도 한다(이슈 #556).
  MESSAGE_DELIVERY_FAILED:
    'AI 요청이 취소됐어요. 잠시 후 다시 요청해 주세요. 대화에 보이지 않는 메시지도 다시 보내 주세요.',
  // 보낸 화면은 배너 대신 그 메시지를 되돌려 준다. 이 문구는 보낸 뒤 방을 나갔다 왔거나 새로고침한 화면, 같은 사람이 연 다른 탭에서
  // 보인다(이슈 #557) — 보낸 탭에서 이미 다시 보냈을 수도 있어 대화를 먼저 보게 한다.
  MESSAGE_NOT_SENT:
    '보내지 못한 메시지가 있어요. 대화에 보이지 않으면 다시 보내 주세요.',
  // 다시 시도해도 같다 — 메시지 하나에는 한 번만 물을 수 있다(이슈 #486).
  ALREADY_ASKED: '이미 AI에게 물은 메시지예요.',
  // 다시 시도해도 같다 — 멘션을 고쳐 새로 보내야 풀린다(이슈 #548).
  AI_MENTION_MIXED: '@AI는 다른 전문가와 함께 부를 수 없어요.',
  TOO_MANY_AGENTS: '한 메시지에 부를 수 있는 전문가 수를 넘었어요.',
  // 재시도로 풀리지 않는다 — 새 대화를 놓을 조직 설정이 서버에 아직 없거나 둘 이상이라 관리자가 고쳐야 한다.
  SERVICE_UNAVAILABLE:
    '지금은 새 대화를 만들 수 없어요. 서버의 조직 설정이 준비되지 않았으니 관리자에게 문의해 주세요.',
  // 운영자 전용 API(#348)라 화면에서 부르지 않는다. 코드 목록과 맞추려고 둔다.
  REBUILD_IN_PROGRESS:
    '이미 진행 중인 재처리가 있어요. 끝난 뒤 다시 시도해 주세요.',
  // 재시도로 풀리지 않는다 — 서버의 Keycloak 관리 클라이언트 id·secret이나 역할이 맞지 않는다(#326). 일반 사용자의
  // 초대 검색에서도 나오므로 client id·secret 같은 설정 항목은 밝히지 않고 관리자에게 넘긴다.
  KEYCLOAK_ADMIN_UNAVAILABLE:
    '지금은 사용자 정보를 불러올 수 없어요. 서버의 Keycloak 관리 연결 설정을 확인해야 하니 관리자에게 문의해 주세요.',
  // 모델 목록에는 API 키를 채우지 않은 모델도 뜬다 — 어떤 키가 설정됐는지는 게이트웨이만 알기
  // 때문이다. 그래서 고르기 전에 막지 못하고 이 시점에 안내한다.
  MODEL_UNAVAILABLE:
    '이 모델을 사용할 수 없어요. API 키가 설정되어 있는지 확인하거나 다른 모델을 선택해 주세요.',
  // 답이 길어 턴 시간 제한에 걸렸다(이슈 #389). 모델 문제가 아니라서 API 키 안내를 띄우지 않는다.
  AI_TURN_TIMEOUT:
    '답변이 시간 제한을 넘겨 중단됐어요. 질문을 나눠서 다시 요청해 주세요.',
  // 모델이 도구를 정식으로 부르지 않고 호출문을 본문에 글자로 썼다(이슈 #441). 도구는 돌지 않았고 그 글자는 답으로 남기지 않는다.
  AI_TOOL_CALL_NOT_EXECUTED:
    '모델이 도구를 실행하지 못하고 호출문만 답했어요. 같은 질문을 다시 보내 주세요.',
  // 서버가 이 방 구독을 잃었다(버퍼 넘침 등, 이슈 #161). 다시 구독하고 놓친 대화는 따라잡지만,
  // 그 사이 보낸 메시지는 들어가지 않았을 수 있다.
  NOT_SUBSCRIBED:
    '방 연결이 잠시 끊겨 다시 연결했어요. 방금 보낸 메시지가 보이지 않으면 다시 보내 주세요.',
  // 입력창 첨부와 방 문서 등록이 같은 code를 쓰므로 "첨부"라고 하지 않는다.
  UNSUPPORTED_FILE: 'txt·md·csv·pdf·docx 파일만 올릴 수 있어요.',
  FILE_TOO_LARGE: '파일은 10MB까지 올릴 수 있어요.',
  EMPTY_FILE_TEXT:
    '파일에서 글자를 찾지 못했어요. 스캔한 PDF처럼 이미지로만 된 파일은 읽을 수 없어요.',
  UNREADABLE_FILE:
    '파일을 읽지 못했어요. 손상되었거나 암호가 걸린 파일인지 확인해 주세요.',
  // 이미 보낸 첨부를 다시 실었거나(재시도 등), 한 번에 5개를 넘겼다.
  INVALID_ATTACHMENT:
    '첨부 파일을 보낼 수 없어요. 파일을 다시 올린 뒤 보내 주세요(한 번에 5개까지).',
};

const GENERIC_MESSAGE =
  '일시적인 오류가 발생했어요. 잠시 후 다시 시도해 주세요.';

/** code로 친화 문구를 고른다. 미지 code/누락 시 제네릭 문구로 폴백한다. */
export function friendlyMessageForCode(code?: string): string {
  if (code && code in FRIENDLY_BY_CODE) {
    return FRIENDLY_BY_CODE[code];
  }
  return GENERIC_MESSAGE;
}

/** 공통 에러 봉투 문자열을 파싱한다. 봉투가 아니면 null을 반환해 호출부가 제네릭 처리로 폴백하게 한다. */
export function parseErrorEnvelope(
  body: string,
): { code?: string; traceId?: string } | null {
  try {
    const parsed = JSON.parse(body) as Partial<BffErrorEnvelope>;
    if (parsed && typeof parsed === 'object' && parsed.error) {
      return { code: parsed.error.code, traceId: parsed.error.traceId };
    }
  } catch {
    // 봉투 JSON이 아님 — 5xx 평문·네트워크 오류·스트림 중단 등.
  }
  return null;
}

/** BFF가 돌려준 Error를 친화 문구로 변환한다. non-2xx 응답의 바디 텍스트가 Error.message에
 * 실려 오므로, 그 안의 에러 봉투를 파싱해 code→문구로 매핑한다. 봉투가 아니면 제네릭 문구로 폴백한다. */
export function resolveChatError(error: Error): {
  message: string;
  code?: string;
  traceId?: string;
} {
  const envelope = parseErrorEnvelope(error.message);
  return {
    message: friendlyMessageForCode(envelope?.code),
    code: envelope?.code,
    traceId: envelope?.traceId,
  };
}
