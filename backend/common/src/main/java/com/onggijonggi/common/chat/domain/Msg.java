package com.onggijonggi.common.chat.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * Class Name : Msg.java
 * Description : Message(V11__message.sql `msg`). 생성자를 노출하지 않고 종류별 팩토리만 두는 것은
 *               ath_kind별 컬럼 대응(msg_human_has_participant·msg_pending_only_for_agent·
 *               msg_completed_at_matches_status CHECK)을 호출부가 실수로 어기지 못하게 하기
 *               위함이다.
 *
 *               완료된 행은 DB 트리거가 UPDATE 자체를 막으므로, complete()·fail()은 PENDING인
 *               동안 정확히 한 번만 호출돼야 한다 — 호출부(MsgPersistenceService)가 보장한다.
 */
@Entity
@Table(name = "msg")
public class Msg {

	@Id
	private UUID id;

	@Column(name = "thr_id", nullable = false)
	private UUID thrId;

	/** 이 값은 DB trigger가 Thread의 tnn_id로 채운다. 엔티티는 쓰지 않는다(쓰면 trigger가 채운 값을 null로 덮어쓸 수 있다). */
	@Column(name = "tnn_id", insertable = false, updatable = false)
	private UUID tenantId;

	@Column(nullable = false)
	private long seq;

	@Column(name = "rpl_msg_id")
	private UUID rplMsgId;

	@Enumerated(EnumType.STRING)
	@Column(name = "ath_kind", nullable = false)
	private AthKind athKind;

