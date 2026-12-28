package com.onggijonggi.api.authz;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Class Name : WorkspaceKnowledge.java
 * Description : 노드에 활성 서류철(#536)이나 유효한 확정 기억(#541), 사용 중인 스킬(#540)이 붙어 있는지 본다. 노드를 비활성화하는 두 길(권한
 *               관리, 배포 설정)이 DB 트리거에 걸리기 전에 함께 쓴다. 두 길 모두 고객사 행을 FOR UPDATE로 잠근 뒤 부르므로, 그 행을
 *               FOR SHARE로 잠그는 서류철 · 스킬 변경, 기억 저장과 겹치지 않는다.
 */
@Component
class WorkspaceKnowledge {

	private final JdbcTemplate jdbc;

	WorkspaceKnowledge(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	boolean attachedTo(UUID node) {
		return Boolean.TRUE.equals(jdbc.queryForObject("""
				select exists(select 1 from knw_doc where wrk_node_id = ? and status = 'ACTIVE')
					or exists(select 1 from knw_mem where wrk_node_id = ? and status = 'CONFIRMED' and (vld_unt is null or vld_unt > now()))""",
				Boolean.class, node, node));
	}

	/** 사용 안 함이거나 초안인 스킬은 답변에 쓰이지 않아 막지 않는다. */
	boolean skillAttachedTo(UUID node) {
		return Boolean.TRUE.equals(jdbc.queryForObject(
				"select exists(select 1 from knw_skl where wrk_node_id = ? and status = 'ACTIVE')", Boolean.class, node));
	}
}
