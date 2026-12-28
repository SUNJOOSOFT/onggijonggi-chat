package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Class Name : FrontSystemPromptTest.java
 * Description : 맨 앞 시스템 메시지의 구획 순서(#534)와, 지침이 없을 때 전과 같은 글이 되는 것을 확인한다.
 */
class FrontSystemPromptTest {

	private static final String MINUTES = "회의록 안내";
	private final AgentDefinition fin = new AgentDefinitions().get(Agent.FIN);

	@Test
	void putsTheCompanysInstructionsAroundTheExpertsDefinition() {
		AgentInstructions both = new AgentInstructions(new AgentInstructions.Text(1, "공통 글"), new AgentInstructions.Text(1, "재무 글"));

		assertThat(FrontSystemPrompt.of(true, MINUTES, fin, both)).isEqualTo(String.join("\n\n", SpeakerLabels.GUIDE,
				FrontSystemPrompt.PRODUCT_RULES_FIRST, MINUTES, "회사 공통 지침:\n공통 글", fin.systemPrompt(),
				"회사가 @FIN에 덧붙인 지침:\n재무 글"));
		assertThat(FrontSystemPrompt.of(true, MINUTES, fin, new AgentInstructions(null, new AgentInstructions.Text(1, "재무 글"))))
				.isEqualTo(String.join("\n\n", SpeakerLabels.GUIDE, FrontSystemPrompt.PRODUCT_RULES_FIRST, MINUTES, fin.systemPrompt(),
						"회사가 @FIN에 덧붙인 지침:\n재무 글"));
	}

	/** 1:1에는 이름표가 없고 회의록도 만들지 않는다. */
	@Test
	void aDirectChatGetsOnlyTheCommonInstructions() {
		assertThat(FrontSystemPrompt.of(false, MINUTES, null, new AgentInstructions(new AgentInstructions.Text(1, "공통 글"), null)))
				.isEqualTo(FrontSystemPrompt.PRODUCT_RULES_FIRST + "\n\n회사 공통 지침:\n공통 글");
		assertThat(FrontSystemPrompt.of(false, MINUTES, null, AgentInstructions.NONE)).isNull();
	}

	@Test
	void withoutInstructionsNothingAboutThemIsSaid() {
		assertThat(FrontSystemPrompt.of(true, MINUTES, null, AgentInstructions.NONE)).isEqualTo(SpeakerLabels.GUIDE + "\n\n" + MINUTES);
		assertThat(FrontSystemPrompt.of(true, null, fin, AgentInstructions.NONE))
				.isEqualTo(SpeakerLabels.GUIDE + "\n\n" + fin.systemPrompt());
	}
}
