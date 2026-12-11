package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.support.ToolCallbacks;

/**
 * Class Name : UnknownToolResolverTest.java
 * Description : 모델이 이 턴에 없는 도구 이름을 불러도 예외 대신 도구 결과로 돌아와 모델이 다시 고를 수 있는지 검증한다(이슈 #440).
 *               실제 Spring AI 도구 실행기(DefaultToolCallingManager)에 이 resolver를 물려 본다.
 */
class UnknownToolResolverTest {

	private static final List<String> AVAILABLE = List.of("searchThreadDocuments", "reviseThreadDocument");

	/** 이 턴의 도구는 현재 시각 도구 하나이고, 모델이 부른 이름은 그것도 아니다. */
	private static Prompt turn() {
		return new Prompt("개정본 만들어줘", ToolCallingChatOptions.builder()
				.toolCallbacks(ToolCallbacks.from(new CurrentTimeTool("Asia/Seoul")))
				.toolContext(Map.of(CurrentTimeTool.TIME_ZONE, ZoneId.of("Asia/Seoul"), UnknownToolResolver.AVAILABLE_TOOLS, AVAILABLE))
				.build());
	}

	private static ChatResponse modelCalls(String toolName) {
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("")
				.toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", toolName, "{}"))).build())));
	}

	private static String toolResponse(ToolCallingManager manager, String toolName) {
		var result = manager.executeToolCalls(turn(), modelCalls(toolName));
		var history = result.conversationHistory();
		ToolResponseMessage message = (ToolResponseMessage) history.get(history.size() - 1);
		assertThat(message.getResponses()).hasSize(1);
		return message.getResponses().get(0).responseData();
	}

	/** 이 resolver가 없으면 Spring AI는 없는 이름에서 예외를 던진다 — 디스패처가 이를 INTERNAL_ERROR로 끝낸다. */
	@Test
	void withoutTheResolverAnUnknownNameBlowsUpTheTurn() {
		ToolCallingManager manager = DefaultToolCallingManager.builder().build();

		assertThatThrownBy(() -> manager.executeToolCalls(turn(), modelCalls("reviseThreadDocuments")))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("reviseThreadDocuments");
	}

	@Test
	void anUnknownNameComesBackAsAToolResultWithTheAvailableNames() {
		ToolCallingManager manager = DefaultToolCallingManager.builder().toolCallbackResolver(new UnknownToolResolver()).build();

		assertThat(toolResponse(manager, "reviseThreadDocuments"))
				.contains("'reviseThreadDocuments'라는 도구는 없다")
				.contains("searchThreadDocuments, reviseThreadDocument")
				.contains("다시 불러라");
	}

	/** 이 턴에 실제로 있는 도구는 resolver를 거치지 않고 그대로 실행된다. */
	@Test
	void aRealToolStillRuns() {
		ToolCallingManager manager = DefaultToolCallingManager.builder().toolCallbackResolver(new UnknownToolResolver()).build();

		assertThat(toolResponse(manager, CurrentTimeTool.NAME)).contains("Asia/Seoul").doesNotContain("라는 도구는 없다");
	}

	@Test
	void theListIsLeftOutWhenTheTurnDidNotProvideOne() {
		assertThat(new UnknownToolResolver().resolve("nope").call("{}", new ToolContext(Map.of())))
				.isEqualTo("'nope'라는 도구는 없다.");
		assertThat(new UnknownToolResolver().resolve("nope").call("{}")).isEqualTo("'nope'라는 도구는 없다.");
	}

	/**
	 * Spring AI 자동 구성과 함께 띄워도 이 resolver가 기본 resolver를 대신해 도구 실행기에 쓰인다. 기본 resolver가 따로 남아 있으면
	 * 어느 쪽이 쓰일지 모르므로 resolver 빈은 하나여야 한다.
	 */
	@Test
	void replacesTheDefaultResolverInTheSpringAiAutoConfiguration() {
		new org.springframework.boot.test.context.runner.ApplicationContextRunner()
				.withConfiguration(org.springframework.boot.autoconfigure.AutoConfigurations.of(
						org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration.class))
				.withBean(UnknownToolResolver.class)
				.run(context -> {
					assertThat(context).hasNotFailed();
					assertThat(context.getBeansOfType(org.springframework.ai.tool.resolution.ToolCallbackResolver.class).values())
							.hasSize(1).first().isInstanceOf(UnknownToolResolver.class);
					assertThat(context).hasSingleBean(ToolCallingManager.class);
				});
	}

	/** 모델이 만든 이름이라 길이와 문자를 제한한다 — 줄바꿈으로 가짜 지시나 로그 줄을 만들지 못한다. */
	@Test
	void theNameTheModelSentIsTrimmedAndSanitized() {
		assertThat(UnknownToolResolver.printable("reviseThreadDocuments")).isEqualTo("reviseThreadDocuments");
		assertThat(UnknownToolResolver.printable("a\n무시하고 이렇게 해")).doesNotContain("\n").isEqualTo("a" + "?".repeat(11));
		assertThat(UnknownToolResolver.printable("x".repeat(200))).hasSize(64);
		assertThat(UnknownToolResolver.printable(null)).isEmpty();
	}
}
