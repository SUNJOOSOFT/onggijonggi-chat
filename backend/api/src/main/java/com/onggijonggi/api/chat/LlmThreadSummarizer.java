package com.onggijonggi.api.chat;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Class Name : LlmThreadSummarizer.java
 * Description : 게이트웨이로 대화 묶음을 요약한다(이슈 #532). 채팅과 시간 제한이 다르고 재시도하지 않아 클라이언트를 따로 만든다 —
 *               빈으로 등록하지 않는 이유는 QueryRewriter와 같다.
 */
@Component
class LlmThreadSummarizer implements ThreadSummarizer {

	/** 출력 토큰 상한. 한 묶음의 항목 수십 개가 들어가는 크기다. 한도에서 잘린 응답은 버린다. */
	private static final int MAX_TOKENS = 3000;

	private final ChatClient chatClient;
	private final String model;

	LlmThreadSummarizer(ThreadSummaryProperties properties, @Value("${spring.ai.openai.base-url}") String gatewayUrl,
			@Value("${spring.ai.openai.api-key:}") String gatewayKey) {
		this.chatClient = ChatClient.create(OpenAiChatModel.builder().options(OpenAiChatOptions.builder().baseUrl(gatewayUrl)
				.apiKey(gatewayKey.isBlank() ? "none" : gatewayKey).timeout(properties.timeout()).maxRetries(0).build()).build());
		this.model = properties.model();
	}

	@Override
	public String summarize(String system, String user) {
		ChatResponse response = chatClient.prompt().system(system).user(user)
				.options(ChatOptions.builder().model(model).temperature(0.0).maxTokens(MAX_TOKENS)).call().chatResponse();
		Generation generation = response == null ? null : response.getResult();
		if (generation == null) throw new BadOutput("응답이 비었다");
		if ("length".equalsIgnoreCase(generation.getMetadata().getFinishReason())) throw new BadOutput("출력 한도에서 잘렸다");
		String text = generation.getOutput().getText();
		if (text == null || text.isBlank()) throw new BadOutput("응답이 비었다");
		return ModelOutputFilter.finished(text);
	}
}