	@Column(name = "thr_mbr_id")
	private UUID thrMbrId;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false)
	private MsgStatus status;

	@Column(nullable = false)
	private String content;

	@Column(name = "created_at", nullable = false)
	private Instant createdAt;

	@Column(name = "completed_at")
	private Instant completedAt;

	/** 방 문서 검색(#344)으로 찾은 근거(Citation 목록)를 직렬화해 둔다(이슈 #347) — HUMAN·대부분의
	 * AGENT 메시지는 null이다. jsonb 컬럼에 문자열을 그대로 넣으면 PostgreSQL이 받아들이지 않아
	 * JSON 타입으로 바인딩한다(AuthorizationAudit와 같은 이유). */
	@JdbcTypeCode(SqlTypes.JSON)
	@Column(name = "src_json")
	private String srcJson;

	/** AGENT는 답변이 무엇으로 만들어졌는지(답한 전문가·모델·지침 버전, 이슈 #357·#534)를 담는다. `@AI`와 1:1 답변에는 전문가 칸이
	 * 없고, #534 전의 답변에는 전문가 칸만 있거나 null이다. SYSTEM은 입퇴장·승인 줄의 내용을, HUMAN은 이어받은 앞 전문가 답변(이슈 #547)을
	 * 담고 없으면 null이다. src_json과 같은 이유로 JSON 타입으로 바인딩한다. */
	@JdbcTypeCode(SqlTypes.JSON)
	@Column(name = "pyl_json")
	private String pylJson;

	/** AGENT가 답할 때 본 방 문서들의 등급(api의 SeenGrade, 이슈 #544). 이 칸이 생기기 전의 답변과 본문 없이 끝난 답변, AGENT가 아닌
	 * 메시지는 null이다. src_json과 같은 이유로 JSON 타입으로 바인딩한다. */
	@JdbcTypeCode(SqlTypes.JSON)
	@Column(name = "grd_json")
	private String grdJson;

	/** 보낸 화면이 발화에 실은 임시 메시지 id(이슈 #564). 이력에 함께 돌려줘, 연결이 끊겨 에코를 놓친 화면이 자기 메시지가
	 * 서버에 닿았는지 안다. HUMAN이 아니거나 화면이 싣지 않았거나 이 칸이 생기기 전의 메시지면 null이다. */
	@Column(name = "idm_key")
	private String clientMsgId;

	protected Msg() {
	}

	/**
	* id를 밖에서 받는다 — 방송 프레임이 저장보다 먼저 나가야 해서 호출부가 id를 미리 알아야
	* 하는 경로가 있다(이슈 #190). id는 DB가 아니라 앱이 만드는 값이라 가능한 일이다.
	*/
	private Msg(UUID id, UUID thrId, long seq, AthKind athKind, UUID thrMbrId, MsgStatus status,
			String content) {
		this.id = id;
		this.thrId = thrId;
		this.seq = seq;
		this.athKind = athKind;
		this.thrMbrId = thrMbrId;
		this.status = status;
		this.content = content;
		this.createdAt = Instant.now();
		if (status != MsgStatus.PENDING) {
			this.completedAt = this.createdAt;
		}
	}

	/** HUMAN 메시지는 쓰이는 순간 이미 완료된 메시지다 — thrMbrId는 작성 시점의 참여 기록을 가리킨다. */
	public static Msg human(UUID id, UUID thrId, long seq, UUID thrMbrId, String content) {
		return new Msg(id, thrId, seq, AthKind.HUMAN, thrMbrId, MsgStatus.COMPLETE, content);
	}

	/** 보낸 화면이 실은 임시 메시지 id까지 남긴다(이슈 #564). 완료된 행은 바꿀 수 없어 INSERT 때 함께 적는다. */
	public static Msg human(UUID id, UUID thrId, long seq, UUID thrMbrId, String content, String clientMsgId) {
		Msg msg = human(id, thrId, seq, thrMbrId, content);
		msg.clientMsgId = clientMsgId;
		return msg;
	}

	/** 이어받은 앞 전문가 답변(이슈 #547)을 pylJson에 함께 남긴다. */
	public static Msg human(UUID id, UUID thrId, long seq, UUID thrMbrId, String content, String clientMsgId,
			String pylJson) {
		Msg msg = human(id, thrId, seq, thrMbrId, content, clientMsgId);
		msg.pylJson = pylJson;
		return msg;
	}

	/** AGENT만 PENDING으로 시작할 수 있다 — 스트리밍이 끝나면 complete()/fail()로 전이한다. */
	/** 이 id가 곧 턴 식별자다 — AI 턴 하나는 PENDING 행 하나와 1:1이다(D5, 이슈 #190). */
	public static Msg pendingAgent(UUID id, UUID thrId, long seq) {
		return new Msg(id, thrId, seq, AthKind.AGENT, null, MsgStatus.PENDING, "");
	}

	/** 어느 사람 메시지에 응한 답변인지(이슈 #486)를 INSERT 때 함께 남긴다 — 완료된 행은 바꿀 수 없어 나중에 채울 수 없다. */
	public static Msg pendingAgent(UUID id, UUID thrId, long seq, UUID rplMsgId) {
		Msg msg = pendingAgent(id, thrId, seq);
		msg.rplMsgId = rplMsgId;
		return msg;
	}

	/** HTTP 1:1 응답은 스트림이 정상 완료된 뒤에만 COMPLETE AGENT 행으로 저장한다. */
	public static Msg completedAgent(UUID id, UUID thrId, long seq, String content) {
		return new Msg(id, thrId, seq, AthKind.AGENT, null, MsgStatus.COMPLETE, content);
	}

	/** SYSTEM 메시지는 HUMAN과 같이 쓰이는 순간 이미 완료된 메시지다 — 작성자가 없어 thrMbrId는 두지 않는다. */
	public static Msg system(UUID thrId, long seq, String content) {
		return new Msg(UUID.randomUUID(), thrId, seq, AthKind.SYSTEM, null, MsgStatus.COMPLETE, content);
	}

	/** 화면이 문구를 만들 사건(입퇴장 등)을 pylJson에 담는 SYSTEM 메시지. */
	public static Msg system(UUID thrId, long seq, String content, String pylJson) {
		Msg msg = system(thrId, seq, content);
		msg.pylJson = pylJson;
		return msg;
	}

	public void complete(String content) {
		complete(content, null, null, null);
	}

	public void complete(String content, String citationsJson) {
		complete(content, citationsJson, null, null);
	}

	/** citationsJson은 방 문서 검색으로 찾은 근거를 직렬화한 것이다(이슈 #347) — 없으면 null.
	 * agentJson은 답변이 무엇으로 만들어졌는지를 직렬화한 것이다(이슈 #357·#534).
	 * gradeJson은 답할 때 본 방 문서들의 등급이다(이슈 #544). */
	public void complete(String content, String citationsJson, String agentJson, String gradeJson) {
		this.content = content;
		this.srcJson = citationsJson;
		this.pylJson = agentJson;
		this.grdJson = gradeJson;
		this.status = MsgStatus.COMPLETE;
		this.completedAt = Instant.now();
	}

	public void fail(MsgStatus terminalStatus) {
		fail(terminalStatus, null);
	}

	/** agentJson은 답변이 무엇으로 만들어졌는지다(이슈 #357·#534) — 실패해도 어느 에이전트의 답이었는지는 이력에 남긴다. */
	public void fail(MsgStatus terminalStatus, String agentJson) {
		this.pylJson = agentJson;
		this.status = terminalStatus;
		this.completedAt = Instant.now();
	}

	/**
	* 중단된 답변은 그때까지 생성된 내용을 남긴다(이슈 #160) — 사용자가 읽던 글이 새로고침 뒤에
	* 사라지면 손실로 느낀다. 문맥 조회는 COMPLETE만 읽으므로 잘린 답변이 다음 LLM 문맥에 끼지 않는다.
	*/
	public void cancel(String partialContent) {
		cancel(partialContent, null, null);
	}

	/** agentJson은 협업방 역할별 에이전트 표시다(이슈 #357) — 중단돼도 어느 에이전트의 답이었는지는 이력에 남긴다.
	 * gradeJson은 답할 때 본 방 문서들의 등급이다(이슈 #544). 시작하기 전에 중단돼 본문이 없으면 null이다. */
	public void cancel(String partialContent, String agentJson, String gradeJson) {
		this.pylJson = agentJson;
		this.grdJson = gradeJson;
		this.content = partialContent;
		this.status = MsgStatus.CANCELLED;
		this.completedAt = Instant.now();
	}

	public UUID getId() {
		return id;
	}

	public UUID getThrId() {
		return thrId;
	}

	public UUID getTenantId() {
		return tenantId;
	}

	public long getSeq() {
		return seq;
	}

	public UUID getRplMsgId() {
		return rplMsgId;
	}

	public AthKind getAthKind() {
		return athKind;
	}

	public UUID getThrMbrId() {
		return thrMbrId;
	}

	public MsgStatus getStatus() {
		return status;
	}

	public String getContent() {
		return content;
	}

	public String getSrcJson() {
		return srcJson;
	}

	public String getPylJson() {
		return pylJson;
	}

	public String getGrdJson() {
		return grdJson;
	}

	public String getClientMsgId() {
		return clientMsgId;
	}

	public Instant getCreatedAt() {
		return createdAt;
	}

	public Instant getCompletedAt() {
		return completedAt;
	}

}
