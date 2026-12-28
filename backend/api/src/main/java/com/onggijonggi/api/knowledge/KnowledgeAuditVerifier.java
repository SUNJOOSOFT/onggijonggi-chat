package com.onggijonggi.api.knowledge;

import com.onggijonggi.common.knowledge.KnowledgeAuditEntry;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : KnowledgeAuditVerifier.java
 * Description : 지식 변경 기록(knw_adt)의 해시 사슬을 처음부터 다시 계산하고 사슬 끝 표와 맞춰 손댄 흔적을 찾는다(#543). 어긋나면 서버
 *               로그에 남기고, 회사마다 마지막 결과를 knw_adt_vrf에 둔다. 자동으로 고치지 않는다.
 *               기록은 추가만 되므로 잠그지 않고 읽는다. 읽기와 덮어쓰기뿐이라 서버 두 대가 함께 돌아도 된다.
 *               기록·해시·사슬 끝을 모두 맞게 고친 것은 찾지 못한다(사슬 끝을 DB 밖에 고정하는 2차 개발의 몫이다).
 */
@Service
public class KnowledgeAuditVerifier {

	private static final Logger log = LoggerFactory.getLogger(KnowledgeAuditVerifier.class);
	private static final int PAGE_SIZE = 500;
	private static final int MAX_REPORTED = 100;
	private static final int MAX_LOGGED = 5;

	public enum Fault {
		/** 순번이 비었다. 이어서 여럿이 지워져도 빠진 첫 순번으로 한 번만 센다. */
		RECORD_MISSING,
		/** 내용이 저장된 해시와 맞지 않는다. */
		RECORD_CHANGED,
		/** 직전 기록의 해시와 이어지지 않는다. 직전 기록을 해시까지 함께 고친 경우다. */
		LINK_BROKEN,
		/** 사슬 끝 표가 마지막 기록과 다르거나 없다. */
		TAIL_MISMATCH
	}

	public record Break(long seq, Fault kind) {
	}

	/** breaks는 앞에서부터 100곳까지이고, 모두 몇 곳인지는 breakCount다. */
	public record Report(UUID tenantId, Instant checkedAt, long lastSeq, long breakCount, List<Break> breaks) {
	}

	private final JdbcTemplate jdbc;
	private final ObjectMapper objectMapper;
	/** 이 서버에서 검사가 도는 회사. */
	private final Set<UUID> running = ConcurrentHashMap.newKeySet();

	public KnowledgeAuditVerifier(JdbcTemplate jdbc, ObjectMapper objectMapper) {
		this.jdbc = jdbc;
		this.objectMapper = objectMapper;
	}

	/** 한 회사의 검사가 실패해도 나머지 회사는 검사한다. */
	@Scheduled(fixedDelayString = "${app.knowledge.audit.check-interval:1h}", initialDelayString = "${app.knowledge.audit.initial-delay:5m}")
	public void verifyAll() {
		// 기록 표도 함께 본다. 사슬 끝 행이 지워진 회사를 빠뜨리지 않는다.
		for (UUID tenantId : jdbc.queryForList("select tnn_id from knw_adt_tail union select tnn_id from knw_adt", UUID.class)) {
			if (running.add(tenantId)) run(tenantId);
		}
	}

	/** 회사 하나의 검사를 배경에서 시작한다(지식 감사 화면의 [무결성 검사]). 이미 도는 중이면 새로 돌리지 않는다. */
	public void start(UUID tenantId) {
		if (!running.add(tenantId)) return;
		try {
			Schedulers.boundedElastic().schedule(() -> run(tenantId));
		} catch (RuntimeException rejected) {
			running.remove(tenantId);
			throw rejected;
		}
	}

	public boolean isRunning(UUID tenantId) {
		return running.contains(tenantId);
	}

	private void run(UUID tenantId) {
		try {
			verify(tenantId);
		} catch (RuntimeException failure) {
			log.error("지식 변경 기록을 검사하지 못했다 tenantId={}", tenantId, failure);
		} finally {
			running.remove(tenantId);
		}
	}

	/** 회사 하나를 검사하고 결과를 남긴다. */
	public Report verify(UUID tenantId) {
		return verify(tenantId, PAGE_SIZE);
	}

	Report verify(UUID tenantId, int pageSize) {
		Instant checkedAt = Instant.now();
		// 한 문장으로 읽는다. 나눠 읽으면 그 사이에 남은 기록이 어긋남으로 보인다. 사슬 끝 행이 없으면 기록도 없어야 하므로 0으로 본다.
		Head head = jdbc.queryForObject("""
				select coalesce((select max(a.seq) from knw_adt a where a.tnn_id = c.id), 0) as max_seq,
				       coalesce(t.last_seq, 0) as last_seq, t.last_hash
				from (select ?::uuid as id) c left join knw_adt_tail t on t.tnn_id = c.id
				""", (rs, rowNum) -> new Head(rs.getLong("max_seq"), rs.getLong("last_seq"), rs.getString("last_hash")), tenantId);

		List<Break> breaks = new ArrayList<>();
		long seen = 0;
		String hash = null;
		while (seen < head.maxSeq()) {
			List<KnowledgeAuditEntry> page = jdbc.query("select " + KnowledgeAuditEntry.COLUMNS
					+ " from knw_adt where tnn_id = ? and seq > ? and seq <= ? order by seq limit ?", KnowledgeAuditEntry.MAPPER, tenantId,
					seen, head.maxSeq(), pageSize);
			// 검사하는 사이에 뒤쪽이 지워졌다. 아래에서 사슬 끝과 맞추면 드러난다.
			if (page.isEmpty()) break;
			for (KnowledgeAuditEntry entry : page) {
				// 어긋나도 저장된 해시로 이어 간다. 고칠 수 없는 기록이라 첫 어긋남에서 멈추면 그 뒤의 새 훼손을 영영 찾지 못한다.
				if (entry.seq() != seen + 1) breaks.add(new Break(seen + 1, Fault.RECORD_MISSING));
				else if (!Objects.equals(entry.previousHash(), hash)) breaks.add(new Break(entry.seq(), Fault.LINK_BROKEN));
				if (!intact(entry)) breaks.add(new Break(entry.seq(), Fault.RECORD_CHANGED));
				seen = entry.seq();
				hash = entry.hash();
			}
		}
		if (head.tailSeq() > seen) breaks.add(new Break(seen + 1, Fault.RECORD_MISSING));
		else if (head.tailSeq() < seen || !Objects.equals(head.tailHash(), hash)) breaks.add(new Break(seen, Fault.TAIL_MISMATCH));

		if (!breaks.isEmpty())
			log.error("지식 변경 기록이 어긋났다 tenantId={} count={} first={}", tenantId, breaks.size(),
					breaks.subList(0, Math.min(MAX_LOGGED, breaks.size())));
		Report report = new Report(tenantId, checkedAt, seen, breaks.size(),
				List.copyOf(breaks.subList(0, Math.min(MAX_REPORTED, breaks.size()))));
		save(report);
		return report;
	}

	private static boolean intact(KnowledgeAuditEntry entry) {
		try {
			return entry.expectedHash().equals(entry.hash());
		} catch (ArithmeticException outOfRange) {
			// 시각을 'infinity'로 고치면 계산이 넘친다. 예외로 두면 그 회사의 검사가 멈춰 지난번의 정상 결과가 그대로 보인다.
			return false;
		}
	}

	private void save(Report report) {
		jdbc.update("""
				insert into knw_adt_vrf(tnn_id, chc_at, last_seq, err_cnt, err_json) values (?, ?, ?, ?, ?::jsonb)
				on conflict (tnn_id) do update
				set chc_at = excluded.chc_at, last_seq = excluded.last_seq, err_cnt = excluded.err_cnt, err_json = excluded.err_json
				""", report.tenantId(), Timestamp.from(report.checkedAt()), report.lastSeq(), report.breakCount(),
				objectMapper.writeValueAsString(report.breaks()));
	}

	private record Head(long maxSeq, long tailSeq, String tailHash) {
	}
}
