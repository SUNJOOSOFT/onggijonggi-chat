package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import com.onggijonggi.common.user.AppUser;
import com.onggijonggi.common.user.AppUserRepository;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.web.reactive.result.method.annotation.RequestMappingHandlerMapping;
import reactor.core.publisher.Mono;

/**
 * Class Name : KnowledgeAuditHttpTest.java
 * Description : 지식 감사 API(#546)의 역할별 경로, 요청 읽기, 응답 머리말을 실제 서버 기동 상태에서 확인한다. 지식 감사자가 다른 관리
 *               API를 하나라도 열 수 있으면 실패한다. 조회와 확인의 규칙은 KnowledgeAuditPostgresTest가 본다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class})
class KnowledgeAuditHttpTest {

	private static final String BASE = "/api/platform/knowledge-audit/tenants";
	private static final UUID VERSION = UUID.randomUUID();
	private static final String AUDITOR = "KNOWLEDGE_AUDITOR";
	private static final String ADMIN = "PLATFORM_ADMIN";

	private record Route(HttpMethod method, String path) {
	}

	/** 지식 감사자에게 여는 것 전부. */
	private static final List<Route> OPEN = List.of(new Route(HttpMethod.GET, ""), new Route(HttpMethod.GET, "/acme/options"),
			new Route(HttpMethod.GET, "/acme/changes"), new Route(HttpMethod.GET, "/acme/changes/3/content"),
			new Route(HttpMethod.GET, "/acme/changes/3/versions/" + VERSION + "/original"), new Route(HttpMethod.POST, "/acme/changes/3/review"),
			new Route(HttpMethod.GET, "/acme/recheck"), new Route(HttpMethod.GET, "/acme/verification"),
			new Route(HttpMethod.POST, "/acme/verification"));

	@LocalServerPort
	private int port;
	@MockitoBean
	private KnowledgeAuditService audits;
	@Autowired
	private AppUserRepository users;
	@Autowired
	@Qualifier("requestMappingHandlerMapping")
	private RequestMappingHandlerMapping mappings;

	private RestTestClient client;

	@BeforeEach
	void setUp() {
		client = RestTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
		when(audits.tenants(true)).thenReturn(Mono.just(new KnowledgeAuditView.Tenants(true, List.of())));
		when(audits.tenants(false)).thenReturn(Mono.just(new KnowledgeAuditView.Tenants(false, List.of())));
		when(audits.options(any())).thenReturn(Mono.empty());
		when(audits.changes(any(), any(), any())).thenReturn(Mono.just(new KnowledgeAuditView.Changes(List.of(), null)));
		when(audits.content(any(), any(), anyLong())).thenReturn(Mono.just(new KnowledgeAuditView.Content(true, List.of())));
		when(audits.original(any(), any(), anyLong(), any())).thenReturn(
				Mono.just(new ThreadDocumentService.Original("예산 규정.txt", "본문".getBytes(StandardCharsets.UTF_8))));
		when(audits.review(any(), any(), anyBoolean(), anyLong())).thenReturn(Mono.empty());
		when(audits.recheck(any(), any(), anyBoolean())).thenReturn(Mono.just(new KnowledgeAuditView.Recheck(0, List.of())));
		KnowledgeAuditView.Verification state = new KnowledgeAuditView.Verification(true, null, 0, 0, List.of());
		when(audits.verification(any())).thenReturn(Mono.just(state));
		when(audits.verify(any())).thenReturn(Mono.just(state));
	}

	@Test
	void auditPathsAreForAdministratorsAndAuditorsOnly() {
		for (Route route : OPEN) {
			for (String role : List.of(ADMIN, AUDITOR))
				assertThat(status(route, role).is2xxSuccessful()).as(role + " " + route).isTrue();
			assertThat(status(route, "USER")).as("USER " + route).isEqualTo(HttpStatus.FORBIDDEN);
			client.method(route.method()).uri(BASE + route.path()).exchange().expectStatus().isEqualTo(HttpStatus.UNAUTHORIZED);
		}
	}

	/** 감사 경로에 새 API가 생기면 위 목록에 적게 한다. 고치는 API가 감사자에게 열린 채 지나가지 않게 하려는 것이다. */
	@Test
	void theListAboveCoversEveryAuditPath() {
		List<String> served = routes().filter(route -> route.path().startsWith(BASE)).map(Route::toString).sorted().toList();
		List<String> listed = OPEN.stream().map(route -> new Route(route.method(), BASE + route.path().replace("/acme", "/{tenantKey}")
				.replace("/3/", "/{seq}/").replace(VERSION.toString(), "{versionId}"))).map(Route::toString).sorted().toList();
		assertThat(served).isEqualTo(listed);
	}

	/** 등록된 관리 API를 하나하나 감사자로 불러 본다. 새로 생기는 것도 저절로 들어온다. */
	@Test
	void anAuditorCannotCallAnyOtherPlatformApi() {
		List<Route> others = routes().filter(route -> route.path().startsWith("/api/platform/") && !route.path().startsWith(BASE)).toList();
		assertThat(others).extracting(Route::path).contains("/api/platform/agents/tenants/{tenantKey}/{key}/instruction",
				"/api/platform/knowledge/tenants/{tenantKey}/documents/{documentId}", "/api/platform/rag/rebuilds");

		for (Route route : others) {
			String path = route.path().replaceAll("\\{[^}]*}", VERSION.toString());
			HttpStatus status = HttpStatus.valueOf(client.method(route.method()).uri(path)
					.header(HttpHeaders.AUTHORIZATION, bearer(AUDITOR)).exchange().expectBody().returnResult().getStatus().value());
			assertThat(status).as(route.toString()).isEqualTo(HttpStatus.FORBIDDEN);
		}
	}

	/** 토큰은 만료될 때까지 역할을 들고 있다. 계정이 비활성이 되면 바로 막혀야 한다. */
	@Test
	void aDeactivatedAccountReachesNothing() {
		AppUser retired = new AppUser("audit-retired");
		retired.deactivate();
		users.save(retired);

		for (Route route : OPEN) for (String role : List.of(ADMIN, AUDITOR))
			client.method(route.method()).uri(BASE + route.path())
					.header(HttpHeaders.AUTHORIZATION, "Bearer " + TestJwtSupport.signedJwt("audit-retired", List.of(role)))
					.exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
		verifyNoInteractions(audits);
	}

	@Test
	void onlyAnAdministratorIsToldTheyCanManage() {
		get("", ADMIN).expectBody().jsonPath("$.manages").isEqualTo(true);
		get("", AUDITOR).expectBody().jsonPath("$.manages").isEqualTo(false);
	}

	/** 기억의 재확인은 글을 볼 수 있는 관리자의 것만 센다. 누가 관리자인지는 토큰에서만 알 수 있다. */
	@Test
	void theServiceIsToldWhetherAnAdministratorIsChecking() {
		for (String role : List.of(ADMIN, AUDITOR)) {
			status(new Route(HttpMethod.POST, "/acme/changes/3/review"), role);
			get("/acme/recheck", role).expectStatus().isOk();
			verify(audits).review(eq("acme"), any(), eq(role.equals(ADMIN)), eq(3L));
			verify(audits).recheck(eq("acme"), any(), eq(role.equals(ADMIN)));
		}
	}

	@Test
	void filtersReachTheServiceAndSystemChangesStayHiddenByDefault() {
		get("/acme/changes", AUDITOR).expectStatus().isOk();
		verify(audits).changes(eq("acme"), any(), eq(new KnowledgeAuditService.Filter(false, null, null, null, null, null, false, null)));

		get("/acme/changes?attention=true&kind=FOLDER&nodeId=" + VERSION + "&actorId=" + VERSION
				+ "&from=2026-12-01T00:00:00Z&to=2026-12-02T00:00:00Z&system=true&before=9", AUDITOR).expectStatus().isOk();
		verify(audits).changes(eq("acme"), any(), eq(new KnowledgeAuditService.Filter(true, KnowledgeTargetKind.FOLDER, VERSION, VERSION,
				Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2026-12-02T00:00:00Z"), true, 9L)));

		get("/acme/changes?kind=NOTHING", AUDITOR).expectStatus().isBadRequest();
	}

	@Test
	void theOriginalIsAnAttachmentThatIsNotCached() {
		get("/acme/changes/3/versions/" + VERSION + "/original", AUDITOR).expectStatus().isOk()
				.expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
				.expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
				.expectHeader().value(HttpHeaders.CONTENT_DISPOSITION, value -> assertThat(value).startsWith("attachment;"));
	}

	private Stream<Route> routes() {
		return mappings.getHandlerMethods().keySet().stream().flatMap(info -> info.getPatternsCondition().getPatterns().stream()
				.flatMap(pattern -> info.getMethodsCondition().getMethods().stream()
						.map(method -> new Route(method.asHttpMethod(), pattern.getPatternString()))));
	}

	private HttpStatusCode status(Route route, String role) {
		return client.method(route.method()).uri(BASE + route.path()).header(HttpHeaders.AUTHORIZATION, bearer(role)).exchange()
				.expectBody().returnResult().getStatus();
	}

	private RestTestClient.ResponseSpec get(String path, String role) {
		return client.get().uri(BASE + path).header(HttpHeaders.AUTHORIZATION, bearer(role)).exchange();
	}

	private static String bearer(String role) {
		return "Bearer " + TestJwtSupport.signedJwt("audit-" + role, List.of(role));
	}
}
