package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import com.onggijonggi.common.chat.domain.Msg;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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

	/** 불러온 스킬은 부른 순서대로 남고, 화면에는 나가지 않는다(이슈 #539). */
	@Test
	void loadedSkillsAreKeptInOrderAndNotShown() {
		Map<String, String> skills = new LinkedHashMap<>();
		skills.put("meeting-minutes", "abc");
		skills.put("budget-check", "def");
		String trace = new AnswerTrace(Agent.FIN, "m-1", null, null, skills, null, null, null, null).toPylJson(json);

		assertThat(trace).isEqualTo("{\"agent\":\"fin\",\"model\":\"m-1\",\"skills\":{\"meeting-minutes\":\"abc\",\"budget-check\":\"def\"}}");
		assertThat(new AnswerTrace(null, "m-1", null, null, Map.of(), null, null, null, null).toPylJson(json)).isEqualTo("{\"model\":\"m-1\"}");

		Msg answer = Msg.pendingAgent(UUID.randomUUID(), UUID.randomUUID(), 1);
		answer.complete("답", null, trace, null);
		assertThat(json.writeValueAsString(MsgItem.from(answer, null, null, List.of(), null, null, false, null, List.of(), null, json)))
				.contains("\"agent\":\"fin\"").doesNotContain("meeting-minutes").doesNotContain("skills");
	}

	/** 기억을 빠뜨린 답변에만 칸이 있다(이슈 #541). */
	@Test
	void missedMemoriesAreMarked() {
		assertThat(new AnswerTrace(null, "m-1", null, null, Map.of(), true, null, null, null).toPylJson(json)).isEqualTo("{\"model\":\"m-1\",\"memoryMissed\":true}");
	}

	/** 부탁받은 웹 검색을 하지 못했거나 하지 않은 답변에만 칸이 있고, 이력이 그 값을 화면에 준다. 옛 답변과 모르는 값에는 붙지 않는다. */
	@Test
	void anAnswerThatDidNotSearchTheWebIsMarkedAndShownInTheHistory() {
		String trace = new AnswerTrace(null, "m-1", null, null, Map.of(), null, null, null, WebNotice.NOT_SEARCHED).toPylJson(json);
		assertThat(trace).isEqualTo("{\"model\":\"m-1\",\"webNotice\":\"not_searched\"}");

		assertThat(webNoticeInHistory(trace)).isEqualTo(WebNotice.NOT_SEARCHED);
		assertThat(webNoticeInHistory("{\"model\":\"m-1\",\"webNotice\":\"failed\"}")).isEqualTo(WebNotice.FAILED);
		assertThat(webNoticeInHistory("{\"model\":\"m-1\"}")).isNull();
		assertThat(webNoticeInHistory(null)).isNull();
		assertThat(webNoticeInHistory("{\"webNotice\":\"later\"}")).isNull();
	}

	private WebNotice webNoticeInHistory(String trace) {
		Msg answer = Msg.pendingAgent(UUID.randomUUID(), UUID.randomUUID(), 1);
		answer.complete("웹에서 찾았습니다", null, trace, null);
		return MsgItem.from(answer, null, null, List.of(), null, null, false, null, List.of(), null, json).webNotice();
	}

	/** 부탁받고 저장하지 못한 답변에만 칸이 있고, 이력이 그 값을 화면에 준다(이슈 #541). 사람 메시지와 저장한 답변에는 주지 않는다. */
	@Test
	void anAnswerThatSavedNothingIsMarkedAndShownInTheHistory() {
		String trace = new AnswerTrace(null, "m-1", null, null, Map.of(), null, true, null, null).toPylJson(json);
		assertThat(trace).isEqualTo("{\"model\":\"m-1\",\"nothingSaved\":true}");

		Msg answer = Msg.pendingAgent(UUID.randomUUID(), UUID.randomUUID(), 1);
		answer.complete("저장했습니다", null, trace, null);
		MemoryView saved = new MemoryView(UUID.randomUUID(), "common", "회사", "사실", "CONFIRMED", false, false);
		assertThat(MsgItem.from(answer, null, null, List.of(), null, null, false, null, List.of(), null, json).nothingSaved()).isTrue();
		assertThat(MsgItem.from(answer, null, null, List.of(), null, null, false, null, List.of(saved), null, json).nothingSaved()).isFalse();

		answer.complete("만들었습니다", null, new AnswerTrace(null, "m-1", null, null, Map.of(), null, null, true, null).toPylJson(json), null);
		SkillDraftView draft = new SkillDraftView(UUID.randomUUID(), "acme", "품의 확인", true);
		assertThat(MsgItem.from(answer, null, null, List.of(), null, null, false, null, List.of(), null, json).nothingDrafted()).isTrue();
		assertThat(MsgItem.from(answer, null, null, List.of(), null, null, false, null, List.of(), draft, json).nothingDrafted()).isFalse();

		Msg plain = Msg.pendingAgent(UUID.randomUUID(), UUID.randomUUID(), 1);
		plain.complete("답", null, new AnswerTrace(null, "m-1", null, null).toPylJson(json), null);
		assertThat(MsgItem.from(plain, null, null, List.of(), null, null, false, null, List.of(), null, json).nothingSaved()).isFalse();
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
