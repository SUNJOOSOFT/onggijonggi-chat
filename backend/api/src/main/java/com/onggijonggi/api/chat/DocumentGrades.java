package com.onggijonggi.api.chat;

import com.onggijonggi.common.document.DocumentGrade;
import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.document.KnowledgeGrade;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Class Name : DocumentGrades.java
 * Description : 방 문서의 지금 등급을 읽는다(#544). AI 판정은 현재 회차(검색 범위 searchScope와 같은 정의)의 태그에서, 사람이 정한 등급은
 *               문서에서 가져온다. 답변이 본 서류철과 기억의 등급(#545)도 여기서 읽는다. 방 접근은 확인하지 않는다 — 부르는 쪽이 먼저 확인한다.
 */
@Service
@EnableConfigurationProperties(GradeProperties.class)
class DocumentGrades {

	/**
	 * @param reason AI가 판정한 이유. AI 판정이 없거나 이유를 답하지 않았으면 null이다.
	 * @param setBy  사람이 정한 등급을 정한 사람. 없으면 null이다.
	 * @param previous setBy가 올리기 전에 다른 사람이 정해 둔 등급. 없으면 null이다.
	 */
	record Row(DocumentGrade grade, String reason, UUID setBy, Grade previous) { }

	private static final Logger log = LoggerFactory.getLogger(DocumentGrades.class);

	private final JdbcTemplate jdbc;
	private final GradeProperties settings;

	DocumentGrades(JdbcTemplate jdbc, GradeProperties settings) {
		this.jdbc = jdbc;
		this.settings = settings;
	}

	/** 방 문서가 아닌 id는 결과에 없다. */
	Map<UUID, Row> find(Collection<UUID> documents) {
		Map<UUID, Row> found = new HashMap<>();
		if (documents.isEmpty()) return found;
		jdbc.query("""
				select d.id, d.status, d.hmn_grd, d.chc_grd, d.hmn_grd_user_id, d.prv_grd, d.last_grd, d.ans_grd, t.grd, t.grd_rsn
				from thr_doc d
				left join thr_doc_tag t on t.doc_id = d.id and t.run_seq =
				    (select max(r.run_seq) from thr_doc_run r where r.doc_id = d.id and r.status = 'DONE')
				where d.id = any(?)""",
				statement -> statement.setArray(1, statement.getConnection().createArrayOf("uuid", documents.toArray())),
				(ResultSet rs) -> {
					found.put(rs.getObject("id", UUID.class), row(rs));
				});
		return found;
	}

	/**
	 * 서류철의 지금 최종 등급. 정해지지 않은 것은 결과에 없다. 지운 서류철은 지울 때의 등급이고, 정해지지 않은 채 지웠으면 다시 정할 길이 없어
	 * 기밀로 본다.
	 */
	Map<UUID, Grade> knowledge(Collection<UUID> documents) {
		Map<UUID, Grade> found = new HashMap<>();
		if (documents.isEmpty()) return found;
		jdbc.query("select " + KnowledgeGrade.COLUMNS + ", d.id, d.status, d.last_grd from knw_doc d"
				+ " left join knw_doc_tag t on t.ver_id = d.cur_ver_id where d.id = any(?)",
				statement -> statement.setArray(1, statement.getConnection().createArrayOf("uuid", documents.toArray())),
				(ResultSet rs) -> {
					Grade last = grade(rs.getString("last_grd"));
					Grade now = rs.getString("status").equals("DELETED") ? (last == null ? Grade.SECRET : last)
							: KnowledgeGrade.read(rs, settings.taggingEnabled()).settled();
					if (now != null) found.put(rs.getObject("id", UUID.class), now);
				});
		return found;
	}

	/** 기억의 등급. 완전 삭제한 기억도 남아 있다. 등급이 생기기 전에 저장한 기억은 뒤에 정할 길이 없어 기밀로 본다. */
	Map<UUID, Grade> memories(Collection<UUID> memories) {
		Map<UUID, Grade> found = new HashMap<>();
		if (memories.isEmpty()) return found;
		jdbc.query("select id, grd from knw_mem where id = any(?)",
				statement -> statement.setArray(1, statement.getConnection().createArrayOf("uuid", memories.toArray())),
				(ResultSet rs) -> {
					Grade grade = grade(rs.getString("grd"));
					found.put(rs.getObject("id", UUID.class), grade == null ? Grade.SECRET : grade);
				});
		return found;
	}

	/**
	 * 읽은 버전으로 정하는 조직 스킬(#540)의 등급. 정해지지 않은 것은 결과에 없다. AI는 현재 버전만 판정하므로, 판정되지 않은 채 새 버전이 나온
	 * 버전은 계속 정해지지 않는다. 지운 스킬도 판정은 남아 있어 같은 규칙으로 정하고, 정할 수 없으면 서류철처럼 기밀로 본다.
	 */
	Map<SeenGrade.SkillRead, Grade> skills(Collection<SeenGrade.SkillRead> reads) {
		Map<SeenGrade.SkillRead, Grade> found = new HashMap<>();
		if (reads.isEmpty()) return found;
		List<SeenGrade.SkillRead> asked = List.copyOf(reads);
		jdbc.query("""
				select r.n, t.grd, s.hmn_grd, case when s.chc_ver = r.ver then s.chc_grd end as chc_grd, s.cur_ver = r.ver as cur, s.status
				from unnest(?, ?) with ordinality as r(id, ver, n)
				join knw_skl s on s.id = r.id
				left join knw_skl_tag t on t.skl_id = r.id and t.ver = r.ver""",
				statement -> {
					statement.setArray(1, statement.getConnection().createArrayOf("uuid", asked.stream().map(SeenGrade.SkillRead::skill).toArray()));
					statement.setArray(2, statement.getConnection().createArrayOf("integer", asked.stream().map(SeenGrade.SkillRead::version).toArray()));
				},
				(ResultSet rs) -> {
					SeenGrade.SkillRead read = asked.get(rs.getInt("n") - 1);
					Grade settled = settled(read, grade(rs.getString("grd")), grade(rs.getString("hmn_grd")), grade(rs.getString("chc_grd")),
							rs.getBoolean("cur"));
					if (settled == null && rs.getString("status").equals("DELETED")) settled = Grade.SECRET;
					if (settled != null) found.put(read, settled);
				});
		return found;
	}

	/** judged와 checked는 읽은 버전의 것이고, picked는 스킬에 지금 고른 등급이다. */
	private Grade settled(SeenGrade.SkillRead read, Grade judged, Grade picked, Grade checked, boolean current) {
		// 읽을 때 고른 등급은 floor에 있다. 지금 고른 등급과 견주면 나중에 바꾼 등급이 앞 답변까지 바꾼다.
		if (read.picked()) return judged;
		// 태깅이 꺼진 배포는 판정을 기다리지 않지만, 읽은 뒤 글이 바뀌었으면 고른 등급은 다른 글을 본 것이다.
		return new KnowledgeGrade(judged, picked, checked, settings.taggingEnabled() || !current, false).settled();
	}

	private Row row(ResultSet rs) throws SQLException {
		if (rs.getString("status").equals("DELETED")) {
			// 태그가 정리되므로 지울 때 남긴 등급을 쓴다. 판정 없이 지워졌으면 다시 판정할 수단이 없어 기준 등급으로 본다.
			Grade last = grade(rs.getString("last_grd"));
			return new Row(new DocumentGrade(last == null ? unjudged(rs) : last, null, null), null, null, null);
		}
		Grade judged = grade(rs.getString("grd"));
		if (judged == null && !settings.taggingEnabled()) judged = unjudged(rs);
		return new Row(new DocumentGrade(judged, grade(rs.getString("hmn_grd")), rs.getString("chc_grd")), rs.getString("grd_rsn"),
				rs.getObject("hmn_grd_user_id", UUID.class), grade(rs.getString("prv_grd")));
	}

	/** AI 판정 대신 쓰는 등급. AI가 고쳐 등록한 문서는 본 것의 등급을 물려받아, 기본 등급보다 높으면 그것을 쓴다(#545). */
	private Grade unjudged(ResultSet rs) throws SQLException {
		Grade inherited = grade(rs.getString("ans_grd"));
		return inherited == null ? settings.fallback() : Grade.max(settings.fallback(), inherited);
	}

	/** 아직 모르는 문서의 등급을 지금 값으로 푼다. 조회가 실패하면 판정 전으로 둔 채 돌려준다 — 답변·출력을 남기는 일은 막지 않는다. */
	SeenGrade resolve(SeenGrade seen) {
		if (!seen.waiting()) return seen;
		try {
			return seen.resolved(find(seen.unjudged())).knowledgeResolved(knowledge(seen.unjudgedKnowledge()))
					.memoriesResolved(memories(seen.unjudgedMemories())).skillsResolved(skills(seen.unjudgedSkills()));
		} catch (RuntimeException error) {
			log.error("문서 등급 조회 실패 — 판정 전으로 적는다 count={}",
					seen.unjudged().size() + seen.unjudgedKnowledge().size() + seen.unjudgedMemories().size() + seen.unjudgedSkills().size(), error);
			return seen;
		}
	}

	/** 화면에 보이는 등급 이름(배포 설정). */
	Map<Grade, String> displayNames() {
		return settings.displayNames();
	}

	private static Grade grade(String value) {
		return value == null ? null : Grade.valueOf(value);
	}
}
