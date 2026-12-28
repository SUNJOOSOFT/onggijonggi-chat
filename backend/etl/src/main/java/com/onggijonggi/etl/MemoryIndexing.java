package com.onggijonggi.etl;

import com.onggijonggi.common.document.ChunkIndexContract;
import com.onggijonggi.common.document.MemoryIndexContract;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Class Name : MemoryIndexing.java
 * Description : 답변에 쓰일 기억(knw_mem, #541)을 검색 색인에 넣고, 끝난 것을 뺀다. DB가 정본이라 색인이 지워지거나 임베딩 모델이
 *               바뀌면 다시 채운다. 쓰기 전에 idx_status를 WRITING으로 바꾸므로, 쓰는 도중 멈추거나 취소돼도 다음 주기가 마저 처리한다.
 *               로그에 문장을 남기지 않는다.
 */
@Component
public class MemoryIndexing {

	private static final Logger log = LoggerFactory.getLogger(MemoryIndexing.class);
	private static final String INDEX = "knw_mem_v1";
	/** 한 주기에 넣거나 빼는 수. */
	private static final int BATCH = 100;
	/** 색인에 둘 기억. 앞날부터 바뀌는 대체면 이전 기억도 유효 종료까지는 답변에 쓰인다(ThreadMemoryService.USABLE). */
	private static final String INDEXED = "(status = 'CONFIRMED' or (status = 'REPLACED' and fact is not null and coalesce(vld_unt > now(), false)))";

	private final JdbcTemplate jdbc;
	private final EmbeddingClient embeddings;
	private final RestClient client;
	private final ObjectMapper json;

	public MemoryIndexing(JdbcTemplate jdbc, EmbeddingClient embeddings, EtlProperties properties, ObjectMapper json) {
		this.jdbc = jdbc;
		this.embeddings = embeddings;
		this.client = HttpCalls.client(properties.elasticsearch().url(), properties.requestTimeout());
		this.json = json;
	}

	private record Memory(UUID id, UUID tenant, String fact) {
	}

	@Scheduled(fixedDelayString = "${app.etl.sweep-delay:30s}")
	public void sync() {
		// 임베딩 주소가 없는 배포는 기억을 받지 않는다. 경고는 문서 처리 쪽이 남긴다.
		if (!embeddings.configured()) return;
		try {
			ensure();
			remove();
			index();
		} catch (RuntimeException error) {
			log.warn("기억 색인을 준비하거나 지우지 못했다 — 다음 주기에 다시 한다: {}", error.getMessage());
		}
	}

	/** 색인이 없으면 만든다. 만들기 전에 모두 다시 넣게 표시한다 — 만든 뒤에 하면 그사이 멈췄을 때 빈 색인이 채워지지 않는다. */
	private void ensure() {
		try {
			client.get().uri("/_alias/{alias}", MemoryIndexContract.ALIAS).retrieve().toBodilessEntity();
			return;
		} catch (HttpClientErrorException.NotFound missing) {
			// 끝난 것은 두어 remove()가 지우게 한다. 별칭만 사라졌으면 색인에 문장이 남아 있다.
			jdbc.update("update knw_mem set idx_status = 'NONE' where " + INDEXED + " and idx_status <> 'NONE'");
		} catch (RuntimeException error) {
			throw HttpCalls.classify("MEMORY_INDEX", error);
		}
		try {
			create();
		} catch (RuntimeException error) {
			throw HttpCalls.classify("MEMORY_INDEX", error);
		}
	}

	private void create() {
		ObjectNode body;
		try (InputStream in = new ClassPathResource(MemoryIndexContract.MAPPING).getInputStream()) {
			body = (ObjectNode) json.readTree(in);
		} catch (IOException error) {
			throw new IllegalStateException("기억 색인 매핑을 읽지 못했다: " + MemoryIndexContract.MAPPING, error);
		}
		body.putObject("aliases").putObject(MemoryIndexContract.ALIAS);
		try {
			client.put().uri("/{index}", INDEX).contentType(MediaType.APPLICATION_JSON).body(utf8(body)).retrieve().toBodilessEntity();
		} catch (HttpClientErrorException.BadRequest rejected) {
			// 인덱스만 있고 별칭이 없으면 별칭만 붙인다. 그 밖의 거절은 원인을 그대로 남긴다.
			if (!rejected.getResponseBodyAsString().contains("resource_already_exists_exception")) throw rejected;
			client.put().uri("/{index}/_alias/{alias}", INDEX, MemoryIndexContract.ALIAS).retrieve().toBodilessEntity();
		}
	}

	/** 끝난 것(취소·대체)을 뺀다. 쓰다 만 것(WRITING)도 색인에 있을 수 있어 함께 지운다. */
	private void remove() {
		for (UUID id : jdbc.queryForList("select id from knw_mem where not " + INDEXED + " and idx_status <> 'NONE' limit ?", UUID.class, BATCH)) {
			try {
				client.delete().uri("/{alias}/_doc/{id}", MemoryIndexContract.ALIAS, id).retrieve().toBodilessEntity();
			} catch (HttpClientErrorException.NotFound gone) {
				// 색인에 들어간 적이 없거나 이미 지웠다.
			} catch (RuntimeException error) {
				throw HttpCalls.classify("MEMORY_INDEX", error);
			}
			// 지우는 사이에 되살아났으면(대체 취소) 그대로 두어 index()가 다시 넣게 한다.
			jdbc.update("update knw_mem set idx_status = 'NONE' where id = ?", id);
		}
	}

	/**
	 * 아직 들어가지 않았거나 다른 모델로 들어간 기억을 넣는다. 앞서 실패한 것은 뒤로 미루고 그 안의 순서는 섞는다 — 일시 실패에서 멈추므로,
	 * 순서가 같으면 늘 실패하는 하나가 뒤의 것을 계속 막는다.
	 */
	private void index() {
		List<Memory> due = jdbc.query("""
				select id, tnn_id, fact from knw_mem
				where %s and (idx_status <> 'DONE' or emb_mdl is distinct from ?)
				order by idx_status = 'WRITING', case when idx_status = 'WRITING' then random() end, created_at limit ?""".formatted(INDEXED),
				(rs, row) -> new Memory(rs.getObject("id", UUID.class), rs.getObject("tnn_id", UUID.class), rs.getString("fact")),
				embeddings.model(), BATCH);
		int failed = 0;
		String cause = null;
		for (Memory memory : due) {
			try {
				write(memory);
			} catch (EtlFailure failure) {
				failed++;
				cause = failure.code();
				if (!failure.permanent()) break;
			}
		}
		// 거절 응답에는 보낸 문장이 실릴 수 있어 코드만 남긴다.
		if (failed > 0) log.warn("기억 {}건을 색인하지 못했다 — 다음 주기에 다시 한다: {}", failed, cause);
	}

	private void write(Memory memory) {
		if (jdbc.update("update knw_mem set idx_status = 'WRITING' where id = ? and " + INDEXED, memory.id()) == 0) return;
		float[] vector = embeddings.embed(List.of(memory.fact()), () -> { }).get(0);
		Map<String, Object> document = Map.of(MemoryIndexContract.MEM_ID, memory.id().toString(), ChunkIndexContract.TNN_ID, memory.tenant().toString(),
				MemoryIndexContract.FACT, memory.fact(), ChunkIndexContract.EMB, vector, ChunkIndexContract.EMB_MDL, embeddings.model());
		try {
			// require_alias: 별칭이 사라졌으면 ES가 매핑 없는 같은 이름의 인덱스를 만들지 않고 404를 준다.
			client.put().uri("/{alias}/_doc/{id}?require_alias=true", MemoryIndexContract.ALIAS, memory.id()).contentType(MediaType.APPLICATION_JSON)
					.body(utf8(document)).retrieve().toBodilessEntity();
		} catch (HttpClientErrorException.NotFound aliasMissing) {
			throw EtlFailure.transientFailure("MEMORY_INDEX_UNAVAILABLE", "기억 색인 별칭이 없다", aliasMissing);
		} catch (RuntimeException error) {
			throw HttpCalls.classify("MEMORY_INDEX", error);
		}
		// 넣는 사이에 취소됐으면 WRITING으로 남겨 다음 주기에 뺀다.
		jdbc.update("update knw_mem set idx_status = case when " + INDEXED + " then 'DONE' else 'WRITING' end, emb_mdl = ? where id = ?",
				embeddings.model(), memory.id());
	}

	private byte[] utf8(Object body) {
		return json.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
	}
}
