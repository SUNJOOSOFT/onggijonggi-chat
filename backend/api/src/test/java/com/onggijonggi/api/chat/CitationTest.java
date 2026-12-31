package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import com.onggijonggi.common.document.Grade;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Class Name : CitationTest.java
 * Description : Citation.fromSrcJson이 chunkId·loc 필드가 없던 과거 메시지(이슈 #347 저장분)를
 *               오류 없이 복원하는지 확인한다(이슈 #352). kind가 없던 과거 근거와 웹 출처(이슈 #401)도 본다.
 */
class CitationTest {

	private final ObjectMapper objectMapper = new JsonMapper();

	@Test
	void restoresPastCitationsWithoutChunkIdOrLocAsNull() {
		String legacyJson = """
				[{"docId":"doc-001","title":"규정.pdf","snippet":"발췌","score":0.9}]""";

		List<Citation> citations = Citation.fromSrcJson(objectMapper, legacyJson);

		assertThat(citations).containsExactly(new Citation("doc-001", "규정.pdf", "발췌", 0.9, null, null, null));
	}

	@Test
	void restoresCitationsWithChunkIdAndLoc() {
		String json = """
				[{"docId":"doc-001","title":"규정.pdf","snippet":"발췌","score":0.9,"chunkId":"doc-001:1:0","loc":"page=3"}]""";

		List<Citation> citations = Citation.fromSrcJson(objectMapper, json);

		assertThat(citations).containsExactly(new Citation("doc-001", "규정.pdf", "발췌", 0.9, "doc-001:1:0", "page=3", null));
	}

	/** kind가 없던 과거 메시지는 방 문서 근거로 읽는다(이슈 #401). */
	@Test
	void readsPastCitationsWithoutKindAsDocuments() {
		String json = """
				[{"docId":"doc-001","title":"규정.pdf","snippet":"발췌","score":0.9,"chunkId":"c","loc":"para=1"}]""";

		assertThat(Citation.fromSrcJson(objectMapper, json)).singleElement().satisfies(citation -> {
			assertThat(citation.kind()).isEqualTo(Citation.DOCUMENT);
			assertThat(citation.url()).isNull();
			assertThat(citation.read()).isFalse();
			assertThat(citation.chunkId()).isEqualTo("c");
		});
	}

	@Test
	void roundTripsWebCitations() {
		Citation web = Citation.web("https://spring.io/guides", "Guides", "요약", "스프링", true);

		List<Citation> restored = Citation.fromSrcJson(objectMapper, objectMapper.writeValueAsString(List.of(web)));

		assertThat(restored).containsExactly(web);
		assertThat(web.kind()).isEqualTo(Citation.WEB);
		assertThat(web.docId()).isNull();
		assertThat(web.msgId()).isNull();
	}

	/** 방 대화 출처(이슈 #531)는 이동할 메시지 id를 갖는다. */
	@Test
	void roundTripsConversationCitations() {
		UUID msgId = UUID.randomUUID();
		Citation conversation = Citation.conversation("12/24 14:03 황정민 대리", "A사로 합시다", msgId);

		assertThat(Citation.fromSrcJson(objectMapper, objectMapper.writeValueAsString(List.of(conversation))))
				.containsExactly(conversation);
		assertThat(conversation.kind()).isEqualTo(Citation.CONVERSATION);
		assertThat(conversation.msgId()).isEqualTo(msgId.toString());
	}

	/** 서류철 근거(이슈 #537)는 답할 때의 노드·버전을 갖는다. 그 칸이 없던 과거 근거는 null로 읽는다. */
	@Test
	void roundTripsKnowledgeCitations() {
		UUID document = UUID.randomUUID();
		Citation knowledge = Citation.knowledge(document, "예산 편성 규정", "발췌", 0.8, "v:1:0", "page=4", "재무팀", 3, Grade.INTERNAL);

		assertThat(Citation.fromSrcJson(objectMapper, objectMapper.writeValueAsString(List.of(knowledge)))).containsExactly(knowledge);
		assertThat(knowledge.kind()).isEqualTo(Citation.KNOWLEDGE);
		assertThat(knowledge.docId()).isEqualTo(document.toString());
		assertThat(knowledge.grade()).isEqualTo("INTERNAL");
		assertThat(Citation.fromSrcJson(objectMapper, "[{\"title\":\"규정.pdf\",\"snippet\":\"발췌\",\"score\":0.9}]")).singleElement()
				.satisfies(past -> assertThat(past).extracting(Citation::node, Citation::version).containsOnlyNulls());
	}

	/** 저장된 기억(이슈 #541)은 방 문서로 읽히지 않게 docId를 비우고, 저장했다 읽어도 같다. */
	@Test
	void aMemoryKeepsWhatItSaidThenAndIsNotADocument() {
		var memory = new MemoryRecall.Memory(UUID.randomUUID(), "품의 기준은 500만 원이다", List.of("fin"), "재무팀", LocalDate.of(2026, 7, 2), null, 0.7, Grade.SECRET);
		Citation cited = Citation.memory(memory);

		assertThat(Citation.fromSrcJson(objectMapper, objectMapper.writeValueAsString(List.of(cited)))).containsExactly(cited);
		assertThat(cited).extracting(Citation::kind, Citation::docId, Citation::chunkId, Citation::snippet, Citation::agent, Citation::node, Citation::savedOn)
				.containsExactly("MEMORY", null, memory.id().toString(), "품의 기준은 500만 원이다", "fin", "재무팀", "2026-07-02");
		assertThat(SeenGrade.of(objectMapper, null, objectMapper.writeValueAsString(List.of(cited)))).isEqualTo(SeenGrade.NONE);
	}

	/** 여럿이 쓰는 기억은 모두 남기고, 옛 앱이 읽는 칸에는 첫 사람을 적는다(이슈 #617). */
	@Test
	void aMemoryCitationKeepsEveryExpertAndTheFirstForOlderApps() {
		Citation cited = Citation.memory(new MemoryRecall.Memory(UUID.randomUUID(), "품의 기준은 500만 원이다", List.of("fin", "law"), "재무팀",
				LocalDate.of(2026, 7, 2), null, 0.7, Grade.NORMAL));

		assertThat(cited.agents()).containsExactly("fin", "law");
		assertThat(cited.agent()).isEqualTo("fin");
		assertThat(Citation.fromSrcJson(objectMapper, objectMapper.writeValueAsString(List.of(cited)))).containsExactly(cited);
	}

	@Test
	void aPastMemoryCitationWithOneExpertStillOpens() {
		String past = "[{\"kind\":\"MEMORY\",\"title\":\"기억\",\"snippet\":\"발췌\",\"score\":0.7,\"agent\":\"law\",\"savedOn\":\"2026-07-02\"}]";
		assertThat(Citation.fromSrcJson(objectMapper, past)).singleElement().satisfies(cited -> assertThat(cited.agents()).containsExactly("law"));
		assertThat(Citation.fromSrcJson(objectMapper, "[{\"title\":\"규정.pdf\",\"snippet\":\"발췌\",\"score\":0.9}]")).singleElement()
				.satisfies(cited -> assertThat(cited.agents()).isNull());
	}

	/** 그 뒤 바뀌었다는 표시(이슈 #625)는 얹었을 때만 나간다. 저장하는 근거와 WS 프레임의 모양은 그대로다. */
	@Test
	void theMarkIsWrittenOnlyWhenSet() {
		Citation cited = Citation.memory(new MemoryRecall.Memory(UUID.randomUUID(), "품의 기준은 500만 원이다", List.of("fin"), "재무팀",
				LocalDate.of(2026, 7, 2), null, 0.7, Grade.NORMAL));

		assertThat(objectMapper.writeValueAsString(cited)).doesNotContain("changed");
		assertThat(objectMapper.writeValueAsString(cited.asChanged())).isEqualTo(objectMapper.writeValueAsString(cited).replaceFirst("}$", ",\"changed\":true}"));
	}
}
