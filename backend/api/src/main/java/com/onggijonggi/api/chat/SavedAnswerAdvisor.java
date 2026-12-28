package com.onggijonggi.api.chat;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

/**
 * Class Name : SavedAnswerAdvisor.java
 * Description : 답을 다 쓴 뒤 기억 저장·스킬 초안 도구를 부른 모델에게 도구 결과를 돌려줄 때, 답과 도구 호출을 assistant 메시지 둘로 나눠
 *               보낸다(이슈 #541). 한 메시지로 보내면 모델이 그 답에 이어 쓰려 해, 같은 답을 처음부터 다시 쓰거나 뜻 없는 글자를 섞거나
 *               시간 제한까지 끝나지 않는 글을 낸다.
 *               모델에 보내는 것만 바꾼다. 도구 루프가 쌓는 대화와 화면에 나간 글은 그대로다.
 */
final class SavedAnswerAdvisor implements StreamAdvisor {

	private static final Set<String> SAVING = Set.of(SaveMemoryTool.NAME, DraftSkillTool.NAME);

	/** 답을 쓴 뒤에 부르는 도구인가. 찾거나 읽는 도구는 답을 쓰기 전에 부르므로 들지 않는다. */
	static boolean saves(String toolName) {
		return SAVING.contains(toolName);
	}

	@Override
	public String getName() {
		return getClass().getSimpleName();
	}

	/** 도구 루프 안쪽이어야 도구 결과를 싣고 다시 부르는 요청을 본다. */
	@Override
	public int getOrder() {
		return ToolCallingAdvisor.DEFAULT_ORDER + 1;
	}

	@Override
	public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
		Prompt prompt = request.prompt();
		List<Message> messages = prompt.getInstructions().stream().flatMap(SavedAnswerAdvisor::split).toList();
		if (messages.size() == prompt.getInstructions().size()) return chain.nextStream(request);
		return chain.nextStream(request.mutate().prompt(prompt.mutate().messages(messages).build()).build());
	}

	private static Stream<Message> split(Message message) {
		if (!(message instanceof AssistantMessage answer) || answer.getText() == null || answer.getText().isBlank()
				|| answer.getToolCalls().stream().noneMatch(call -> saves(call.name()))) return Stream.of(message);
		return Stream.of(new AssistantMessage(answer.getText()),
				AssistantMessage.builder().content("").properties(answer.getMetadata()).toolCalls(answer.getToolCalls()).build());
	}
}
