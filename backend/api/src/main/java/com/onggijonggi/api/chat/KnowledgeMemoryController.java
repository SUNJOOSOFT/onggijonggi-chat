package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.auth.CurrentActorProvider;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.stream.Stream;
import org.springframework.http.HttpStatus;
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
 * Class Name : KnowledgeMemoryController.java
 * Description : 기억 관리 API(#542). `/api/platform/**`이라 PLATFORM_ADMIN만 들어온다(SecurityConfig). 권한 판정(casbin)이 꺼진 배포에서도 쓰므로
 *               프로필을 붙이지 않는다. requestId는 재전송 식별자다. expected로 시작하는 값과 objectionId는 관리자가 보고 있던 것이라, 그사이
 *               달라졌으면 409다. 바꾸는 규칙은 방 API와 함께 ThreadMemoryService에 있다.
 */
@RestController
@RequestMapping("/api/platform/knowledge/tenants/{tenantKey}/memories")
public class KnowledgeMemoryController {

	private final CurrentActorProvider actors;
	private final KnowledgeMemoryService reads;
	private final ThreadMemoryService memories;
	private final AdminNames names;

	public KnowledgeMemoryController(CurrentActorProvider actors, KnowledgeMemoryService reads, ThreadMemoryService memories, AdminNames names) {
		this.actors = actors;
		this.reads = reads;
		this.memories = memories;
		this.names = names;
	}

	/**
	 * fact와 nodeId는 고치거나 옮겨 승인할 때만 있다. withoutReplacing은 대체하려던 기억이 이미 끝난 것을 알고 확정하는 것이다. expectedAgents는 이것이
	 * 생기기 전에 열어 둔 화면에는 없다.
	 */
	public record ApproveRequest(@NotNull UUID requestId, String fact, UUID nodeId, @NotNull Boolean withoutReplacing, Set<@NotNull String> expectedAgents) { }
	public record RejectRequest(@NotNull UUID requestId, @NotNull String reason) { }
	public record ReplaceRequest(@NotNull UUID requestId, @NotNull UUID expectedNodeId, @NotNull String fact, UUID objectionId) { }
	public record CancelRequest(@NotNull UUID requestId, @NotNull UUID expectedNodeId, UUID objectionId) { }
	public record MoveRequest(@NotNull UUID requestId, @NotNull UUID nodeId, @NotNull UUID expectedNodeId) { }
	public record AgentsRequest(@NotNull UUID requestId, @NotNull Set<@NotNull String> expectedAgents, @NotNull Set<@NotNull String> agents) { }
	public record PurgeRequest(@NotNull UUID requestId, @NotNull String expectedStatus) { }

	// ------------------------------------------------------------------ 조회

	@GetMapping
	public Mono<List<KnowledgeMemoriesView.Item>> confirmed(@PathVariable String tenantKey, @RequestParam UUID nodeId) {
		return as(actor -> reads.confirmed(tenantKey, nodeId)).flatMap(this::named);
	}

	@GetMapping("/counts")
	public Mono<KnowledgeMemoriesView.Counts> counts(@PathVariable String tenantKey) {
		return as(actor -> reads.counts(tenantKey));
	}

	@GetMapping("/waiting")
	public Mono<KnowledgeMemoriesView.Waiting> waiting(@PathVariable String tenantKey) {
		return as(actor -> reads.waiting(tenantKey)).flatMap(found -> names(Stream.of(
				found.candidates().stream().map(KnowledgeMemoriesView.Item::userId), found.objections().stream().map(KnowledgeMemoriesView.Objection::userId),
				found.objections().stream().map(each -> each.memory().userId())).flatMap(Function.identity()).toList())
				.map(by -> new KnowledgeMemoriesView.Waiting(named(found.candidates(), by), found.objections().stream().map(each ->
						new KnowledgeMemoriesView.Objection(each.id(), each.memory().withUserName(by.get(each.memory().userId())), each.reason(), each.proposed(),
								each.userId(), by.get(each.userId()), each.createdAt())).toList())));
	}

	@GetMapping("/stale")
	public Mono<List<KnowledgeMemoriesView.Item>> stale(@PathVariable String tenantKey) {
		return as(actor -> reads.stale(tenantKey)).flatMap(this::named);
	}

	@GetMapping("/ended")
	public Mono<List<KnowledgeMemoriesView.Item>> ended(@PathVariable String tenantKey, @RequestParam(required = false) UUID before) {
		return as(actor -> reads.ended(tenantKey, before)).flatMap(this::named);
	}

	@GetMapping("/{memoryId}/source")
	public Mono<KnowledgeMemoriesView.Source> source(@PathVariable String tenantKey, @PathVariable UUID memoryId) {
		return as(actor -> reads.source(tenantKey, memoryId, actor)).flatMap(found -> names(found.messages().stream()
				.map(KnowledgeMemoriesView.Message::userId).toList()).map(by -> new KnowledgeMemoriesView.Source(found.deleted(), found.messages().stream()
						.map(each -> new KnowledgeMemoriesView.Message(each.userId(), nameOf(each.userId(), by), each.agent(), each.content(), each.createdAt(),
								each.origin())).toList(), found.meeting())));
	}

	@GetMapping("/{memoryId}/similar")
	public Mono<KnowledgeMemoriesView.SimilarMemories> similar(@PathVariable String tenantKey, @PathVariable UUID memoryId) {
		return as(actor -> reads.similar(tenantKey, memoryId));
	}

	@GetMapping("/{memoryId}/documents")
	public Mono<KnowledgeMemoriesView.RelatedDocuments> documents(@PathVariable String tenantKey, @PathVariable UUID memoryId) {
		return actors.currentActor().flatMap(actor -> reads.documents(tenantKey, memoryId));
	}

	/** 기억의 등급이 어느 문서에서 왔는지(#545). */
	@GetMapping("/{memoryId}/grounds")
	public Mono<KnowledgeMemoriesView.Grounds> grounds(@PathVariable String tenantKey, @PathVariable UUID memoryId) {
		return as(actor -> reads.grounds(tenantKey, memoryId, actor));
	}

	@GetMapping("/{memoryId}/uses")
	public Mono<KnowledgeMemoriesView.Uses> uses(@PathVariable String tenantKey, @PathVariable UUID memoryId) {
		return as(actor -> reads.uses(tenantKey, memoryId, actor));
	}

	@GetMapping("/{memoryId}/history")
	public Mono<KnowledgeMemoriesView.History> history(@PathVariable String tenantKey, @PathVariable UUID memoryId) {
		return as(actor -> reads.history(tenantKey, memoryId)).flatMap(found -> names(found.events().stream()
				.map(KnowledgeDocumentView.Event::actorUserId).toList()).map(by -> new KnowledgeMemoriesView.History(found.lineage(),
						found.events().stream().map(event -> event.withActorName(nameOf(event.actorUserId(), by))).toList())));
	}

	// ------------------------------------------------------------------ 처리

	@PostMapping("/{memoryId}/approve")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> approve(@PathVariable String tenantKey, @PathVariable UUID memoryId, @Valid @RequestBody ApproveRequest request) {
		return change(tenantKey, (tenant, actor) -> memories.confirm(tenant, memoryId, request.requestId(), actor,
				new ThreadMemoryService.Approval(request.fact(), request.nodeId(), request.withoutReplacing(), request.expectedAgents())));
	}

	@PostMapping("/{memoryId}/reject")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> reject(@PathVariable String tenantKey, @PathVariable UUID memoryId, @Valid @RequestBody RejectRequest request) {
		return change(tenantKey, (tenant, actor) -> memories.reject(tenant, memoryId, request.requestId(), actor, request.reason()));
	}

	@PostMapping("/{memoryId}/replace")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> replace(@PathVariable String tenantKey, @PathVariable UUID memoryId, @Valid @RequestBody ReplaceRequest request) {
		return change(tenantKey, (tenant, actor) -> memories.rewrite(tenant, memoryId, request.requestId(), actor, request.expectedNodeId(),
				request.fact(), request.objectionId()));
	}

	@PostMapping("/{memoryId}/cancel")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> cancel(@PathVariable String tenantKey, @PathVariable UUID memoryId, @Valid @RequestBody CancelRequest request) {
		return change(tenantKey, (tenant, actor) -> memories.withdraw(tenant, memoryId, request.requestId(), actor, request.expectedNodeId(),
				request.objectionId()));
	}

	/** 되돌릴 수 없다. */
	@PostMapping("/{memoryId}/purge")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> purge(@PathVariable String tenantKey, @PathVariable UUID memoryId, @Valid @RequestBody PurgeRequest request) {
		return change(tenantKey, (tenant, actor) -> memories.purge(tenant, memoryId, request.requestId(), actor, request.expectedStatus()));
	}

	@PutMapping("/{memoryId}/node")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> move(@PathVariable String tenantKey, @PathVariable UUID memoryId, @Valid @RequestBody MoveRequest request) {
		return change(tenantKey, (tenant, actor) -> memories.move(tenant, memoryId, request.requestId(), actor, request.expectedNodeId(), request.nodeId()));
	}

	/** 이 기억을 쓰는 전문가를 바꾼다(#617). */
	@PutMapping("/{memoryId}/agents")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> changeAgents(@PathVariable String tenantKey, @PathVariable UUID memoryId, @Valid @RequestBody AgentsRequest request) {
		return change(tenantKey, (tenant, actor) -> memories.changeAgents(tenant, memoryId, request.requestId(), actor, request.expectedAgents(), request.agents()));
	}

	/** 받아들이는 것은 objectionId를 담은 취소나 고치기다. */
	@PostMapping("/objections/{objectionId}/reject")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> rejectObjection(@PathVariable String tenantKey, @PathVariable UUID objectionId, @Valid @RequestBody RejectRequest request) {
		return change(tenantKey, (tenant, actor) -> memories.rejectObjection(tenant, objectionId, request.requestId(), actor, request.reason()));
	}

	// ------------------------------------------------------------------ 공통

	/** 읽기도 거친다. 비활성이 된 관리자의 토큰은 만료될 때까지 남아 있다. */
	private <T> Mono<T> as(Function<CurrentActor, T> work) {
		return actors.currentActor().flatMap(actor -> Mono.fromCallable(() -> work.apply(actor)).subscribeOn(Schedulers.boundedElastic()));
	}

	private Mono<Void> change(String tenantKey, BiConsumer<UUID, CurrentActor> work) {
		return actors.currentActor().flatMap(actor -> Mono.<Void>fromRunnable(() -> work.accept(reads.tenant(tenantKey), actor))
				.subscribeOn(Schedulers.boundedElastic()));
	}

	private Mono<List<KnowledgeMemoriesView.Item>> named(List<KnowledgeMemoriesView.Item> items) {
		return names(items.stream().map(KnowledgeMemoriesView.Item::userId).toList()).map(by -> named(items, by));
	}

	private static List<KnowledgeMemoriesView.Item> named(List<KnowledgeMemoriesView.Item> items, Map<UUID, String> by) {
		return items.stream().map(item -> item.withUserName(by.get(item.userId()))).toList();
	}

	/** 사람이 없으면 null이다. 이름을 찾은 결과가 불변 Map이면 null로 찾을 수 없다. */
	private static String nameOf(UUID user, Map<UUID, String> by) {
		return user == null ? null : by.get(user);
	}

	/** AI가 쓴 글이나 시스템의 변경처럼 사람이 없는 것은 뺀다. */
	private Mono<Map<UUID, String>> names(Collection<UUID> users) {
		return names.ofUsers(users.stream().filter(Objects::nonNull).toList());
	}
}
