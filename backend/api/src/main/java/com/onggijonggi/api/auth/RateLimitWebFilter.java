package com.onggijonggi.api.auth;

import java.time.Clock;
import java.util.Optional;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : RateLimitWebFilter.java
 * Description : sub(JWT subject)별 in-memory 고정 윈도우 RateLimit. Spring이
 *               자동으로 전역 등록하지 않도록 @Component를 붙이지 않고, 각 시큐리티 설정이
 *               addFilterAfter(AUTHORIZATION)로 자기 체인 내부에만 직접 끼워 넣는다 — 인가 이후에
 *               붙어야 JWT sub를 읽을 수 있고, 전역 WebFilter로도 등록되면 요청마다 두 번 카운트된다.
 *               지금 이걸 꽂는 곳은 둘이다: SecurityConfig(HTTP)와 WsSecurityConfig(WS 핸드셰이크, 이슈 #6).
 *               세는 일은 FixedWindowRateLimiter가 맡고 이 필터는 자기 인스턴스를 소유한다 —
 *               인스턴스가 다르면 버킷도 갈리므로 두 체인이 한도를 나눠 갖는다. 그 리미터를 static이나
 *               공용 빈으로 끌어올리면 두 정책이 조용히 한 통이 된다(WS 메시지 한도(#74)도 자기 것을 쓴다).
 *               HTTP는 읽기와 바꾸기를 다른 통에 센다(이슈 #552) — 화면이 스스로 읽는 요청이 많아 한 통에 담으면
 *               평범하게 쓰다가 막히고, 그렇다고 한도를 함께 올리면 바꾸는 요청까지 느슨해진다.
 *               레이트리밋 자체는 인증도 인가도 아니지만, SecurityConfig·WsSecurityConfig가 직접
 *               만들어 자기 체인에 꽂는 구현 세부사항이므로 api/auth에 둔다 — 배선하는 설정과
 *               떼어놓으면 이 의도가 보이지 않는다(이슈 #106).
 *               미인증(permitAll) 경로는 SecurityContext에 JwtAuthenticationToken이 없으므로 통과시킨다.
 *               sub 추출은 Optional&lt;String&gt; 단계에서 완결한다 — chain.filter()의 결과인 Mono&lt;Void&gt;는
 *               성공해도 onNext 없이 완료되어 "빈 Mono"와 구별되지 않으므로, 여기에 switchIfEmpty를
 *               걸면 정상 요청도 매번 체인이 두 번 실행되는 버그가 생긴다(요청 바디 재소비로 두 번째
 *               실행이 실패해 이미 커밋된 응답 위에 에러를 쓰려다 커넥션이 강제 종료됨 — 실제로 겪음).
 */
final class RateLimitWebFilter implements WebFilter {

	private static final Logger log = LoggerFactory.getLogger(RateLimitWebFilter.class);

	/** 경로에 사람(subject)이 들어가는 자리 — 참여자 내보내기·나가기와 초대 취소(CollabThreadController). */
	private static final Pattern PERSON_IN_PATH = Pattern.compile("(?<=/(?:participants|invitations)/)(?!candidates$)[^/]+");

	private final Bucket reads;
	private final Bucket writes;
	private final ObjectMapper objectMapper;

	/** 읽기(GET·HEAD)와 바꾸기(그 밖의 모든 메서드)를 따로 센다. */
	RateLimitWebFilter(ObjectMapper objectMapper, Clock clock, long windowSeconds, int readLimit, int writeLimit) {
		this.objectMapper = objectMapper;
		this.reads = new Bucket("읽기", clock, windowSeconds, readLimit);
		this.writes = new Bucket("바꾸기", clock, windowSeconds, writeLimit);
	}

	/** 읽기·바꾸기 구분이 없는 WS 핸드셰이크용 — 한 통으로 센다. */
	RateLimitWebFilter(ObjectMapper objectMapper, Clock clock, long windowSeconds, int handshakeLimit) {
		this.objectMapper = objectMapper;
		this.reads = new Bucket("WS 연결", clock, windowSeconds, handshakeLimit);
		this.writes = this.reads;
	}

	/** 인증된 요청만 sub 기준으로 카운트하고, 그 외(permitAll 경로 등)는 그대로 통과시킨다. */
	@Override
	public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
		return ReactiveSecurityContextHolder.getContext()
				.map(SecurityContext::getAuthentication)
				.map(RateLimitWebFilter::extractSubject)
				.defaultIfEmpty(Optional.empty())
				.flatMap(subject -> subject.isPresent()
						? applyLimit(exchange, chain, subject.get())
						: chain.filter(exchange));
	}

	private static Optional<String> extractSubject(Authentication authentication) {
		if (authentication instanceof JwtAuthenticationToken jwtAuthentication) {
			return Optional.of(jwtAuthentication.getToken().getSubject());
		}
		return Optional.empty();
	}

	private Mono<Void> applyLimit(ServerWebExchange exchange, WebFilterChain chain, String sub) {
		HttpMethod method = exchange.getRequest().getMethod();
		Bucket bucket = HttpMethod.GET.equals(method) || HttpMethod.HEAD.equals(method) ? reads : writes;
		if (bucket.limiter.tryAcquire(sub)) {
			return chain.filter(exchange);
		}
		// 막힌 화면은 계속 다시 부르므로 사람마다 창 하나에 한 번만 적는다. 쿼리는 검색어 같은 값이 실릴 수 있어 빼고,
		// 경로에 든 사람도 가린다 — 어느 기능이 자주 걸리는지만 보려는 기록이다.
		if (bucket.logOnce.tryAcquire(sub)) {
			log.warn("요청 한도 초과: {} 한도 {}회, {} {}", bucket.name, bucket.limit, method,
					PERSON_IN_PATH.matcher(exchange.getRequest().getPath().value()).replaceAll("{subject}"));
		}
		exchange.getResponse().getHeaders()
				.add(HttpHeaders.RETRY_AFTER, String.valueOf(bucket.limiter.secondsUntilWindowResets()));
		return EdgeErrorResponseWriter.write(exchange, HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
				"요청이 너무 많습니다. 잠시 후 다시 시도해주세요.", objectMapper);
	}

	/** 한도 하나. logOnce는 그 한도에 걸렸다고 이미 적었는지를 같은 창으로 센다. */
	private static final class Bucket {

		private final String name;
		private final int limit;
		private final FixedWindowRateLimiter limiter;
		private final FixedWindowRateLimiter logOnce;

		Bucket(String name, Clock clock, long windowSeconds, int limit) {
			this.name = name;
			this.limit = limit;
			this.limiter = new FixedWindowRateLimiter(clock, windowSeconds, limit);
			this.logOnce = new FixedWindowRateLimiter(clock, windowSeconds, 1);
		}
	}

}
