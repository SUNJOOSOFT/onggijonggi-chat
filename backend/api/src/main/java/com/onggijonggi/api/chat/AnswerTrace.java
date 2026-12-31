package com.onggijonggi.api.chat;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : AnswerTrace.java
 * Description : AI 답변이 무엇으로 만들어졌는지(이슈 #534). 답변 메시지의 msg.pyl_json에 남고, 화면에는 agent, nothingSaved, nothingDrafted, webNotice와 minutes가 있는지,
 *               memoryChoices에서 만든 MemoryChoiceView만 나간다(MsgItem).
 *               없는 값은 칸을 뺀다. agent는 Agent.fromPylJson이 읽는다.
 *
 * @param agent        답한 전문가. `@AI`와 1:1은 null이다.
 * @param model        답을 요청한 모델(게이트웨이에 등록된 이름)
 * @param baseVersion  전문가 기본판 버전(본문 SHA-256). 기본판이 없는 `@AI`와 1:1은 null이다.
 * @param instructions 들어간 회사 지침의 칸별 버전. 지침이 없었으면 빈 값이고, 읽지 못했거나 읽기 전에 끝났으면 null이다.
 * @param skills       불러온 스킬의 이름과 버전, 부른 순서대로(이슈 #539). 내장 스킬의 버전은 본문 SHA-256이고,
 *                     조직 스킬(이슈 #540)은 `<스킬 id>:<버전 번호>`다. 하나도 없으면 칸을 뺀다.
 * @param memoryMissed 저장된 기억을 제때 다 찾지 못했으면 true다(이슈 #541). 그 밖에는 칸을 뺀다.
 * @param nothingSaved 기억을 저장해 달라는 부탁이었는데 저장한 것이 없으면 true다(이슈 #541). 그 밖에는 칸을 뺀다. 화면이 답변 아래에 알린다.
 * @param nothingDrafted 스킬을 만들어 달라는 부탁이었는데 만든 초안이 없으면 true다(이슈 #540). 나머지는 nothingSaved와 같다.
 * @param webNotice 웹에서 찾아 달라는 부탁이었는데 찾지 못했거나 찾지 않았으면 그 안내다(WebNotice). 그 밖에는 칸을 뺀다.
 * @param minutes 끝까지 답한 회의록 답변이면 그 답이 본 대화다(이슈 #619). 그 밖에는 칸을 뺀다.
 * @param memoryChoices 다른 전문가에게 비슷한 기억이 있어 사람에게 고르게 한 것이다(이슈 #617). 없으면 칸을 뺀다.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
record AnswerTrace(Agent agent, String model, String baseVersion, Map<String, Integer> instructions,
		@JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> skills, Boolean memoryMissed, Boolean nothingSaved, Boolean nothingDrafted,
		WebNotice webNotice, Minutes minutes, @JsonInclude(JsonInclude.Include.NON_EMPTY) List<MemoryChoice> memoryChoices) {

	/**
	 * 회의록 답변이 본 대화(이슈 #619).
	 *
	 * @param spans  [처음, 끝] 메시지 번호, 양끝을 포함한다. 나누어 읽으면 가운데가 빌 수 있어 여럿이다.
	 * @param unread 답변 끝에 적은, 읽지 못한 부분. 다 읽었으면 칸을 뺀다.
	 */
	@JsonInclude(JsonInclude.Include.NON_NULL)
	record Minutes(List<List<Long>> spans, String unread) { }

	private static final Logger log = LoggerFactory.getLogger(AnswerTrace.class);

	private static final int MAX_MODEL_LENGTH = 200;

	/** 모델 이름은 화면이 보낸 값 그대로다. PostgreSQL이 받지 않는 글자가 섞이면 답변의 끝 저장이 실패해 답이 진행 중으로 남으므로 뺀다. */
	AnswerTrace {
		if (model != null && (model.length() > MAX_MODEL_LENGTH || model.chars().anyMatch(Character::isISOControl))) model = null;
	}

	/** 스킬을 불러오지 않은 답변. */
	AnswerTrace(Agent agent, String model, String baseVersion, Map<String, Integer> instructions) {
		this(agent, model, baseVersion, instructions, Map.of(), null, null, null, null, null, List.of());
	}

	/** 답변을 끝내는 길에서 부르므로 예외를 던지지 않는다. */
	String toPylJson(ObjectMapper objectMapper) {
		try {
			return objectMapper.writeValueAsString(this);
		} catch (RuntimeException e) {
			log.error("답변 추적 직렬화 실패", e);
			return null;
		}
	}

	static boolean nothingSaved(ObjectMapper objectMapper, String pylJson) {
		return marked(objectMapper, pylJson, "nothingSaved");
	}

	static boolean nothingDrafted(ObjectMapper objectMapper, String pylJson) {
		return marked(objectMapper, pylJson, "nothingDrafted");
	}

	/** 적어 둔 웹 검색 안내. 없거나 모르는 값이면 null이다. */
	static WebNotice webNotice(ObjectMapper objectMapper, String pylJson) {
		if (pylJson == null) return null;
		try {
			JsonNode notice = objectMapper.readTree(pylJson).path("webNotice");
			return notice.isMissingNode() ? null : objectMapper.treeToValue(notice, WebNotice.class);
		} catch (RuntimeException unreadable) {
			log.error("답변 추적 역직렬화 실패", unreadable);
			return null;
		}
	}

	/** 답한 모델. 적혀 있지 않거나 읽지 못하면 null이다. */
	static String model(ObjectMapper objectMapper, String pylJson) {
		try {
			return pylJson == null ? null : objectMapper.readTree(pylJson).path("model").asString(null);
		} catch (RuntimeException unreadable) {
			log.error("답변 추적 역직렬화 실패", unreadable);
			return null;
		}
	}

	/** 적어 둔 회의록 범위. 없거나 읽지 못하면 null이다. */
	static Minutes minutes(ObjectMapper objectMapper, String pylJson) {
		if (pylJson == null) return null;
		try {
			JsonNode minutes = objectMapper.readTree(pylJson).path("minutes");
			return minutes.isMissingNode() ? null : objectMapper.treeToValue(minutes, Minutes.class);
		} catch (RuntimeException unreadable) {
			log.error("답변 추적 역직렬화 실패", unreadable);
			return null;
		}
	}

	/** 사람에게 고르게 한 것. 없거나 읽지 못하면 비어 있다. */
	static List<MemoryChoice> memoryChoices(ObjectMapper objectMapper, String pylJson) {
		if (pylJson == null) return List.of();
		try {
			JsonNode choices = objectMapper.readTree(pylJson).path("memoryChoices");
			return choices.isMissingNode() ? List.of() : List.of(objectMapper.treeToValue(choices, MemoryChoice[].class));
		} catch (RuntimeException unreadable) {
			log.error("답변 추적 역직렬화 실패", unreadable);
			return List.of();
		}
	}

	private static boolean marked(ObjectMapper objectMapper, String pylJson, String field) {
		if (pylJson == null) return false;
		try {
			return objectMapper.readTree(pylJson).path(field).asBoolean(false);
		} catch (RuntimeException unreadable) {
			log.error("답변 추적 역직렬화 실패", unreadable);
			return false;
		}
	}
}
