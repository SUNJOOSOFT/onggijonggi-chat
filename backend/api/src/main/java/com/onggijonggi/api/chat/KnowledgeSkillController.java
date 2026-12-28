package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.auth.CurrentActorProvider;
import com.onggijonggi.common.document.Grade;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Class Name : KnowledgeSkillController.java
 * Description : 조직 스킬 관리 API(이슈 #540). `/api/platform/**`이라 PLATFORM_ADMIN만 들어온다(SecurityConfig). 권한 판정(casbin)이 꺼진
 *               배포에서도 쓰므로 프로필을 붙이지 않는다. requestId는 재전송 식별자이고, expectedVersion은 관리자가 보고 고친 버전이다.
 */
@RestController
@RequestMapping("/api/platform/knowledge/tenants/{tenantKey}/skills")
public class KnowledgeSkillController {

	private final CurrentActorProvider actors;
	private final KnowledgeSkillService skills;
	private final AdminNames names;

	public KnowledgeSkillController(CurrentActorProvider actors, KnowledgeSkillService skills, AdminNames names) {
		this.actors = actors;
		this.skills = skills;
		this.names = names;
	}

	/** name을 비우면 서버가 만든다. */
	public record CreateRequest(@NotNull UUID requestId, @NotNull UUID nodeId, String name, @NotNull Set<String> agents, @NotNull Grade grade,
			@NotNull String label, @NotNull String description, @NotNull String body) { }
	/** expectedNodeId는 화면이 보인 조직이다. */
	public record ApproveRequest(@NotNull UUID requestId, @NotNull UUID expectedNodeId, @NotNull Integer expectedVersion, @NotNull Grade grade,
			@NotNull String label, @NotNull String description, @NotNull String body) { }
	public record RejectRequest(@NotNull UUID requestId, @NotNull String reason) { }
	/** version과 expected로 시작하는 셋은 화면이 보고 있던 값이다(KnowledgeDocumentView.Grading). */
	public record GradeRequest(@NotNull UUID requestId, @NotNull Grade grade, @NotNull Integer version, @NotNull String expected,
			Grade expectedPicked, String expectedJudged, String reason) { }
	public record SaveRequest(@NotNull UUID requestId, @NotNull Integer expectedVersion, @NotNull String label, @NotNull String description,
			@NotNull String body) { }
	public record RestoreRequest(@NotNull UUID requestId, @NotNull Integer expectedVersion, @NotNull Integer version) { }
	public record AgentsRequest(@NotNull UUID requestId, @NotNull Set<String> agents) { }
	/** expectedStatus는 초안 화면만 보낸다(DRAFT). 있으면 지금 상태가 그것일 때만 옮긴다. */
	public record MoveRequest(@NotNull UUID requestId, @NotNull UUID nodeId, String expectedStatus) { }
	public record EnabledRequest(@NotNull UUID requestId, @NotNull Boolean enabled) { }

	@GetMapping
	public Mono<KnowledgeSkillsView> list(@PathVariable String tenantKey, @RequestParam UUID nodeId) {
		return as(actor -> skills.list(tenantKey, nodeId));
	}

	/** 승인을 기다리는 초안과 등급을 확인할 스킬. 회사 전체에서 모은다. */
	@GetMapping("/review")
	public Mono<KnowledgeSkillsView.Review> review(@PathVariable String tenantKey) {
		return as(actor -> skills.review(tenantKey));
	}

	@GetMapping("/{skillId}/draft")
	public Mono<KnowledgeSkillsView.DraftDetail> draft(@PathVariable String tenantKey, @PathVariable UUID skillId) {
		return as(actor -> skills.draft(tenantKey, skillId, actor))
				.flatMap(draft -> names.ofUsers(List.of(draft.userId())).map(found -> draft.withUserName(found.get(draft.userId()))));
	}

	@PostMapping("/{skillId}/approve")
	public Mono<KnowledgeSkillsView.Skill> approve(@PathVariable String tenantKey, @PathVariable UUID skillId,
			@Valid @RequestBody ApproveRequest request) {
		return as(actor -> skills.approve(tenantKey, skillId, actor, request.requestId(), request.expectedNodeId(), request.expectedVersion(),
				request.grade(), request.label(), request.description(), request.body()));
	}

	@PostMapping("/{skillId}/reject")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> reject(@PathVariable String tenantKey, @PathVariable UUID skillId, @Valid @RequestBody RejectRequest request) {
		return actors.currentActor().flatMap(actor -> Mono
				.<Void>fromRunnable(() -> skills.reject(tenantKey, skillId, actor, request.requestId(), request.reason()))
				.subscribeOn(Schedulers.boundedElastic()));
	}

	@PutMapping("/{skillId}/grade")
	public Mono<KnowledgeSkillsView.Skill> changeGrade(@PathVariable String tenantKey, @PathVariable UUID skillId,
			@Valid @RequestBody GradeRequest request) {
		var change = new KnowledgeGradeChange(request.requestId(), request.grade(), request.version().toString(), request.expected(),
				request.expectedPicked(), request.expectedJudged(), request.reason());
		return as(actor -> skills.changeGrade(tenantKey, skillId, actor, change));
	}

	@PostMapping
	@ResponseStatus(HttpStatus.CREATED)
	public Mono<KnowledgeSkillsView.Skill> create(@PathVariable String tenantKey, @Valid @RequestBody CreateRequest request) {
		return as(actor -> skills.create(tenantKey, actor, request.requestId(), request.nodeId(), request.name(), request.agents(),
				request.grade(), request.label(), request.description(), request.body()));
	}

	@PutMapping("/{skillId}/content")
	public Mono<KnowledgeSkillsView.Saved> save(@PathVariable String tenantKey, @PathVariable UUID skillId, @Valid @RequestBody SaveRequest request) {
		return as(actor -> skills.save(tenantKey, skillId, actor, request.requestId(), request.expectedVersion(), request.label(),
				request.description(), request.body()));
	}

	@PostMapping("/{skillId}/restore")
	public Mono<KnowledgeSkillsView.Saved> restore(@PathVariable String tenantKey, @PathVariable UUID skillId,
			@Valid @RequestBody RestoreRequest request) {
		return as(actor -> skills.restore(tenantKey, skillId, actor, request.requestId(), request.expectedVersion(), request.version()));
	}

	@PutMapping("/{skillId}/agents")
	public Mono<KnowledgeSkillsView.Skill> changeAgents(@PathVariable String tenantKey, @PathVariable UUID skillId,
			@Valid @RequestBody AgentsRequest request) {
		return as(actor -> skills.changeAgents(tenantKey, skillId, actor, request.requestId(), request.agents()));
	}

	@PutMapping("/{skillId}/node")
	public Mono<KnowledgeSkillsView.Skill> move(@PathVariable String tenantKey, @PathVariable UUID skillId, @Valid @RequestBody MoveRequest request) {
		return as(actor -> skills.move(tenantKey, skillId, actor, request.requestId(), request.nodeId(), request.expectedStatus()));
	}

	@PutMapping("/{skillId}/enabled")
	public Mono<KnowledgeSkillsView.Skill> setEnabled(@PathVariable String tenantKey, @PathVariable UUID skillId,
			@Valid @RequestBody EnabledRequest request) {
		return as(actor -> skills.setEnabled(tenantKey, skillId, actor, request.requestId(), request.enabled()));
	}

	@DeleteMapping("/{skillId}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> delete(@PathVariable String tenantKey, @PathVariable UUID skillId, @RequestParam UUID requestId) {
		return actors.currentActor().flatMap(actor -> Mono.<Void>fromRunnable(() -> skills.delete(tenantKey, skillId, actor, requestId))
				.subscribeOn(Schedulers.boundedElastic()));
	}

	@GetMapping("/{skillId}/versions")
	public Mono<List<KnowledgeSkillsView.Version>> versions(@PathVariable String tenantKey, @PathVariable UUID skillId) {
		return as(actor -> skills.versions(tenantKey, skillId))
				.flatMap(versions -> names.ofUsers(versions.stream().map(KnowledgeSkillsView.Version::userId).toList())
						.map(found -> versions.stream().map(version -> version.withUserName(found.get(version.userId()))).toList()));
	}

	@GetMapping("/{skillId}/history")
	public Mono<List<KnowledgeDocumentView.Event>> history(@PathVariable String tenantKey, @PathVariable UUID skillId) {
		return as(actor -> skills.history(tenantKey, skillId))
				.flatMap(events -> names.ofUsers(events.stream().map(KnowledgeDocumentView.Event::actorUserId).filter(Objects::nonNull).toList())
						.map(found -> events.stream().map(event -> event.withActorName(found.get(event.actorUserId()))).toList()));
	}

	/** 읽기도 거친다. 비활성이 된 관리자의 토큰은 만료될 때까지 남아 있다. */
	private <T> Mono<T> as(Function<CurrentActor, T> work) {
		return actors.currentActor().flatMap(actor -> Mono.fromCallable(() -> work.apply(actor)).subscribeOn(Schedulers.boundedElastic()));
	}
}
