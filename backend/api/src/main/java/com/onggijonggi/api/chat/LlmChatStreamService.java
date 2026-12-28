package com.onggijonggi.api.chat;

import com.onggijonggi.api.web.WebSources;
import com.onggijonggi.api.web.WebTools;
import com.openai.errors.OpenAIServiceException;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Class Name : LlmChatStreamService.java
 * Description : ChatClient.prompt().advisors().stream() 오케스트레이션을 거쳐 실제 LLM(vLLM 등
 *               OpenAI 호환 엔드포인트) 응답을 텍스트 청크 스트림으로 생성하는 구현체. RAG Advisor
 *               Chain은 아직 없다. advisor는 기억 저장·스킬 초안 뒤의 요청을 고치는 SavedAnswerAdvisor(이슈 #541)뿐이다.
 *               도구는 TurnToolExecutions로 감싸 붙여 모든 도구 호출이 한 곳을 지나게 한다(이슈 #390).
 */
@Service
public class LlmChatStreamService {

	private final ChatClient chatClient;
	private final CurrentTimeTool currentTimeTool;
	private final WebTools webTools;

	public LlmChatStreamService(ChatClient.Builder chatClientBuilder, CurrentTimeTool currentTimeTool, WebTools webTools) {
		this.chatClient = chatClientBuilder.build();
		this.currentTimeTool = currentTimeTool;
		this.webTools = webTools;
	}

	/**
	 * 화면에서 고른 modelId로 라우팅한다. 이 값은 게이트웨이 model_list의 model_name(별칭)이라
	 * 게이트웨이가 실제 공급자·모델을 찾아준다. 목록에 없는 이름이면 게이트웨이가 거절한다 —
	 * 어떤 이름이 유효한지 아는 곳이 게이트웨이 하나뿐이라 BFF는 따로 대조하지 않는다.
	 */
	public Flux<String> streamChat(ChatStreamRequest request) {
		List<Message> messages = request.messages().stream()
				.map(this::toSpringAiMessage)
				.toList();

		// toolContext는 요청마다 새로 만든다 — 웹 읽기 허락 목록·웹 출처(이슈 #401)가 이 턴에만 쌓인다.
		Map<String, Object> toolContext = new HashMap<>(currentTimeTool.context(request.timeZone()));
		List<Object> tools = new ArrayList<>(List.of(currentTimeTool));
		if (webTools.enabled()) {
			toolContext.putAll(webTools.context(request.messages().stream()
					.filter(message -> isUser(message.role()) && !message.byOtherAgent())
					.map(ChatMessage::content)
					.toList(), request.webSources() != null ? request.webSources() : new WebSources()));
			tools.add(webTools);
		}
		if (request.documentTool() != null) {
			tools.add(request.documentTool());
		}
		if (request.knowledgeTool() != null) {
			tools.add(request.knowledgeTool());
		}
		if (request.createTool() != null) {
			tools.add(request.createTool());
		}
		if (request.memoryTool() != null) {
			tools.add(request.memoryTool());
		}
		if (request.draftTool() != null) {
			tools.add(request.draftTool());
		}
		if (request.conversationTool() != null) {
			tools.add(request.conversationTool());
		}

		// 모든 도구 호출이 이 턴의 공통 지점을 지나게 감싼다(이슈 #390). 감싸도 모델이 보는 도구 정의는 그대로고,
		// 도구 루프(ToolCallingAdvisor)·스트림은 손대지 않는다.
		TurnToolExecutions toolExecutions = request.toolExecutions() != null ? request.toolExecutions()
				: new TurnToolExecutions(request.sessionId(), null, List.of());
		List<ToolCallback> turnTools = new ArrayList<>(List.of(ToolCallbacks.from(tools.toArray())));
		// 설명이 턴마다 달라 @Tool이 아니라 ToolCallback으로 온다(이슈 #539).
		if (request.skillTool() != null) {
			turnTools.add(request.skillTool());
		}
		ToolCallback[] callbacks = toolExecutions.wrap(turnTools.toArray(ToolCallback[]::new));
		// 모델이 이 턴에 없는 도구 이름을 부르면 UnknownToolResolver가 이 목록을 보여 주며 다시 고르게 한다(이슈 #440).
		toolContext.put(UnknownToolResolver.AVAILABLE_TOOLS,
				Arrays.stream(callbacks).map(callback -> callback.getToolDefinition().name()).toList());
		return chatClient.prompt()
				// 모델이 도구를 부르지 않아도 오늘 날짜를 알게 한다(이슈 #444). 방 문서·역할 지시 같은 다른 system 메시지는 messages에 그대로 있다.
				.system(currentTimeTool.todayInstruction(request.timeZone()))
				.messages(messages)
				.options(ChatOptions.builder().model(request.modelId()))
				// toolCallbacks(…)는 Spring AI 2.0에서 제거 예정이라 tools(…)로 넘긴다 — 감싼 ToolCallback은 그대로 담긴다.
				.tools((Object[]) callbacks)
				.toolContext(toolContext)
				.advisors(new SavedAnswerAdvisor())
				.stream()
				.content()
				.onErrorMap(LlmChatStreamService::unwrapGatewayRejection);
	}

	/**
	* SDK가 비동기 호출이라 게이트웨이가 거절한 응답이 CompletionException 등에 싸여 올라온다.
	* @ExceptionHandler는 던져진 타입만 보고 원인 체인은 보지 않아, 감싼 채로 두면 전용 핸들러
	* (MODEL_UNAVAILABLE) 대신 catch-all(INTERNAL_ERROR)에 걸린다 — 사용자에게 원인 모를 문구가
	* 나가므로 원래 예외를 꺼내 다시 던진다. 게이트웨이 거절이 아니면 그대로 흘려보낸다.
	*/
	private static Throwable unwrapGatewayRejection(Throwable error) {
		Throwable current = error;
		while (current != null) {
			if (current instanceof OpenAIServiceException) {
				return current;
			}
			current = current.getCause() == current ? null : current.getCause();
		}
		return error;
	}

	/** toSpringAiMessage와 같은 규칙 — assistant·system이 아니면 user다. */
	private static boolean isUser(String role) {
		String lower = role.toLowerCase();
		return !lower.equals("assistant") && !lower.equals("system");
	}

	/** role이 "assistant"/"system"이 아니면 무조건 user로 취급한다(알 수 없는 role도 안전하게 처리). */
	private Message toSpringAiMessage(ChatMessage message) {
		return switch (message.role().toLowerCase()) {
			case "assistant" -> new AssistantMessage(message.content());
			case "system" -> new SystemMessage(message.content());
			default -> new UserMessage(message.content());
		};
	}

}
