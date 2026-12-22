package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Class Name : ChatMessageTest.java
 * Description : 문서 검색 요청의 history로 들어오는 JSON이 role·content만으로 읽히고, 서버가 정하는 값은 받지 않는지
 *               검증한다(이슈 #530).
 */
class ChatMessageTest {

	private final JsonMapper json = JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

	@Test
	void readsRoleAndContentOnly() {
		assertThat(json.readValue("{\"role\":\"user\",\"content\":\"안녕\"}", ChatMessage.class))
				.isEqualTo(new ChatMessage("user", "안녕"));
		assertThat(json.readValue("{\"role\":\"user\",\"content\":\"안녕\",\"byOtherAgent\":true}", ChatMessage.class))
				.isEqualTo(new ChatMessage("user", "안녕"));
	}

}
