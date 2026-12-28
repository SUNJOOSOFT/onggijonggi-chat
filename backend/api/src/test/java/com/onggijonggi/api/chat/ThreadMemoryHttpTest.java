package com.onggijonggi.api.chat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.onggijonggi.common.user.AppUser;
import com.onggijonggi.common.user.AppUserRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.client.RestTestClient;
import reactor.core.publisher.Mono;

/**
 * Class Name : ThreadMemoryHttpTest.java
 * Description : 기억 취소·출처 API(#541)의 주소·본문·인증과 거절 코드를 확인한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
class ThreadMemoryHttpTest {

	@LocalServerPort
	private int port;
	@MockitoBean
	private ThreadMemoryService memories;
	@MockitoBean
	private RankedDisplayNames names;
	@Autowired
	private AppUserRepository users;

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

	/** 볼 수 없는 방이면 상태만 나가고, 저장한 사람은 로그인 식별자가 아니라 이름으로 나간다. */
	@Test
	void theSourceShowsTheNameAndOnlyAVisibleRoom() {
		UUID origin = UUID.randomUUID();
		when(memories.origin(eq(thread), eq(memory), any())).thenReturn(
				new ThreadMemoryService.Origin("saver", MemorySource.RoomState.VISIBLE, origin, "예산 방"),
				new ThreadMemoryService.Origin("saver", MemorySource.RoomState.HIDDEN, null, null));
		when(names.displayName("saver")).thenReturn(Mono.just(Optional.of("황정민 대리")), Mono.just(Optional.empty()));

		source("memory-owner").expectStatus().isOk().expectBody().json("{\"requester\":\"황정민 대리\",\"roomState\":\"VISIBLE\",\"threadId\":\"" + origin
				+ "\",\"title\":\"예산 방\"}", JsonCompareMode.STRICT);
		source("memory-owner").expectStatus().isOk().expectBody().json("{\"requester\":null,\"roomState\":\"HIDDEN\",\"threadId\":null,\"title\":null}",
				JsonCompareMode.STRICT);
	}

	/** 토큰은 만료될 때까지 살아 있다. 비활성이 된 계정은 읽기도 바로 막혀야 한다. */
	@Test
	void aDeactivatedAccountCannotReadTheSource() {
		AppUser retired = new AppUser("memory-retired");
		retired.deactivate();
		users.save(retired);

		source("memory-retired").expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
		verifyNoInteractions(memories);
	}

	private RestTestClient.ResponseSpec source(String subject) {
		return client.get().uri("/api/threads/" + thread + "/memories/" + memory + "/source")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + TestJwtSupport.signedJwt(subject, List.of("USER"))).exchange();
	}

	private RestTestClient.ResponseSpec cancel(String body) {
		return client.post().uri("/api/threads/" + thread + "/memories/" + memory + "/cancel").header(HttpHeaders.AUTHORIZATION, "Bearer " + TestJwtSupport.signedJwt("memory-owner", List.of("USER")))
				.contentType(MediaType.APPLICATION_JSON).body(body).exchange();
	}
}
