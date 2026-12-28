package com.onggijonggi.api.chat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.onggijonggi.common.user.AppUser;
import com.onggijonggi.common.user.AppUserRepository;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.client.RestTestClient;
import reactor.core.publisher.Mono;

/**
 * Class Name : AgentAdminHttpTest.java
 * Description : 전문가 지침 관리 API와 역할 설명 API(#535)의 인가, 요청 읽기, 오류 코드를 실제 서버 기동 상태에서 확인한다. casbin
 *               프로필 없이 뜬다. 저장 규칙은 AgentAdminPostgresTest가 본다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class})
class AgentAdminHttpTest {

	private static final String BASE = "/api/platform/agents/tenants";

	@LocalServerPort
	private int port;
	@MockitoBean
	private AgentAdminService agents;
	@Autowired
	private AppUserRepository users;

	private RestTestClient client;
	private final UUID request = UUID.randomUUID();

	@BeforeEach
	void setUp() {
		client = RestTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
	}

	@Test
	void everyAdminPathIsForPlatformAdministratorsOnly() {
		Map<String, HttpMethod> paths = new LinkedHashMap<>();
		paths.put("", HttpMethod.GET);
		paths.put("/acme", HttpMethod.GET);
		paths.put("/acme/fin/instruction", HttpMethod.PUT);
		paths.put("/acme/fin/instruction/versions", HttpMethod.GET);
		paths.put("/acme/fin/instruction/restore", HttpMethod.POST);
		paths.put("/acme/fin/role", HttpMethod.PUT);
		paths.forEach((path, method) -> {
			client.method(method).uri(BASE + path).header(HttpHeaders.AUTHORIZATION, bearer("USER")).exchange()
					.expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
			client.method(method).uri(BASE + path).exchange().expectStatus().isEqualTo(HttpStatus.UNAUTHORIZED);
		});
		verifyNoInteractions(agents);
	}

	/** 토큰은 만료될 때까지 관리자 역할을 들고 있다. 계정이 비활성이 되면 읽기도 바로 막혀야 한다. */
	@Test
	void aDeactivatedAdministratorCannotRead() {
		AppUser retired = new AppUser("agents-retired");
		retired.deactivate();
		users.save(retired);

		for (String path : List.of("", "/acme", "/acme/fin/instruction/versions")) {
			client.get().uri(BASE + path)
					.header(HttpHeaders.AUTHORIZATION, "Bearer " + TestJwtSupport.signedJwt("agents-retired", List.of("PLATFORM_ADMIN")))
					.exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
		}
		verifyNoInteractions(agents);
	}

	@Test
	void requestsReachTheirOwnOperation() {
		when(agents.tenants()).thenReturn(Mono.just(List.of(new AgentAdminView.Tenant("acme", "에이스"))));
		when(agents.save(any(), any(), any(), any(), anyInt(), any())).thenReturn(Mono.just(new AgentAdminView.Saved(4)));
		when(agents.restore(any(), any(), any(), any(), anyInt(), anyInt())).thenReturn(Mono.just(new AgentAdminView.Saved(5)));
		when(agents.changeRole(any(), any(), any(), any(), any())).thenReturn(Mono.empty());

		client.get().uri(BASE).header(HttpHeaders.AUTHORIZATION, bearer("PLATFORM_ADMIN")).exchange()
				.expectStatus().isOk().expectBody().json("[{\"key\":\"acme\",\"name\":\"에이스\"}]", JsonCompareMode.STRICT);
		send(HttpMethod.PUT, "/instruction", "{\"requestId\":\"" + request + "\",\"expectedVersion\":3,\"content\":\"글\"}")
				.expectStatus().isOk().expectBody().jsonPath("$.version").isEqualTo(4);
		send(HttpMethod.POST, "/instruction/restore", "{\"requestId\":\"" + request + "\",\"expectedVersion\":4,\"version\":2}")
				.expectStatus().isOk().expectBody().jsonPath("$.version").isEqualTo(5);
		send(HttpMethod.PUT, "/role", "{\"requestId\":\"" + request + "\",\"role\":\"\"}").expectStatus().isNoContent();

		verify(agents).save(eq("acme"), eq("fin"), any(), eq(request), eq(3), eq("글"));
		verify(agents).restore(eq("acme"), eq("fin"), any(), eq(request), eq(4), eq(2));
		verify(agents).changeRole(eq("acme"), eq("fin"), any(), eq(request), eq(""));
	}

	/** 버전을 빠뜨린 요청이 0(저장한 적 없음)으로 읽히면 안 된다. */
	@Test
	void incompleteRequestsNeverReachTheService() {
		send(HttpMethod.PUT, "/instruction", "{\"requestId\":\"" + request + "\",\"content\":\"글\"}").expectStatus().isBadRequest();
		send(HttpMethod.PUT, "/instruction", "{\"requestId\":\"" + request + "\",\"expectedVersion\":0}").expectStatus().isBadRequest();
		send(HttpMethod.POST, "/instruction/restore", "{\"requestId\":\"" + request + "\",\"version\":1}").expectStatus().isBadRequest();
		send(HttpMethod.PUT, "/role", "{\"role\":\"설명\"}").expectStatus().isBadRequest();
		verifyNoInteractions(agents);
	}

	@Test
	void refusalsKeepTheirOwnCode() {
		when(agents.save(any(), any(), any(), any(), anyInt(), any())).thenReturn(Mono.error(AgentInstructionException.versionConflict()),
				Mono.error(AgentInstructionException.tooLong()));
		String body = "{\"requestId\":\"" + request + "\",\"expectedVersion\":0,\"content\":\"글\"}";

		send(HttpMethod.PUT, "/instruction", body).expectStatus().isEqualTo(HttpStatus.CONFLICT)
				.expectBody().jsonPath("$.error.code").isEqualTo("INSTRUCTION_VERSION_CONFLICT");
		send(HttpMethod.PUT, "/instruction", body).expectStatus().isBadRequest()
				.expectBody().jsonPath("$.error.code").isEqualTo("INSTRUCTION_TOO_LONG");
	}

	/** 응답의 칸을 통째로 비교해, 지침 글 같은 다른 값이 섞이면 실패한다. */
	@Test
	void anyoneSignedInReadsOnlyTheChangedRoles() {
		when(agents.rolesFor(any())).thenReturn(Mono.just(Map.of("fin", "자금 검토")));

		client.get().uri("/api/chat/agents").header(HttpHeaders.AUTHORIZATION, bearer("USER")).exchange()
				.expectStatus().isOk().expectBody().json("[{\"key\":\"fin\",\"role\":\"자금 검토\"}]", JsonCompareMode.STRICT);
		client.get().uri("/api/chat/agents").exchange().expectStatus().isEqualTo(HttpStatus.UNAUTHORIZED);
	}

	private RestTestClient.ResponseSpec send(HttpMethod method, String path, String body) {
		return client.method(method).uri(BASE + "/acme/fin" + path).header(HttpHeaders.AUTHORIZATION, bearer("PLATFORM_ADMIN"))
				.contentType(MediaType.APPLICATION_JSON).body(body).exchange();
	}

	private static String bearer(String role) {
		return "Bearer " + TestJwtSupport.signedJwt("agents-" + role, List.of(role));
	}
}
