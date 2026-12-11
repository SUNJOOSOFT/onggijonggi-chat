package com.onggijonggi.api.chat;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.resolution.ToolCallbackResolver;
import org.springframework.stereotype.Component;

/**
 * Class Name : UnknownToolResolver.java
 * Description : 모델이 이 턴에 없는 도구 이름을 불렀을 때 답변 전체가 오류로 끝나지 않게 한다(이슈 #440). Spring AI는 부른 이름을
 *               이 턴의 도구에서 찾고, 없으면 이 resolver에 묻고, 그래도 없으면 예외를 던져 턴이 INTERNAL_ERROR로 끝난다.
 *               여기서는 예외 대신 "그런 도구는 없다"와 이 턴에서 쓸 수 있는 도구 이름을 도구 결과로 돌려, 모델이 이름을 고쳐 다시 부르게 한다.
 *               이 턴의 도구 이름은 toolContext(AVAILABLE_TOOLS)로 받는다 — resolver는 하나뿐이라 턴마다 다른 도구 목록을 알 수 없다.
 *               Spring AI의 기본 resolver를 대신한다(ConditionalOnMissingBean). 이 저장소는 도구를 턴마다 직접 붙여 기본 resolver가
 *               찾아 주던 전역 도구(@Bean 도구)가 없다. 실제 도구가 아니라 TurnToolExecutions로 감싸지 않으므로 진행 표시·실행 기록에 남지 않는다.
 */
@Component
public class UnknownToolResolver implements ToolCallbackResolver {

	/** toolContext에 싣는 이 턴의 도구 이름 목록(List of String). */
	static final String AVAILABLE_TOOLS = "availableTools";
	/** 모델이 부른 이름의 길이 상한. 결과 문장과 로그에 되풀이되므로 자른다. */
	private static final int MAX_NAME_LENGTH = 64;

	private static final Logger log = LoggerFactory.getLogger(UnknownToolResolver.class);

	@Override
	public ToolCallback resolve(String toolName) {
		return new Unknown(printable(toolName));
	}

	/** 모델이 만든 문자열이라 길이를 자르고 허용 문자(영숫자·_·.·:·-) 밖은 ?로 바꾼다. 줄바꿈 등으로 가짜 로그 줄이나 지시를 만들지 못하게 한다. */
	static String printable(String name) {
		String text = name == null ? "" : name.length() > MAX_NAME_LENGTH ? name.substring(0, MAX_NAME_LENGTH) : name;
		return text.replaceAll("[^\\w.:-]", "?");
	}

	private static final class Unknown implements ToolCallback {

		private final String name;

		private Unknown(String name) {
			this.name = name;
		}

		@Override
		public ToolDefinition getToolDefinition() {
			return ToolDefinition.builder().name(name).description("이 턴에 없는 도구").inputSchema("{}").build();
		}

		@Override
		public String call(String toolInput) {
			return call(toolInput, null);
		}

		@Override
		public String call(String toolInput, ToolContext toolContext) {
			// 인자는 남기지 않는다 — 사내 내용이 섞인 검색어·문서 본문이 들어갈 수 있다.
			log.warn("모델이 없는 도구 이름을 불렀다: tool={}", name);
			StringBuilder result = new StringBuilder("'").append(name).append("'라는 도구는 없다.");
			Object available = toolContext == null ? null : toolContext.getContext().get(AVAILABLE_TOOLS);
			if (available instanceof List<?> names && !names.isEmpty()) {
				result.append(" 쓸 수 있는 도구: ").append(String.join(", ", names.stream().map(String::valueOf).toList()))
						.append(". 목록에 있는 이름 그대로 다시 불러라.");
			}
			return result.toString();
		}
	}
}
