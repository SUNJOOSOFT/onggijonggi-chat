package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActorProvider;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * Class Name : ThreadReadController.java
 * Description : 협업방의 안 읽은 메시지 수 조회와 읽음 표시 API(#236). 화면이 자주 되묻는 조회라, 참여자 이름까지 붙이는
 *               방 목록(CollabThreadController)과 나눠 둔다.
 */
@RestController
public class ThreadReadController {
	private final CurrentActorProvider actors;
	private final ThreadReadService reads;

	public ThreadReadController(CurrentActorProvider actors, ThreadReadService reads) {
		this.actors = actors;
		this.reads = reads;
	}

	@GetMapping("/api/collab/threads/unread")
	public Mono<List<UnreadCount>> unread() {
		return actors.currentActor().flatMap(reads::unread);
	}

	@PutMapping("/api/collab/threads/{threadId}/read")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> markRead(@PathVariable UUID threadId, @Valid @RequestBody MarkReadRequest request) {
		return actors.currentActor().flatMap(actor -> reads.markRead(threadId, request.seq(), actor));
	}
}
