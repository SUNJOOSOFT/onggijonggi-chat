package com.onggijonggi.api.chat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;

/**
 * Class Name : KnowledgeSources.java
 * Description : 서류철 원본의 예약·저장·확정·정리(knw_doc_end, #536). 저장하기 전에 정리 참조를 먼저 남기고 등록이 확정될 때만 빼므로,
 *               중간에 실패하거나 응답이 끊겨도 따로 보상하지 않는다 — 남은 참조를 보고 정리 작업이 원본을 지운다.
 *               방 문서와 같은 저장소를 쓴다. 저장 경로의 thread 자리는 서류철 문서 id, document 자리는 버전 id다(ETL도 같다).
 */
@Component
class KnowledgeSources {

	private static final Logger log = LoggerFactory.getLogger(KnowledgeSources.class);
	private final JdbcTemplate jdbc;
	private final ThreadSourceStorage storage;
	private final int maxFileBytes;
	@Value("${app.document.cleanup-enabled:true}") private boolean cleanupEnabled;

	KnowledgeSources(JdbcTemplate jdbc, ThreadSourceStorage storage, @Value("${app.knowledge.max-file-size}") DataSize maxFileSize) {
		this.jdbc = jdbc;
		this.storage = storage;
		this.maxFileBytes = Math.toIntExact(maxFileSize.toBytes());
	}

	record Reserved(UUID tenant, UUID document, UUID version, String hash, Instant expiresAt) { }
	private record Job(UUID tenant, UUID document, UUID version, String hash, int attempts) { }

	/** 부르는 쪽 트랜잭션에서 정리 참조를 남긴다. */
	Reserved reserve(UUID tenant, UUID document, UUID version, String hash) {
		Instant cleanupAt = jdbc.queryForObject("""
				insert into knw_doc_end(ver_id, doc_id, tnn_id, content_hash, next_at)
				values (?, ?, ?, ?, now() + ? * interval '1 second') returning next_at""",
				(rs, row) -> rs.getTimestamp(1).toInstant(), version, document, tenant, hash, ThreadDocumentService.CLEANUP_GRACE_SECONDS);
		return new Reserved(tenant, document, version, hash, cleanupAt
				.minusSeconds(ThreadDocumentService.CLEANUP_GRACE_SECONDS - ThreadDocumentService.RESERVATION_SECONDS));
	}

	/** 원본 통신이라 트랜잭션 밖에서 부른다. */
	void save(Reserved reserved, byte[] content) {
		storage.save(reserved.tenant(), reserved.document(), reserved.version(), reserved.hash(), content, reserved.expiresAt(), null);
	}

	/** 보관된 원본. 삭제된 문서인지는 부르는 쪽이 본다. */
	byte[] read(UUID tenant, UUID document, UUID version, String hash) {
		byte[] content = storage.readKnowledge(tenant, document, version, hash, maxFileBytes);
		if (!ThreadDocumentService.digest(content).equals(hash))
			throw ThreadDocumentException.storageUnavailable(new IllegalStateException("서류철 원본 digest 불일치: " + version));
		return content;
	}

	/** 등록을 확정하는 트랜잭션에서 정리 참조를 뺀다. 정리가 먼저 집어 갔으면 원본이 없을 수 있어 등록을 되돌린다. */
	void confirm(Reserved reserved) {
		if (jdbc.update("delete from knw_doc_end where ver_id = ? and att_cnt = 0", reserved.version()) != 1)
			throw ThreadDocumentException.storageUnavailable(
					new IllegalStateException("등록을 확정하기 전에 원본 정리가 먼저 시작됐다: " + reserved.version()));
	}

	/** 삭제하는 트랜잭션에서 그 문서의 모든 버전을 정리에 넘긴다. */
	void discard(UUID document) {
		jdbc.update("""
				insert into knw_doc_end(ver_id, doc_id, tnn_id, content_hash, next_at)
				select v.id, d.id, d.tnn_id, v.content_hash, now() from knw_doc_ver v join knw_doc d on d.id = v.doc_id
				where d.id = ?""", document);
	}

	@Scheduled(fixedDelayString = "${app.document.cleanup-delay-ms:10000}")
	void cleanup() {
		if (!cleanupEnabled) return;
		cleanupDue();
	}

	/** 제어된 테스트와 스케줄러가 같은 정리 루프를 쓴다. 원본을 지우는 동안(HTTP, 최대 60초) DB 잠금을 쥐지 않게 한 문장으로 선점한다. */
	void cleanupDue() {
		List<UUID> due = jdbc.queryForList("select ver_id from knw_doc_end where next_at <= now() order by next_at limit 20", UUID.class);
		for (UUID version : due) {
			try {
				List<Job> claimed = jdbc.query("""
						update knw_doc_end set att_cnt = att_cnt + 1, next_at = now() + ? * interval '1 second'
						where ver_id = ? and next_at <= now() returning tnn_id, doc_id, ver_id, content_hash, att_cnt""",
						(rs, row) -> new Job(rs.getObject("tnn_id", UUID.class), rs.getObject("doc_id", UUID.class),
								rs.getObject("ver_id", UUID.class), rs.getString("content_hash"), rs.getInt("att_cnt")),
						ThreadDocumentService.CLEANUP_LEASE_SECONDS, version);
				if (!claimed.isEmpty()) delete(claimed.get(0));
			} catch (RuntimeException failure) { log.error("서류철 원본 정리 기록 실패: {}", version, failure); }
		}
	}

	private void delete(Job job) {
		try {
			storage.delete(job.tenant(), job.document(), job.version(), job.hash(), null);
		} catch (RuntimeException failure) {
			jdbc.update("update knw_doc_end set err = 'SOURCE_DELETE_FAILED', next_at = now() + ? * interval '1 second' where ver_id = ?",
					ThreadDocumentService.CLEANUP_RETRY_SECONDS, job.version());
			if (job.attempts() >= ThreadDocumentService.CLEANUP_ALERT_ATTEMPTS)
				log.error("서류철 원본 정리가 {}회 연속 실패했다 — 워커·저장소 확인 필요: {}", job.attempts(), job.version(), failure);
			else log.warn("서류철 원본 정리 재시도 대기({}회): {}", job.attempts(), job.version(), failure);
			return;
		}
		jdbc.update("delete from knw_doc_end where ver_id = ?", job.version());
	}
}
