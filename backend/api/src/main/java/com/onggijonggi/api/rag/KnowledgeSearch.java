package com.onggijonggi.api.rag;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.chat.Agent;
import com.onggijonggi.api.chat.KnowledgeScope;
import com.onggijonggi.api.chat.KnowledgeScopeService;
import java.text.Normalizer;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * Class Name : KnowledgeSearch.java
 * Description : 서류철 검색(#537)의 흐름. 방 문서 검색(ThreadDocumentSearch)과 같은 설정·실행 스레드를 쓴다. 다른 점은 셋이다.
 *               검색 문장은 모델이 독립된 문장으로 쓴 것이거나 관련된 기억이 있는 턴의 질문 그대로(#541)이고, 다시 쓰지 않는다. 임베딩 모델이 지금 설정과 다른 문서는 그 문서만 뺀다 —
 *               서류철 하나 때문에 여러 방의 검색이 멈추지 않게 한다. 결과에는 어느 노드의 몇 번째 버전인지가 함께 있다.
 */
@Service
public class KnowledgeSearch {

	/** 찾은 조각과 그 조각이 나온 서류철. */
	public record Found(ChunkSearcher.Hit chunk, KnowledgeScope.Target document) { }

	/** reason은 FOUND면 null이다. */
	public record Result(SearchResult.Status status, SearchResult.Reason reason, List<Found> found) { }

	private static final Logger log = LoggerFactory.getLogger(KnowledgeSearch.class);

	private final KnowledgeScopeService scopes;
	private final QueryEmbedder embedder;
	private final ChunkSearcher searcher;
	private final Scheduler scheduler;

	public KnowledgeSearch(KnowledgeScopeService scopes, QueryEmbedder embedder, ChunkSearcher searcher,
			@Qualifier("ragSearchScheduler") Scheduler scheduler) {
		this.scopes = scopes;
		this.embedder = embedder;
		this.searcher = searcher;
		this.scheduler = scheduler;
	}

	/** 이 방에서 이 전문가가 지금 쓸 수 있는 서류철. DB만 읽는다. */
	public Mono<List<KnowledgeScope.Target>> available(UUID thread, CurrentActor actor, Agent agent) {
		return Mono.fromCallable(() -> scopes.scope(thread, actor, agent).targets()).subscribeOn(Schedulers.boundedElastic());
	}

	/** 범위는 부를 때마다 다시 읽는다 — 턴이 시작된 뒤 지워지거나 바뀐 서류철을 쓰지 않는다. */
	public Mono<Result> search(UUID thread, CurrentActor actor, Agent agent, String question) {
		return search("thread=" + thread, () -> scopes.scope(thread, actor, agent), question);
	}

	/** 방 없이 노드에서 볼 수 있는 서류철에서 찾는다. 관리 화면만 쓴다(#542). */
	public Mono<Result> searchFrom(UUID tenant, UUID node, List<String> marks, String question) {
		return search("node=" + node, () -> scopes.scope(tenant, node, marks), question);
	}

	private Mono<Result> search(String where, Callable<KnowledgeScope> range, String question) {
		return Mono.fromCallable(range)
				.subscribeOn(Schedulers.boundedElastic())
				.flatMap(scope -> Mono.fromCallable(() -> run(where, scope, question))
						.subscribeOn(scheduler)
						.onErrorResume(RejectedExecutionException.class, full -> {
							log.warn("서류철 검색 대기열이 가득 찼다: {}", where);
							return Mono.just(unavailable(SearchResult.Reason.OVERLOADED));
						}));
	}

	private Result run(String where, KnowledgeScope scope, String question) {
		if (scope.targets().isEmpty()) return new Result(SearchResult.Status.NO_EVIDENCE, SearchResult.Reason.NO_MATCH, List.of());
		try {
			if (!embedder.configured()) throw new RagUnavailableException(SearchResult.Reason.NOT_CONFIGURED, "임베딩 주소(app.rag.embedding.url)가 비어 있다");
			Map<Boolean, List<KnowledgeScope.Target>> byModel = scope.targets().stream().collect(Collectors.partitioningBy(
					target -> embedder.model().equals(target.embeddingModel()) && embedder.dimensions() == target.dimensions()));
			if (!byModel.get(false).isEmpty())
				log.warn("임베딩 모델이 검색 설정({}/{})과 다른 서류철을 뺀다 — 다시 처리해야 한다: {}", embedder.model(), embedder.dimensions(),
						byModel.get(false).stream().map(target -> target.document() + "=" + target.embeddingModel() + "/" + target.dimensions()).toList());
			if (byModel.get(true).isEmpty())
				throw new RagUnavailableException(SearchResult.Reason.MODEL_MISMATCH, "검색할 수 있는 서류철이 남지 않았다");
			String query = Normalizer.normalize(question, Normalizer.Form.NFC);
			KnowledgeScope usable = new KnowledgeScope(scope.tenant(), byModel.get(true));
			List<ChunkSearcher.Hit> hits = searcher.search(usable, query, embedder.embed(query));
			// 색인을 잃으면 ETL이 빈 색인을 다시 만들고, 서류철은 관리자가 다시 처리할 때까지 채워지지 않는다. 그동안 근거가 없다고 말하지 않는다.
			if (hits.isEmpty() && !searcher.indexed(usable))
				throw new RagUnavailableException("서류철 색인이 비어 있다 — 서류철을 다시 처리해야 한다");
			Map<String, KnowledgeScope.Target> byId = byModel.get(true).stream()
					.collect(Collectors.toMap(target -> target.document().toString(), Function.identity()));
			// 검색 조건에 이미 걸려 있지만, 범위 밖 조각이 응답에 섞여도 내보내지 않게 한 번 더 대조한다.
			List<Found> found = hits.stream().filter(hit -> {
				KnowledgeScope.Target target = byId.get(hit.document());
				return target != null && target.version().toString().equals(hit.version()) && target.runSeq() == hit.runSeq();
			}).map(hit -> new Found(hit, byId.get(hit.document()))).toList();
			return found.isEmpty() ? new Result(SearchResult.Status.NO_EVIDENCE, SearchResult.Reason.NO_MATCH, List.of())
					: new Result(SearchResult.Status.FOUND, null, found);
		} catch (RagUnavailableException unavailable) {
			log.warn("서류철 검색을 끝내지 못했다: {} reason={} {}", where, unavailable.reason(), unavailable.getMessage(),
					unavailable.getCause());
			return unavailable(unavailable.reason());
		}
	}

	private static Result unavailable(SearchResult.Reason reason) {
		return new Result(SearchResult.Status.UNAVAILABLE, reason, List.of());
	}
}
