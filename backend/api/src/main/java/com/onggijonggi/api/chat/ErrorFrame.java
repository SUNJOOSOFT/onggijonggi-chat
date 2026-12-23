package com.onggijonggi.api.chat;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.UUID;

/**
 * Class Name : ErrorFrame.java
 * Description : WebSocket으로 전환된 뒤 프레임을 주고받는 동안 생긴 오류를 알린다. HTTP 쪽 공통
 *               에러 봉투(ErrorResponse)와 code/message/traceId 세 필드를 같은 모양으로 맞춰,
 *               프론트가 두 경로의 오류를 한 가지로 다루게 한다.
 *
 *               인증·인가·레이트리밋 실패는 이 프레임으로 오지 않는다. 전환 전 핸드셰이크는 아직
 *               HTTP라 보안 체인이 그 자리에서 HTTP 에러 봉투로 끊고(WsSecurityConfig·
 *               WsOriginWebFilter·RateLimitWebFilter), 전환된 뒤의 토큰 만료는
 *               ThreadWebSocketHandler가 커스텀 close code로 끊는다(이슈 #62). 핸드셰이크 실패를
 *               굳이 프레임으로 바꾸지 않는 이유는 브라우저가 그 응답의 status도 body도
 *               클라이언트에 넘기지 않아 어차피 닿지 않기 때문이다
 *               (frontend lib/api/ws-connection.ts). 이 경계의 논의는 이슈 #11에 있다.
 *
 *               연결 수립 자체가 실패하는 경우처럼 특정 방에 속하지 않는 오류라면 threadId는
 *               null일 수 있다.
 *
 *               traceId는 연결 단위가 아니라 메시지(턴) 단위로 발급한다(이슈 #12) — 커넥션 하나가
 *               여러 턴을 실어 나르는 WS 특성상, HTTP처럼 요청 하나 단위의 추적력을 유지하려면
 *               턴마다 새로 발급해야 한다. 발급 지점은 ThreadWebSocketHandler가 인바운드 프레임을
 *               받는 자리다.
 *
 *               MESSAGE_NOT_SENT는 서버가 받은 협업방 메시지를 방에 보이기 전에 잃었다는 뜻이다(이슈 #557). 잃은 메시지마다
 *               보낸 사람에게만 간다 — 방 전체가 한 sink를 나눠 받으므로, 연결마다 내보내는 자리(ThreadWebSocketHandler)가
 *               recipientSubject로 거른다.
 *
 * @param clientMsgId 서버가 잃었거나(MESSAGE_NOT_SENT) 받아들이기 전에 거절한(이슈 #561) 발화에 클라이언트가 실은 임시 메시지
 *        id. 화면이 이것으로 내용을 되돌려 주므로, 그 발화가 방에 보인 뒤의 오류에는 싣지 않는다 — 실으면 같은 말을 두 번 올리게
 *        된다. 1:1은 질문을 저장한 뒤 보이기 전에 거절될 수도 있지만, 같은 id로 다시 보내면 그 질문을 이어 쓰므로 싣는다
 *        (첨부는 그 질문에 이미 붙어 있어 빼고 보내야 받는다).
 *        다시 보내도 받을 수 없는 거절(MALFORMED_REQUEST·IDEMPOTENCY_KEY_CONFLICT)에는 싣지 않는다. 첨부를 쓸 수 없다는
 *        거절은 첨부를 빼면 보낼 수 있어 싣는다. 싣지 않는 오류이거나 발화에 id가 없었으면 null
 * @param recipientSubject 방으로 보낼 때 받을 사람. null이면 거르지 않는다. 보낸 연결에 바로 답하는 오류는 거를 일이 없어 비운다.
 *        서버 안에서만 들고 직렬화하지 않는다
 */
public record ErrorFrame(UUID threadId, String code, String message, String traceId, String clientMsgId,
		@JsonIgnore String recipientSubject) implements WsFrame {

	/** 임시 메시지 id와 받을 사람을 싣지 않는 오류. */
	public ErrorFrame(UUID threadId, String code, String message, String traceId) {
		this(threadId, code, message, traceId, null, null);
	}

	/** 발화를 거절한다고 보낸 연결에 바로 답하는 오류(이슈 #561). */
	public ErrorFrame(UUID threadId, String code, String message, String traceId, String clientMsgId) {
		this(threadId, code, message, traceId, clientMsgId, null);
	}

	/** 방으로 보낸 이 오류를 그 사람에게 내보내도 되는지. */
	boolean isFor(String subject) {
		return recipientSubject == null || recipientSubject.equals(subject);
	}
}
