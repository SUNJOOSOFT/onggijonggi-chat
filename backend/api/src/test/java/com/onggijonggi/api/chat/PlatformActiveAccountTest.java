package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import com.onggijonggi.common.user.AppUser;
import com.onggijonggi.common.user.AppUserRepository;
import java.nio.file.Files;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.web.reactive.result.method.annotation.RequestMappingHandlerMapping;

/**
 * Class Name : PlatformActiveAccountTest.java
 * Description : 관리 API(`/api/platform/**`)가 비활성 계정을 거절하는지 확인한다. 권한 관리 API까지 모두 등록되는 casbin 프로필로 띄우고,
 *               등록된 경로를 하나하나 불러 새로 생기는 API도 저절로 들어오게 한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({ "test", "casbin" })
class PlatformActiveAccountTest extends PostgresSpringTestBase {

	private record Route(HttpMethod method, String path) {
	}

	@DynamicPropertySource
	static void casbinAddress(DynamicPropertyRegistry registry) {
		registry.add("app.casbin.address", () -> WorkspaceManagementCasbinHttpTest.casbin().getHost() + ":"
				+ WorkspaceManagementCasbinHttpTest.casbin().getMappedPort(50051));
	}

	@LocalServerPort
	private int port;
	@Autowired
	private AppUserRepository users;
	@Autowired
	@Qualifier("requestMappingHandlerMapping")
	private RequestMappingHandlerMapping mappings;

	private RestTestClient client;
	private final String subject = "platform-account-" + UUID.randomUUID();

	@BeforeEach
	void setUp() {
		client = RestTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
	}

	/** 토큰은 만료될 때까지 관리자 역할을 들고 있다. */
	@Test
	void aDeactivatedAdministratorReachesNoPlatformApi() {
		AppUser retired = new AppUser(subject);
		retired.deactivate();
		users.save(retired);

		List<Route> routes = mappings.getHandlerMethods().keySet().stream()
				.flatMap(info -> info.getPatternsCondition().getPatterns().stream()
						.flatMap(pattern -> info.getMethodsCondition().getMethods().stream()
								.map(method -> new Route(method.asHttpMethod(), pattern.getPatternString()))))
				.filter(route -> route.path().startsWith("/api/platform/")).toList();
		// 프로필이 바뀌어 권한 관리 API가 빠지면 이 테스트가 아무것도 지키지 않게 된다.
		assertThat(routes).extracting(Route::path).contains("/api/platform/rbac/admin/status", "/api/platform/rbac/bootstrap/retry",
				"/api/platform/rag/rebuilds", "/api/platform/rbac/tenants/{tenantKey}/org-units");
		assertThat(routes).allSatisfy(route -> assertThat(status(route.method(), route.path().replaceAll("\\{[^}]*}", UUID.randomUUID().toString())))
				.isEqualTo(HttpStatus.FORBIDDEN));

		retired.reactivate();
		users.save(retired);
		assertThat(status(HttpMethod.GET, "/api/platform/rbac/admin/status")).isEqualTo(HttpStatus.OK);
	}

	/** 처음 설치할 때와 복구할 때의 관리자는 아직 계정 행이 없다. 그때도 열리고, 확인하느라 행을 만들지 않는다. */
	@Test
	void anAdministratorWithoutAnAccountRowMayStillSetUpPermissions() throws Exception {
		Files.writeString(BOOTSTRAP_CONFIG, ""); // 다른 테스트가 남긴 설정을 다시 적용하지 않는다.
		assertThat(status(HttpMethod.POST, "/api/platform/rbac/bootstrap/retry")).isEqualTo(HttpStatus.OK);
		assertThat(status(HttpMethod.GET, "/api/platform/rbac/admin/status")).isEqualTo(HttpStatus.OK);
		assertThat(users.findByKeycloakSubj(subject)).isEmpty();
	}

	private HttpStatusCode status(HttpMethod method, String path) {
		return client.method(method).uri(path)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + TestJwtSupport.signedJwt(subject, List.of("PLATFORM_ADMIN")))
				.exchange().expectBody().returnResult().getStatus();
	}
}
