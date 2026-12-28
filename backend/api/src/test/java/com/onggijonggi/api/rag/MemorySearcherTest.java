package com.onggijonggi.api.rag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Class Name : MemorySearcherTest.java
 * Description : 비슷한 기억 검색(#541)이 DB가 고른 id·회사·모델 안에서만 기준값으로 찾는지, 고장을 "비슷한 것 없음"으로 숨기지 않는지 확인한다.
 */
class MemorySearcherTest {

	private static final UUID TENANT = UUID.randomUUID();
	private static final UUID MEMORY = UUID.randomUUID();

	private final JsonMapper json = JsonMapper.builder().build();
	private StubHttpServer server;

	@BeforeEach
	void setUp() throws Exception {
		server = new StubHttpServer();
		server.reply("/v1/embeddings", 200, "{\"model\":\"bge-m3\",\"data\":[{\"index\":0,\"embedding\":[0.5,0,1]}]}");
	}

	@AfterEach
	void tearDown() {
		server.close();
	}

	private MemorySearcher searcher(String embeddingUrl, String searchUrl) {
		var properties = new RagProperties(new RagProperties.Elasticsearch(searchUrl, "thr_doc_chunk", Duration.ofSeconds(2)),
				new RagProperties.Embedding(embeddingUrl, "bge-m3", 3, Duration.ofSeconds(2)), null,
				new RagProperties.Search(5, 3, 20, 100, 0.5, "75%", 60, 8, 100), true);
		return new MemorySearcher(new QueryEmbedder(properties, WebClient.builder(), json), properties, WebClient.builder(), json, 0.85);
	}

	@Test
	void onlyTheGivenMemoriesOfTheTenantAndModelAreSearched() {
		server.reply("/knw_mem/_search", 200, "{\"timed_out\":false,\"_shards\":{\"failed\":0},\"hits\":{\"hits\":[{\"_id\":\"" + MEMORY + "\"}]}}");

		assertThat(searcher(server.url(), server.url()).similar(TENANT, List.of(MEMORY), "기준은 500만 원이다")).containsExactly(MEMORY);

		JsonNode knn = json.readTree(server.requests.get(1).body()).path("knn");
		assertThat(knn.path("similarity").asDouble()).isEqualTo(0.85);
		assertThat(knn.path("filter").toString()).isEqualTo("[{\"term\":{\"tnn_id\":\"" + TENANT + "\"}},{\"term\":{\"emb_mdl\":\"bge-m3\"}},"
				+ "{\"terms\":{\"mem_id\":[\"" + MEMORY + "\"]}}]");
	}

	@Test
	void nothingToCompareCallsNothing() {
		assertThat(searcher(server.url(), server.url()).similar(TENANT, List.of(), "기준")).isEmpty();
		assertThat(server.requests).isEmpty();
	}

	@Test
	void aBrokenSearchIsAnErrorAndNotAnEmptyResult() {
		MemorySearcher searcher = searcher(server.url(), server.url());
		for (String body : List.of("{}", "{\"timed_out\":true,\"hits\":{\"hits\":[]}}", "{\"_shards\":{\"failed\":1},\"hits\":{\"hits\":[]}}", "아님")) {
			server.reply("/knw_mem/_search", 200, body);
			assertThatThrownBy(() -> searcher.similar(TENANT, List.of(MEMORY), "기준")).isInstanceOf(RagUnavailableException.class);
		}
		server.reply("/knw_mem/_search", 404, "{}");
		assertThatThrownBy(() -> searcher.similar(TENANT, List.of(MEMORY), "기준")).isInstanceOf(RagUnavailableException.class);
	}

	@Test
	void aDeploymentWithoutEmbeddingOrSearchIsNotConfigured() {
		assertThat(searcher(server.url(), server.url()).configured()).isTrue();
		assertThat(searcher("", server.url()).configured()).isFalse();
		assertThat(searcher(server.url(), "").configured()).isFalse();
	}
}
