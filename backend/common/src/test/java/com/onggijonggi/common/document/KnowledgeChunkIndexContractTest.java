package com.onggijonggi.common.document;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Class Name : KnowledgeChunkIndexContractTest.java
 * Description : 서류철 청크 매핑의 필드 목록이 계약과 같은지, 분석기·본문·벡터 설정이 방 문서 매핑과 같은지 확인한다.
 */
class KnowledgeChunkIndexContractTest {

	@Test
	void theMappingDeclaresExactlyTheContractFields() throws Exception {
		JsonNode mapping = read(KnowledgeChunkIndexContract.MAPPING).path("mappings");

		assertThat(List.copyOf(mapping.path("properties").propertyNames()))
				.containsExactlyInAnyOrderElementsOf(KnowledgeChunkIndexContract.FIELDS);
		assertThat(mapping.path("dynamic").asString()).isEqualTo("strict");
	}

	/** 두 색인의 분석기나 벡터 설정이 갈리면 같은 질문이 한쪽에서만 찾아진다. */
	@Test
	void analysisAndSharedFieldsMatchTheThreadDocumentMapping() throws Exception {
		JsonNode knowledge = read(KnowledgeChunkIndexContract.MAPPING);
		JsonNode thread = read(ChunkIndexContract.MAPPING);

		assertThat(knowledge.path("settings")).isEqualTo(thread.path("settings"));
		for (String field : KnowledgeChunkIndexContract.FIELDS)
			if (!field.equals(KnowledgeChunkIndexContract.VER_ID))
				assertThat(knowledge.path("mappings").path("properties").path(field)).as(field)
						.isEqualTo(thread.path("mappings").path("properties").path(field));
	}

	private static JsonNode read(String resource) throws Exception {
		try (InputStream in = new ClassPathResource(resource).getInputStream()) {
			return JsonMapper.builder().build().readTree(in);
		}
	}
}
