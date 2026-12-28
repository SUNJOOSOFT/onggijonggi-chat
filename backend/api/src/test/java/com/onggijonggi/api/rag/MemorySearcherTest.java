package com.onggijonggi.api.rag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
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
		return new MemorySearcher(new QueryEmbedder(properties, WebClient.builder(), json), properties, WebClient.builder(), json, 0.75, 0.55);
	}

	@Test
	void onlyTheGivenMemoriesOfTheTenantAndModelAreSearched() {
		server.reply("/knw_mem/_search", 200, "{\"timed_out\":false,\"_shards\":{\"failed\":0},\"hits\":{\"hits\":[{\"_id\":\"" + MEMORY + "\"}]}}");

		assertThat(searcher(server.url(), server.url()).similar(TENANT, List.of(MEMORY), "기준은 500만 원이다")).containsExactly(MEMORY);

		JsonNode knn = json.readTree(server.requests.get(1).body()).path("knn");
		assertThat(knn.path("similarity").asDouble()).isEqualTo(0.75);
		assertThat(knn.path("filter").toString()).isEqualTo("[{\"term\":{\"tnn_id\":\"" + TENANT + "\"}},"
				+ "{\"terms\":{\"mem_id\":[\"" + MEMORY + "\"]}},{\"term\":{\"emb_mdl\":\"bge-m3\"}}]");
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

	/** 낱말과 뜻을 따로 찾아 순위로 합친다. 낱말로만 걸린 것은 뜻도 조금은 가까워야 쓴다 — 흔한 낱말 하나만 겹쳐도 걸리기 때문이다. */
	@Test
	void relevantMemoriesMergeWordsAndMeaningWithinTheGivenIds() {
		UUID both = UUID.randomUUID();
		UUID words = UUID.randomUUID();
		UUID near = UUID.randomUUID();
		UUID commonWord = UUID.randomUUID();
		// _score 0.875는 코사인 0.75, 0.75는 코사인 0.5다.
		server.reply("/_msearch", 200, "{\"responses\":[" + channel(Map.of(MEMORY, 0.875, both, 0.8125, words, 0.75, near, 0.75)) + ","
				+ channel(Map.of(both, 9.0, words, 8.0, commonWord, 7.0)) + "]}");

		assertThat(searcher(server.url(), server.url()).relevant(TENANT, List.of(MEMORY, both, words, near, commonWord), "품의 기준 알려줘")).containsExactly(
				new MemorySearcher.Relevant(both, 0.625), new MemorySearcher.Relevant(MEMORY, 0.75), new MemorySearcher.Relevant(words, 0.5));

		String[] lines = server.requests.get(1).body().split("\n");
		assertThat(lines[0]).isEqualTo("{\"index\":\"knw_mem\"}").isEqualTo(lines[2]);
		JsonNode knn = json.readTree(lines[1]).path("knn");
		assertThat(knn.path("similarity").asDouble()).isEqualTo(0.45);
		JsonNode keyword = json.readTree(lines[3]).path("query").path("bool");
		assertThat(keyword.path("must").toString()).contains("품의 기준 알려줘").contains("\"minimum_should_match\":\"75%\"");
		for (JsonNode filter : List.of(knn.path("filter"), keyword.path("filter")))
			assertThat(filter.toString()).contains("{\"term\":{\"tnn_id\":\"" + TENANT + "\"}}").contains("{\"terms\":{\"mem_id\":[\"" + MEMORY + "\",");
		assertThat(knn.path("filter").toString()).contains("{\"term\":{\"emb_mdl\":\"bge-m3\"}}");
	}

	@Test
	void onlyTheFiveMostRelevantMemoriesAreUsed() {
		List<UUID> many = Stream.generate(UUID::randomUUID).limit(7).toList();
		server.reply("/_msearch", 200, found(many, List.of()));

		assertThat(searcher(server.url(), server.url()).relevant(TENANT, many, "기준")).extracting(MemorySearcher.Relevant::id)
				.containsExactlyElementsOf(many.subList(0, 5));
		assertThat(searcher(server.url(), server.url()).relevant(TENANT, List.of(), "기준")).isEmpty();
		assertThat(server.requests).as("고른 기억이 없으면 부르지 않는다").hasSize(2);
	}

	/** 한쪽만 실패해도 장애다. 반만 본 결과로 관련된 기억이 없다고 하지 않는다. */
	@Test
	void aHalfFailedRelevanceSearchIsAnError() {
		MemorySearcher searcher = searcher(server.url(), server.url());
		String ok = "{\"hits\":{\"hits\":[]}}";
		for (String body : List.of("{}", "{\"responses\":[" + ok + "]}", "{\"responses\":[" + ok + ",{\"error\":{},\"status\":404}]}",
				"{\"responses\":[{\"timed_out\":true,\"hits\":{\"hits\":[]}}," + ok + "]}")) {
			server.reply("/_msearch", 200, body);
			assertThatThrownBy(() -> searcher.relevant(TENANT, List.of(MEMORY), "기준")).isInstanceOf(RagUnavailableException.class);
		}
	}

	/** 한 채널의 결과를 점수가 높은 순서로. */
	private static String channel(Map<UUID, Double> scores) {
		return "{\"hits\":{\"hits\":[" + scores.entrySet().stream().sorted(Map.Entry.<UUID, Double>comparingByValue().reversed())
				.map(hit -> "{\"_id\":\"" + hit.getKey() + "\",\"_score\":" + hit.getValue() + "}").collect(Collectors.joining(",")) + "]}}";
	}

	/** 벡터 채널과 키워드 채널의 결과. _score 0.875는 코사인 0.75다. */
	private static String found(List<UUID> semantic, List<UUID> keyword) {
		return "{\"responses\":[" + Stream.of(semantic, keyword).map(ids -> "{\"hits\":{\"hits\":["
				+ ids.stream().map(id -> "{\"_id\":\"" + id + "\",\"_score\":0.875}").collect(Collectors.joining(",")) + "]}}")
				.collect(Collectors.joining(",")) + "]}";
	}

	@Test
	void aDeploymentWithoutEmbeddingOrSearchIsNotConfigured() {
		assertThat(searcher(server.url(), server.url()).configured()).isTrue();
		assertThat(searcher("", server.url()).configured()).isFalse();
		assertThat(searcher(server.url(), "").configured()).isFalse();
	}
}
