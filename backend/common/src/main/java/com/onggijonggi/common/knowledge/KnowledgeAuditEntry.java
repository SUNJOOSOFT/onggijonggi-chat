package com.onggijonggi.common.knowledge;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;

/**
 * Class Name : KnowledgeAuditEntry.java
 * Description : 저장된 지식 변경 기록(knw_adt) 한 줄. 손댄 흔적을 찾으려면 저장된 글자 그대로 다시 계산해야 하므로, 종류와 전후 값을
 *               enum이나 객체로 바꾸지 않는다.
 */
public record KnowledgeAuditEntry(UUID tenantId, long seq, String targetKind, UUID targetId, UUID workspaceNodeId, String action,
		String actorKind, UUID actorUserId, String source, String reason, String beforeJson, String afterJson,
		String beforeContentHash, String afterContentHash, UUID requestKey, String requestFingerprint, Instant createdAt,
		String previousHash, String hash) {

	/** 해시 형식 번호. 칸을 더하거나 계산을 바꾸면 이 번호를 표에 칸으로 두고 기록마다 가려야 한다. */
	private static final String FORMAT = "1";

	/** MAPPER가 읽는 칸. `*`로 읽으면 칸을 더하는 배포 때, 떠 있던 연결의 첫 기록이 "cached plan must not change result type"으로 실패한다. */
	public static final String COLUMNS = "tnn_id, seq, trg_kind, trg_id, wrk_node_id, evt_kind, act_kind, act_user_id, src_kind, rsn, "
			+ "bfr_json, aft_json, bfr_content_hash, aft_content_hash, req_key, req_fgpt, created_at, prv_hash, hash";

	public static final RowMapper<KnowledgeAuditEntry> MAPPER = (rs, rowNum) -> new KnowledgeAuditEntry(
			rs.getObject("tnn_id", UUID.class), rs.getLong("seq"), rs.getString("trg_kind"), rs.getObject("trg_id", UUID.class),
			rs.getObject("wrk_node_id", UUID.class), rs.getString("evt_kind"), rs.getString("act_kind"),
			rs.getObject("act_user_id", UUID.class), rs.getString("src_kind"), rs.getString("rsn"), rs.getString("bfr_json"),
			rs.getString("aft_json"), rs.getString("bfr_content_hash"), rs.getString("aft_content_hash"),
			rs.getObject("req_key", UUID.class), rs.getString("req_fgpt"), rs.getObject("created_at", OffsetDateTime.class).toInstant(),
			rs.getString("prv_hash"), rs.getString("hash"));

	/** hash를 뺀 모든 칸으로 다시 계산한 해시. 저장된 hash와 다르면 누가 고친 것이다. */
	public String expectedHash() {
		return KnowledgeHash.of(FORMAT, tenantId, seq, targetKind, targetId, workspaceNodeId, action, actorKind, actorUserId, source,
				reason, beforeJson, afterJson, beforeContentHash, afterContentHash, requestKey, requestFingerprint,
				ChronoUnit.MICROS.between(Instant.EPOCH, createdAt), previousHash);
	}
}
