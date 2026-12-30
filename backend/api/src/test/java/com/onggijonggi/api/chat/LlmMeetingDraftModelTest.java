package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : LlmMeetingDraftModelTest.java
 * Description : 회의 기록 초안(#619)의 모델 호출이 답의 모양을 정하는 설정까지 실제로 보내는지, 쓸 수 없는 응답을 버리는지를 HTTP로 확인한다.
 */
class LlmMeetingDraftModelTest {

	private final AtomicReference<String> received = new AtomicReference<>();
	private final AtomicInteger calls = new AtomicInteger();
	private HttpServer server;
	private int status = 200;
	private String finish = "stop";

	@BeforeEach void start() throws Exception {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", exchange -> {
			calls.incrementAndGet();
			received.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			byte[] body = ("{\"id\":\"1\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,\"finish_reason\":\"" + finish
					+ "\",\"message\":{\"role\":\"assistant\",\"content\":\"결과\"}}]}").getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().add("Content-Type", "application/json");
			exchange.sendResponseHeaders(status, body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		server.start();
	}

	@AfterEach void stop() {
		server.stop(0);
	}

	@Test void asksTheGivenModelForTheGivenShape() {
		assertThat(write()).isEqualTo("결과");
		JsonNode sent = new ObjectMapper().readTree(received.get());
		assertThat(sent.path("stop").valueStream().map(JsonNode::asString)).as("빈 줄만 끝없이 쓰지 않게").containsExactly("\n\n", "\n \n", "\n  \n", "\n    \n");
		JsonNode format = sent.path("response_format");
		assertThat(format.path("type").asString()).isEqualTo("json_schema");
		assertThat(format.path("json_schema").path("strict").asBoolean()).isTrue();
		assertThat(format.path("json_schema").path("name").asString()).isNotBlank();
		assertThat(format.path("json_schema").path("schema")).isEqualTo(new ObjectMapper().readTree(MeetingDraftPrompt.DRAFT.schema()));
		assertThat(sent.path("model").asString()).isEqualTo("답한-모델");
		assertThat(sent.path("temperature").asDouble(-1)).isZero();
		assertThat(received.get()).contains("3500").contains("안건이나 날짜를 정해 부탁했으면").contains("대화");
	}

	@Test void aCutAnswerIsUnusableAndRefusalsAreNotRetried() {
		finish = "length";
		assertThatThrownBy(this::write).isInstanceOf(ThreadSummarizer.BadOutput.class);
		status = 500;
		calls.set(0);
		assertThatThrownBy(this::write).isInstanceOf(RuntimeException.class);
		assertThat(calls).hasValue(1);
	}

	private String write() {
		return new LlmMeetingDraftModel("http://localhost:" + server.getAddress().getPort(), "").write("답한-모델", MeetingDraftPrompt.DRAFT, "대화");
	}
}
