package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.document.KnowledgeGrade;
import com.onggijonggi.common.document.TagPrompt;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Class Name : KnowledgeScopeService.java
 * Description : 방에서 전문가가 쓸 수 있는 서류철을 DB에서 고른다(#537). 답변 턴의 목록과 검색 도구가 같은 조회를 쓴다.
 *               범위는 방의 노드에서 ROOT까지와 COMMON이다. 부른 사람의 권한으로 거르지 않는다 — 답변은 방의 모두가 보므로, 사람마다
 *               범위가 다르면 권한이 다른 참여자에게 자료가 샌다. 방에 들어올 수 있는지만 방 문서·출력과 같게 확인한다.
 *               등급이 정해지지 않았거나 COMMON에 붙은 기밀은 뺀다(#545). 그 조건은 KnowledgeGrade에만 있고 관리 화면도 같은 것을 보인다.
 *               호출부는 boundedElastic에서 실행한다.
 */
@Service
public class KnowledgeScopeService {

	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final ThreadOutputService rooms;
	private final GradeProperties grades;

	KnowledgeScopeService(JdbcTemplate jdbc, PlatformTransactionManager manager, ThreadOutputService rooms, GradeProperties grades) {
		this.jdbc = jdbc;
		this.transactions = new TransactionTemplate(manager);
		this.rooms = rooms;
		this.grades = grades;
	}

	/** agent가 null이면(`@AI`) 공통 표시가 있는 것만이다. */
	public KnowledgeScope scope(UUID thread, CurrentActor actor, Agent agent) {
		return transactions.execute(tx -> {
			Thr room = rooms.access(thread, actor);
			List<String> marks = agent == null ? List.of("common") : List.of("common", agent.key());
			return new KnowledgeScope(room.getTenantId(), targets(room.getWorkspaceNodeId(), marks));
		});
	}

	/** 방 없이 노드에서 본 범위. 관리 화면이 기억과 견줄 서류철을 찾는 데 쓴다(#542). 부르는 쪽이 회사 관리자인지 확인한다. */
	public KnowledgeScope scope(UUID tenant, UUID node, List<String> marks) {
		return new KnowledgeScope(tenant, targets(node, marks));
	}

	/**
	 * 현재 버전의 가장 큰 DONE 회차를 고른다. 버전의 상태는 보지 않는다 — 다시 처리하는 동안 PROCESSING이 되지만 앞 회차의 청크를 그대로 쓴다.
	 */
	private List<KnowledgeScope.Target> targets(UUID node, List<String> marks) {
		return jdbc.query("select " + KnowledgeGrade.COLUMNS + """
				, d.id, d.title, v.id as ver_id, v.ver_seq, n.name as node_name, nullif(t.ctg, ?) as ctg, r.run_seq, r.emb_mdl, r.emb_dim
				from wrk_node room
				join knw_doc d on d.tnn_id = room.tnn_id and d.status = 'ACTIVE' and d.agn && ?
				join wrk_node n on n.id = d.wrk_node_id and (n.id = any(room.path) or n.kind = 'COMMON')
				join knw_doc_ver v on v.id = d.cur_ver_id
				join lateral (select run_seq, emb_mdl, emb_dim from knw_doc_run where doc_id = d.id and ver_id = d.cur_ver_id and status = 'DONE'
				    order by run_seq desc limit 1) r on true
				left join knw_doc_tag t on t.ver_id = v.id
				where room.id = ?
				order by array_position(room.path, n.id) desc nulls last, d.updated_at desc, d.id""",
				statement -> {
					statement.setString(1, TagPrompt.UNCLASSIFIED);
					statement.setArray(2, statement.getConnection().createArrayOf("text", marks.toArray()));
					statement.setObject(3, node);
				},
				(rs, row) -> {
					KnowledgeGrade grade = KnowledgeGrade.read(rs, grades.taggingEnabled());
					return grade.blocked() != null ? null : new KnowledgeScope.Target(rs.getObject("id", UUID.class), rs.getObject("ver_id", UUID.class),
							rs.getInt("ver_seq"), rs.getString("title"), rs.getString("node_name"), rs.getString("ctg"), rs.getInt("run_seq"),
							rs.getString("emb_mdl"), rs.getInt("emb_dim"), grade.settled());
				}).stream().filter(Objects::nonNull).toList();
	}
}
