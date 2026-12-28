package com.onggijonggi.api.rag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.chat.Agent;
import com.onggijonggi.api.chat.KnowledgeScope;
import com.onggijonggi.api.chat.KnowledgeScopeService;
import com.onggijonggi.common.document.Grade;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.scheduler.Schedulers;

/**
 * Class Name : KnowledgeSearchTest.java
 * Description : 서류철 검색(#537)의 흐름 — 임베딩 모델이 다른 서류철만 빼는 것, 범위 밖 조각을 버리는 것, 장애와 근거 없음의 구분.
 *               범위 조회와 실제 색인 검색은 KnowledgeSearchIntegrationTest가 본다.
 */
class KnowledgeSearchTest {

	private final UUID tenant = UUID.randomUUID();
	private final UUID room = UUID.randomUUID();
	private final CurrentActor actor = new CurrentActor(UUID.randomUUID(), "s", "s");
	private final KnowledgeScopeService scopes = mock(KnowledgeScopeService.class);
	private final QueryEmbedder embedder = mock(QueryEmbedder.class);
	private final ChunkSearcher searcher = mock(ChunkSearcher.class);
	private final KnowledgeSearch search = new KnowledgeSearch(scopes, embedder, searcher, Schedulers.immediate());

	@BeforeEach void setUp() {
		when(embedder.configured()).thenReturn(true);
		when(embedder.model()).thenReturn("bge-m3");
		when(embedder.dimensions()).thenReturn(3);
		when(embedder.embed(anyString())).thenReturn(new float[] {1, 0, 0});
	}

	@Test
	void onlyDocumentsOfAnotherEmbeddingModelAreLeftOut() {
		var usable = target("bge-m3", 3);
		scope(usable, target("old-model", 3), target("bge-m3", 1024));
		when(searcher.search(any(KnowledgeScope.class), any(), any())).thenReturn(List.of(hit(usable, usable.version(), 2)));

		KnowledgeSearch.Result result = search("예산");

		assertThat(result.status()).isEqualTo(SearchResult.Status.FOUND);
		assertThat(result.found()).singleElement().satisfies(found -> assertThat(found.document()).isEqualTo(usable));
		ArgumentCaptor<KnowledgeScope> searched = ArgumentCaptor.forClass(KnowledgeScope.class);
		verify(searcher).search(searched.capture(), eq("예산"), any());
		assertThat(searched.getValue()).isEqualTo(new KnowledgeScope(tenant, List.of(usable)));
	}

	@Test
	void whenNoDocumentOfTheCurrentModelIsLeftTheSearchIsUnavailable() {
		scope(target("old-model", 3));

		assertThat(search("예산")).isEqualTo(new KnowledgeSearch.Result(SearchResult.Status.UNAVAILABLE, SearchResult.Reason.MODEL_MISMATCH, List.of()));
		verify(embedder, never()).embed(any());
		verifyNoInteractions(searcher);
	}

	/** 색인이 범위 밖 문서나 앞 버전·앞 회차의 조각을 돌려줘도 내보내지 않는다. */
	@Test
	void chunksOutsideTheScopeAreDropped() {
		var target = target("bge-m3", 3);
		scope(target);
		when(searcher.search(any(KnowledgeScope.class), any(), any())).thenReturn(List.of(hit(target, UUID.randomUUID(), 2),
				hit(target, target.version(), 1), hit(target("bge-m3", 3), target.version(), 2)));

		assertThat(search("예산")).isEqualTo(new KnowledgeSearch.Result(SearchResult.Status.NO_EVIDENCE, SearchResult.Reason.NO_MATCH, List.of()));
	}

	/** 색인을 잃은 뒤 ETL이 빈 색인을 다시 만들면 결과 0건이 온다. 조각이 하나도 없을 때만 확인하지 못했다고 한다. */
	@Test
	void noHitsFromAnEmptyIndexIsUnavailableNotNoEvidence() {
		scope(target("bge-m3", 3), target("old-model", 3));
		when(searcher.search(any(KnowledgeScope.class), any(), any())).thenReturn(List.of());

		assertThat(search("예산")).isEqualTo(new KnowledgeSearch.Result(SearchResult.Status.UNAVAILABLE, SearchResult.Reason.BACKEND_ERROR, List.of()));
		when(searcher.indexed(argThat(scope -> scope.targets().size() == 1))).thenReturn(true);
		assertThat(search("예산").status()).isEqualTo(SearchResult.Status.NO_EVIDENCE);
	}

	/** 목록을 보여 준 뒤 서류철이 모두 지워졌으면 장애가 아니라 근거 없음이다. */
	@Test
	void anEmptyScopeIsNoEvidenceWithoutExternalCalls() {
		scope();

		assertThat(search("예산").status()).isEqualTo(SearchResult.Status.NO_EVIDENCE);
		verifyNoInteractions(embedder, searcher);
	}

	@Test
	void outagesAndAFullQueueAreUnavailable() {
		scope(target("bge-m3", 3));
		when(searcher.search(any(KnowledgeScope.class), any(), any()))
				.thenThrow(new RagUnavailableException(SearchResult.Reason.BACKEND_ERROR, "색인 없음"));
		assertThat(search("예산").reason()).isEqualTo(SearchResult.Reason.BACKEND_ERROR);

		when(embedder.configured()).thenReturn(false);
		assertThat(search("예산")).isEqualTo(new KnowledgeSearch.Result(SearchResult.Status.UNAVAILABLE, SearchResult.Reason.NOT_CONFIGURED, List.of()));

		var full = new KnowledgeSearch(scopes, embedder, searcher,
				Schedulers.fromExecutor(task -> { throw new RejectedExecutionException("full"); }));
		assertThat(full.search(room, actor, Agent.SOL, "예산").block())
				.isEqualTo(new KnowledgeSearch.Result(SearchResult.Status.UNAVAILABLE, SearchResult.Reason.OVERLOADED, List.of()));
		assertThat(full.available(room, actor, Agent.SOL).block()).as("목록은 검색 대기열과 무관하다").hasSize(1);
	}

	private KnowledgeSearch.Result search(String question) {
		return search.search(room, actor, Agent.SOL, question).block();
	}

	private void scope(KnowledgeScope.Target... targets) {
		when(scopes.scope(room, actor, Agent.SOL)).thenReturn(new KnowledgeScope(tenant, List.of(targets)));
	}

	/** 현재 회차는 2다. */
	private static KnowledgeScope.Target target(String model, int dimensions) {
		return new KnowledgeScope.Target(UUID.randomUUID(), UUID.randomUUID(), 1, "예산 규정", "재무팀", null, 2, model, dimensions, Grade.NORMAL);
	}

	private static ChunkSearcher.Hit hit(KnowledgeScope.Target target, UUID version, int runSeq) {
		return new ChunkSearcher.Hit("c", target.document().toString(), version.toString(), runSeq, 1, "page=1", "본문", 0.9, null);
	}
}
