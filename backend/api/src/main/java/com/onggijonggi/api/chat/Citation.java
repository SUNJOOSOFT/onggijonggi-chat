package com.onggijonggi.api.chat;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.onggijonggi.common.document.Grade;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : Citation.java
 * Description : 근거 인용 한 건. ChatAnswerFrame.citations의 원소 타입이다. 프론트엔드
 *               CitationsResponse 타입(frontend/lib/api/chat.ts)의 citation 항목과 필드
 *               구성이 같다. 방 문서 근거·웹 출처(이슈 #401)·방 대화 출처(이슈 #531)·서류철 근거(이슈 #537)·저장된 기억(이슈 #541)을 kind로 나눠 한 배열에 담는다.
 * @param kind 근거 종류 — DOCUMENT(방 문서), WEB(웹 출처), CONVERSATION(방 대화), KNOWLEDGE(서류철), MEMORY(저장된 기억). 이 필드가 없던 과거 메시지는 DOCUMENT로 읽는다
 * @param docId 방 문서 id. 서류철이면 서류철 문서 id라, 방 문서를 찾을 때는 kind를 먼저 본다. 웹 출처는 null이다
 * @param score 방 문서·서류철 검색 점수. 웹 출처는 0이고 화면에 보이지 않는다
 * @param chunkId 이 근거가 나온 청크의 식별자(이슈 #352). 같은 문서에서 청크 여러 개가 근거로
 *        쓰이면 docId가 같아지므로, 화면이 항목을 구분하는 키로 쓴다. 위치 필드가 없던 과거
 *        메시지의 역직렬화 호환을 위해 null을 허용한다. 웹 출처는 null이다. 기억이면 기억 id다.
 * @param loc 그 청크의 문서 내 위치(PDF는 "page=N", 그 외는 "para=N", 이슈 #352). 위치 필드가
 *        없던 과거 메시지의 역직렬화 호환을 위해 null을 허용한다. 웹 출처는 null이다.
 * @param url 웹 출처 주소. 방 문서 근거는 null이다
 * @param query 웹 출처를 처음 찾은 검색어. 검색 없이 읽은 주소와 방 문서 근거는 null이다
 * @param read 웹 출처의 본문을 웹 읽기로 실제로 읽었는지. 방 문서 근거는 false다. 이 필드가 없던 과거 메시지를
 *        읽을 수 있게 boolean이 아니라 Boolean으로 받는다 — Jackson 3는 없는 primitive 필드를 거부한다
 *        (FAIL_ON_NULL_FOR_PRIMITIVES 기본 켬).
 * @param msgId 방 대화 출처가 가리키는 메시지 id. 누르면 그 메시지로 이동한다. 다른 종류는 null이다
 * @param grade 답할 때 이 방 문서나 서류철·기억(이슈 #545)의 보안 등급(이슈 #544) — NORMAL·INTERNAL·SECRET, 판정 전이면 PENDING. 웹·방 대화 출처, 등급을 읽지 못한
 *        근거, 이 필드가 없던 과거 근거는 null이다. 방 문서가 null이거나 PENDING이면 화면이 방 문서 목록에서 지금 등급을 찾는다
 * @param node 답할 때 서류철이나 기억이 붙어 있던 노드의 이름. 다른 종류는 null이다
 * @param version 답할 때 서류철의 버전 번호. 다른 종류는 null이다
 * @param agent 기억의 전문가 표시(이슈 #541) — common·sol·fin·law. 여럿이면 첫 사람이고, 되돌린 옛 앱이 읽는다. 다른 종류는 null이다
 * @param savedOn 기억을 저장한 날(`2026-07-02`). 다른 종류는 null이다
 * @param agents 이 기억을 쓰는 전문가 표시 모두(이슈 #617). 이 필드가 없던 과거 근거는 agent 하나로 채운다. 다른 종류는 null이다
 * @param changed 그 뒤 쓰이지 않게 된 기억이면 true, 아니면 null이다(이슈 #625). 다른 칸은 답할 때의 값이고 이것만 이력을 읽을 때의 값이라, 저장한 근거와 WS 프레임에는 없다
 */
public record Citation(String kind, String docId, String title, String snippet, double score, String chunkId,
		String loc, String url, String query, Boolean read, String msgId, String grade, String node, Integer version,
		String agent, String savedOn, List<String> agents, @JsonInclude(JsonInclude.Include.NON_NULL) Boolean changed) {

	public static final String DOCUMENT = "DOCUMENT";
	public static final String WEB = "WEB";
	public static final String CONVERSATION = "CONVERSATION";
	public static final String KNOWLEDGE = "KNOWLEDGE";
	public static final String MEMORY = "MEMORY";

	private static final Logger log = LoggerFactory.getLogger(Citation.class);

	public Citation {
		if (kind == null) kind = DOCUMENT;
		if (read == null) read = false;
		if (agents == null && agent != null) agents = List.of(agent);
	}

	/** 방 문서 근거. */
	public Citation(String docId, String title, String snippet, double score, String chunkId, String loc, String grade) {
		this(DOCUMENT, docId, title, snippet, score, chunkId, loc, null, null, false, null, grade, null, null, null, null, null, null);
	}

	/** 웹 출처(이슈 #401). */
	static Citation web(String url, String title, String snippet, String query, boolean read) {
		return new Citation(WEB, null, title, snippet, 0.0, null, null, url, query, read, null, null, null, null, null, null, null, null);
	}

	/** 방 대화 출처(이슈 #531). title은 누가 언제 한 말인지(`12/21 14:03 황정민 대리`)다. */
	static Citation conversation(String title, String snippet, UUID msgId) {
		return new Citation(CONVERSATION, null, title, snippet, 0.0, null, null, null, null, false, msgId.toString(), null, null, null, null, null, null, null);
	}

	/** 서류철 근거(이슈 #537). 이름·노드·버전·등급은 그때의 값이라, 뒤에 바뀌거나 지워져도 그대로 보인다. */
	static Citation knowledge(UUID docId, String title, String snippet, double score, String chunkId, String loc, String node, int version,
			Grade grade) {
		return new Citation(KNOWLEDGE, docId.toString(), title, snippet, score, chunkId, loc, null, null, false, null, grade.name(), node, version, null, null, null, null);
	}

	/** 저장된 기억(이슈 #541). 문장과 노드·저장일·등급은 그때의 값이라, 뒤에 취소되거나 대체돼도 그대로 보인다(그랬다는 표시는 changed).
	 * 요청자와 기억이 나온 방은 싣지 않는다 — 볼 수 있는지가 사람마다 달라, 누를 때 서버가 확인해 준다(MemorySource). */
	static Citation memory(MemoryRecall.Memory memory) {
		return new Citation(MEMORY, null, "기억", memory.fact(), memory.score(), memory.id().toString(), null, null, null, false, null,
				memory.grade() == null ? null : memory.grade().name(),
				memory.node(), null, memory.agents().get(0), memory.savedOn().toString(), memory.agents(), null);
	}

	/** 이 근거가 가리키는 기억. 기억이 아니거나 id를 읽을 수 없으면 null이다. */
	UUID memoryId() {
		if (!MEMORY.equals(kind) || chunkId == null) return null;
		try {
			return UUID.fromString(chunkId);
		} catch (IllegalArgumentException notId) {
			return null;
		}
	}

	/** 그 뒤 쓰이지 않게 된 기억이라고 적은 근거. 이력을 읽을 때만 쓰고 저장하지 않는다. */
	Citation asChanged() {
		return new Citation(kind, docId, title, snippet, score, chunkId, loc, url, query, read, msgId, grade, node, version, agent, savedOn, agents, true);
	}

	/**
	* Msg.srcJson(이슈 #347)을 역직렬화한다. 실시간 스트리밍 때 저장한 것과 같은 값을 이력 조회·
	* 재연결 양쪽에서 똑같이 복원하기 위한 공용 지점이다(changed는 이력 조회가 그 위에 얹는다). null·빈 문자열이거나 역직렬화가 깨지면
	* 조용히 빈 리스트로 — 과거 메시지 하나의 근거를 못 읽는다고 이력 조회 전체가 실패하면 안 된다.
	*/
	static List<Citation> fromSrcJson(ObjectMapper objectMapper, String srcJson) {
		if (srcJson == null || srcJson.isBlank()) {
			return List.of();
		}
		try {
			return List.of(objectMapper.readValue(srcJson, Citation[].class));
		} catch (RuntimeException e) {
			log.error("저장된 citations 역직렬화 실패", e);
			return List.of();
		}
	}

}
