package com.onggijonggi.api.chat;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : HandoffRef.java
 * Description : 사람 메시지가 이어받은 앞 전문가 답변(이슈 #547). WS chat.message·이력(MsgItem)·저장(msg.pyl_json)이 같은 모양을 쓴다.
 *               프론트 frames.ts의 handoff와 JSON 표현이 같아야 한다.
 *
 * @param msgId 앞 답변의 id
 * @param agent 앞 답변을 쓴 전문가. 앞 답변이 불러온 이력 밖이어도 화면이 "FIN 답변 이어서"를 보이게 함께 적는다. 끝난 답변은 바뀌지
 *              않아 어긋날 일이 없다
 */
public record HandoffRef(UUID msgId, Agent agent) {

	private static final Logger log = LoggerFactory.getLogger(HandoffRef.class);

	/** 이어받은 답변이 없으면 pyl_json에 남길 게 없다. */
	static String toPylJson(ObjectMapper objectMapper, HandoffRef handoff) {
		if (handoff == null) {
			return null;
		}
		try {
			return objectMapper.writeValueAsString(new Payload(handoff));
		} catch (RuntimeException e) {
			log.error("handoff 직렬화 실패", e);
			return null;
		}
	}

	/** 비어 있거나(대부분의 메시지) 깨졌으면 null이다. */
	static HandoffRef fromPylJson(ObjectMapper objectMapper, String pylJson) {
		if (pylJson == null || pylJson.isBlank()) {
			return null;
		}
		try {
			return objectMapper.readValue(pylJson, Payload.class).handoff();
		} catch (RuntimeException e) {
			log.error("저장된 handoff 역직렬화 실패", e);
			return null;
		}
	}

	private record Payload(HandoffRef handoff) {
	}

}
