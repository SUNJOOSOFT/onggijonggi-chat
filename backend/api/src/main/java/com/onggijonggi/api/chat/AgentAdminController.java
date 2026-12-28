package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActorProvider;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * Class Name : AgentAdminController.java
 * Description : 전문가 지침 관리 API(이슈 #535). `/api/platform/**`이라 PLATFORM_ADMIN만 들어온다(SecurityConfig). 권한 판정(casbin)이
 *               꺼진 배포에서도 쓰므로 프로필을 붙이지 않는다. requestId는 재전송 식별자이고, expectedVersion은 관리자가 보고 고친
 *               버전이다. 읽기도 요청자를 해석한다 — 토큰의 역할만으로는 비활성이 된 관리자를 막지 못한다.
 */
@RestController
@RequestMapping("/api/platform/agents/tenants")
public class AgentAdminController {

	private final CurrentActorProvider actors;
	private final AgentAdminService agents;

	public AgentAdminController(CurrentActorProvider actors, AgentAdminService agents) {
		this.actors = actors;
		this.agents = agents;
	}

	public record SaveRequest(@NotNull UUID requestId, @NotNull Integer expectedVersion, @NotNull String content) { }
	public record RestoreRequest(@NotNull UUID requestId, @NotNull Integer expectedVersion, @NotNull Integer version) { }
	public record RoleRequest(@NotNull UUID requestId, @NotNull String role) { }

	@GetMapping
	public Mono<List<AgentAdminView.Tenant>> tenants() {
		return actors.currentActor().flatMap(actor -> agents.tenants());
	}

	@GetMapping("/{tenantKey}")
	public Mono<AgentAdminView> overview(@PathVariable String tenantKey) {
		return actors.currentActor().flatMap(actor -> agents.overview(tenantKey));
	}

	@PutMapping("/{tenantKey}/{key}/instruction")
	public Mono<AgentAdminView.Saved> save(@PathVariable String tenantKey, @PathVariable String key, @Valid @RequestBody SaveRequest request) {
		return actors.currentActor().flatMap(actor -> agents.save(tenantKey, key, actor, request.requestId(), request.expectedVersion(),
				request.content()));
	}

	@GetMapping("/{tenantKey}/{key}/instruction/versions")
	public Mono<List<AgentAdminView.Version>> versions(@PathVariable String tenantKey, @PathVariable String key) {
		return actors.currentActor().flatMap(actor -> agents.versions(tenantKey, key));
	}

	@PostMapping("/{tenantKey}/{key}/instruction/restore")
	public Mono<AgentAdminView.Saved> restore(@PathVariable String tenantKey, @PathVariable String key,
			@Valid @RequestBody RestoreRequest request) {
		return actors.currentActor().flatMap(actor -> agents.restore(tenantKey, key, actor, request.requestId(), request.expectedVersion(),
				request.version()));
	}

	@PutMapping("/{tenantKey}/{key}/role")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> changeRole(@PathVariable String tenantKey, @PathVariable String key, @Valid @RequestBody RoleRequest request) {
		return actors.currentActor().flatMap(actor -> agents.changeRole(tenantKey, key, actor, request.requestId(), request.role()));
	}
}
