package com.onggijonggi.api.chat;

import com.onggijonggi.common.document.TagPrompt;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Class Name : ThreadSummaryProperties.java
 * Description : 협업방 대화 배경 요약 설정(app.thread.summary.*, 이슈 #532). model이 비면 요약하지도, 이미 만든 요약을 읽지도 않는다 —
 *               대화 모델로 대신하지 않는 것은 방 대화가 모르는 사이 다른 모델로 나가지 않게 하려는 것이다.
 */
@ConfigurationProperties("app.thread.summary")
record ThreadSummaryProperties(
		/** 게이트웨이의 모델 이름. */
		@DefaultValue("") String model,
		/** 안건의 분야 목록. 문서 태깅과 같은 목록을 쓴다. 비면 기본 목록(TagPrompt.DEFAULT_CATEGORIES)이다. */
		List<String> categories,
		/** 아직 요약하지 않은 메시지가 이만큼 쌓이면 요약한다. */
		@DefaultValue("20") int every,
		/** 한 번에 요약할 원문의 글자 수. */
		@DefaultValue("8000") int batchChars,
		/** 요약 호출 하나의 응답 대기 상한. */
		@DefaultValue("120s") Duration timeout,
		/** AI를 부를 때, 요약 뒤부터 문맥 창 앞까지의 원문을 함께 싣는 글자 수(첨부 포함). 넘으면 밀린 것으로 본다. */
		@DefaultValue("12000") int maxTailChars,
		/** AI를 부를 때 싣는 요약의 글자 수. */
		@DefaultValue("8000") int maxChars) {

	ThreadSummaryProperties {
		List<String> named = categories == null ? List.of()
				: categories.stream().map(String::strip).filter(name -> !name.isEmpty()).distinct().toList();
		categories = named.isEmpty() ? TagPrompt.DEFAULT_CATEGORIES : named;
		model = model.strip();
		if (every < 1 || batchChars < 1 || maxTailChars < 1 || maxChars < 1 || timeout.isZero() || timeout.isNegative()) {
			throw new IllegalArgumentException("app.thread.summary.* must be positive");
		}
	}

	boolean enabled() {
		return !model.isEmpty();
	}
}
