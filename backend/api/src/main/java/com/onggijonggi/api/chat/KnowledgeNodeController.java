package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActorProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Class Name : KnowledgeNodeController.java
 * Description : 전문가 지식 관리 화면(#538)이 서류철과 스킬을 붙일 노드를 고르는 트리 조회. `/api/platform/**`이라 PLATFORM_ADMIN만 들어온다
 *               (SecurityConfig). 권한 관리의 트리 조회(WorkspaceManagementQueryController)는 casbin 프로필에만 있어, 권한 판정이 꺼진
 *               배포에서도 쓰도록 프로필 없이 따로 둔다. 비활성이 된 관리자가 읽지 못하게 요청자를 해석한다.
 */
@RestController
@RequestMapping("/api/platform/knowledge/tenants/{tenantKey}/nodes")
public class KnowledgeNodeController {

	private final CurrentActorProvider actors;
	private final KnowledgeDocumentService documents;

	public KnowledgeNodeController(CurrentActorProvider actors, KnowledgeDocumentService documents) {
		this.actors = actors;
		this.documents = documents;
	}

	@GetMapping
	public Mono<KnowledgeNodesView> nodes(@PathVariable String tenantKey) {
		return actors.currentActor().flatMap(actor -> Mono.fromCallable(() -> documents.nodes(tenantKey)).subscribeOn(Schedulers.boundedElastic()));
	}
}
