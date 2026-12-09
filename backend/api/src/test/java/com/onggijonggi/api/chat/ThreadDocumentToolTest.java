package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import java.util.Arrays;

/**
 * Class Name : ThreadDocumentToolTest.java
 * Description : 개정본 도구 설명 검증(이슈 #439). 개정본은 매번 고정 원본에서 새로 만들어 번호만 오르므로,
 *               모델이 수정을 나누어 부르거나 앞 개정본에 이어 고치는 줄 알면 번호가 높은 파일이 일부 수정만 담게 된다.
 *               설명에 "한 번에 모두"와 "고정 원본에서 새로" 가 있어야 한다.
 */
class ThreadDocumentToolTest {

	@Test
	void reviseDescriptionTellsToPassAllEditsInOneCallAndThatEachRevisionStartsFromTheOriginal() {
		ToolCallback revise = Arrays.stream(ToolCallbacks.from(new ThreadDocumentTool(query -> "", (fileName, edits) -> "")))
				.filter(callback -> callback.getToolDefinition().name().equals(ThreadDocumentTool.REVISE_NAME))
				.findFirst().orElseThrow();

		assertThat(revise.getToolDefinition().description())
				.contains("한 번에 모두").contains("고정된 원본에서 새로").contains("다시 담아");
	}
}
