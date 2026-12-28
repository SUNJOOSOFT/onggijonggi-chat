package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.text.Normalizer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Class Name : SkillRequestTest.java
 * Description : 스킬을 만들어 달라는 메시지와, 스킬을 묻거나 지난 일을 말하는 메시지를 가르는지 확인한다(#540).
 */
class SkillRequestTest {

	@ParameterizedTest
	@ValueSource(strings = { "@FIN 이 경비 정산 절차를 스킬로 만들어줘", "@SOL @FIN 출장 신청 절차도 스킬로 만들어줘. 1. 신청서를 쓴다", "스킬 만들어 줘", "스킬을 만들어 주세요",
			"스킬로 정리해줘", "스킬로 등록해 주세요", "스킬로 저장해줘", "스킬 초안 만들어줘", "스킬 초안을 작성해 줘", "스킬 초안으로 만들어줄래?", "스킬로 하나 만들어줘", "스킬 초안 다시 만들어줘", "이거 스킬로 만들어",
			"스킬로 만들어 줄 수 있어?", "스킬로 만들어주고 요약도 해줘" })
	void requestsToMakeASkill(String message) {
		assertThat(SkillRequest.asks(message)).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = { "스킬이 뭐야?", "어떤 스킬이 있어?", "스킬을 만들 수 있어?", "스킬로 만들어줘서 고마워", "스킬로 만들어야 할까?", "스킬은 어떻게 만들어?", "스킬 만들어?", "스킬 정리해줘",
			"어떤 스킬이 있는지 정리해줘", "스킬 교육 자료 만들어줘", "스킬로 만들어 줬어?", "회의록 만들어줘", "" })
	void notRequests(String message) {
		assertThat(SkillRequest.asks(message)).isFalse();
	}

	@Test
	void decomposedHangulIsRead() {
		assertThat(SkillRequest.asks(Normalizer.normalize("스킬로 만들어줘", Normalizer.Form.NFD))).isTrue();
	}
}
