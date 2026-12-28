package com.onggijonggi.api.chat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.client.RestTestClient;

/**
 * Class Name : ThreadMemoryHttpTest.java
 * Description : 기억 취소 API(#541)의 주소·본문·인증과 거절 코드를 확인한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
class ThreadMemoryHttpTest {

	@LocalServerPort
	private int port;
	@MockitoBean
	private ThreadMemoryService memories;

	private RestTestClient client;
	private final UUID thread = UUID.randomUUID();
	private final UUID memory = UUID.randomUUID();
	private final UUID request = UUID.randomUUID();

	@BeforeEach
	void setUp() {
		client = RestTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
	}

	@Test
	void cancellingReachesTheServiceAsTheCaller() {
		cancel("{\"requestId\":\"" + request + "\"}").expectStatus().isNoContent();
		verify(memories).cancel(eq(thread), eq(memory), eq(request), any());
	}

	@Test
	void refusalsKeepTheirCodeAndIncompleteOrAnonymousRequestsStopHere() {
		cancel("{}").expectStatus().isBadRequest();
		client.post().uri("/api/threads/" + thread + "/memories/" + memory + "/cancel").exchange().expectStatus().isUnauthorized();
		verifyNoInteractions(memories);

		doThrow(ThreadDocumentException.memoryConflict()).when(memories).cancel(any(), any(), any(), any());
		cancel("{\"requestId\":\"" + request + "\"}").expectStatus().isEqualTo(HttpStatus.CONFLICT)
				.expectBody().jsonPath("$.error.code").isEqualTo("MEMORY_STATE_CONFLICT");
	}

	private RestTestClient.ResponseSpec cancel(String body) {
		return client.post().uri("/api/threads/" + thread + "/memories/" + memory + "/cancel").header(HttpHeaders.AUTHORIZATION, "Bearer " + TestJwtSupport.signedJwt("memory-owner", List.of("USER")))
				.contentType(MediaType.APPLICATION_JSON).body(body).exchange();
	}
}
