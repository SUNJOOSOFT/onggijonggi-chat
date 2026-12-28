package com.onggijonggi.api.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.auth.keycloak.KeycloakAdminUnavailableException;
import com.onggijonggi.api.authz.RbacStateConflictException;
import com.onggijonggi.common.knowledge.KnowledgeRequestConflictException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.method.annotation.ExceptionHandlerMethodResolver;
import org.springframework.web.server.ResponseStatusException;

/**
 * Class Name : GlobalExceptionHandlerTest.java
 * Description : 새 참여자 상태 충돌 경로(이슈 #137)만 다룬다. ResponseStatusException 계열은
 *               ThreadParticipantControllerTest 등의 통합 테스트가 이미 응답 코드까지 검증한다.
 */
class GlobalExceptionHandlerTest {

	private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

	/**
	* ThrMbr.ver 같은 낙관적 잠금 필드가 읽은 뒤 다른 트랜잭션에 덮어써졌을 때 handleStatusException의
	* 409(PARTICIPANT_STATE_CONFLICT)와 같은 코드·문구로 응답해야, 클라이언트가 참여자 상태 충돌을
	* 한 가지 코드로 다루면 된다.
	*/
	@Test
	void mapsOptimisticLockingFailureToParticipantStateConflict() {
		MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.delete("/api/x"));

		var response = handler.handleOptimisticLockingFailure(
				new OptimisticLockingFailureException("stale row"), exchange);

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
		assertThat(response.getBody().error().code()).isEqualTo("PARTICIPANT_STATE_CONFLICT");
	}

	/** Keycloak 관리 클라이언트 설정 문제(#326)는 "잠시 후 다시"와 다른 코드로 나가고, 사유·경로는 응답에 싣지 않는다. */
	@Test
	void mapsAKeycloakAdminConfigurationProblemToItsOwnCode() {
		MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/x"));
		exchange.getAttributes().put(TraceIdWebFilter.TRACE_ID_ATTR, "trace-1");

		var response = handler.handleKeycloakAdminUnavailable(new KeycloakAdminUnavailableException(
				KeycloakAdminUnavailableException.Reason.FORBIDDEN, 403, "/admin/realms/app-realm/users"), exchange);

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		assertThat(response.getBody().error().code()).isEqualTo("KEYCLOAK_ADMIN_UNAVAILABLE");
		assertThat(response.getBody().error().message()).isEqualTo("사용자 정보를 불러올 수 없습니다.");
		assertThat(response.getBody().error().traceId()).isEqualTo("trace-1");
	}

	/** 새 대화를 놓을 Tenant를 정할 수 없을 때(503)와 워크스페이스 누락(400)이 화면이 문구를 고를 수 있는 코드로 나간다. */
	@Test
	void mapsBadRequestAndServiceUnavailableToTheirOwnCodes() {
		MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/x"));

		var badRequest = handler.handleStatusException(new ResponseStatusException(HttpStatus.BAD_REQUEST), exchange);
		var unavailable = handler.handleStatusException(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE), exchange);

		assertThat(badRequest.getBody().error().code()).isEqualTo("VALIDATION_ERROR");
		assertThat(unavailable.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		assertThat(unavailable.getBody().error().code()).isEqualTo("SERVICE_UNAVAILABLE");
	}

	/** 지식 변경(#543)의 요청 키 충돌은 참여자 상태 충돌이 아니라 요청 키 충돌로 나간다. 처리기를 직접 부르면 연결이 빠져도 통과하므로 연결도 본다. */
	@Test
	void mapsAKnowledgeRequestConflictToTheIdempotencyKeyConflict() {
		MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/x"));
		var conflict = new KnowledgeRequestConflictException();

		assertThat(new ExceptionHandlerMethodResolver(GlobalExceptionHandler.class).resolveMethod(conflict).getName())
				.isEqualTo("handleIdempotencyKeyConflict");
		var response = handler.handleIdempotencyKeyConflict(conflict, exchange);
		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
		assertThat(response.getBody().error().code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
	}

	/** 권한 구성 충돌은 지금 코드를 지키고, 예외가 든 코드와 문구를 그대로 낸다(#536이 코드를 하나 더 둔다). */
	@Test
	void mapsAnRbacStateConflictToTheCodeItCarries() {
		MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/x"));

		var response = handler.handleRbacStateConflict(new RbacStateConflictException(), exchange);

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
		assertThat(response.getBody().error().code()).isEqualTo("RBAC_STATE_CONFLICT");
		assertThat(response.getBody().error().message()).isEqualTo("권한 구성 상태 때문에 요청을 처리할 수 없습니다.");

		RbacStateConflictException attached = mock(RbacStateConflictException.class);
		when(attached.getCode()).thenReturn("WORKSPACE_HAS_KNOWLEDGE");
		when(attached.getReason()).thenReturn("서류철이 붙어 있습니다.");
		var refused = handler.handleRbacStateConflict(attached, exchange);
		assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
		assertThat(refused.getBody().error().code()).isEqualTo("WORKSPACE_HAS_KNOWLEDGE");
		assertThat(refused.getBody().error().message()).isEqualTo("서류철이 붙어 있습니다.");
	}
}
