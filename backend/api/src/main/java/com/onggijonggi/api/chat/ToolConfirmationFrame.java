package com.onggijonggi.api.chat;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * Class Name : ToolConfirmationFrame.java
 * Description : AI가 파일을 만들거나 등록하는 도구를 실행하기 전에 요청자의 확인을 기다리고 있음을(PENDING), 또는 그
 *               기다림이 끝났음을(CONFIRMED·REJECTED·EXPIRED·CANCELLED) 방에 알린다(이슈 #435). 저장하지 않는다 —
 *               기다리는 동안 들어온 화면에는 방에 들어올 때 PENDING을 다시 보낸다.
 *
 *               방 전체가 받는다 — 요청자가 아닌 참여자는 "확인을 기다리는 중"을 볼 수 있다. 확인 모달은 mine이 true인
 *               화면만 띄운다. mine은 ChatAnswerFrame처럼 방송 때는 null이고, 연결마다 내보내는 자리가 채운다.
 *               kind·target은 진행 표시(chat.activity)와 같은 종류 코드·대상이다 — 도구의 다른 인자(문서 본문·바꿀 문장)는
 *               싣지 않는다. expiresAt이 지나면 서버는 실행하지 않고 EXPIRED를 보낸다.
 *
 *               expiresInMs는 보내는 순간 서버가 잰 남은 시간이다. 화면은 이 값을 받은 때부터 스스로 줄여 남은 초를
 *               보인다 — expiresAt에서 PC 시각을 빼면 PC 시계가 틀린 만큼 틀리므로. 같은 확인을 다시 보낼 때(방에 다시
 *               들어온 화면)는 그때 남은 값으로 고쳐 보낸다(sentAt). 끝난 상태에서는 0이다.
 */
public record ToolConfirmationFrame(
		UUID threadId,
		UUID msgId,
		UUID turnId,
		UUID confirmationId,
		String kind,
		String target,
		Status status,
		Instant expiresAt,
		long expiresInMs,
		Agent agent,
		Boolean mine,
		@JsonIgnore String requesterSubject) implements WsFrame {

	public enum Status {
		PENDING, CONFIRMED, REJECTED, EXPIRED, CANCELLED
	}

	/** 지금(now)부터 timeout 동안 기다리는 새 확인. */
	static ToolConfirmationFrame pending(UUID threadId, UUID msgId, UUID turnId, UUID confirmationId, String kind,
			String target, Instant now, Duration timeout, Agent agent, String requesterSubject) {
		return new ToolConfirmationFrame(threadId, msgId, turnId, confirmationId, kind, target, Status.PENDING,
				now.plus(timeout), timeout.toMillis(), agent, null, requesterSubject);
	}

	/** 같은 확인의 다른 상태. 끝난 상태에는 남은 시간이 없다. */
	ToolConfirmationFrame withStatus(Status next) {
		return new ToolConfirmationFrame(threadId, msgId, turnId, confirmationId, kind, target, next, expiresAt,
				next == Status.PENDING ? expiresInMs : 0L, agent, mine, requesterSubject);
	}

	/** now에 다시 보내는 복사본 — 남은 시간을 그때 기준으로 고친다. 이미 지났으면 0. */
	ToolConfirmationFrame sentAt(Instant now) {
		long left = status == Status.PENDING ? Math.max(0L, Duration.between(now, expiresAt).toMillis()) : 0L;
		return new ToolConfirmationFrame(threadId, msgId, turnId, confirmationId, kind, target, status, expiresAt, left,
				agent, mine, requesterSubject);
	}

	/** 받는 사람이 요청자인지 채운 복사본. */
	ToolConfirmationFrame forRecipient(String subject) {
		return new ToolConfirmationFrame(threadId, msgId, turnId, confirmationId, kind, target, status, expiresAt,
				expiresInMs, agent, requesterSubject != null && requesterSubject.equals(subject), requesterSubject);
	}

	static Status statusOf(ToolConfirmations.Decision decision) {
		return switch (decision) {
			case CONFIRMED -> Status.CONFIRMED;
			case REJECTED -> Status.REJECTED;
			case EXPIRED -> Status.EXPIRED;
			case CANCELLED -> Status.CANCELLED;
		};
	}
}
