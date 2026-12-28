package com.onggijonggi.common.document;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Class Name : MemoryIndexContractTest.java
 * Description : 기억 매핑의 필드 목록이 계약과 같은지, 분석기·본문·벡터 설정이 방 문서 매핑과 같은지 확인한다.
 */
class MemoryIndexContractTest {

	@Test
	void theMappingDeclaresExactlyTheContractFields() throws Exception {
		JsonNode mapping = read(MemoryIndexContract.MAPPING).path("mappings");

		assertThat(List.copyOf(mapping.path("properties").propertyNames())).containsExactlyInAnyOrderElementsOf(MemoryIndexContract.FIELDS);
		assertThat(mapping.path("dynamic").asString()).isEqualTo("strict");
	}

	/** 분석기나 벡터 설정이 갈리면 같은 질문이 한쪽에서만 찾아진다. */
	@Test
	void analysisTextAndVectorMatchTheThreadDocumentMapping() throws Exception {
		JsonNode memory = read(MemoryIndexContract.MAPPING);
		JsonNode thread = read(ChunkIndexContract.MAPPING);
		JsonNode memoryFields = memory.path("mappings").path("properties");
		JsonNode threadFields = thread.path("mappings").path("properties");

		assertThat(memory.path("settings")).isEqualTo(thread.path("settings"));
		assertThat(memoryFields.path(MemoryIndexContract.FACT)).isEqualTo(threadFields.path(ChunkIndexContract.CONTENT));
		for (String field : List.of(ChunkIndexContract.TNN_ID, ChunkIndexContract.EMB, ChunkIndexContract.EMB_MDL))
			assertThat(memoryFields.path(field)).as(field).isEqualTo(threadFields.path(field));
	}

	private static JsonNode read(String resource) throws Exception {
		try (InputStream in = new ClassPathResource(resource).getInputStream()) {
			return JsonMapper.builder().build().readTree(in);
		}
	}
}
