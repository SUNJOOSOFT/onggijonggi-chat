package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Class Name : ModelOutputFilterTest.java
 * Description : 모델 출력에서 생각 구간과 실행되지 않은 도구 호출문을 거르는 규칙을 검증한다(이슈 #441).
 */
class ModelOutputFilterTest {

	private static final String CALL = "{\"name\": \"webSearch\", \"arguments\": {\"query\": \"x\"}}";

	@Test
	void thoughtSegmentsAreRemoved() {
		String raw = "<|channel>thought\n생각 중<channel|>정답입니다.";

		assertThat(ModelOutputFilter.finished(raw)).isEqualTo("정답입니다.");
		assertThat(ModelOutputFilter.streaming(raw)).isEqualTo("정답입니다.");
	}

	@Test
	void anUnterminatedThoughtDropsTheRest() {
		assertThat(ModelOutputFilter.finished("앞 <|channel>끝나지 않은 생각")).isEqualTo("앞 ");
		assertThat(ModelOutputFilter.streaming("앞 <|channel>끝나지 않은 생각")).isEqualTo("앞 ");
	}

	@Test
	void aTrailingPartialMarkerIsHeldBackWhileStreamingButKeptWhenFinished() {
		assertThat(ModelOutputFilter.streaming("안녕 <|chan")).isEqualTo("안녕 ");
		assertThat(ModelOutputFilter.finished("안녕 <|chan")).isEqualTo("안녕 <|chan");
	}

	@Test
	void streamingOnlyGrowsAsChunksArrive() {
		String raw = "<|channel>생각<channel|>본문입니다";
		String previous = "";
		for (int end = 1; end <= raw.length(); end++) {
			String now = ModelOutputFilter.streaming(raw.substring(0, end));
			assertThat(now).startsWith(previous);
			previous = now;
		}
		assertThat(previous).isEqualTo("본문입니다");
	}

	@Test
	void plainTextIsLeftAlone() {
		assertThat(ModelOutputFilter.streaming("그냥 답변")).isEqualTo("그냥 답변");
		assertThat(ModelOutputFilter.finished("그냥 답변")).isEqualTo("그냥 답변");
		assertThat(ModelOutputFilter.isUnexecutedToolCall("그냥 답변")).isFalse();
	}

	@Test
	void aWholeTextToolCallIsDetected() {
		assertThat(ModelOutputFilter.isUnexecutedToolCall(CALL)).isTrue();
		assertThat(ModelOutputFilter.isUnexecutedToolCall("leton\n" + CALL)).isTrue();
		assertThat(ModelOutputFilter.isUnexecutedToolCall("<tool_call>\n" + CALL + "\n</tool_call>")).isTrue();
	}

	@Test
	void aToolCallMixedWithProseIsDetected() {
		assertThat(ModelOutputFilter.isUnexecutedToolCall("확인하겠습니다.\n\n" + CALL + "\n검색 결과를 알려드리겠습니다.")).isTrue();
		assertThat(ModelOutputFilter.isUnexecutedToolCall("{\n  \"name\": \"currentDateTime\",\n  \"arguments\": {}\n}")).isTrue();
	}

	@Test
	void jsonInsideACodeFenceOrWithoutArgumentsIsNotDetected() {
		assertThat(ModelOutputFilter.isUnexecutedToolCall("예시입니다:\n```json\n" + CALL + "\n```\n끝")).isFalse();
		assertThat(ModelOutputFilter.isUnexecutedToolCall("{\"name\": \"홍길동\", \"age\": 3}")).isFalse();
		// 인라인 코드, 다른 키가 붙은 데이터, 도구 이름 꼴이 아닌 이름은 호출문이 아니다.
		assertThat(ModelOutputFilter.isUnexecutedToolCall("이렇게 씁니다: `" + CALL + "` 끝")).isFalse();
		assertThat(ModelOutputFilter.isUnexecutedToolCall(
				"{\"name\": \"cfg\", \"arguments\": {\"a\": 1}, \"version\": 2}")).isFalse();
		assertThat(ModelOutputFilter.isUnexecutedToolCall("{\"name\": \"홍 길동\", \"arguments\": {\"a\": 1}}")).isFalse();
		// 문자열 안의 중괄호는 짝을 세지 않는다.
		assertThat(ModelOutputFilter.isUnexecutedToolCall("{\"name\": \"t\", \"arguments\": {\"q\": \"}{\"}}")).isTrue();
		// 닫히지 않고 잘린 호출문은 호출문으로 본다.
		assertThat(ModelOutputFilter.isUnexecutedToolCall("확인합니다 {\"name\": \"t\", \"arguments\": {\"q\": \"서")).isTrue();
	}

	@Test
	void streamingStopsAtTheStartOfAToolCallInsideProse() {
		assertThat(ModelOutputFilter.streaming("확인하겠습니다.\n\n{\n  \"na")).isEqualTo("확인하겠습니다.\n\n");
		assertThat(ModelOutputFilter.streaming("확인하겠습니다.\n\n" + CALL + "\n뒤")).isEqualTo("확인하겠습니다.\n\n");
		assertThat(ModelOutputFilter.streaming("값은 {\"title\": 1} 입니다")).isEqualTo("값은 {\"title\": 1} 입니다");
	}

	@Test
	void textThatMayBecomeAToolCallIsHeldBackWhileStreaming() {
		assertThat(ModelOutputFilter.streaming("leton\n{\"na")).isEmpty();
		assertThat(ModelOutputFilter.streaming("leton\n" + CALL)).isEmpty();
		assertThat(ModelOutputFilter.streaming("<tool_c")).isEmpty();
	}

	@Test
	void holdEndsAsSoonAsTheTextCannotBeAToolCall() {
		assertThat(ModelOutputFilter.streaming("answer")).isEqualTo("answer");
		assertThat(ModelOutputFilter.streaming("Hello 안녕")).isEqualTo("Hello 안녕");
		assertThat(ModelOutputFilter.streaming("{\"title\": 1}")).isEqualTo("{\"title\": 1}");
	}

	@Test
	void forPromptDropsPollutedHistoryAndStripsThoughts() {
		assertThat(ModelOutputFilter.forPrompt("leton\n" + CALL)).isNull();
		assertThat(ModelOutputFilter.forPrompt("확인하겠습니다.\n" + CALL + "\n알려드리겠습니다.")).isNull();
		assertThat(ModelOutputFilter.forPrompt("   ")).isNull();
		assertThat(ModelOutputFilter.forPrompt(null)).isNull();
		assertThat(ModelOutputFilter.forPrompt("<|channel>생각<channel|>답")).isEqualTo("답");
		assertThat(ModelOutputFilter.forPrompt("정상 답변")).isEqualTo("정상 답변");
	}

	private static final String LABEL = "[12/21 14:05 @FIN]";

	@Test
	void aMimickedAgentLabelAtTheStartIsRemovedOnlyInLabelledTurns() {
		assertThat(ModelOutputFilter.finished(LABEL + "\n답", "FIN")).isEqualTo("답");
		assertThat(ModelOutputFilter.finished("[2025/12/21 14:05 @FIN의 답변] 답", "FIN")).isEqualTo("답");
		assertThat(ModelOutputFilter.finished("[@FIN] " + LABEL + "\n답", "FIN")).isEqualTo("답");
		// 자기 이름을 헷갈려 다른 전문가의 이름표를 붙인 것
		assertThat(ModelOutputFilter.finished(LABEL + "\n답", "LAW")).isEqualTo("답");
		assertThat(ModelOutputFilter.finished("<|channel>생각<channel|>" + LABEL + "\n답", "FIN")).isEqualTo("답");
		assertThat(ModelOutputFilter.finished(LABEL, "FIN")).isEmpty();
		assertThat(ModelOutputFilter.finished(LABEL + "\n답")).isEqualTo(LABEL + "\n답");
	}

	/** SpeakerLabels가 붙이는 모든 꼴을 알아본다 — 전문가나 표기가 늘면 여기서 드러난다. */
	@Test
	void everyLabelTheContextUsesIsRecognised() {
		SpeakerLabels labels = new SpeakerLabels(ZoneId.of("Asia/Seoul"), Instant.parse("2026-12-22T01:00:00Z"));
		List<Agent> agents = new ArrayList<>(List.of(Agent.values()));
		agents.add(null);
		for (Agent agent : agents) {
			for (Instant at : List.of(Instant.parse("2026-12-21T05:05:00Z"), Instant.parse("2025-12-21T05:05:00Z"))) {
				String own = SpeakerLabels.nameOf(agent);
				assertThat(ModelOutputFilter.finished(labels.own(agent, at, "답"), own)).isEqualTo("답");
				assertThat(ModelOutputFilter.finished(labels.other(agent, at, "답"), own)).isEqualTo("답");
			}
		}
	}

	/** 함께 쓰기 요청이 담은 문장은 다른 전문가의 기억이다(이슈 #617). 다음 답변의 문맥으로 새지 않게 한다. */
	@Test
	void aShareIsMentionedToTheModelWithoutItsSentence() {
		Map<String, String> said = Map.of("CONFIRMED", "다른 전문가의 기억을 함께 쓰기로 함", "CANDIDATE", "다른 전문가의 기억을 함께 쓰게 해 달라고 승인 요청함",
				"CANCELLED", "취소된 기억", "REJECTED", "쓰지 않는 기억");
		said.forEach((status, text) -> {
			String mark = SpeakerLabels.saved(List.of(new MemoryView(UUID.randomUUID(), List.of("law"), "재무팀", "한도는 50만 원이다", status, false, false, true)), false, false);
			assertThat(mark).isEqualTo("[saveMemory로 저장: (" + text + ")]");
			assertThat(ModelOutputFilter.finished(mark + "\n답", "FIN")).isEqualTo("답");
		});
	}

	/** 앞 답변에 붙이는 저장 표시(이슈 #541)를 흉내 내면 이름표와 함께 지운다. 흐르는 동안에도 보이지 않고, 본문 가운데의 것은 둔다. */
	@Test
	void aMimickedSaveMarkAtTheStartIsRemoved() {
		MemoryView memory = new MemoryView(UUID.randomUUID(), List.of("fin"), "재무팀", "기준은 [월 단위] \"500만 원\"이다", "CANDIDATE", false, true, false);
		MemoryView cancelled = new MemoryView(UUID.randomUUID(), List.of("fin"), "재무팀", "틀린 사실", "CANCELLED", false, false, false);
		String mark = SpeakerLabels.saved(List.of(memory, cancelled), false, false);
		assertThat(mark).isEqualTo("[saveMemory로 저장: \"기준은  월 단위  '500만 원'이다\" (승인 요청); (취소된 기억)]");
		assertThat(SpeakerLabels.saved(List.of(), false, false)).isNull();
		for (String status : List.of("REJECTED", "EXPIRED"))
			assertThat(SpeakerLabels.saved(List.of(new MemoryView(UUID.randomUUID(), List.of("fin"), "재무팀", "틀린 사실", status, false, false, false)), false, false))
					.isEqualTo("[saveMemory로 저장: (쓰지 않는 기억)]");
		String drafted = SpeakerLabels.drafted(new SkillDraftView(UUID.randomUUID(), "acme", "[품의]\n\"확인\"", true), false);
		assertThat(drafted).isEqualTo("[draftSkill로 만든 초안: \" 품의  '확인'\" (승인 대기)]");
		assertThat(SpeakerLabels.drafted(null, false)).isNull();
		for (String each : List.of(mark, SpeakerLabels.saved(List.of(), true, false), SpeakerLabels.saved(List.of(), true, true), drafted, SpeakerLabels.drafted(null, true), mark + "\n" + drafted)) {
			for (String raw : List.of(each + "\n답", LABEL + "\n" + each + "\n답")) {
				String previous = "";
				for (int end = 1; end <= raw.length(); end++) {
					String now = ModelOutputFilter.streaming(raw.substring(0, end), "FIN");
					assertThat(now).startsWith(previous).doesNotContain("saveMemory", "draftSkill");
					previous = now;
				}
				assertThat(previous).isEqualTo("답").isEqualTo(ModelOutputFilter.finished(raw, "FIN"));
			}
			assertThat(ModelOutputFilter.finished("앞서 " + each, "FIN")).isEqualTo("앞서 " + each);
		}
	}

	/** 이름표처럼 생긴 본문은 건드리지 않는다 — 회의록 제목, 링크, 본문 가운데의 이름표, 전문가별로 나눈 제목, 글이 이어지는 인용. */
	@Test
	void textThatOnlyLooksLikeALabelIsKept() {
		for (String text : new String[] { "[12/22 14:00 주간 회의] 요약", "[링크](https://a.example)", "앞서 " + LABEL + "에서",
				"[ ] 할 일", "[12/2", "[@FIN의 답변]\n- 투자\n\n[@LAW의 답변]\n- 계약", "[@FIN]\n- 투자",
				LABEL + "에 따르면 부족합니다" }) {
			assertThat(ModelOutputFilter.finished(text, "AI")).isEqualTo(text);
		}
		assertThat(ModelOutputFilter.streaming("[12/22 14:00 주", "AI")).isEqualTo("[12/22 14:00 주");
	}

	/** 시각 없이 날짜만 있는 이름표는 자기 이름일 때만 지운다. 다른 전문가의 것은 날짜별로 나눠 정리한 제목일 수 있다. */
	@Test
	void aLabelWithOnlyADateIsRemovedOnlyForTheAnsweringAgent() {
		for (String raw : List.of("[12/28 @FIN]\n답", "[2025/12/28 @FIN의 답변] 답", "[12/28 @FIN] [12/28 14:05 @FIN]\n답")) {
			assertThat(ModelOutputFilter.finished(raw, "FIN")).isEqualTo("답");
			for (int end = 1; end < raw.length(); end++)
				assertThat(ModelOutputFilter.streaming(raw.substring(0, end), "FIN")).as(raw.substring(0, end)).isEmpty();
			assertThat(ModelOutputFilter.streaming(raw, "FIN")).isEqualTo("답");
		}
		for (String text : List.of("[12/27 @LAW]\n- 계약", "[12/28 주간 회의] 요약", "[12/28 @FIN]에 따르면 부족합니다", "앞서 [12/28 @FIN]에서")) {
			String previous = "";
			for (int end = 1; end <= text.length(); end++) {
				String now = ModelOutputFilter.streaming(text.substring(0, end), "FIN");
				assertThat(now).startsWith(previous);
				previous = now;
			}
			assertThat(previous).isEqualTo(text).isEqualTo(ModelOutputFilter.finished(text, "FIN"));
		}
	}

	@Test
	void streamingOnlyGrowsAroundLabels() {
		assertThat(ModelOutputFilter.streaming(LABEL, "FIN")).isEmpty();
		assertThat(ModelOutputFilter.streaming(LABEL.substring(0, 9), "FIN")).isEmpty();
		for (String raw : new String[] { LABEL + "\n[@FIN의 답변] 본문", "\n" + LABEL + " 본문", "[링크] 본문", "[@LAW의 답변]\n본문",
				LABEL + "에 따르면 본문" }) {
			String previous = "";
			for (int end = 1; end <= raw.length(); end++) {
				String now = ModelOutputFilter.streaming(raw.substring(0, end), "FIN");
				assertThat(now).startsWith(previous);
				previous = now;
			}
			assertThat(previous).isEqualTo(ModelOutputFilter.finished(raw, "FIN")).endsWith("본문");
		}
	}
}
