package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.text.Normalizer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Class Name : MemoryRequestTest.java
 * Description : 기억 저장을 부탁하는 메시지와, 기억을 묻거나 지난 일을 말하는 메시지를 가르는지 확인한다(#541).
 */
class MemoryRequestTest {

	@ParameterizedTest
	@ValueSource(strings = { "@FIN 품의 기준은 500만 원이야. 기억해줘", "기억해 줘", "이거 기억해주세요", "기억해 주실래요?", "기억해 줄래?", "기억해 줄 수 있어?",
			"꼭 기억해 둬", "기억해두세요", "기억해놔", "기억해라", "기억해달라고 했잖아", "기억해.", "기억해!", "이건 기억해", "기억해\n기준은 500만 원", "기억해주고 요약도 해줘" })
	void requestsToSave(String message) {
		assertThat(MemoryRequest.asks(message)).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = { "품의 기준 기억해?", "지난번 말한 거 기억해 ?", "기억해줘서 고마워", "기억해야 할 일 정리해줘", "기억해 낸 내용이 뭐야", "기억해 두고 있어?", "기억나?", "기억하고 있어?",
			"요약해줘", "" })
	void notRequests(String message) {
		assertThat(MemoryRequest.asks(message)).isFalse();
	}

	@Test
	void decomposedHangulIsRead() {
		assertThat(MemoryRequest.asks(Normalizer.normalize("기억해줘", Normalizer.Form.NFD))).isTrue();
	}

	@Test
	void answersToTheReplacementQuestion() {
		for (String message : new String[] { "응 대체해줘", "바꿔줘", "따로 저장해", "둘 다 남겨줘" }) assertThat(MemoryRequest.decides(message)).as(message).isTrue();
		for (String message : new String[] { "다음 회의는 언제야", "고마워" }) assertThat(MemoryRequest.decides(message)).as(message).isFalse();
	}
}
