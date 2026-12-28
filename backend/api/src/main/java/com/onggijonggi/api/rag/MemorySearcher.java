package com.onggijonggi.api.rag;

import com.onggijonggi.common.document.ChunkIndexContract;
import com.onggijonggi.common.document.MemoryIndexContract;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : MemorySearcher.java
 * Description : 저장하려는 기억과 뜻이 비슷한 기억을 벡터로 찾는다(#541). 색인에는 노드·전문가·상태가 없으므로 부르는 쪽이 DB에서 고른
 *               id 안에서만 찾는다. 블로킹 호출이고, 실패하면 RagUnavailableException이다.
 */
@Component
public class MemorySearcher {

	/** 한 번에 돌려주는 수. 사용자에게 어느 것을 대체할지 묻는 데 쓰므로 많을 필요가 없다. */
	private static final int LIMIT = 3;

	private final QueryEmbedder embedder;
	private final RagProperties properties;
	private final double threshold;
	private final WebClient client;
	private final ObjectMapper json;

	public MemorySearcher(QueryEmbedder embedder, RagProperties properties, WebClient.Builder builder, ObjectMapper json,
			@Value("${app.memory.similarity-threshold:0.85}") double threshold) {
		this.embedder = embedder;
		this.properties = properties;
		this.threshold = threshold;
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
		Map<String, Object> knn = Map.of("field", ChunkIndexContract.EMB, "query_vector", embedder.embed(fact), "k", LIMIT,
				"num_candidates", properties.search().numCandidates(), "similarity", threshold,
				"filter", List.of(Map.of("term", Map.of(ChunkIndexContract.TNN_ID, tenant.toString())),
						Map.of("term", Map.of(ChunkIndexContract.EMB_MDL, embedder.model())),
						Map.of("terms", Map.of(MemoryIndexContract.MEM_ID, ids.stream().map(UUID::toString).toList()))));
		JsonNode response;
		try {
			response = json.readTree(client.post().uri("/" + MemoryIndexContract.ALIAS + "/_search").contentType(MediaType.APPLICATION_JSON)
					.bodyValue(Map.of("size", LIMIT, "_source", false, "knn", knn)).retrieve().bodyToMono(String.class)
					.blockOptional(properties.elasticsearch().timeout()).orElse(""));
		} catch (RuntimeException error) {
			throw new RagUnavailableException("기억 검색 실패: " + error.getClass().getSimpleName(), error);
		}
		JsonNode hits = response.path("hits").path("hits");
		if (response.path("timed_out").asBoolean(false) || response.path("_shards").path("failed").asInt(0) > 0 || !hits.isArray())
			throw new RagUnavailableException("기억 검색이 끝나지 않았다");
		List<UUID> found = new ArrayList<>();
		for (JsonNode hit : hits) found.add(UUID.fromString(hit.path("_id").asString()));
		return found;
	}
}
