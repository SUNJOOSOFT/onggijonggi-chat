package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import com.onggijonggi.common.chat.domain.AthKind;
import com.onggijonggi.common.chat.domain.Msg;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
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
		String trace = new AnswerTrace(Agent.FIN, "m-1", null, null, skills, null, null, null, null, null, List.of()).toPylJson(json);

		assertThat(trace).isEqualTo("{\"agent\":\"fin\",\"model\":\"m-1\",\"skills\":{\"meeting-minutes\":\"abc\",\"budget-check\":\"def\"}}");
		assertThat(new AnswerTrace(null, "m-1", null, null, Map.of(), null, null, null, null, null, List.of()).toPylJson(json)).isEqualTo("{\"model\":\"m-1\"}");

		Msg answer = Msg.pendingAgent(UUID.randomUUID(), UUID.randomUUID(), 1);
		answer.complete("답", null, trace, null);
		assertThat(json.writeValueAsString(MsgItem.from(answer, null, null, List.of(), List.of(), null, null, false, null, List.of(), null, List.of(), null, json)))
				.contains("\"agent\":\"fin\"").doesNotContain("meeting-minutes").doesNotContain("skills");
	}

	/** 기억을 빠뜨린 답변에만 칸이 있다(이슈 #541). */
	@Test
	void missedMemoriesAreMarked() {
		assertThat(new AnswerTrace(null, "m-1", null, null, Map.of(), true, null, null, null, null, List.of()).toPylJson(json)).isEqualTo("{\"model\":\"m-1\",\"memoryMissed\":true}");
	}

	/** 부탁받은 웹 검색을 하지 못했거나 하지 않은 답변에만 칸이 있고, 이력이 그 값을 화면에 준다. 옛 답변과 모르는 값에는 붙지 않는다. */
	@Test
	void anAnswerThatDidNotSearchTheWebIsMarkedAndShownInTheHistory() {
		String trace = new AnswerTrace(null, "m-1", null, null, Map.of(), null, null, null, WebNotice.NOT_SEARCHED, null, List.of()).toPylJson(json);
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
		return MsgItem.from(answer, null, null, List.of(), List.of(), null, null, false, null, List.of(), null, List.of(), null, json).webNotice();
	}

	/** 회의록 답변이 본 대화는 저장되고, 화면에는 있다는 표시만 나간다(이슈 #619). 가운데가 비면 구간이 여럿이다. */
	@Test
	void keepsTheRangeOfAMinutesAnswer() {
		AnswerTrace.Minutes minutes = new AnswerTrace.Minutes(List.of(List.of(3L, 12L), List.of(20L, 31L)), "※ 메시지 7개는 읽지 않고 답했습니다.");
		String trace = minutesTrace(minutes);

		assertThat(trace).isEqualTo("{\"model\":\"m-1\",\"minutes\":{\"spans\":[[3,12],[20,31]],\"unread\":\"※ 메시지 7개는 읽지 않고 답했습니다.\"}}");
		assertThat(AnswerTrace.minutes(json, trace)).isEqualTo(minutes);
		assertThat(minutesTrace(new AnswerTrace.Minutes(List.of(List.of(3L, 3L)), null))).as("다 읽음").endsWith("\"minutes\":{\"spans\":[[3,3]]}}");

		assertThat(item(AthKind.AGENT, trace).minutes()).isTrue();
		assertThat(json.writeValueAsString(item(AthKind.AGENT, trace))).contains("\"minutes\":true").doesNotContain("spans");
		assertThat(item(AthKind.HUMAN, trace).minutes()).as("사람 메시지").isFalse();
	}

	@Test
	void otherAnswersHaveNoMinutesField() {
		assertThat(minutesTrace(null)).isEqualTo("{\"model\":\"m-1\"}");
		assertThat(AnswerTrace.minutes(json, minutesTrace(null))).isNull();
		assertThat(item(AthKind.AGENT, minutesTrace(null)).minutes()).isFalse();
		assertThat(item(AthKind.AGENT, null).minutes()).as("추적을 남기기 전의 답변").isFalse();
	}

	@Test
	void anUnreadableTraceHasNoMinutes() {
		assertThat(AnswerTrace.minutes(json, "{\"minutes\":")).isNull();
		assertThat(AnswerTrace.minutes(json, "{\"minutes\":\"later\"}")).isNull();
		assertThat(item(AthKind.AGENT, "{\"minutes\":\"later\"}").minutes()).isFalse();
	}

	private String minutesTrace(AnswerTrace.Minutes minutes) {
		return new AnswerTrace(null, "m-1", null, null, Map.of(), null, null, null, null, minutes, List.of()).toPylJson(json);
	}

	private MsgItem item(AthKind kind, String trace) {
		Msg msg = kind == AthKind.AGENT ? Msg.pendingAgent(UUID.randomUUID(), UUID.randomUUID(), 1)
				: Msg.human(UUID.randomUUID(), UUID.randomUUID(), 1, UUID.randomUUID(), "말");
		ReflectionTestUtils.setField(msg, "pylJson", trace);
		return MsgItem.from(msg, null, null, List.of(), List.of(), null, null, false, null, List.of(), null, List.of(), null, json);
	}

	/** 부탁받고 저장하지 못한 답변에만 칸이 있고, 이력이 그 값을 화면에 준다(이슈 #541). 사람 메시지와 저장한 답변에는 주지 않는다. */
	@Test
	void anAnswerThatSavedNothingIsMarkedAndShownInTheHistory() {
		String trace = new AnswerTrace(null, "m-1", null, null, Map.of(), null, true, null, null, null, List.of()).toPylJson(json);
		assertThat(trace).isEqualTo("{\"model\":\"m-1\",\"nothingSaved\":true}");

		Msg answer = Msg.pendingAgent(UUID.randomUUID(), UUID.randomUUID(), 1);
		answer.complete("저장했습니다", null, trace, null);
		MemoryView saved = new MemoryView(UUID.randomUUID(), List.of("common"), "회사", "사실", "CONFIRMED", false, false, false);
		assertThat(MsgItem.from(answer, null, null, List.of(), List.of(), null, null, false, null, List.of(), null, List.of(), null, json).nothingSaved()).isTrue();
		assertThat(MsgItem.from(answer, null, null, List.of(), List.of(), null, null, false, null, List.of(saved), null, List.of(), null, json).nothingSaved()).isFalse();

		answer.complete("만들었습니다", null, new AnswerTrace(null, "m-1", null, null, Map.of(), null, null, true, null, null, List.of()).toPylJson(json), null);
		SkillDraftView draft = new SkillDraftView(UUID.randomUUID(), "acme", "품의 확인", true);
		assertThat(MsgItem.from(answer, null, null, List.of(), List.of(), null, null, false, null, List.of(), null, List.of(), null, json).nothingDrafted()).isTrue();
		assertThat(MsgItem.from(answer, null, null, List.of(), List.of(), null, null, false, null, List.of(), draft, List.of(), null, json).nothingDrafted()).isFalse();

		Msg plain = Msg.pendingAgent(UUID.randomUUID(), UUID.randomUUID(), 1);
		plain.complete("답", null, new AnswerTrace(null, "m-1", null, null).toPylJson(json), null);
		assertThat(MsgItem.from(plain, null, null, List.of(), List.of(), null, null, false, null, List.of(), null, List.of(), null, json).nothingSaved()).isFalse();
	}

	/** 고르게 한 답변에만 칸이 있고, 있던 기억의 문장은 남기지 않는다(이슈 #617). 읽지 못하는 값은 없는 것과 같다. */
	@Test
	void theEndFrameAndHistoryCarryTheChoicesOnlyTheAskerCanMake() {
		MemoryChoice choice = new MemoryChoice(1, "기준은 500만 원이다", List.of("law"), LocalDate.of(2026, 7, 1), List.of(UUID.randomUUID()));
		String trace = new AnswerTrace(Agent.LAW, "m-1", null, null, Map.of(), null, true, null, null, null, List.of(choice)).toPylJson(json);
		assertThat(AnswerTrace.memoryChoices(json, trace)).containsExactly(choice);
		assertThat(json.readTree(trace).path("memoryChoices").get(0).propertyNames()).containsExactlyInAnyOrder("ordinal", "fact", "marks", "validFrom", "similar");
		assertThat(Agent.fromPylJson(json, trace)).isEqualTo(Agent.LAW);
		for (String none : new String[] { null, "{\"model\":\"m-1\"}", "{\"memoryChoices\":\"later\"}",
				"{\"memoryChoices\":[{\"ordinal\":1,\"fact\":\"기준\",\"similar\":[]}]}" })
			assertThat(AnswerTrace.memoryChoices(json, none)).isEmpty();

		MemoryChoiceView view = new MemoryChoiceView(1, choice.fact(), List.of("law"), null, List.of(), false, true);
		Msg answer = Msg.pendingAgent(UUID.randomUUID(), UUID.randomUUID(), 1);
		answer.complete("아래에서 골라 주세요", null, trace, null);
		assertThat(MsgItem.from(answer, null, null, List.of(), List.of(), null, null, false, null, List.of(), null, List.of(view), null, json)).satisfies(item -> {
			assertThat(item.memoryChoices()).containsExactly(view);
			assertThat(item.nothingSaved()).as("저장한 것은 없다").isTrue();
		});
		assertThat(MsgItem.from(answer, null, null, List.of(), List.of(), null, null, false, null, List.of(), null, List.of(), null, json).nothingSaved())
				.as("고를 것이 남지 않았으면 골라 저장한 것이 고쳐져 보이지 않을 수 있다").isFalse();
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
