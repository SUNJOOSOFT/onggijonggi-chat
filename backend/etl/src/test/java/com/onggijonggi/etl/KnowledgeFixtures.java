package com.onggijonggi.etl;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Class Name : KnowledgeFixtures.java
 * Description : 서류철(#536) 테스트 자료. 관리 API(BFF)가 하는 등록·새 버전·다시 처리·삭제의 DB 변경을 흉내 낸다. 노드 트리거는 FK와 달리
 *               건너뛸 수 없어 회사·노드·사용자를 실제로 만든다.
 */
final class KnowledgeFixtures {

	record Doc(UUID id, UUID tenant, UUID root, UUID node, UUID user) { }

	private final JdbcTemplate jdbc;

	KnowledgeFixtures(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** COMMON 노드에 붙은, 아직 버전이 없는 문서. */
	Doc document() {
		Doc doc = new Doc(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
		jdbc.update("insert into tnn(id, tnn_key, name) values (?, ?, '회사')", doc.tenant, "t-" + doc.tenant);
		jdbc.update("insert into app_user(id, keycloak_subj) values (?, ?)", doc.user, "kc-" + doc.user);
		jdbc.update("insert into wrk_node(id, tnn_id, node_key, kind, name, path) values (?, ?, 'root', 'ROOT', 'Root', array[?]::uuid[])",
				doc.root, doc.tenant, doc.root);
		node(doc, doc.node, "common", "COMMON");
		jdbc.update("insert into knw_doc(id, tnn_id, wrk_node_id, title, agn, user_id) values (?, ?, ?, '규정', '{common}', ?)",
				doc.id, doc.tenant, doc.node, doc.user);
		return doc;
	}

	void node(Doc doc, UUID id, String key, String kind) {
		jdbc.update("insert into wrk_node(id, tnn_id, prn_id, node_key, kind, name, path) values (?, ?, ?, ?, ?, ?, array[?, ?]::uuid[])",
				id, doc.tenant, doc.root, key, kind, key, doc.root, id);
	}

	/** 새 버전과 그 처리 회차. 버전 id를 돌려준다. */
	UUID version(Doc doc, String fileName, String digest) {
		UUID version = UUID.randomUUID();
		jdbc.update("insert into knw_doc_ver(id, doc_id, ver_seq, file_name, file_size, content_hash, user_id)"
				+ " select ?, ?, coalesce(max(ver_seq), 0) + 1, ?, 1, ?, ? from knw_doc_ver where doc_id = ?",
				version, doc.id, fileName, digest, doc.user, doc.id);
		run(doc, version);
		return version;
	}

	/** 다시 처리: 버전을 처리 중으로 되돌리고 회차를 하나 더 만든다. */
	void reprocess(Doc doc, UUID version) {
		jdbc.update("update knw_doc_ver set status = 'PROCESSING' where id = ?", version);
		run(doc, version);
	}

	private void run(Doc doc, UUID version) {
		jdbc.update("insert into knw_doc_run(id, doc_id, ver_id, run_seq) select ?, ?, ?, coalesce(max(run_seq), 0) + 1 from knw_doc_run"
				+ " where doc_id = ?", UUID.randomUUID(), doc.id, version, doc.id);
	}

	/** 삭제: 문서와 처리 중인 버전만 바꾸고 회차는 건드리지 않는다. 호출자의 트랜잭션 안에서 실행한다. */
	void delete(Doc doc) {
		jdbc.update("update knw_doc set status = 'DELETED', deleted_at = now() where id = ?", doc.id);
		jdbc.update("update knw_doc_ver set status = 'CANCELLED' where doc_id = ? and status = 'PROCESSING'", doc.id);
	}

	UUID current(Doc doc) {
		return jdbc.queryForObject("select cur_ver_id from knw_doc where id = ?", UUID.class, doc.id);
	}

	String status(UUID version) {
		return jdbc.queryForObject("select status from knw_doc_ver where id = ?", String.class, version);
	}

	String runStatus(Doc doc, int seq) {
		return jdbc.queryForObject("select status from knw_doc_run where doc_id = ? and run_seq = ?", String.class, doc.id, seq);
	}

	String runError(Doc doc, int seq) {
		List<String> errors = jdbc.queryForList("select err from knw_doc_run where doc_id = ? and run_seq = ?", String.class, doc.id, seq);
		return errors.get(0);
	}
}
