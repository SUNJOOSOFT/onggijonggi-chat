package com.onggijonggi.common.knowledge;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Class Name : KnowledgeAuditWriter.java
 * Description : 지침·서류철·스킬·기억·등급의 변경을 고칠 수 없는 기록(knw_adt)에 남긴다(#543). BFF와 ETL이 함께 쓴다.
 *               변경과 같은 트랜잭션에서 아래 순서로 부른다.
 * <pre>{@code
 * try {
 *     return transactions.execute(tx -> {
 *         // 1. 권한 확인(재전송에도 최신 기준으로) 2. 대상 잠금
 *         var done = audits.replayed(request);               // 3. 상태 검사보다 먼저 본다
 *         if (done.isPresent()) return view(done.get());
 *         // 4. 상태 검사 5. 변경
 *         return view(audits.record(request, change));       // 6. 맨 마지막
 *     });
 * } catch (KnowledgeChangeReplayedException | DataIntegrityViolationException lost) {
 *     // 동시에 온 같은 요청에 졌을 수 있다. 내 변경은 되돌려졌으니 새 트랜잭션에서 앞 결과를 찾고, 없으면 원래 예외를 낸다.
 *     // 바꾸는 표의 유일 제약에 먼저 걸리면 JDBC는 DuplicateKeyException, JPA는 그 상위(DataIntegrityViolationException)로 나온다.
 *     return transactions.execute(tx -> view(audits.replayed(request).orElseThrow(() -> lost)));   // 권한 확인도 다시
 * }
 * }</pre>
 *               record는 회사의 사슬 끝 행을 커밋까지 잠근다. 그 뒤에 다른 행을 잠그면 서로 기다리다 멈출 수 있어 맨 마지막에 부르고,
 *               한 트랜잭션에서는 한 회사만 기록한다.
 *               기억 문장처럼 요청의 values에 내용을 넣을 수 없는 대상은 이 부품이 내용을 비교하지 못한다. 부르는 쪽이 replayed가 돌려준
 *               기록과 새 내용을 비교해, 다르면 KnowledgeRequestConflictException을 직접 던진다.
 */
@Service
public class KnowledgeAuditWriter {

	private final JdbcTemplate jdbc;
	private final TransactionTemplate joined;

	public KnowledgeAuditWriter(JdbcTemplate jdbc, PlatformTransactionManager manager) {
		this.jdbc = jdbc;
		this.joined = new TransactionTemplate(manager);
		this.joined.setPropagationBehavior(TransactionDefinition.PROPAGATION_MANDATORY);
	}

	/** 이미 끝난 요청이면 그 기록을 돌려준다. 같은 키에 내용이 다르면 KnowledgeRequestConflictException. */
	public Optional<KnowledgeAuditEntry> replayed(KnowledgeRequest request) {
		List<KnowledgeAuditEntry> done = jdbc.query("select * from knw_adt where tnn_id = ? and req_key = ?", KnowledgeAuditEntry.MAPPER,
				request.tenantId(), request.key());
		if (done.isEmpty()) return Optional.empty();
		if (!done.get(0).requestFingerprint().equals(request.fingerprint())) throw new KnowledgeRequestConflictException();
		return Optional.of(done.get(0));
	}

	/**
	 * 변경을 모두 끝낸 뒤 부르는 쪽 트랜잭션의 맨 마지막에 부른다. 거부하면 그 트랜잭션을 롤백만 되게 표시해, 부르는 쪽이 예외를
	 * 삼켜도 기록 없는 변경이 커밋되지 않는다.
	 */
	public KnowledgeAuditEntry record(KnowledgeRequest request, KnowledgeChange change) {
		return joined.execute(status -> append(status, request, change));
	}

	private KnowledgeAuditEntry append(TransactionStatus status, KnowledgeRequest request, KnowledgeChange change) {
		if (request.targetId() != null && !request.targetId().equals(change.targetId()))
			throw new IllegalArgumentException("요청한 대상과 바뀐 대상이 다르다: " + request.targetId() + ", " + change.targetId());
		// 밀린 JPA 변경을 먼저 내보낸다. 커밋 때 나가면 바꾼 행을 사슬 끝보다 늦게 잠근다.
		status.flush();
		// 회사 행은 권한 관리가 FOR UPDATE로 잡으므로 잠그지 않고 있는지만 본다.
		jdbc.update("insert into knw_adt_tail(tnn_id, last_seq) select id, 0 from tnn where id = ? on conflict (tnn_id) do nothing",
				request.tenantId());
		Tail tail = jdbc.query("select last_seq, last_hash from knw_adt_tail where tnn_id = ? for update",
				(rs, rowNum) -> new Tail(rs.getLong(1), rs.getString(2)), request.tenantId()).stream().findFirst()
				.orElseThrow(() -> new IllegalArgumentException("없는 회사다: " + request.tenantId()));
		// 사슬 끝을 잠근 뒤에 봐야, 동시에 온 같은 요청이 먼저 커밋한 기록을 놓치지 않는다.
		if (replayed(request).isPresent()) throw new KnowledgeChangeReplayedException();

		KnowledgeActor actor = request.actor();
		// timestamptz가 보존하는 마이크로초까지만 쓴다. 더 자세하면 읽어서 다시 계산한 해시가 달라진다.
		KnowledgeAuditEntry entry = new KnowledgeAuditEntry(request.tenantId(), tail.seq() + 1, request.targetKind().name(),
				change.targetId(), change.workspaceNodeId(), request.action(), actor.kind().name(), actor.userId(),
				actor.source() == null ? null : actor.source().name(), request.reason(), KnowledgeHash.json(change.before()),
				KnowledgeHash.json(change.after()), change.beforeContentHash(), change.afterContentHash(), request.key(),
				request.fingerprint(), Instant.now().truncatedTo(ChronoUnit.MICROS), tail.hash(), null);
		KnowledgeAuditEntry saved = jdbc.queryForObject("""
				insert into knw_adt(tnn_id, seq, trg_kind, trg_id, wrk_node_id, evt_kind, act_kind, act_user_id, src_kind, rsn, bfr_json,
				    aft_json, bfr_content_hash, aft_content_hash, req_key, req_fgpt, created_at, prv_hash, hash)
				values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::json, ?::json, ?, ?, ?, ?, ?, ?, ?)
				returning *
				""", KnowledgeAuditEntry.MAPPER, entry.tenantId(), entry.seq(), entry.targetKind(), entry.targetId(),
				entry.workspaceNodeId(), entry.action(), entry.actorKind(), entry.actorUserId(), entry.source(), entry.reason(),
				entry.beforeJson(), entry.afterJson(), entry.beforeContentHash(), entry.afterContentHash(), entry.requestKey(),
				entry.requestFingerprint(), Timestamp.from(entry.createdAt()), entry.previousHash(), entry.expectedHash());
		jdbc.update("update knw_adt_tail set last_seq = ?, last_hash = ? where tnn_id = ?", saved.seq(), saved.hash(), saved.tenantId());
		return saved;
	}

	private record Tail(long seq, String hash) {
	}
}
