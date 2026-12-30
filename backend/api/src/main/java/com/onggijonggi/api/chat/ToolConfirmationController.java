package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActorProvider;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * Class Name : ToolConfirmationController.java
 * Description : AI 도구 실행 전 확인에 요청자가 답하는 API(이슈 #435). 확인 요청은 tool.confirmation 프레임으로 온다.
 *               결정은 메모리의 기다림을 풀 뿐 DB를 쓰지 않는다. 요청자가 아니면 403, 이미 끝났거나 없는 확인이면 404다.
 */
@RestController
public class ToolConfirmationController {

	private final CurrentActorProvider actors;
	private final ToolConfirmations confirmations;

	public ToolConfirmationController(CurrentActorProvider actors, ToolConfirmations confirmations) {
		this.actors = actors;
		this.confirmations = confirmations;
	}

	public record DecisionRequest(@NotNull Boolean confirmed) { }

	@PutMapping("/api/threads/{threadId}/tool-confirmations/{confirmationId}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> decide(@PathVariable UUID threadId, @PathVariable UUID confirmationId,
			@Valid @RequestBody DecisionRequest request) {
		return actors.currentActor()
				.doOnNext(actor -> confirmations.decide(threadId, confirmationId, actor.subject(), request.confirmed()))
				.then();
	}
}
