package com.onggijonggi.api.chat;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Class Name : AiMentionParserTest.java
 * Description : 서버 측 {@code @AI} 멘션 인식과 프롬프트 정규화를 검증한다.
 */
class AiMentionParserTest {

	@Test
	void removesEveryRecognizedMentionAndTrimsOnlyThePrompt() {
		AiMentionParser.MentionResult result = AiMentionParser.parse("  @AI 첫 요청, @AI야 두 번째 요청  ");

		assertThat(result.mentioned()).isTrue();
		assertThat(result.prompt()).isEqualTo("첫 요청, 야 두 번째 요청");
	}

	@Test
	void recognizesKoreanSuffixButNotIdentifierCharacters() {
		assertThat(AiMentionParser.parse("@AI에게 알려줘").mentioned()).isTrue();
		assertThat(AiMentionParser.parse("team@AI에게 알려줘").mentioned()).isFalse();
		assertThat(AiMentionParser.parse("@AIX 알려줘").mentioned()).isFalse();
		assertThat(AiMentionParser.parse("@AI_1 알려줘").mentioned()).isFalse();
	}

	@Test
	void preservesWhitespaceChunksInTheRemainingPrompt() {
		AiMentionParser.MentionResult result = AiMentionParser.parse("@AI keep   these spaces");

		assertThat(result.prompt()).isEqualTo("keep   these spaces");
	}

	@Test
	void recognizesRoleAgentMentionsAndResolvesThePersona() {
		assertThat(AiMentionParser.parse("@FIN 비용 관점에서 검토해줘").agents()).containsExactly(Agent.FIN);
		assertThat(AiMentionParser.parse("@law 유의할 점은?").agents()).containsExactly(Agent.LAW);
		assertThat(AiMentionParser.parse("@SOL 요약해줘").agents()).containsExactly(Agent.SOL);
	}

	@Test
	void aiMentionHasNoAgentPersona() {
		AiMentionParser.MentionResult result = AiMentionParser.parse("@AI 알려줘");

		assertThat(result.mentioned()).isTrue();
		assertThat(result.agents()).isEmpty();
		assertThat(result.mixedWithAi()).isFalse();
	}

	@Test
	void severalAgentsKeepTheOrderTheyWereFirstWrittenInAndLeaveNoMentionInThePrompt() {
		AiMentionParser.MentionResult result = AiMentionParser.parse("@law @SOL 회의 내용 @LAW 정리해줘");

		assertThat(result.agents()).containsExactly(Agent.LAW, Agent.SOL);
		assertThat(result.mixedWithAi()).isFalse();
		assertThat(result.prompt()).isEqualTo("회의 내용  정리해줘");
		assertThat(AiMentionParser.parse("@SOL @FIN @LAW ").prompt()).isEmpty();
	}

	@Test
	void flagsAiMixedWithAnAgentInEitherOrder() {
		assertThat(AiMentionParser.parse("@AI @FIN 봐줘").mixedWithAi()).isTrue();
		assertThat(AiMentionParser.parse("@FIN 봐줘 @ai").mixedWithAi()).isTrue();
	}

	@Test
	void repeatingTheSameMentionCallsTheAgentOnce() {
		AiMentionParser.MentionResult result = AiMentionParser.parse("@FIN 먼저 보고, @FIN 다시 정리해줘");

		assertThat(result.agents()).containsExactly(Agent.FIN);
	}

}
