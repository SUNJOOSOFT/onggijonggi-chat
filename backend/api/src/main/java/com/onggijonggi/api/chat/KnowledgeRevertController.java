package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActorProvider;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Class Name : KnowledgeRevertController.java
 * Description : 지식 변경을 되돌리는 API(#546). 지식 감사 화면에서 부르지만 감사 경로 아래에 두지 않는다. 그 경로는 지식 감사자에게도 열려
 *               있고, 여기는 PLATFORM_ADMIN만 들어온다(SecurityConfig). requestId는 재전송 식별자다.
 */
@RestController
@RequestMapping("/api/platform/knowledge/tenants/{tenantKey}/changes")
public class KnowledgeRevertController {

	private final CurrentActorProvider actors;
	private final KnowledgeRevertService reverts;

	KnowledgeRevertController(CurrentActorProvider actors, KnowledgeRevertService reverts) {
		this.actors = actors;
		this.reverts = reverts;
	}

	public record RevertRequest(@NotNull UUID requestId, String reason) { }

	@PostMapping("/{seq}/revert")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> revert(@PathVariable String tenantKey, @PathVariable long seq, @Valid @RequestBody RevertRequest request) {
		return actors.currentActor().flatMap(actor -> Mono
				.<Void>fromRunnable(() -> reverts.revert(tenantKey, actor, seq, request.requestId(), request.reason()))
				.subscribeOn(Schedulers.boundedElastic()));
	}
}
