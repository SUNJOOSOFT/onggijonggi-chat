package com.onggijonggi.etl;

import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.document.KnowledgeGrade;
import com.onggijonggi.common.document.TagPrompt;
import com.onggijonggi.common.knowledge.KnowledgeActor;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import com.onggijonggi.common.knowledge.KnowledgeChange;
import com.onggijonggi.common.knowledge.KnowledgeRequest;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Class Name : KnowledgeTagStore.java
 * Description : 서류철 버전의 카테고리와 보안 등급(knw_doc_tag, #536·#545)의 대상 조회와 저장. 회차가 아니라 버전 단위다. 모델이 함께 준
 *               키워드·요약은 버린다. 등급이 정해져야 서류철이 검색되므로(KnowledgeGrade), 모델이 등급을 빠뜨린 버전도 실패와 같은 간격으로 다시 한다.
 *               태깅하는 동안 문서가 삭제되거나 새 버전으로 바뀌어도 그대로 저장한다. 버전 행은 지우지 않으므로 태그 한 줄이 남을 뿐이고,
 *               새 버전은 다음 바퀴에 대상이 된다.
 */
@Component
public class KnowledgeTagStore {

	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final KnowledgeAuditWriter audits;

	public KnowledgeTagStore(JdbcTemplate jdbc, PlatformTransactionManager manager, KnowledgeAuditWriter audits) {
		this.jdbc = jdbc;
		this.transactions = new TransactionTemplate(manager);
		this.audits = audits;
	}

	/**
	 * 태깅할 버전 하나. Job의 thread는 서류철 문서, document는 버전이다(KnowledgeRunStore와 같은 대응). 회차 ID·번호·시도 횟수는 쓰지 않는다.
	 * 대상은 삭제되지 않은 문서의 현재 버전 가운데 태그가 없거나, 다시 할 때가 됐거나(실패했거나 등급이 없거나 설정 지문이 다름), 등급이 없고
	 * 설정 지문이 다른 것이다. 등급이 없어 검색에 쓰이지 않는 것부터 한다. 태그 없음(등급 칸이 생기기 전의 태그 포함) → 실패 재시도 → 재태깅 순서다.
	 */
	public Optional<RunStore.Job> next(String fingerprint) {
		return jdbc.query("select v.id, d.tnn_id, d.id, v.file_name, v.content_hash from knw_doc d join knw_doc_ver v on v.id = d.cur_ver_id"
				+ " left join knw_doc_tag t on t.ver_id = v.id"
				+ " where d.status = 'ACTIVE' and (t.ver_id is null"
				+ " or (t.next_at <= now() and (t.grd is null or t.tag_cnf <> ?))"
				+ " or (t.grd is null and t.tag_cnf <> ?))"
				+ " order by case when t.ver_id is null or (t.grd is null and t.err is null) then 0 when t.grd is null then 1 else 2 end,"
				+ " v.created_at, v.id limit 1",
				(rs, row) -> new RunStore.Job(null, rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), 0, 0,
						rs.getString(4), rs.getString(5), null, KnowledgeRunStore.KIND),
				fingerprint, fingerprint).stream().findFirst();
	}

	/**
	 * 태그를 남긴다. 현재 버전의 판정으로 최종 등급이 올라갔으면 시스템 변경으로 기록한다. 관리 API도 문서 행을 먼저 잠그므로 등급 변경·이동과
	 * 서로 앞서지 않는다. 모델이 등급을 빠뜨렸으면 이 버전의 이전 판정을 지키고, 이전 판정도 없으면 saveFailed와 같은 간격으로 다시 하게 둔다.
	 */
	public void saveDone(RunStore.Job target, TagPrompt.Tags tags, String fingerprint, Duration firstDelay, Duration maxDelay) {
		transactions.executeWithoutResult(tx -> {
			jdbc.queryForList("select id from knw_doc where id = ? for update", target.thread());
			KnowledgeGrade before = grade(target);
			String grade = tags.grade() == null ? null : tags.grade().name();
			jdbc.update("insert into knw_doc_tag(ver_id, ctg, tag_cnf, grd, grd_rsn, att_cnt, err, next_at)"
					+ " values (?, ?, ?, ?, ?, ?, ?, now() + ? * interval '1 millisecond')"
					+ " on conflict (ver_id) do update set ctg = excluded.ctg, tag_cnf = excluded.tag_cnf, updated_at = now(),"
					+ " grd = coalesce(excluded.grd, knw_doc_tag.grd),"
					// 이유는 등급과 짝이다. 따로 채우면 새 등급에 옛 이유가 붙는다.
					+ " grd_rsn = case when excluded.grd is null then knw_doc_tag.grd_rsn else excluded.grd_rsn end,"
					+ " att_cnt = case when coalesce(excluded.grd, knw_doc_tag.grd) is null then knw_doc_tag.att_cnt + 1 else 0 end,"
					+ " err = case when knw_doc_tag.grd is null then excluded.err end,"
					+ " next_at = case when coalesce(excluded.grd, knw_doc_tag.grd) is null then " + RETRY_AT + " else now() end",
					target.document(), tags.category(), fingerprint, grade, tags.gradeReason(), grade == null ? 1 : 0,
					grade == null ? TagStore.GRADE_MISSING : null, grade == null ? firstDelay.toMillis() : 0, maxDelay.toMillis(),
					firstDelay.toMillis());
			if (before != null && tags.grade() != null) recordRaise(target, before, before.judge(tags.grade()));
		});
	}

	/** 다시 할 시각. 잇따를수록 두 배씩 늘려 상한까지 간다. 값은 상한, 첫 간격 순서다. */
	private static final String RETRY_AT =
			"now() + least(?, ? * power(2, least(knw_doc_tag.att_cnt, 20))) * interval '1 millisecond'";

	/** 이 버전이 삭제되지 않은 문서의 현재 버전이고 관리자가 등급을 골랐으면 그 등급. 아니면 최종 등급이 없어 null이다. */
	private KnowledgeGrade grade(RunStore.Job target) {
		// 이 작업이 돌고 있으므로 태깅은 켜져 있다.
		return jdbc.query("select " + KnowledgeGrade.COLUMNS + " from knw_doc d left join knw_doc_tag t on t.ver_id = d.cur_ver_id"
				+ " where d.id = ? and d.cur_ver_id = ? and d.status = 'ACTIVE' and d.hmn_grd is not null",
				(rs, row) -> KnowledgeGrade.read(rs, true), target.thread(), target.document()).stream().findFirst().orElse(null);
	}

	/** 새 버전의 첫 판정은 관리자가 고른 등급과 견준다. 판정 전이라 최종 등급이 없었다. 판정의 이유는 본문을 담을 수 있어 지울 수 없는 기록에 넣지 않는다. */
	private void recordRaise(RunStore.Job target, KnowledgeGrade before, KnowledgeGrade after) {
		Grade raised = after.settled();
		if (raised.compareTo(before.known()) <= 0) return;
		int version = jdbc.queryForObject("select ver_seq from knw_doc_ver where id = ?", Integer.class, target.document());
		audits.record(new KnowledgeRequest(target.tenant(), UUID.randomUUID(), KnowledgeActor.system(KnowledgeActor.Source.ETL),
				KnowledgeTargetKind.GRADE, target.thread(), "RAISED", null,
				KnowledgeGrade.requested(KnowledgeGrade.DOCUMENT, raised, after.picked())),
				new KnowledgeChange(target.thread(), jdbc.queryForObject("select wrk_node_id from knw_doc where id = ?", UUID.class, target.thread()),
						KnowledgeGrade.recorded(KnowledgeGrade.DOCUMENT, before.known(), before.picked(), version),
						KnowledgeGrade.recorded(KnowledgeGrade.DOCUMENT, raised, after.picked(), version), null, null));
	}

	/**
	 * 실패를 남긴다. 다음 시도는 firstDelay 뒤이고 잇따를수록 두 배씩 늘려 maxDelay까지 간다. 이미 등급이 있으면 태그와 그 지문은 그대로
	 * 두고 간격만 둔다 — 지문이 옛것이라 간격이 지나면 다시 대상이 된다. 등급이 없으면 지금 지문으로 맞춘다. 옛 지문을 두면 간격을 기다리지 않는다.
	 */
	public void saveFailed(UUID version, String code, String fingerprint, Duration firstDelay, Duration maxDelay) {
		jdbc.update("insert into knw_doc_tag(ver_id, tag_cnf, att_cnt, err, next_at) values (?, ?, 1, ?, now() + ? * interval '1 millisecond')"
				+ " on conflict (ver_id) do update set att_cnt = knw_doc_tag.att_cnt + 1, err = excluded.err,"
				+ " next_at = " + RETRY_AT + ", updated_at = now(),"
				+ " tag_cnf = case when knw_doc_tag.grd is null then excluded.tag_cnf else knw_doc_tag.tag_cnf end",
				version, fingerprint, code, firstDelay.toMillis(), maxDelay.toMillis(), firstDelay.toMillis());
	}

	/** 실패의 대기 간격을 풀어 바로 다시 대상이 되게 한다(ETL 기동 때, TagStore.releaseFailures와 같은 이유). 풀어 준 행 수를 돌려준다. */
	public int releaseFailures() {
		return jdbc.update("update knw_doc_tag set next_at = now(), att_cnt = 0, updated_at = now() where err is not null and next_at > now()");
	}
}
