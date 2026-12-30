package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActorProvider;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Class Name : ThreadMemoryController.java
 * Description : 방에서 남긴 기억의 API(#541). 저장은 AI 도구(SaveMemoryTool)로 하고, 여기서는 그 도구가 사람에게 넘긴 고르기(#617)와 취소, 출처 조회,
 *               방 기억 목록, 틀렸다고 알리기(#542)를 받는다. 관리 화면의 API는 KnowledgeMemoryController다.
 */
@RestController
public class ThreadMemoryController {

	private final CurrentActorProvider actors;
	private final ThreadMemoryService memories;
	private final RankedDisplayNames names;

	public ThreadMemoryController(CurrentActorProvider actors, ThreadMemoryService memories, RankedDisplayNames names) {
		this.actors = actors;
		this.memories = memories;
		this.names = names;
	}

	/** requestId는 재전송 식별자다. expectedStatus는 화면이 보고 있던 상태다. 그사이 달라졌으면 409다. */
	public record CancelRequest(@NotNull UUID requestId, @NotNull String expectedStatus) {
	}

	/** fact가 없으면 취소하고, 있으면 그 문장으로 대체한다. expectedStatus는 취소와 같고, expectedNodeId도 보고 있던 노드다. */
	public record CorrectRequest(@NotNull UUID requestId, @NotNull String expectedStatus, @NotNull UUID expectedNodeId, String fact) {
	}

	/** fact는 고칠 문장이다. 적지 않아도 된다. */
	public record ObjectRequest(@NotNull UUID requestId, @NotNull String reason, String fact) {
	}

	/** agents로 바꾼다. expectedAgents는 화면이 보고 있던 전문가다. 그사이 달라졌으면 409다. */
	public record AgentsRequest(@NotNull UUID requestId, @NotNull Set<@NotNull String> expectedAgents, @NotNull Set<@NotNull String> agents) {
	}

	/** 답변 아래에서 고른 것(#617). ordinal은 그 답변의 몇 번째 문장인가이고, memoryId는 함께 쓰거나 바꿀 기억이다. 따로 남기면 없다. */
	public record ChoiceRequest(@NotNull Integer ordinal, @NotNull ThreadMemoryService.Choice choice, UUID memoryId) {
	}

	/** @param memory 새로 저장했거나 승인을 요청한 기억. 있던 기억을 바로 함께 쓰게 됐으면 null이다 */
	public record ChoiceResult(MemoryView memory) {
	}

	/** 저장을 부탁한 사람이 비슷한 기억을 함께 쓸지, 바꿀지, 따로 남길지 고른다(#617). 같은 것을 다시 고르면 앞 결과를 돌려준다. */
	@PostMapping("/api/threads/{threadId}/messages/{messageId}/memory-choice")
	public Mono<ChoiceResult> choose(@PathVariable UUID threadId, @PathVariable UUID messageId, @Valid @RequestBody ChoiceRequest request) {
		return actors.currentActor().flatMap(actor -> Mono.fromCallable(() -> new ChoiceResult(memories.choose(threadId, messageId, request.ordinal(),
				request.choice(), request.memoryId(), actor))).subscribeOn(Schedulers.boundedElastic()));
	}

	@PostMapping("/api/threads/{threadId}/memories/{memoryId}/cancel")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> cancel(@PathVariable UUID threadId, @PathVariable UUID memoryId, @Valid @RequestBody CancelRequest request) {
		return actors.currentActor().flatMap(actor -> Mono.fromRunnable(() -> memories.cancel(threadId, memoryId, request.requestId(), actor,
				request.expectedStatus()))
				.subscribeOn(Schedulers.boundedElastic())).then();
	}

	/** 이 방에서 쓰이는 기억과 내가 남긴 요청(#542). */
	@GetMapping("/api/threads/{threadId}/memories")
	public Mono<RoomMemoriesView> list(@PathVariable UUID threadId) {
		return actors.currentActor().flatMap(actor -> Mono.fromCallable(() -> memories.inRoom(threadId, actor)).subscribeOn(Schedulers.boundedElastic()));
	}

	/** 노드의 관리자가 틀린 기억을 바로 거두거나 고친다(#542). */
	@PostMapping("/api/threads/{threadId}/memories/{memoryId}/correct")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> correct(@PathVariable UUID threadId, @PathVariable UUID memoryId, @Valid @RequestBody CorrectRequest request) {
		return actors.currentActor().flatMap(actor -> Mono.<Void>fromRunnable(() -> memories.correct(threadId, memoryId, request.requestId(), actor,
				request.expectedStatus(), request.expectedNodeId(), request.fact())).subscribeOn(Schedulers.boundedElastic()));
	}

	/** 이 기억을 쓰는 전문가를 바꾼다(#617). 확정된 기억은 노드의 관리자, 승인을 기다리는 기억은 저장한 사람도 바꾼다. */
	@PutMapping("/api/threads/{threadId}/memories/{memoryId}/agents")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> changeAgents(@PathVariable UUID threadId, @PathVariable UUID memoryId, @Valid @RequestBody AgentsRequest request) {
		return actors.currentActor().flatMap(actor -> Mono.<Void>fromRunnable(() -> memories.changeRoomAgents(threadId, memoryId, request.requestId(), actor,
				request.expectedAgents(), request.agents())).subscribeOn(Schedulers.boundedElastic()));
	}

	/** 참여자가 틀렸다고 알린다(#542). 회사 관리자가 처리할 때까지 기억은 그대로 쓰인다. */
	@PostMapping("/api/threads/{threadId}/memories/{memoryId}/objections")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> object(@PathVariable UUID threadId, @PathVariable UUID memoryId, @Valid @RequestBody ObjectRequest request) {
		return actors.currentActor().flatMap(actor -> Mono.<Void>fromRunnable(() -> memories.object(threadId, memoryId, request.requestId(), actor,
				request.reason(), request.fact())).subscribeOn(Schedulers.boundedElastic()));
	}

	/** 지금 보는 방에서 쓰이는 기억을 누가 어느 방에서 남겼는지. */
	@GetMapping("/api/threads/{threadId}/memories/{memoryId}/source")
	public Mono<MemorySource> source(@PathVariable UUID threadId, @PathVariable UUID memoryId) {
		return actors.currentActor().flatMap(actor -> Mono.fromCallable(() -> memories.origin(threadId, memoryId, actor))
				.subscribeOn(Schedulers.boundedElastic()))
				.flatMap(origin -> names.displayName(origin.saver())
						.map(name -> new MemorySource(name.orElse(null), origin.roomState(), origin.thread(), origin.title())));
	}
}
