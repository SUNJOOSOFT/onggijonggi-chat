package com.onggijonggi.common.chat.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/**
 * Class Name : MsgAnsEnd.java
 * Description : 답변이 시작되기 전에 끝난 협업방 AI 요청(V20261218120000000__msg_ans_end.sql `msg_ans_end`, 이슈 #505).
 *               대기열 초과·시작 전 취소·방 닫힘으로 끝난 요청은 AI 답변 행이 남지 않아, 답하지 못하고 끝난 요청을
 *               다음 턴 문맥에서 빼는 필터(#482)가 사람 메시지만 보고는 일반 대화와 가를 수 없다. 사람 메시지 행에 표시를
 *               덧쓰지 않는 이유는 완료된 msg 행의 UPDATE를 DB 트리거가 막기 때문이다(클래스 Msg 설명 참고).
 *
 *               요청 하나에 한 줄이고, 같은 메시지를 다시 물어(#486) 또 시작 전에 끝나면 마지막 결과로 바꾼다.
 */
@Entity
@Table(name = "msg_ans_end")
public class MsgAnsEnd {

	/** 1:1 방이 닫힌 답변 행에 남기는 것과 같은 상태만 받는다 — 대기열 초과 DENIED, 취소 CANCELLED, 방 닫힘 FAILED. */
	private static final Set<MsgStatus> ENDED = Set.of(MsgStatus.DENIED, MsgStatus.CANCELLED, MsgStatus.FAILED);

	@Id
	@Column(name = "msg_id")
	private UUID msgId;

	/** 이 값은 DB trigger가 Thread의 tnn_id로 채운다. 엔티티는 쓰지 않는다(쓰면 trigger가 채운 값을 null로 덮어쓸 수 있다). */
	@Column(name = "tnn_id", insertable = false, updatable = false)
	private UUID tenantId;

	@Column(name = "thr_id", nullable = false)
	private UUID thrId;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false, length = 16)
	private MsgStatus status;

	@Column(name = "ended_at", nullable = false)
	private Instant endedAt;

	protected MsgAnsEnd() {
	}

	public MsgAnsEnd(UUID msgId, UUID thrId, MsgStatus status) {
		this.msgId = msgId;
		this.thrId = thrId;
		end(status);
	}

	/** 다시 물은 요청이 또 시작 전에 끝났다 — 마지막 결과로 바꾼다. */
	public void end(MsgStatus status) {
		if (!ENDED.contains(status)) {
			throw new IllegalArgumentException("시작 전에 끝난 요청의 상태가 아니다: " + status);
		}
		this.status = status;
		this.endedAt = Instant.now();
	}

	public UUID getMsgId() {
		return msgId;
	}

	public UUID getTenantId() {
		return tenantId;
	}

	public UUID getThrId() {
		return thrId;
	}

	public MsgStatus getStatus() {
		return status;
	}

	public Instant getEndedAt() {
		return endedAt;
	}

}
