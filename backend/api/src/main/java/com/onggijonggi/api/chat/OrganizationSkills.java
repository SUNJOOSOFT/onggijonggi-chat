package com.onggijonggi.api.chat;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Class Name : OrganizationSkills.java
 * Description : 방에서 쓸 수 있는 조직 스킬(이슈 #540)을 읽는다. 범위는 방이 놓인 노드로만 정하고 부른 사람의 권한은 보지 않는다. 저장과 관리는
 *               KnowledgeSkillService가 한다.
 */
@Component
class OrganizationSkills {

	private final JdbcTemplate jdbc;

	OrganizationSkills(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 방 노드와 그 상위 노드, 그 회사의 COMMON에 붙은 사용 중인 스킬. 방 노드 → 가까운 상위 → COMMON 순서이고 같은 노드 안에서는 이름순이다.
	 * 본문은 부를 때 이 목록에 실린 버전으로 읽는다 — 버전 행은 바뀌지 않아, 그사이 고치거나 끈 스킬도 목록에서 본 대로 나온다.
	 */
	List<SkillDefinition> usableBlocking(UUID threadId) {
		return jdbc.query("""
				select s.id, s.name, s.agn, v.ver, v.lbl, v.dsc
				  from thr t
				  join wrk_node r on r.id = t.wrk_node_id
				  join wrk_node n on n.tnn_id = r.tnn_id and (n.id = any(r.path) or n.kind = 'COMMON')
				  join knw_skl s on s.wrk_node_id = n.id and s.status = 'ACTIVE'
				  join knw_skl_ver v on v.skl_id = s.id and v.ver = s.cur_ver
				 where t.id = ?
				 order by n.kind = 'COMMON', cardinality(n.path) desc, s.name collate "C"
				""", (rs, row) -> {
			UUID id = rs.getObject("id", UUID.class);
			int version = rs.getInt("ver");
			List<String> marks = KnowledgeDocumentService.agents(rs);
			Set<Agent> experts = EnumSet.noneOf(Agent.class);
			for (Agent agent : Agent.values()) {
				if (marks.contains(agent.key())) experts.add(agent);
			}
			return new SkillDefinition(rs.getString("name"), rs.getString("lbl"), rs.getString("dsc"), marks.contains(SkillDefinitions.COMMON),
					experts, () -> bodyBlocking(id, version), id + ":" + version);
		}, threadId);
	}

	private String bodyBlocking(UUID skill, int version) {
		return jdbc.queryForObject("select content from knw_skl_ver where skl_id = ? and ver = ?", String.class, skill, version);
	}
}
