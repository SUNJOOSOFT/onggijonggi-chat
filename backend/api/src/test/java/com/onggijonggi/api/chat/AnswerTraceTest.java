package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : AnswerTraceTest.java
 * Description : 답변 추적(#534)의 저장 모양과, 옛 모양·새 모양에서 답한 전문가를 읽는 것을 확인한다.
 */
class AnswerTraceTest {

	private final ObjectMapper json = new ObjectMapper();

	@Test
	void leavesOutWhatIsNotKnown() {
		Map<String, Integer> versions = new LinkedHashMap<>();
		versions.put("common", 3);
		versions.put("fin", 2);

		assertThat(new AnswerTrace(Agent.FIN, "m-1", "abc", versions).toPylJson(json))
				.isEqualTo("{\"agent\":\"fin\",\"model\":\"m-1\",\"baseVersion\":\"abc\",\"instructions\":{\"common\":3,\"fin\":2}}");
		assertThat(new AnswerTrace(null, "m-1", null, Map.of()).toPylJson(json)).as("지침이 없던 답변")
				.isEqualTo("{\"model\":\"m-1\",\"instructions\":{}}");
		assertThat(new AnswerTrace(null, "m-1", null, null).toPylJson(json)).as("지침을 읽지 못한 답변")
				.isEqualTo("{\"model\":\"m-1\"}");
	}

	@Test
	void theExpertIsReadFromOldAndNewShapes() {
		assertThat(Agent.fromPylJson(json, "{\"agent\":\"fin\"}")).isEqualTo(Agent.FIN);
		assertThat(Agent.fromPylJson(json, new AnswerTrace(Agent.LAW, "m-1", "abc", Map.of("common", 1)).toPylJson(json)))
				.isEqualTo(Agent.LAW);
		assertThat(Agent.fromPylJson(json, "{\"agent\":\"sol\",\"later\":[1]}")).isEqualTo(Agent.SOL);
		assertThat(Agent.fromPylJson(json, new AnswerTrace(null, "m-1", null, Map.of()).toPylJson(json))).isNull();
		assertThat(Agent.fromPylJson(json, null)).isNull();
	}

	@Test
	void aModelNameTheDatabaseCouldRefuseIsLeftOut() {
		assertThat(new AnswerTrace(null, "m\u0000", null, Map.of()).toPylJson(json)).isEqualTo("{\"instructions\":{}}");
		assertThat(new AnswerTrace(null, "m".repeat(200), null, null).model()).hasSize(200);
		assertThat(new AnswerTrace(null, "m".repeat(201), null, null).model()).isNull();
	}
}
