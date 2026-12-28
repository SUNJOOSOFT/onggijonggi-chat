package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActorProvider;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Class Name : ThreadMemoryController.java
 * Description : 방에서 남긴 기억의 API(#541). 저장은 AI 도구(SaveMemoryTool)로만 하고, 여기서는 취소와, 답변에 쓰인 기억의 출처 조회를 받는다.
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

	/** requestId는 재전송 식별자다. */
	public record CancelRequest(@NotNull UUID requestId) {
	}

	@PostMapping("/api/threads/{threadId}/memories/{memoryId}/cancel")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> cancel(@PathVariable UUID threadId, @PathVariable UUID memoryId, @Valid @RequestBody CancelRequest request) {
		return actors.currentActor().flatMap(actor -> Mono.fromRunnable(() -> memories.cancel(threadId, memoryId, request.requestId(), actor))
				.subscribeOn(Schedulers.boundedElastic())).then();
	}

	/** 지금 보는 방의 답변에 쓰인 기억을 누가 어느 방에서 남겼는지. */
	@GetMapping("/api/threads/{threadId}/memories/{memoryId}/source")
	public Mono<MemorySource> source(@PathVariable UUID threadId, @PathVariable UUID memoryId) {
		return actors.currentActor().flatMap(actor -> Mono.fromCallable(() -> memories.origin(threadId, memoryId, actor))
				.subscribeOn(Schedulers.boundedElastic()))
				.flatMap(origin -> names.displayName(origin.saver())
						.map(name -> new MemorySource(name.orElse(null), origin.roomState(), origin.thread(), origin.title())));
	}
}
