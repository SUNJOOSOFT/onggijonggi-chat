package com.onggijonggi.api.rag;

import com.onggijonggi.common.document.ChunkIndexContract;
import com.onggijonggi.common.document.MemoryIndexContract;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.StreamSupport;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : MemorySearcher.java
 * Description : 저장하려는 기억과 뜻이 비슷한 기억을 벡터로 찾고, 질문과 관련된 기억을 방 문서 검색(ChunkSearcher)과 같은 방식으로 찾는다(#541).
 *               색인에는 노드·전문가·상태가 없으므로 부르는 쪽이 DB에서 고른 id 안에서만 찾는다. 블로킹 호출이고, 실패하면
 *               RagUnavailableException이다.
 */
@Component
public class MemorySearcher {

	/** 질문과 관련된 기억 하나. score는 코사인 유사도다. */
	public record Relevant(UUID id, double score) {
	}

	/** 한 번에 돌려주는 수. 사용자에게 어느 것을 대체할지 묻는 데 쓰므로 많을 필요가 없다. */
	private static final int LIMIT = 3;
	/** 답변 하나에 넣는 기억 수. */
	private static final int RELEVANT_LIMIT = 5;
	/** 낱말로만 걸린 기억도 이 유사도는 넘어야 쓴다. 짧은 질문은 "기준"처럼 흔한 낱말과 "이다"만 겹쳐도 걸린다. */
	private static final double KEYWORD_FLOOR = 0.45;

	private final QueryEmbedder embedder;
	private final RagProperties properties;
	private final double threshold;
	private final double relevance;
	private final WebClient client;
	private final ObjectMapper json;

	public MemorySearcher(QueryEmbedder embedder, RagProperties properties, WebClient.Builder builder, ObjectMapper json,
			@Value("${app.memory.similarity-threshold:0.75}") double threshold,
			@Value("${app.memory.recall.min-similarity:0.55}") double relevance) {
		this.embedder = embedder;
		this.properties = properties;
		this.threshold = threshold;
		this.relevance = relevance;
		this.client = builder.clone().baseUrl(properties.elasticsearch().url()).build();
		this.json = json;
	}

	/** 기억을 찾을 수 있는 배포인가. 아니면 저장해도 답변에 쓰일 수 없다. */
	public boolean configured() {
		return embedder.configured() && !properties.elasticsearch().url().isBlank();
	}

	/** 색인된 벡터와 비교할 수 있는 임베딩 모델. */
	public String model() {
		return embedder.model();
	}

	/** ids 가운데 fact와 코사인 유사도가 기준 이상인 것을 가까운 순서로. */
	public List<UUID> similar(UUID tenant, Collection<UUID> ids, String fact) {
		if (ids.isEmpty()) return List.of();
		return hits(post("/" + MemoryIndexContract.ALIAS + "/_search", MediaType.APPLICATION_JSON,
				nearest(tenant, ids, fact, LIMIT, threshold))).stream().map(MemorySearcher::id).toList();
	}

	/**
	 * ids 가운데 질문과 관련된 것을 관련도 순서로 다섯까지. 뜻이 기준을 넘거나, 낱말이 들어맞고 뜻이
	 * KEYWORD_FLOOR를 넘으면 고르고 순위(RRF)로 합친다. 한쪽이라도 끝나지 않으면
	 * 장애다 — 반만 본 결과를 "관련된 기억 없음"으로 읽지 않는다.
	 */
	public List<Relevant> relevant(UUID tenant, Collection<UUID> ids, String question) {
		if (ids.isEmpty()) return List.of();
		RagProperties.Search search = properties.search();
		Map<String, Object> keyword = Map.of("size", search.candidates(), "_source", false, "query", Map.of("bool", Map.of(
				"must", List.of(Map.of("match", Map.of(MemoryIndexContract.FACT,
						Map.of("query", question, "minimum_should_match", search.keywordMinimumShouldMatch())))),
				"filter", scope(tenant, ids))));
		String head = json.writeValueAsString(Map.of("index", MemoryIndexContract.ALIAS));
		String lines = String.join("\n", head, json.writeValueAsString(nearest(tenant, ids, question, search.candidates(), Math.min(relevance, KEYWORD_FLOOR))), head,
				json.writeValueAsString(keyword), "");
		JsonNode responses = post("/_msearch", MediaType.parseMediaType("application/x-ndjson"), lines).path("responses");
		if (responses.size() != 2) throw new RagUnavailableException("기억 검색이 끝나지 않았다");
		// kNN _score는 (1+코사인)/2다. 뜻이 가까운 순서다.
		Map<UUID, Double> cosines = new LinkedHashMap<>();
		hits(responses.get(0)).forEach(hit -> cosines.put(id(hit), Math.max(-1, Math.min(1, 2 * hit.path("_score").asDouble() - 1))));
		List<UUID> semantic = cosines.keySet().stream().filter(id -> cosines.get(id) >= relevance).toList();
		List<UUID> words = hits(responses.get(1)).stream().map(MemorySearcher::id).filter(cosines::containsKey).toList();

		Map<UUID, Double> ranks = new LinkedHashMap<>();
		for (List<UUID> channel : List.of(semantic, words))
			for (int rank = 0; rank < channel.size(); rank++) ranks.merge(channel.get(rank), 1.0 / (search.rrfK() + rank + 1), Double::sum);
		return ranks.entrySet().stream().sorted(Map.Entry.comparingByValue(Comparator.reverseOrder())).limit(RELEVANT_LIMIT)
				.map(found -> new Relevant(found.getKey(), cosines.get(found.getKey()))).toList();
	}

	private Map<String, Object> nearest(UUID tenant, Collection<UUID> ids, String text, int limit, double similarity) {
		List<Object> filter = new ArrayList<>(scope(tenant, ids));
		filter.add(Map.of("term", Map.of(ChunkIndexContract.EMB_MDL, embedder.model())));
		return Map.of("size", limit, "_source", false, "knn", Map.of("field", ChunkIndexContract.EMB, "query_vector", embedder.embed(text), "k", limit,
				"num_candidates", Math.max(properties.search().numCandidates(), limit), "similarity", similarity, "filter", filter));
	}

	private static List<Object> scope(UUID tenant, Collection<UUID> ids) {
		return List.of(Map.of("term", Map.of(ChunkIndexContract.TNN_ID, tenant.toString())),
				Map.of("terms", Map.of(MemoryIndexContract.MEM_ID, ids.stream().map(UUID::toString).toList())));
	}

	private JsonNode post(String path, MediaType type, Object body) {
		try {
			return json.readTree(client.post().uri(path).contentType(type).bodyValue(body).retrieve().bodyToMono(String.class)
					.blockOptional(properties.elasticsearch().timeout()).orElse(""));
		} catch (RuntimeException error) {
			throw new RagUnavailableException("기억 검색 실패: " + error.getClass().getSimpleName(), error);
		}
	}

	private static List<JsonNode> hits(JsonNode response) {
		JsonNode hits = response.path("hits").path("hits");
		if (response.path("timed_out").asBoolean(false) || response.path("_shards").path("failed").asInt(0) > 0 || !hits.isArray())
			throw new RagUnavailableException("기억 검색이 끝나지 않았다");
		return StreamSupport.stream(hits.spliterator(), false).toList();
	}

	private static UUID id(JsonNode hit) {
		return UUID.fromString(hit.path("_id").asString());
	}
}
