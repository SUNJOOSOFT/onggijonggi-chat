package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.client.RestTestClient;

/**
 * Class Name : RateLimitWebFilterTest.java
 * Description : sub(JWT subject)별 고정 윈도우 RateLimit의 429 응답·Retry-After
 *               헤더·윈도우 리셋, 읽기·바꾸기를 따로 세는 것(이슈 #552), 한도에 걸린 기록을 검증한다.
 *               기본값으로는 요청을 너무 많이 보내야 하므로 한도와 창 길이를 낮게 오버라이드한 별도 컨텍스트를 쓴다
 *               (ChatControllerTest와 다른 프로퍼티라 Spring이 컨텍스트를 별도로 캐싱한다).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = {"app.ratelimit.read-per-minute=2", "app.ratelimit.write-per-minute=1",
				"app.ratelimit.window-seconds=" + RateLimitWebFilterTest.WINDOW_SECONDS})
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class,
		RateLimitWebFilterTest.RateLimitClockTestConfig.class})
@ExtendWith(OutputCaptureExtension.class)
class RateLimitWebFilterTest {

	static final int WINDOW_SECONDS = 2;
	private static final Instant INITIAL_INSTANT = Instant.ofEpochSecond(1);

	@LocalServerPort
	private int port;

	private RestTestClient restTestClient;

	@Autowired
	private MutableClock rateLimitClock;

	@BeforeEach
	void setUp() {
		// 시계만 되돌린다 — RateLimitWebFilter.counters는 필터 빈 자체의 수명(Spring 컨텍스트
		// 캐싱 동안 하나)이라 여기서 리셋되지 않는다. 이 클래스에 테스트를 추가할 때 같은 sub를
		// 재사용하면, 시계는 항상 같은 INITIAL_INSTANT로 돌아가 windowIndex도 같은 값이 나오므로
		// 카운트가 앞 테스트에서 이어져 시작하자마자 429가 난다 — 테스트마다 다른 sub를 쓴다.
		rateLimitClock.set(INITIAL_INSTANT);
		restTestClient = RestTestClient.bindToServer()
				.baseUrl("http://localhost:" + port)
				.build();
	}

	/**
	* returnsRateLimitedAfterExceedingPerMinuteLimit: 한도(2회)까지는 200이 오고, 그다음 요청은
	* 429 + Retry-After 헤더 + RATE_LIMITED 봉투가 오는지, 윈도우가 지나면 다시 200으로 리셋되는지 검증한다.
	* 필터는 sub별 요청 수만 세므로 어느 인증 엔드포인트를 쓰든 결과는 같다(`/api/chat/stream`이
	* 있던 시절 쓰던 것을 이슈 #164로 걷어낸 뒤 `/api/chat/sessions`로 옮겼다).
	*/
	@Test
	void returnsRateLimitedAfterExceedingPerMinuteLimit() {
		String token = "Bearer " + TestJwtSupport.signedJwt("ratelimit-window-reset-user", List.of("USER"));

		for (int i = 0; i < 2; i++) {
			restTestClient.get()
					.uri("/api/chat/sessions")
					.header(HttpHeaders.AUTHORIZATION, token)
					.exchange()
					.expectStatus().isOk();
		}

		restTestClient.get()
				.uri("/api/chat/sessions")
				.header(HttpHeaders.AUTHORIZATION, token)
				.exchange()
				.expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
				.expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "1")
				.expectBody()
				.jsonPath("$.error.code").isEqualTo("RATE_LIMITED");

		rateLimitClock.advance(Duration.ofSeconds(1));

		restTestClient.get()
				.uri("/api/chat/sessions")
				.header(HttpHeaders.AUTHORIZATION, token)
				.exchange()
				.expectStatus().isOk();
	}

	/** 읽기를 다 써도 바꾸기는 통과하고, 바꾸기는 자기 한도로 막히며, 그래도 읽기 한도는 그대로 남는다(이슈 #552). */
	@Test
	void countsReadsAndWritesSeparately() {
		String heavyReader = "Bearer " + TestJwtSupport.signedJwt("ratelimit-heavy-reader", List.of("USER"));
		assertThat(readSessions(heavyReader, "")).isEqualTo(200);
		assertThat(readSessions(heavyReader, "")).isEqualTo(200);
		assertThat(readSessions(heavyReader, "")).isEqualTo(429);

		assertThat(deleteUnknownSession(heavyReader)).isNotEqualTo(429);
		assertThat(deleteUnknownSession(heavyReader)).isEqualTo(429);

		String writer = "Bearer " + TestJwtSupport.signedJwt("ratelimit-writer", List.of("USER"));
		assertThat(deleteUnknownSession(writer)).isNotEqualTo(429);
		assertThat(deleteUnknownSession(writer)).isEqualTo(429);
		assertThat(readSessions(writer, "")).isEqualTo(200);
	}

	/** 막힌 화면이 계속 다시 불러도 창 하나에 한 번만 적고, 경로만 적는다 — 쿼리와 사람은 남기지 않는다(이슈 #552). */
	@Test
	void logsThePathOncePerWindowWithoutTheQuery(CapturedOutput output) {
		String token = "Bearer " + TestJwtSupport.signedJwt("ratelimit-logged-user", List.of("USER"));
		String line = "요청 한도 초과: 읽기 한도 2회, GET /api/chat/sessions";

		for (int i = 0; i < 6; i++) {
			readSessions(token, "?q=private-keyword");
		}
		assertThat(output.getOut()).containsOnlyOnce(line);

		rateLimitClock.advance(Duration.ofSeconds(WINDOW_SECONDS));
		for (int i = 0; i < 6; i++) {
			readSessions(token, "?q=private-keyword");
		}
		assertThat(output.getOut().split(line, -1)).hasSize(3);
		assertThat(output.getOut().lines().filter(logged -> logged.contains("요청 한도 초과")))
				.noneMatch(logged -> logged.contains("private-keyword") || logged.contains("ratelimit-logged-user"));
	}

	/** 참여자 내보내기·초대 취소는 경로에 사람이 들어 있다 — 어느 기능인지만 남기고 사람은 가린다(이슈 #552). */
	@Test
	void hidesThePersonInTheLoggedPath(CapturedOutput output) {
		UUID threadId = UUID.randomUUID();
		for (String kind : List.of("participants", "invitations")) {
			String token = "Bearer " + TestJwtSupport.signedJwt("ratelimit-owner-" + kind, List.of("USER"));
			for (int i = 0; i < 2; i++) {
				restTestClient.delete()
						.uri("/api/collab/threads/" + threadId + "/" + kind + "/removed-person")
						.header(HttpHeaders.AUTHORIZATION, token)
						.exchange()
						.returnResult(Void.class);
			}
			assertThat(output.getOut()).contains("요청 한도 초과: 바꾸기 한도 1회, DELETE /api/collab/threads/" + threadId
					+ "/" + kind + "/{subject}");
		}
		assertThat(output.getOut().lines().filter(logged -> logged.contains("요청 한도 초과")))
				.noneMatch(logged -> logged.contains("removed-person"));
	}

	private int readSessions(String token, String query) {
		return restTestClient.get()
				.uri("/api/chat/sessions" + query)
				.header(HttpHeaders.AUTHORIZATION, token)
				.exchange()
				.returnResult(Void.class).getStatus().value();
	}

	private int deleteUnknownSession(String token) {
		return restTestClient.delete()
				.uri("/api/chat/sessions/" + UUID.randomUUID())
				.header(HttpHeaders.AUTHORIZATION, token)
				.exchange()
				.returnResult(Void.class).getStatus().value();
	}

	/** 레이트리밋이 읽는 Clock 빈을 가변 테스트 Clock으로 갈아끼운다. */
	@TestConfiguration
	static class RateLimitClockTestConfig {

		@Bean
		@Primary
		MutableClock mutableRateLimitClock() {
			return new MutableClock(INITIAL_INSTANT, ZoneOffset.UTC);
		}
	}

	/** {@code Clock.fixed}는 불변이라 전진시킬 수 없어, 윈도우 리셋 검증에 쓸 전진 가능한 Clock을 직접 만든다. */
	static final class MutableClock extends Clock {

		private final AtomicReference<Instant> instant;
		private final ZoneId zone;

		MutableClock(Instant initialInstant, ZoneId zone) {
			this(new AtomicReference<>(initialInstant), zone);
		}

		private MutableClock(AtomicReference<Instant> instant, ZoneId zone) {
			this.instant = instant;
			this.zone = zone;
		}

		@Override
		public ZoneId getZone() {
			return zone;
		}

		@Override
		public Clock withZone(ZoneId newZone) {
			return zone.equals(newZone) ? this : new MutableClock(instant, newZone);
		}

		@Override
		public Instant instant() {
			return instant.get();
		}

		void set(Instant newInstant) {
			instant.set(newInstant);
		}

		void advance(Duration duration) {
			instant.updateAndGet(current -> current.plus(duration));
		}
	}

}
