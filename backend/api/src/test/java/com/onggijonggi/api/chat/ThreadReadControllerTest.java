package com.onggijonggi.api.chat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.client.RestTestClient;
import reactor.core.publisher.Mono;

/**
 * Class Name : ThreadReadControllerTest.java
 * Description : 안 읽음 조회·읽음 표시 API의 경로·상태 코드·입력 검증을 본다(#236). 세는 규칙은 ThreadReadPostgresTest가 본다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class,
		DefaultWorkspaceFixture.class})
class ThreadReadControllerTest {
	@LocalServerPort private int port;
	@MockitoBean private ThreadReadService reads;
	private RestTestClient client;

	@BeforeEach void setUp() {
		client = RestTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
	}

	@Test void returnsUnreadCounts() {
		UUID room = UUID.randomUUID();
		when(reads.unread(any())).thenReturn(Mono.just(List.of(new UnreadCount(room, 3))));
		client.get().uri("/api/collab/threads/unread").header(HttpHeaders.AUTHORIZATION, "Bearer " + TestJwtSupport.signedJwt("reader", List.of("USER"))).exchange()
				.expectStatus().isOk().expectBody()
				.jsonPath("$[0].threadId").isEqualTo(room.toString()).jsonPath("$[0].count").isEqualTo(3);
	}

	@Test void marksReadUpToTheGivenSeq() {
		UUID room = UUID.randomUUID();
		when(reads.markRead(eq(room), eq(7L), any())).thenReturn(Mono.empty());
		put(room, "{\"seq\":7}").expectStatus().isNoContent();
		verify(reads).markRead(eq(room), eq(7L), any());
	}

	@Test void refusesAMissingOrNegativeSeq() {
		put(UUID.randomUUID(), "{}").expectStatus().isBadRequest();
		put(UUID.randomUUID(), "{\"seq\":-1}").expectStatus().isBadRequest();
		verify(reads, never()).markRead(any(), anyLong(), any());
	}

	@Test void requiresSignIn() {
		client.get().uri("/api/collab/threads/unread").exchange().expectStatus().isUnauthorized();
	}

	private RestTestClient.ResponseSpec put(UUID room, String body) {
		return client.put().uri("/api/collab/threads/" + room + "/read")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + TestJwtSupport.signedJwt("reader", List.of("USER"))).contentType(MediaType.APPLICATION_JSON).body(body).exchange();
	}
}
