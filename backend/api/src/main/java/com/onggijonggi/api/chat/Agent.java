package com.onggijonggi.api.chat;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : Agent.java
 * Description : 협업방에서 `@SOL`·`@FIN`·`@LAW`로 멘션할 수 있는 역할별 AI의 키(이슈 #357).
 *               `@AI`는 역할 구분이 없는 기존 동작이라 이 enum에 들어가지 않는다 — AiMentionParser는
 *               `@AI` 멘션에 null을 돌려준다. 프론트 WsFrame(frontend/lib/transport/frames.ts)의
 *               agent와 JSON 표현이 정확히 같아야 한다.
 *               페르소나 글은 resources/agents의 문서에 있고 AgentDefinitions가 읽는다(이슈 #533).
 */
public enum Agent {

	@JsonProperty("sol")
	SOL,

	@JsonProperty("fin")
	FIN,

	@JsonProperty("law")
	LAW;

	private static final Logger log = LoggerFactory.getLogger(Agent.class);

	/** 멘션·JSON·기본판 문서 이름에 쓰는 소문자 키(`fin`). */
	String key() {
		return name().toLowerCase(Locale.ROOT);
	}

	/**
	* Msg.pylJson(이슈 #357)에서 답한 전문가를 읽는다. AnswerTrace가 쓴 모양이고 다른 칸은 보지 않는다.
	* agent 칸이 없거나 null·빈 문자열이거나 역직렬화가 깨지면 조용히 null로 — `@AI`로 답한 메시지가 대부분이라 null이
	* 정상값이다.
	*/
	static Agent fromPylJson(ObjectMapper objectMapper, String pylJson) {
		if (pylJson == null || pylJson.isBlank()) {
			return null;
		}
		try {
			return objectMapper.readValue(pylJson, AgentPayload.class).agent();
		} catch (RuntimeException e) {
			log.error("저장된 agent 역직렬화 실패", e);
			return null;
		}
	}

	private record AgentPayload(Agent agent) {
	}

}
