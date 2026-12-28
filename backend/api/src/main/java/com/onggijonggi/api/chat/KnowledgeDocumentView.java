package com.onggijonggi.api.chat;

import com.onggijonggi.common.document.DocumentGrade;
import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.document.KnowledgeGrade;
import com.onggijonggi.common.knowledge.KnowledgeAuditEntry;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : KnowledgeDocumentView.java
 * Description : 서류철 관리 API의 응답(#536). current는 처리가 끝나 쓰이는 버전이라 첫 처리가 끝나기 전에는 null이고, latest는 마지막으로
 *               처리한 버전이다. 새로 올린 버전이거나, 교체를 되돌려(#546) 다시 쓰려는 앞 버전이다. 둘이 다르면 처리 중이거나 실패한 것이다.
 *               category는 AI가 현재 버전에 붙인 것이다. 아직 붙이지 않았거나 태깅을 끈 배포면 null, 맞는 것이 없으면 UNCLASSIFIED다.
 */
public record KnowledgeDocumentView(UUID id, UUID nodeId, String title, List<String> agents, String category, Grading grading, Version current,
		Version latest, UUID userId, Instant createdAt, Instant updatedAt) {

	/**
	 * error는 마지막 처리가 실패한 이유다. 현재 버전은 다시 처리하다 실패해도 READY로 남으므로 status만으로는 알 수 없다.
	 * userName은 버전 목록에만 채운다. 문서 목록은 화면이 몇 초마다 다시 읽어 이름을 찾지 않는다. 이름을 못 찾으면 null이다.
	 */
	public record Version(UUID id, int seq, String fileName, long fileSize, String status, String error, UUID userId, String userName,
			Instant createdAt) {

		Version withUserName(String name) {
			return new Version(id, seq, fileName, fileSize, status, error, userId, name, createdAt);
		}
	}

	/**
	 * 보안 등급(#545)과 검색에 쓰이는지. 현재 버전이 있고 blocked가 null이면 검색에 쓰인다.
	 *
	 * @param grade 최종 등급. 아직 정해지지 않았으면 PENDING이다
	 * @param picked 관리자가 고른 등급. 등급이 생기기 전에 등록해 아직 고르지 않았으면 null이다
	 * @param judged 현재 버전의 AI 판정. 아직이면 PENDING, 태깅을 끈 배포라 판정하지 않으면 null이다
	 * @param reason AI가 그렇게 판정한 이유
	 * @param error 판정에 실패한 이유(코드). nextAt에 다시 한다. 판정했거나 아직 시도하지 않았으면 둘 다 null이다
	 */
	public record Grading(String grade, Grade picked, String judged, String reason, String error, Instant nextAt, KnowledgeGrade.Block blocked) {

		/** 태그의 grd_rsn, err, next_at을 함께 읽은 행에서 만든다. blocked는 서류철과 스킬(#540)의 쓰이는 조건이 달라 받는다. */
		static Grading of(ResultSet rs, KnowledgeGrade grade, Function<KnowledgeGrade, KnowledgeGrade.Block> blocked) throws SQLException {
			// 이미 판정한 버전을 다시 판정하다 실패한 것은 알리지 않는다. 앞 판정을 그대로 쓴다.
			String error = grade.judged() == null && grade.tagging() ? rs.getString("err") : null;
			Timestamp next = error == null ? null : rs.getTimestamp("next_at");
			return new Grading(DocumentGrade.name(grade.settled()), grade.picked(), KnowledgeGradeChange.judgedName(grade), rs.getString("grd_rsn"),
					error, next == null ? null : next.toInstant(), blocked.apply(grade));
		}
	}

	/**
	 * 공통 지식 변경 기록 한 줄. before·after에는 바뀐 속성만 있고 파일 내용은 없다. 이름을 못 찾으면 actorName이 null이다.
	 * source가 있으면 사람이 아니라 시스템의 변경이다(AI 판정은 ETL).
	 */
	public record Event(long seq, String action, UUID actorUserId, String actorName, String source, String reason, JsonNode before, JsonNode after,
			Instant createdAt) {

		static Event of(KnowledgeAuditEntry entry, ObjectMapper json) {
			return new Event(entry.seq(), entry.action(), entry.actorUserId(), null, entry.source(), entry.reason(),
					entry.beforeJson() == null ? null : json.readTree(entry.beforeJson()),
					entry.afterJson() == null ? null : json.readTree(entry.afterJson()), entry.createdAt());
		}

		Event withActorName(String name) {
			return new Event(seq, action, actorUserId, name, source, reason, before, after, createdAt);
		}
	}
}
