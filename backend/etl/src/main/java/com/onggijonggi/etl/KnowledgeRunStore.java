package com.onggijonggi.etl;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Class Name : KnowledgeRunStore.java
 * Description : 서류철 처리 회차(knw_doc_run)의 선점·연장·완료·실패·재시도·정리 표시(#536). 선점과 소유 규칙은 방 문서(RunStore)와 같다.
 *               Job·Stale의 대응: thread = 서류철 문서 id, document = 버전 id. 원본 경로·청크 ID·색인 조회가 모두 이 대응을 따른다.
 *               잠금 순서는 문서(knw_doc) → 회차로 BFF와 같고, 버전 상태도 문서 잠금 안에서만 바꾼다.
 *               처리하는 동안 현재 버전(cur_ver_id)과 그 청크는 그대로다. 현재 버전을 다시 처리할 때도 같다.
 *               빈으로 두지 않는다 — RunQueue가 둘이 되면 방 문서 쪽 주입이 모호해진다(KnowledgeIngestion이 직접 만든다).
 */
class KnowledgeRunStore implements RunQueue {

	/** 로그에서 방 문서 처리와 구분하는 이름(Job.kind). 표에는 저장하지 않는다. */
	static final String KIND = "KNOWLEDGE";
	/** 한 번의 claim에서 취소·실패로 넘길 수 있는 회차 수. 넘으면 다음 폴링에서 다시 본다. */
	private static final int MAX_SKIPS = 20;
	/** 잠그기 전에 고르는 후보 수. */
	private static final int CANDIDATES = 5;

	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;

	KnowledgeRunStore(JdbcTemplate jdbc, PlatformTransactionManager manager) {
		this.jdbc = jdbc;
		this.transactions = new TransactionTemplate(manager);
	}

	@Override
	public RunStore.Job claim(Duration lease, int maxAttempts) {
		for (int skipped = 0; skipped < MAX_SKIPS; skipped++) {
			Claim claim = transactions.execute(tx -> claimOne(lease, maxAttempts));
			if (claim == null) return null;
			if (claim.job() != null) return claim.job();
		}
		return null;
	}

	/** job이 null이면 처리하지 않고 끝낸 회차다. 다음 후보를 본다. */
	private record Claim(RunStore.Job job) { }

	private Claim claimOne(Duration lease, int maxAttempts) {
		// 후보는 잠그지 않고 고른 뒤 문서 → 회차 순서로 잠근다.
		var candidates = jdbc.queryForList("select id, doc_id, ver_id from knw_doc_run where status in ('PENDING', 'RUNNING')"
				+ " and next_at <= now() order by next_at, id limit " + CANDIDATES);
		for (var candidate : candidates) {
			UUID run = (UUID) candidate.get("id");
			UUID document = (UUID) candidate.get("doc_id");
			UUID version = (UUID) candidate.get("ver_id");
			lock(document);
			var locked = jdbc.queryForList("select status, att_cnt from knw_doc_run where id = ? and status in ('PENDING', 'RUNNING')"
					+ " and next_at <= now() for update skip locked", run);
			if (locked.isEmpty()) continue;
			if (!processing(document, version)) {
				finish(run, "CANCELLED", null);
				return new Claim(null);
			}
			// 시한이 지난 RUNNING은 처리 중에 워커가 죽은 회차다. 워커를 죽이는 문서가 끝없이 다시 집히지 않게 여기서도 상한을 본다.
			if ("RUNNING".equals(locked.get(0).get("status")) && (Integer) locked.get(0).get("att_cnt") >= maxAttempts) {
				failLocked(run, document, version, RunStore.RETRY_EXHAUSTED);
				return new Claim(null);
			}
			jdbc.update("update knw_doc_run set status = 'RUNNING', att_cnt = att_cnt + 1, next_at = now() + ? * interval '1 millisecond',"
					+ " updated_at = now() where id = ?", lease.toMillis(), run);
			return new Claim(jdbc.queryForObject("select d.tnn_id, r.run_seq, r.att_cnt, v.file_name, v.content_hash from knw_doc_run r"
					+ " join knw_doc_ver v on v.id = r.ver_id join knw_doc d on d.id = r.doc_id where r.id = ?",
					(rs, row) -> new RunStore.Job(run, version, rs.getObject(1, UUID.class), document, rs.getInt(2), rs.getInt(3),
							rs.getString(4), rs.getString(5), null, KIND), run));
		}
		return null;
	}

	@Override
	public boolean extend(RunStore.Job job, Duration lease) {
		return jdbc.update("update knw_doc_run r set next_at = now() + ? * interval '1 millisecond', updated_at = now()"
				+ " where r.id = ? and r.status = 'RUNNING' and r.att_cnt = ?"
				+ " and exists (select 1 from knw_doc_ver v join knw_doc d on d.id = v.doc_id"
				+ " where v.id = r.ver_id and v.status = 'PROCESSING' and d.status = 'ACTIVE')",
				lease.toMillis(), job.run(), job.attempts()) == 1;
	}

	/**
	 * 모든 청크를 적재·대조한 뒤 이 버전을 현재 버전으로 바꾼다. 회차 완료와 한 트랜잭션이라, 검색이 새 버전을 보는 순간 그 청크는 이미
	 * 색인에 있다. 그사이 삭제됐으면 false이고 회차는 CANCELLED가 된다.
	 */
	@Override
	public boolean complete(RunStore.Job job, int chunks, String model, int dimensions, String chunking) {
		return Boolean.TRUE.equals(transactions.execute(tx -> {
			lock(job.thread());
			if (!owned(job)) return false;
			if (!processing(job.thread(), job.document())) {
				finish(job.run(), "CANCELLED", null);
				return false;
			}
			jdbc.update("update knw_doc_ver set status = 'READY' where id = ?", job.document());
			jdbc.update("update knw_doc set cur_ver_id = ?, updated_at = now() where id = ?", job.document(), job.thread());
			jdbc.update("update knw_doc_run set status = 'DONE', err = null, emb_mdl = ?, emb_dim = ?, chnk_cnf = ?, chunk_cnt = ?,"
					+ " updated_at = now() where id = ?", model, dimensions, chunking, chunks, job.run());
			return true;
		}));
	}

	@Override
	public void fail(RunStore.Job job, String code) {
		transactions.executeWithoutResult(tx -> {
			lock(job.thread());
			if (owned(job)) failLocked(job.run(), job.thread(), job.document(), code);
		});
	}

	/**
	 * 문서 잠금 안에서 회차를 실패로 끝낸다. 현재 버전을 다시 처리하다 실패했으면 버전은 READY로 돌아간다 — 이전 회차의 청크가 남아 계속
	 * 검색된다. 사유는 회차에 남는다. 그사이 삭제된 문서면 실패가 아니라 취소다(원본이 먼저 지워져 읽기에 실패한 경우 등).
	 */
	private void failLocked(UUID run, UUID document, UUID version, String code) {
		boolean failed = processing(document, version);
		if (failed)
			jdbc.update("update knw_doc_ver v set status = case when d.cur_ver_id = v.id then 'READY' else 'FAILED' end"
					+ " from knw_doc d where d.id = v.doc_id and v.id = ?", version);
		finish(run, failed ? "FAILED" : "CANCELLED", code);
	}

	@Override
	public void retryLater(RunStore.Job job, String code, Duration delay) {
		jdbc.update("update knw_doc_run set status = 'PENDING', err = ?, next_at = now() + ? * interval '1 millisecond', updated_at = now()"
				+ " where id = ? and status = 'RUNNING' and att_cnt = ?", code, delay.toMillis(), job.run(), job.attempts());
	}

	/** 한계는 RunStore.release와 같다(ETL은 한 인스턴스로 띄운다). */
	@Override
	public void release(RunStore.Job job) {
		jdbc.update("update knw_doc_run set status = 'PENDING', att_cnt = att_cnt - 1, next_at = now(), updated_at = now()"
				+ " where id = ? and status = 'RUNNING' and att_cnt = ?", job.run(), job.attempts());
	}

	@Override
	public void cancel(RunStore.Job job) {
		jdbc.update("update knw_doc_run set status = 'CANCELLED', updated_at = now() where id = ? and status = 'RUNNING' and att_cnt = ?",
				job.run(), job.attempts());
	}

	private void lock(UUID document) {
		jdbc.queryForList("select id from knw_doc where id = ? for update", document);
	}

	/** 문서 잠금 안에서 본다. 삭제되지 않은 문서의 처리 중인 버전인가. */
	private boolean processing(UUID document, UUID version) {
		return !jdbc.queryForList("select v.id from knw_doc_ver v join knw_doc d on d.id = v.doc_id"
				+ " where d.id = ? and v.id = ? and d.status = 'ACTIVE' and v.status = 'PROCESSING'", document, version).isEmpty();
	}

	/** 이 워커가 아직 이 회차를 쥐고 있는가(RunStore.owned와 같은 규칙). */
	private boolean owned(RunStore.Job job) {
		return !jdbc.queryForList("select id from knw_doc_run where id = ? and status = 'RUNNING' and att_cnt = ? for update",
				job.run(), job.attempts()).isEmpty();
	}

	private void finish(UUID run, String status, String code) {
		jdbc.update("update knw_doc_run set status = ?, err = coalesce(?, err), updated_at = now() where id = ?", status, code, run);
	}

	/**
	 * 청크를 지울 회차. 실패·취소된 회차와 삭제된 문서의 완료 회차를 먼저, 남은 자리에 새 회차로 대체된 완료 회차를 본다. 대체는 버전이 아니라
	 * 문서 안에서 따진다 — 새 버전이 끝나면 이전 버전의 회차가 대상이다. grace를 두는 이유는 RunStore.stale과 같다.
	 */
	List<RunStore.Stale> stale(int limit, Duration grace) {
		List<RunStore.Stale> due = new ArrayList<>(jdbc.query("select r.id, r.ver_id, r.run_seq from knw_doc_run r"
				+ " join knw_doc d on d.id = r.doc_id where r.status in ('DONE', 'FAILED', 'CANCELLED')"
				+ " and (r.status in ('FAILED', 'CANCELLED') or d.status <> 'ACTIVE') order by r.updated_at limit ?", STALE, limit));
		if (due.size() < limit)
			due.addAll(jdbc.query("select r.id, r.ver_id, r.run_seq from knw_doc_run r join knw_doc d on d.id = r.doc_id"
					+ " where r.status = 'DONE' and d.status = 'ACTIVE'"
					+ " and exists (select 1 from knw_doc_run n where n.doc_id = r.doc_id and n.status = 'DONE' and n.run_seq > r.run_seq"
					+ " and n.updated_at <= now() - ? * interval '1 millisecond')"
					+ " order by r.updated_at limit ?", STALE, grace.toMillis(), limit - due.size()));
		return due;
	}

	private static final RowMapper<RunStore.Stale> STALE =
			(rs, row) -> new RunStore.Stale(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getInt(3));

	/** 정리에 실패한 회차를 정리 순서의 뒤로 미룬다. */
	void postpone(RunStore.Stale stale) {
		jdbc.update("update knw_doc_run set updated_at = now() where id = ? and status in ('DONE', 'FAILED', 'CANCELLED')", stale.run());
	}

	void purged(RunStore.Stale stale) {
		jdbc.update("update knw_doc_run set status = 'PURGED', updated_at = now() where id = ? and status in ('DONE', 'FAILED', 'CANCELLED')",
				stale.run());
	}
}
