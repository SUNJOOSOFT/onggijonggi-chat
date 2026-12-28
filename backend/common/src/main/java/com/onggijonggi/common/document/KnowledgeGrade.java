package com.onggijonggi.common.document;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;

/**
 * Class Name : KnowledgeGrade.java
 * Description : 서류철이나 조직 스킬 하나의 지금 등급과 답변에 쓰이는지(#545, #540). 최종 등급은 방 문서와 같은 규칙(DocumentGrade)으로 정한다.
 *               다른 점은 둘이다. 낮추기는 확인한 버전에만 통하고, 서류철은 판정 전에는 무엇을 고르든 검색에 쓰이지 않는다(판정을 건너뛰는 길이 없다).
 *               스킬은 COMMON에 붙었을 때만 그렇고 다른 노드에서는 판정 전에도 쓰인다(skillBlocked).
 *               답변에서 쓰는 범위, 관리 화면, 판정 저장이 모두 이 규칙을 쓴다.
 * @param judged  현재 버전의 AI 판정. 아직 없으면 null이다
 * @param picked  관리자가 고른 등급. 등급이 생기기 전에 등록해 아직 고르지 않았으면 null이다
 * @param checked 현재 버전의 AI 판정보다 낮출 때 관리자가 확인한 판정. 낮춘 것이 아니면 null이다
 * @param tagging 태깅이 켜진 배포인지. 켜져 있으면 판정을 기다리고, 꺼져 있으면 고른 등급으로 바로 쓴다
 * @param common  COMMON에 붙어 있는지
 */
public record KnowledgeGrade(Grade judged, Grade picked, Grade checked, boolean tagging, boolean common) {

	/** 검색에 쓰이지 않는 이유. */
	public enum Block {
		/** 관리자가 아직 등급을 고르지 않았다. */
		NOT_PICKED,
		/** 기밀인데 COMMON에 붙어 있다. */
		SECRET_IN_COMMON,
		/** 현재 버전을 AI가 아직 판정하지 않았다. */
		JUDGING
	}

	/** 등급 변경 기록(KnowledgeTargetKind.GRADE)의 of. 서류철과 스킬이 같은 종류를 함께 써서 무엇의 등급인지 적는다. */
	public static final String DOCUMENT = "KNOWLEDGE_DOCUMENT";
	public static final String SKILL = "KNOWLEDGE_SKILL";

	/** read가 읽는 칸. d는 knw_doc, t는 현재 버전의 knw_doc_tag(left join)다. */
	public static final String COLUMNS = "t.grd as jdg_grd, d.hmn_grd, case when d.chc_ver_id = d.cur_ver_id then d.chc_grd end as cur_chc_grd,"
			+ " (select g.kind = 'COMMON' from wrk_node g where g.id = d.wrk_node_id) as in_common";

	/** 스킬에서 read가 읽는 칸. s는 knw_skl, t는 현재 버전의 knw_skl_tag(left join)다. */
	public static final String SKILL_COLUMNS = "t.grd as jdg_grd, s.hmn_grd, case when s.chc_ver = s.cur_ver then s.chc_grd end as cur_chc_grd,"
			+ " (select g.kind = 'COMMON' from wrk_node g where g.id = s.wrk_node_id) as in_common";

	public static KnowledgeGrade read(ResultSet rs, boolean tagging) throws SQLException {
		return new KnowledgeGrade(grade(rs.getString("jdg_grd")), grade(rs.getString("hmn_grd")), grade(rs.getString("cur_chc_grd")), tagging,
				rs.getBoolean("in_common"));
	}

	/** 최종 등급. 고르지 않았거나, 판정이 더 높을 수 있어 아직 정할 수 없으면 null이다. */
	public Grade settled() {
		if (picked == null) return null;
		return new DocumentGrade(judged == null && !tagging ? picked : judged, picked, checked == null ? null : checked.name()).settled();
	}

	/** 지금까지 아는 등급. 최종 등급이 없으면 고른 등급이나 AI 판정이다. 둘 다 없으면 null이다. */
	public Grade known() {
		Grade settled = settled();
		return settled != null ? settled : picked != null ? picked : judged;
	}

	/** null이면 검색에 쓰인다. 판정 전이어도 옮겨야 하는 문서는 그 이유를 먼저 알린다. */
	public Block blocked() {
		if (picked == null) return Block.NOT_PICKED;
		if (common && settled() == Grade.SECRET) return Block.SECRET_IN_COMMON;
		return tagging && judged == null ? Block.JUDGING : null;
	}

	/** 스킬이 답변에 쓰이지 않는 이유. null이면 쓰인다. 회사 전체가 보는 COMMON이 아니면 등급을 고르기 전에도, 판정 전에도 쓰인다. */
	public Block skillBlocked() {
		return common ? blocked() : null;
	}

	/** AI 판정이 관리자가 고른 등급보다 높아 최종 등급이 올라가 있는가. */
	public boolean raised() {
		Grade settled = settled();
		return settled != null && settled.compareTo(picked) > 0;
	}

	/** 관리자가 target을 고른 뒤의 등급. 판정 전에는 낮추기를 남기지 않는다 — 보지 않은 판정을 확인한 것이 된다. */
	public KnowledgeGrade pick(Grade target) {
		return new KnowledgeGrade(judged, target, judged != null && target.compareTo(judged) < 0 ? judged : null, tagging, common);
	}

	/** 새 판정이 나온 뒤의 등급. */
	public KnowledgeGrade judge(Grade grade) {
		return new KnowledgeGrade(grade, picked, checked, tagging, common);
	}

	/**
	 * 지식 변경 기록의 전후 값. 최종 등급이 그대로여도 고른 등급은 바뀔 수 있어 함께 남긴다. grade가 null이면 판정 전이다.
	 *
	 * @param of 무엇의 등급인지. DOCUMENT나 SKILL이다
	 * @param version 그때의 현재 버전 번호. 뒤에 새 버전이 올라와도 어느 글의 등급이었는지 알 수 있다. 쓰는 버전이 없었으면 null이다
	 */
	public static Map<String, Object> recorded(String of, Grade grade, Grade picked, Integer version) {
		Map<String, Object> values = requested(of, grade, picked);
		if (version != null) values.put("version", version);
		return values;
	}

	/** 등급을 바꾸는 요청의 값. 요청 지문에 들어가므로, 서버가 정하는 버전 번호는 넣지 않고 모양도 바꾸지 않는다(KnowledgeRequest). */
	public static Map<String, Object> requested(String of, Grade grade, Grade picked) {
		Map<String, Object> values = new HashMap<>(Map.of("of", of, "grade", DocumentGrade.name(grade)));
		if (picked != null) values.put("picked", picked.name());
		return values;
	}

	private static Grade grade(String value) {
		return value == null ? null : Grade.valueOf(value);
	}
}
