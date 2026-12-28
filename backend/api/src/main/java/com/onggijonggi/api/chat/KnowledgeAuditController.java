package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.auth.CurrentActorProvider;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * Class Name : KnowledgeAuditController.java
 * Description : 지식 감사 API(#546). 플랫폼 관리자와 지식 감사자(KNOWLEDGE_AUDITOR)가 들어온다(SecurityConfig). 이 경로 아래에는 읽기와
 *               [확인함], [무결성 검사]만 둔다 — 지식을 고치는 API를 여기 두면 감사자에게도 열린다.
 *               모든 요청이 요청자를 해석한다. 토큰의 역할만으로는 비활성이 된 사람을 막지 못한다.
 */
@RestController
@RequestMapping("/api/platform/knowledge-audit/tenants")
public class KnowledgeAuditController {

	private final CurrentActorProvider actors;
	private final KnowledgeAuditService audits;

	public KnowledgeAuditController(CurrentActorProvider actors, KnowledgeAuditService audits) {
		this.actors = actors;
		this.audits = audits;
	}

	@GetMapping
	public Mono<KnowledgeAuditView.Tenants> tenants() {
		return as(actor -> actors.isPlatformAdmin().flatMap(audits::tenants));
	}

	@GetMapping("/{tenantKey}/options")
	public Mono<KnowledgeAuditView.Options> options(@PathVariable String tenantKey) {
		return as(actor -> audits.options(tenantKey));
	}

	/** attention이면 위험 신호가 있는데 아무도 확인하지 않은 변경만, system이면 시스템 변경까지 돌려준다. */
	@GetMapping("/{tenantKey}/changes")
	public Mono<KnowledgeAuditView.Changes> changes(@PathVariable String tenantKey, @RequestParam(defaultValue = "false") boolean attention,
			@RequestParam(required = false) KnowledgeTargetKind kind, @RequestParam(required = false) UUID nodeId,
			@RequestParam(required = false) UUID actorId, @RequestParam(required = false) Instant from,
			@RequestParam(required = false) Instant to, @RequestParam(defaultValue = "false") boolean system,
			@RequestParam(required = false) Long before) {
		return as(actor -> audits.changes(tenantKey, actor,
				new KnowledgeAuditService.Filter(attention, kind, nodeId, actorId, from, to, system, before)));
	}

	@GetMapping("/{tenantKey}/changes/{seq}/content")
	public Mono<KnowledgeAuditView.Content> content(@PathVariable String tenantKey, @PathVariable long seq) {
		return as(actor -> audits.content(tenantKey, actor, seq));
	}

	@GetMapping("/{tenantKey}/changes/{seq}/versions/{versionId}/original")
	public Mono<ResponseEntity<byte[]>> original(@PathVariable String tenantKey, @PathVariable long seq, @PathVariable UUID versionId) {
		return as(actor -> audits.original(tenantKey, actor, seq, versionId))
				.map(original -> ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
						.header(HttpHeaders.CONTENT_DISPOSITION,
								ContentDisposition.attachment().filename(original.fileName(), StandardCharsets.UTF_8).build().toString())
						.header(HttpHeaders.CACHE_CONTROL, "no-store").header("X-Content-Type-Options", "nosniff").body(original.bytes()));
	}

	@PostMapping("/{tenantKey}/changes/{seq}/review")
	public Mono<KnowledgeAuditView.Change> review(@PathVariable String tenantKey, @PathVariable long seq) {
		return as(actor -> actors.isPlatformAdmin().flatMap(manages -> audits.review(tenantKey, actor, manages, seq)));
	}

	@GetMapping("/{tenantKey}/recheck")
	public Mono<KnowledgeAuditView.Recheck> recheck(@PathVariable String tenantKey) {
		return as(actor -> actors.isPlatformAdmin().flatMap(manages -> audits.recheck(tenantKey, actor, manages)));
	}

	@GetMapping("/{tenantKey}/verification")
	public Mono<KnowledgeAuditView.Verification> verification(@PathVariable String tenantKey) {
		return as(actor -> audits.verification(tenantKey));
	}

	/** 검사는 배경에서 돈다. 화면은 GET으로 끝났는지 본다. */
	@PostMapping("/{tenantKey}/verification")
	@ResponseStatus(HttpStatus.ACCEPTED)
	public Mono<KnowledgeAuditView.Verification> verify(@PathVariable String tenantKey) {
		return as(actor -> audits.verify(tenantKey));
	}

	private <T> Mono<T> as(Function<CurrentActor, Mono<T>> work) {
		return actors.currentActor().flatMap(work);
	}
}
