package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.text.Normalizer;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Class Name : MinutesAnswerTest.java
 * Description : 회의록 답변인지 가리는 규칙(#619)을 확인한다.
 */
class MinutesAnswerTest {

	private static final String MINUTES = "**일시:** 2026년 12월 29일\n**참석자:** 황정민, 김지수\n\n## 안건 1";

	@Test
	void theMinutesSkillAloneIsEnough() {
		assertThat(MinutesAnswer.of("어제 얘기한 거 남겨줘", "답", Set.of("meeting-minutes"))).isTrue();
		assertThat(MinutesAnswer.of("어제 얘기한 거 남겨줘", MINUTES, Set.of("budget-check"))).isFalse();
	}

	@ParameterizedTest
	@ValueSource(strings = { "회의록 써줘", "오늘 회의록", "아까 그 회의록에 예산 얘기도 넣어줘" })
	void aRequestSayingMinutesIsNeverMissed(String request) {
		assertThat(MinutesAnswer.of(request, "답", Set.of())).isTrue();
		assertThat(MinutesAnswer.of(Normalizer.normalize(request, Normalizer.Form.NFD), "답", Set.of())).as("풀어 쓴 한글").isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = { MINUTES, "일시: 12/29\n참석자: 황정민", "# 주간 회의 정리\n\n- **일시**: 12/29 10:00 ~ 11:00\n- **참석자**: 황정민",
			"| 일시 | 12/29 |\n| 참석자 | 황정민 |" })
	void aSummaryCountsOnlyWhenItStartsWithDateAndAttendees(String answer) {
		assertThat(MinutesAnswer.of("지금까지 내용 정리해줘", answer, Set.of())).isTrue();
		assertThat(MinutesAnswer.of("논의한 것 요약해줘", answer, Set.of())).isTrue();
		assertThat(MinutesAnswer.of("회의 내용 기록으로 남겨줘", answer, Set.of())).isTrue();
		assertThat(MinutesAnswer.of("오늘 회의한 거 문서로 만들어줘", answer, Set.of())).isTrue();
		assertThat(MinutesAnswer.of("지금까지 뭐가 정해졌어?", answer, Set.of())).isTrue();
		assertThat(MinutesAnswer.of("오늘 이야기 정리해서 올려줘", "김민수 과장님, 요청하신 오늘(12/30) 논의 내용을 정리해 드립니다.\n\n" + answer, Set.of())).as("인사 한 줄").isTrue();
		assertThat(MinutesAnswer.of("누가 있었지?", answer, Set.of())).as("대화를 남겨 달라는 부탁이 아님").isFalse();
		assertThat(MinutesAnswer.of("지금까지 내용 정리해줘", "예산은 3억으로 정했습니다. ".repeat(6) + answer, Set.of())).as("뒤에 나옴").isFalse();
	}

	@Test
	void summarisingADocumentIsNotMinutes() {
		assertThat(MinutesAnswer.of("이 계약서 요약해줘", "이 계약은 2026년 12월부터 1년이고, 계약금은 3천만 원입니다.", Set.of())).isFalse();
		assertThat(MinutesAnswer.of("이 공지 요약해줘", "교육 일시는 12월 29일이고 장소는 3층입니다.", Set.of())).isFalse();
		assertThat(MinutesAnswer.of("회의 자료 요약해줘", "이 자료는 내년 예산안 세 가지를 견줍니다.", Set.of())).isFalse();
	}
}
