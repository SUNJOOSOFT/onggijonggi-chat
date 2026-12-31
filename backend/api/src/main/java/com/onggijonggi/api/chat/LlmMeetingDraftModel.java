package com.onggijonggi.api.chat;

import com.onggijonggi.api.chat.ThreadSummarizer.BadOutput;
import java.time.Duration;
import java.util.List;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatModel.ResponseFormat;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Class Name : LlmMeetingDraftModel.java
 * Description : 게이트웨이로 회의 기록의 초안을 쓴다(#619). 클라이언트를 따로 만드는 까닭과 빈으로 등록하지 않는 까닭은 LlmThreadSummarizer와 같다.
 *               답의 모양을 정해 보내지만, 이 설정을 모르는 모델에는 게이트웨이가 빼고 보내므로 응답을 읽을 때 앞뒤 글을 걷어낸다.
 */
@Component
class LlmMeetingDraftModel implements MeetingDraftModel {

	private static final Duration TIMEOUT = Duration.ofSeconds(120);

	/** 답의 모양 때문에 끝내지 못한 모델이 빈 줄만 끝없이 쓰는 일이 있다. 붙여 쓴 JSON에는 나오지 않는 글이라 여기서 멈춘다. */
	private static final List<String> STOP = List.of("\n\n", "\n \n", "\n  \n", "\n    \n");

	private final ChatClient chatClient;

	LlmMeetingDraftModel(@Value("${spring.ai.openai.base-url}") String gatewayUrl, @Value("${spring.ai.openai.api-key:}") String gatewayKey) {
		this.chatClient = ChatClient.create(OpenAiChatModel.builder().options(OpenAiChatOptions.builder().baseUrl(gatewayUrl)
				.apiKey(gatewayKey.isBlank() ? "none" : gatewayKey).timeout(TIMEOUT).maxRetries(0).build()).build());
	}

	@Override
	public String write(String model, Ask ask, String user) {
		ChatResponse response = chatClient.prompt().system(ask.system()).user(user).options(OpenAiChatOptions.builder().model(model).temperature(0.0)
				.maxTokens(ask.maxTokens()).stop(STOP).responseFormat(ResponseFormat.builder().type(ResponseFormat.Type.JSON_SCHEMA).jsonSchema(ask.schema()).build())).call().chatResponse();
		Generation generation = response == null ? null : response.getResult();
		if (generation == null) throw new BadOutput("응답이 비었다");
		if ("length".equalsIgnoreCase(generation.getMetadata().getFinishReason())) throw new BadOutput("출력 한도에서 잘렸다");
		String text = generation.getOutput().getText();
		if (text == null || text.isBlank()) throw new BadOutput("응답이 비었다");
		return ModelOutputFilter.finished(text);
	}
}
