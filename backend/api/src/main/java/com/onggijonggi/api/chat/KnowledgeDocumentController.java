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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.util.unit.DataSize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Class Name : KnowledgeDocumentController.java
 * Description : 서류철 관리 API(#536). `/api/platform/**`이라 PLATFORM_ADMIN만 들어온다(SecurityConfig). 권한 판정(casbin)이 꺼진
 *               배포에서도 쓰므로 프로필을 붙이지 않는다. 등록·버전 교체는 파일과 함께 JSON 조각(meta)을 받는다.
 *               requestId는 재전송 식별자이며 사용자 식별자가 아니다. 모든 DB/원본 통신은 boundedElastic에서 실행한다.
 */
@RestController
@RequestMapping("/api/platform/knowledge/tenants/{tenantKey}/documents")
public class KnowledgeDocumentController {

	private final CurrentActorProvider actors;
	private final KnowledgeDocumentService documents;
	private final AdminNames names;
	private final int maxFileBytes;

	public KnowledgeDocumentController(CurrentActorProvider actors, KnowledgeDocumentService documents, AdminNames names,
			@Value("${app.knowledge.max-file-size}") DataSize maxFileSize) {
		this.actors = actors;
		this.documents = documents;
		this.names = names;
		this.maxFileBytes = Math.toIntExact(maxFileSize.toBytes());
	}

	public record RegisterRequest(@NotNull UUID requestId, @NotNull UUID nodeId, @NotNull String title, @NotNull Set<String> agents,
			@NotNull Grade grade) { }
	public record ReplaceRequest(@NotNull UUID requestId) { }
	public record AgentsRequest(@NotNull UUID requestId, @NotNull Set<String> agents) { }
	/** versionId와 expected로 시작하는 셋은 화면이 보고 있던 값이다(KnowledgeDocumentView.Grading). */
	public record GradeRequest(@NotNull UUID requestId, @NotNull Grade grade, UUID versionId, @NotNull String expected, Grade expectedPicked,
			String expectedJudged, String reason) { }
	public record MoveRequest(@NotNull UUID requestId, @NotNull UUID nodeId) { }

	@GetMapping
	public Mono<List<KnowledgeDocumentView>> list(@PathVariable String tenantKey, @RequestParam UUID nodeId) {
		return as(actor -> documents.list(tenantKey, nodeId));
	}

	@PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	@ResponseStatus(HttpStatus.CREATED)
	public Mono<KnowledgeDocumentView> register(@PathVariable String tenantKey, @Valid @RequestPart("meta") RegisterRequest meta,
			@RequestPart("file") FilePart file) {
		return bytes(file).flatMap(content -> as(actor -> documents.register(tenantKey, actor, meta.requestId(), meta.nodeId(), meta.title(),
				meta.agents(), meta.grade(), file.filename(), content)));
	}

	@PostMapping(path = "/{documentId}/versions", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	@ResponseStatus(HttpStatus.CREATED)
	public Mono<KnowledgeDocumentView> replace(@PathVariable String tenantKey, @PathVariable UUID documentId,
			@Valid @RequestPart("meta") ReplaceRequest meta, @RequestPart("file") FilePart file) {
		return bytes(file).flatMap(content -> as(actor -> documents.replace(tenantKey, documentId, actor, meta.requestId(), file.filename(), content)));
	}

	@PostMapping("/{documentId}/versions/{versionId}/reprocess")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> reprocess(@PathVariable String tenantKey, @PathVariable UUID documentId, @PathVariable UUID versionId) {
		return actors.currentActor().flatMap(actor -> Mono.<Void>fromRunnable(() -> documents.reprocess(tenantKey, documentId, versionId))
				.subscribeOn(Schedulers.boundedElastic()));
	}

	@PutMapping("/{documentId}/agents")
	public Mono<KnowledgeDocumentView> changeAgents(@PathVariable String tenantKey, @PathVariable UUID documentId,
			@Valid @RequestBody AgentsRequest request) {
		return as(actor -> documents.changeAgents(tenantKey, documentId, actor, request.requestId(), request.agents()));
	}

	@PutMapping("/{documentId}/grade")
	public Mono<KnowledgeDocumentView> changeGrade(@PathVariable String tenantKey, @PathVariable UUID documentId,
			@Valid @RequestBody GradeRequest request) {
		var change = new KnowledgeGradeChange(request.requestId(), request.grade(),
				request.versionId() == null ? null : request.versionId().toString(), request.expected(),
				request.expectedPicked(), request.expectedJudged(), request.reason());
		return as(actor -> documents.changeGrade(tenantKey, documentId, actor, change));
	}

	@PutMapping("/{documentId}/node")
	public Mono<KnowledgeDocumentView> move(@PathVariable String tenantKey, @PathVariable UUID documentId, @Valid @RequestBody MoveRequest request) {
		return as(actor -> documents.move(tenantKey, documentId, actor, request.requestId(), request.nodeId()));
	}

	@DeleteMapping("/{documentId}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public Mono<Void> delete(@PathVariable String tenantKey, @PathVariable UUID documentId, @RequestParam UUID requestId) {
		return actors.currentActor().flatMap(actor -> Mono.<Void>fromRunnable(() -> documents.delete(tenantKey, documentId, actor, requestId))
				.subscribeOn(Schedulers.boundedElastic()));
	}

	@GetMapping("/{documentId}/versions")
	public Mono<List<KnowledgeDocumentView.Version>> versions(@PathVariable String tenantKey, @PathVariable UUID documentId) {
		return as(actor -> documents.versions(tenantKey, documentId))
				.flatMap(versions -> names.ofUsers(versions.stream().map(KnowledgeDocumentView.Version::userId).toList())
						.map(found -> versions.stream().map(version -> version.withUserName(found.get(version.userId()))).toList()));
	}

	@GetMapping("/{documentId}/history")
	public Mono<List<KnowledgeDocumentView.Event>> history(@PathVariable String tenantKey, @PathVariable UUID documentId) {
		return as(actor -> documents.history(tenantKey, documentId))
				.flatMap(events -> names.ofUsers(events.stream().map(KnowledgeDocumentView.Event::actorUserId).filter(Objects::nonNull).toList())
						.map(found -> events.stream().map(event -> event.actorUserId() == null ? event : event.withActorName(found.get(event.actorUserId()))).toList()));
	}

	/** 읽기도 이 길로 한다. 요청자를 해석할 때 비활성 계정이 거절된다 — 토큰의 역할만으로는 비활성이 된 관리자를 막지 못한다. */
	private <T> Mono<T> as(Function<CurrentActor, T> work) {
		return actors.currentActor().flatMap(actor -> Mono.fromCallable(() -> work.apply(actor)).subscribeOn(Schedulers.boundedElastic()));
	}

	private Mono<byte[]> bytes(FilePart file) {
		return DataBufferUtils.join(file.content(), maxFileBytes)
				.map(buffer -> {
					try {
						byte[] bytes = new byte[buffer.readableByteCount()];
						buffer.read(bytes);
						return bytes;
					} finally { DataBufferUtils.release(buffer); }
				})
				.switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST)))
				.onErrorMap(DataBufferLimitException.class, error -> ThreadDocumentException.tooLarge());
	}
}
