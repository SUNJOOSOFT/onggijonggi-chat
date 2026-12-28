package com.onggijonggi.etl;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Class Name : KnowledgeTagStore.java
 * Description : 서류철 버전의 카테고리(knw_doc_tag, #536)의 대상 조회와 저장. 대상을 고르는 규칙과 실패 간격은 방 문서(TagStore)와 같고,
 *               회차가 아니라 버전 단위다. 카테고리만 남긴다 — 모델이 함께 준 키워드·요약·보안 등급은 버린다(서류철의 등급은 #545).
 *               태깅하는 동안 문서가 삭제되거나 새 버전으로 바뀌어도 그대로 저장한다. 버전 행은 지우지 않으므로 카테고리 한 줄이 남을 뿐이고,
 *               새 버전은 다음 바퀴에 대상이 된다.
 */
@Component
public class KnowledgeTagStore {

	private final JdbcTemplate jdbc;

	public KnowledgeTagStore(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 태깅할 버전 하나. Job의 thread는 서류철 문서, document는 버전이다(KnowledgeRunStore와 같은 대응). 회차 ID·번호·시도 횟수는 쓰지 않는다.
	 * 대상은 삭제되지 않은 문서의 현재 버전 가운데 태그가 없거나, 다시 할 때가 됐거나(실패했거나 설정 지문이 다름), 실패했고 설정 지문이 다른
	 * 것이다. 순서도 방 문서처럼 태그 없음 → 이전 태그가 있는 재태깅 → 실패 재시도다.
	 */
	public Optional<RunStore.Job> next(String fingerprint) {
		return jdbc.query("select v.id, d.tnn_id, d.id, v.file_name, v.content_hash from knw_doc d join knw_doc_ver v on v.id = d.cur_ver_id"
				+ " left join knw_doc_tag t on t.ver_id = v.id"
				+ " where d.status = 'ACTIVE' and (t.ver_id is null"
				+ " or (t.next_at <= now() and (t.ctg is null or t.tag_cnf <> ?))"
				+ " or (t.ctg is null and t.tag_cnf <> ?))"
				+ " order by case when t.ver_id is null then 0 when t.ctg is not null then 1 else 2 end, v.created_at, v.id limit 1",
				(rs, row) -> new RunStore.Job(null, rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), 0, 0,
						rs.getString(4), rs.getString(5), null, KnowledgeRunStore.KIND),
				fingerprint, fingerprint).stream().findFirst();
	}

	public void saveDone(UUID version, String category, String fingerprint) {
		jdbc.update("insert into knw_doc_tag(ver_id, ctg, tag_cnf) values (?, ?, ?) on conflict (ver_id) do update set ctg = excluded.ctg,"
				+ " tag_cnf = excluded.tag_cnf, att_cnt = 0, err = null, next_at = now(), updated_at = now()", version, category, fingerprint);
	}

	/**
	 * 실패를 남긴다. 다음 시도는 firstDelay 뒤이고 잇따를수록 두 배씩 늘려 maxDelay까지 간다. 이미 카테고리가 있으면 카테고리와 그 지문은 그대로
	 * 두고 간격만 둔다 — 지문이 옛것이라 간격이 지나면 다시 대상이 된다.
	 */
	public void saveFailed(UUID version, String code, String fingerprint, Duration firstDelay, Duration maxDelay) {
		jdbc.update("insert into knw_doc_tag(ver_id, tag_cnf, att_cnt, err, next_at) values (?, ?, 1, ?, now() + ? * interval '1 millisecond')"
				+ " on conflict (ver_id) do update set att_cnt = knw_doc_tag.att_cnt + 1, err = excluded.err,"
				+ " next_at = now() + least(?, ? * power(2, least(knw_doc_tag.att_cnt, 20))) * interval '1 millisecond', updated_at = now(),"
				+ " tag_cnf = case when knw_doc_tag.ctg is null then excluded.tag_cnf else knw_doc_tag.tag_cnf end",
				version, fingerprint, code, firstDelay.toMillis(), maxDelay.toMillis(), firstDelay.toMillis());
	}

	/** 실패의 대기 간격을 풀어 바로 다시 대상이 되게 한다(ETL 기동 때, TagStore.releaseFailures와 같은 이유). 풀어 준 행 수를 돌려준다. */
	public int releaseFailures() {
		return jdbc.update("update knw_doc_tag set next_at = now(), att_cnt = 0, updated_at = now() where err is not null and next_at > now()");
	}
}
