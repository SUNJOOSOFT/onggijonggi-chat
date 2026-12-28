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
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Class Name : SkillTagStore.java
 * Description : 조직 스킬 버전의 보안 등급(knw_skl_tag, #540)의 대상 조회와 저장. 대상을 고르는 순서, 다시 하는 간격, 등급이 올라갔을 때의
 *               기록은 서류철(KnowledgeTagStore)과 같다. 스킬에는 카테고리가 없어 등급만 남긴다.
 *               초안은 판정하지 않는다. 승인하면 그때 대상이 된다. 사용하지 않는 스킬은 판정한다 — 다시 켰을 때 기다리지 않는다.
 */
@Component
public class SkillTagStore {

	/** 판정할 스킬의 버전 하나. */
	public record Target(UUID tenant, UUID skill, int version, String label, String description, String body) {

		/** 모델에 주는 글. 이름과 설명도 도구 설명에 실려 모델이 읽으므로 함께 판정한다. */
		String text() {
			return label + "\n" + description + "\n\n" + body;
		}
	}

	/** 다시 할 시각. 잇따를수록 두 배씩 늘려 상한까지 간다. 값은 상한, 첫 간격 순서다. */
	private static final String RETRY_AT =
			"now() + least(?, ? * power(2, least(knw_skl_tag.att_cnt, 20))) * interval '1 millisecond'";

	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final KnowledgeAuditWriter audits;

	public SkillTagStore(JdbcTemplate jdbc, PlatformTransactionManager manager, KnowledgeAuditWriter audits) {
		this.jdbc = jdbc;
		this.transactions = new TransactionTemplate(manager);
		this.audits = audits;
	}

	/** 현재 버전에 등급이 없거나, 다시 할 때가 됐거나, 태깅 설정이 바뀐 스킬 하나. 처음 하는 것 → 실패 재시도 → 다시 판정 순서다. */
	public Optional<Target> next(String fingerprint) {
		return jdbc.query("select s.tnn_id, s.id, v.ver, v.lbl, v.dsc, v.content from knw_skl s"
				+ " join knw_skl_ver v on v.skl_id = s.id and v.ver = s.cur_ver left join knw_skl_tag t on t.skl_id = s.id and t.ver = s.cur_ver"
				+ " where s.status in ('ACTIVE', 'DISABLED') and (t.skl_id is null"
				+ " or (t.next_at <= now() and (t.grd is null or t.tag_cnf <> ?))"
				+ " or (t.grd is null and t.tag_cnf <> ?))"
				+ " order by case when t.skl_id is null then 0 when t.grd is null then 1 else 2 end, v.created_at, s.id limit 1",
				(rs, row) -> new Target(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getInt(3), rs.getString(4), rs.getString(5),
						rs.getString(6)),
				fingerprint, fingerprint).stream().findFirst();
	}

	/**
	 * 판정을 남긴다. 현재 버전의 판정으로 최종 등급이 올라갔으면 시스템 변경으로 기록한다. 관리 API도 스킬 행을 먼저 잠그므로 등급 변경, 이동, 승인과
	 * 서로 앞서지 않는다. 모델이 등급을 빠뜨렸으면 이 버전의 이전 판정을 지키고, 이전 판정도 없으면 saveFailed와 같은 간격으로 다시 하게 둔다.
	 */
	public void saveDone(Target target, TagPrompt.Tags tags, String fingerprint, Duration firstDelay, Duration maxDelay) {
		transactions.executeWithoutResult(tx -> {
			jdbc.queryForList("select id from knw_skl where id = ? for update", target.skill());
			KnowledgeGrade before = grade(target);
			String grade = tags.grade() == null ? null : tags.grade().name();
			jdbc.update("insert into knw_skl_tag(skl_id, ver, tag_cnf, grd, grd_rsn, att_cnt, err, next_at)"
					+ " values (?, ?, ?, ?, ?, ?, ?, now() + ? * interval '1 millisecond')"
					+ " on conflict (skl_id, ver) do update set tag_cnf = excluded.tag_cnf, updated_at = now(),"
					+ " grd = coalesce(excluded.grd, knw_skl_tag.grd),"
					// 이유는 등급과 짝이다. 따로 채우면 새 등급에 옛 이유가 붙는다.
					+ " grd_rsn = case when excluded.grd is null then knw_skl_tag.grd_rsn else excluded.grd_rsn end,"
					+ " att_cnt = case when coalesce(excluded.grd, knw_skl_tag.grd) is null then knw_skl_tag.att_cnt + 1 else 0 end,"
					+ " err = case when knw_skl_tag.grd is null then excluded.err end,"
					+ " next_at = case when coalesce(excluded.grd, knw_skl_tag.grd) is null then " + RETRY_AT + " else now() end",
					target.skill(), target.version(), fingerprint, grade, tags.gradeReason(), grade == null ? 1 : 0,
					grade == null ? TagStore.GRADE_MISSING : null, grade == null ? firstDelay.toMillis() : 0, maxDelay.toMillis(),
					firstDelay.toMillis());
			if (before != null && tags.grade() != null) recordRaise(target, before, before.judge(tags.grade()));
		});
	}

	/** 이 버전이 삭제되지 않은 스킬의 현재 버전이고 관리자가 등급을 골랐으면 그 등급. 아니면 최종 등급이 없어 null이다. */
	private KnowledgeGrade grade(Target target) {
		// 이 작업이 돌고 있으므로 태깅은 켜져 있다.
		return jdbc.query("select " + KnowledgeGrade.SKILL_COLUMNS + " from knw_skl s left join knw_skl_tag t on t.skl_id = s.id and t.ver = s.cur_ver"
				+ " where s.id = ? and s.cur_ver = ? and s.status <> 'DELETED' and s.hmn_grd is not null",
				(rs, row) -> KnowledgeGrade.read(rs, true), target.skill(), target.version()).stream().findFirst().orElse(null);
	}

	/** 판정의 이유는 본문을 담을 수 있어 지울 수 없는 기록에 넣지 않는다. */
	private void recordRaise(Target target, KnowledgeGrade before, KnowledgeGrade after) {
		Grade raised = after.settled();
		if (raised.compareTo(before.known()) <= 0) return;
		audits.record(new KnowledgeRequest(target.tenant(), UUID.randomUUID(), KnowledgeActor.system(KnowledgeActor.Source.ETL),
				KnowledgeTargetKind.GRADE, target.skill(), "RAISED", null,
				KnowledgeGrade.requested(KnowledgeGrade.SKILL, raised, after.picked())),
				new KnowledgeChange(target.skill(), jdbc.queryForObject("select wrk_node_id from knw_skl where id = ?", UUID.class, target.skill()),
						KnowledgeGrade.recorded(KnowledgeGrade.SKILL, before.known(), before.picked(), target.version()),
						KnowledgeGrade.recorded(KnowledgeGrade.SKILL, raised, after.picked(), target.version()), null, null));
	}

	/** 실패를 남긴다. 이미 등급이 있으면 지문은 그대로 두고 간격만 둔다(KnowledgeTagStore.saveFailed와 같은 이유). */
	public void saveFailed(Target target, String code, String fingerprint, Duration firstDelay, Duration maxDelay) {
		jdbc.update("insert into knw_skl_tag(skl_id, ver, tag_cnf, att_cnt, err, next_at)"
				+ " values (?, ?, ?, 1, ?, now() + ? * interval '1 millisecond')"
				+ " on conflict (skl_id, ver) do update set att_cnt = knw_skl_tag.att_cnt + 1, err = excluded.err,"
				+ " next_at = " + RETRY_AT + ", updated_at = now(),"
				+ " tag_cnf = case when knw_skl_tag.grd is null then excluded.tag_cnf else knw_skl_tag.tag_cnf end",
				target.skill(), target.version(), fingerprint, code, firstDelay.toMillis(), maxDelay.toMillis(), firstDelay.toMillis());
	}

	/** 실패의 대기 간격을 풀어 바로 다시 대상이 되게 한다(ETL 기동 때). 풀어 준 행 수를 돌려준다. */
	public int releaseFailures() {
		return jdbc.update("update knw_skl_tag set next_at = now(), att_cnt = 0, updated_at = now() where err is not null and next_at > now()");
	}
}
