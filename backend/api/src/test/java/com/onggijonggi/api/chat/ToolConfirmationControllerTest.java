package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.client.RestTestClient;

/**
 * Class Name : ToolConfirmationControllerTest.java
 * Description : AI 도구 실행 전 확인에 답하는 API(이슈 #435)의 경로·상태 코드·입력 검증을 실제 서버에 HTTP로 보내 본다.
 *               결정이 기다림에 닿는지는 실제 ToolConfirmations 빈으로 확인한다. 턴과 이어지는 흐름은 ThreadMessageDispatcherTest가 본다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class,
		DefaultWorkspaceFixture.class})
class ToolConfirmationControllerTest {
	private static final String REQUESTER = "confirm-requester";
	private static final Duration SHORT = Duration.ofMillis(100);

	@LocalServerPort private int port;
	@Autowired private ToolConfirmations confirmations;
	private RestTestClient client;
	private final UUID threadId = UUID.randomUUID();
	private ToolConfirmations.Pending pending;

	@BeforeEach void setUp() {
		client = RestTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
		pending = confirmations.open(threadId, REQUESTER);
	}

	/** 테스트가 남긴 기다림을 치운다 — 이미 끝났으면 아무 일도 하지 않는다. */
	@AfterEach void tearDown() {
		pending.cancel();
		pending.await(SHORT);
	}

	@Test void theRequesterConfirms() {
		put(threadId, pending.id(), REQUESTER, "{\"confirmed\":true}").expectStatus().isNoContent();

		assertThat(pending.await(SHORT)).isEqualTo(ToolConfirmations.Decision.CONFIRMED);
	}

	@Test void theRequesterRejects() {
		put(threadId, pending.id(), REQUESTER, "{\"confirmed\":false}").expectStatus().isNoContent();

		assertThat(pending.await(SHORT)).isEqualTo(ToolConfirmations.Decision.REJECTED);
	}

	/** 요청자가 아닌 사람의 결정은 403이고, 기다림은 그대로 남아 요청자가 아직 결정할 수 있다. */
	@Test void someoneElseIsForbidden() {
		put(threadId, pending.id(), "someone-else", "{\"confirmed\":true}").expectStatus().isForbidden();

		put(threadId, pending.id(), REQUESTER, "{\"confirmed\":false}").expectStatus().isNoContent();
		assertThat(pending.await(SHORT)).isEqualTo(ToolConfirmations.Decision.REJECTED);
	}

	/** 없는 확인, 다른 방 주소로 보낸 확인, 이미 끝난 확인은 모두 404다. */
	@Test void anUnknownOrFinishedConfirmationIsNotFound() {
		put(threadId, UUID.randomUUID(), REQUESTER, "{\"confirmed\":true}").expectStatus().isNotFound();
		put(UUID.randomUUID(), pending.id(), REQUESTER, "{\"confirmed\":true}").expectStatus().isNotFound();

		assertThat(pending.await(SHORT)).isEqualTo(ToolConfirmations.Decision.EXPIRED);
		put(threadId, pending.id(), REQUESTER, "{\"confirmed\":true}").expectStatus().isNotFound();
	}

	/** 결정 값이 없거나 비었거나 본문이 JSON이 아니면 400이고, 기다림에는 닿지 않는다. */
	@Test void refusesAMissingDecision() {
		put(threadId, pending.id(), REQUESTER, "{}").expectStatus().isBadRequest();
		put(threadId, pending.id(), REQUESTER, "{\"confirmed\":null}").expectStatus().isBadRequest();
		put(threadId, pending.id(), REQUESTER, "확인").expectStatus().isBadRequest();

		assertThat(confirmations.size()).isPositive();
		assertThat(pending.await(SHORT)).isEqualTo(ToolConfirmations.Decision.EXPIRED);
	}

	@Test void requiresSignIn() {
		client.put().uri(path(threadId, pending.id())).contentType(MediaType.APPLICATION_JSON)
				.body("{\"confirmed\":true}").exchange().expectStatus().isUnauthorized();

		assertThat(pending.await(SHORT)).isEqualTo(ToolConfirmations.Decision.EXPIRED);
	}

	private RestTestClient.ResponseSpec put(UUID thread, UUID confirmationId, String subject, String body) {
		return client.put().uri(path(thread, confirmationId))
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + TestJwtSupport.signedJwt(subject, List.of("USER")))
				.contentType(MediaType.APPLICATION_JSON).body(body).exchange();
	}

	private static String path(UUID thread, UUID confirmationId) {
		return "/api/threads/" + thread + "/tool-confirmations/" + confirmationId;
	}
}
