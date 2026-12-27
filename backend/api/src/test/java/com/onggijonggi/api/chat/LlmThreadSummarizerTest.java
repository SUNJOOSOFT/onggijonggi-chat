package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Class Name : LlmThreadSummarizerTest.java
 * Description : 요약 모델 호출(이슈 #532)이 실제 HTTP 실패에서 던지는 예외를 배치가 맞는 이유로 가르는지 검증한다 — 묶음을 줄일지, 작업
 *               전체를 쉴지가 여기서 갈린다.
 */
class LlmThreadSummarizerTest {

	private final AtomicReference<String> received = new AtomicReference<>();
	private final AtomicInteger calls = new AtomicInteger();
	private final ExecutorService pool = Executors.newCachedThreadPool();
	private HttpServer server;
	private int status = 200;
	private String finish = "stop";
	private String content = "{}";
	private long delayMillis;

	@BeforeEach
	void start() throws Exception {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.setExecutor(pool);
		server.createContext("/", exchange -> {
			calls.incrementAndGet();
			received.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			try {
				Thread.sleep(delayMillis);
			} catch (InterruptedException stopped) {
				Thread.currentThread().interrupt();
			}
			byte[] body = (status == 200
					? "{\"id\":\"1\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,\"finish_reason\":\"" + finish
							+ "\",\"message\":{\"role\":\"assistant\",\"content\":\"" + content + "\"}}]}"
					: "{\"error\":{\"message\":\"거절\"}}").getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().add("Content-Type", "application/json");
			exchange.sendResponseHeaders(status, body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		server.start();
	}

	@AfterEach
	void stop() {
		server.stop(0);
		pool.shutdownNow();
	}

	@Test
	void returnsTheAnswerWithoutThoughts() {
		content = ModelOutputFilter.THOUGHT_START + "생각" + ModelOutputFilter.THOUGHT_END + "요약";

		assertThat(summarizer(server.getAddress().getPort()).summarize("지시", "대화")).isEqualTo("요약");
		assertThat(received.get()).contains("\"요약-모델\"").contains("지시").contains("대화").contains("3000");
	}

	@ParameterizedTest
	@CsvSource(nullValues = "없음", value = {"400,REJECTED", "413,REJECTED", "422,REJECTED", "401,없음", "403,없음", "404,없음",
			"429,없음", "500,없음", "503,없음"})
	void refusalsAreTriedOnceAndSorted(int status, String reason) {
		this.status = status;
		assertThat(reasonOf(server.getAddress().getPort())).isEqualTo(reason);
		assertThat(calls).hasValue(1);
	}

	@Test
	void unusableAnswersAreSorted() {
		finish = "length";
		assertThat(reasonOf(server.getAddress().getPort())).isEqualTo("OUTPUT");
		finish = "stop";
		content = " ";
		assertThat(reasonOf(server.getAddress().getPort())).isEqualTo("OUTPUT");
	}

	/** 시간 초과 응답(408)은 우리가 재시도를 꺼도 HTTP 클라이언트(OkHttp)가 그 자리에서 한 번 더 보낸다. 더 보내지는 않는다. */
	@Test
	void aTimeoutAnswerIsSentAgainOnlyOnceByTheHttpClient() {
		status = 408;
		assertThat(reasonOf(server.getAddress().getPort())).isEqualTo("TIMEOUT");
		assertThat(calls).hasValue(2);
	}

	/** 늦은 응답은 묶음을 줄이면 나아질 수 있지만, 연결되지 않은 것은 그렇지 않다. */
	@Test
	void aSlowAnswerIsNotTheSameAsNoConnection() throws Exception {
		delayMillis = 3000;
		assertThat(reasonOf(server.getAddress().getPort())).isEqualTo("TIMEOUT");

		int closed;
		try (ServerSocket socket = new ServerSocket(0)) {
			closed = socket.getLocalPort();
		}
		assertThat(reasonOf(closed)).isNull();
		assertThat(ThreadSummaryBatchService.reasonOf(new RuntimeException(new java.net.SocketTimeoutException("Connect timed out")))).isNull();
	}

	private static String reasonOf(int port) {
		Throwable error = catchThrowable(() -> summarizer(port).summarize("지시", "대화"));
		assertThat(error).isNotNull();
		return ThreadSummaryBatchService.reasonOf(error);
	}

	private static LlmThreadSummarizer summarizer(int port) {
		return new LlmThreadSummarizer(new ThreadSummaryProperties("요약-모델", null, 20, 8000, Duration.ofSeconds(1), 12000, 8000),
				"http://127.0.0.1:" + port + "/v1", "");
	}
}
