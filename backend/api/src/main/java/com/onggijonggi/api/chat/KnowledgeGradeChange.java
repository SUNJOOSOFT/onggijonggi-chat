package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.common.document.DocumentGrade;
import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.document.KnowledgeGrade;
import com.onggijonggi.common.knowledge.KnowledgeActor;
import com.onggijonggi.common.knowledge.KnowledgeRequest;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Class Name : KnowledgeGradeChange.java
 * Description : 관리자의 등급 변경 요청. 서류철(#545)과 스킬(#540)이 함께 쓴다. grade와 이유 말고는 모두 화면이 보고 있던 값이다. 하나라도 그사이
 *               달라졌으면 받지 않는다 — 보지 않은 판정을 확인한 것으로 남기지 않는다.
 *
 * @param version 화면이 보던 현재 버전. 서류철은 버전 id, 스킬은 버전 번호다
 * @param expected 화면이 보던 최종 등급. 정해지지 않았으면 PENDING이다
 * @param expectedJudged 화면이 보던 AI 판정. 판정 전이면 PENDING, 태깅을 끈 배포면 null이다
 */
record KnowledgeGradeChange(UUID requestId, Grade grade, String version, String expected, Grade expectedPicked, String expectedJudged,
		String reason) {

	/** 변경 기록에 남길 요청. 낮추기에 이유가 없으면 400이다. */
	KnowledgeRequest request(UUID tenant, CurrentActor actor, String of, UUID target) {
		// 지금 값이 아니라 화면이 보던 값으로 정한다. 재전송 때 요청 지문이 달라지면 안 된다.
		Grade seen = ThreadDocumentService.expectedGrade(expected);
		Grade judged = expectedJudged == null ? null : ThreadDocumentService.expectedGrade(expectedJudged);
		if (seen == null) seen = expectedPicked != null ? expectedPicked : judged;
		int direction = seen == null ? 0 : grade.compareTo(seen);
		String action = direction < 0 ? "LOWERED" : expectedPicked == null ? "PICKED" : direction > 0 ? "RAISED" : "ACCEPTED";
		Map<String, Object> values = KnowledgeGrade.requested(of, grade, expectedPicked);
		values.put("version", version);
		values.put("expected", expected);
		values.put("expectedJudged", expectedJudged);
		return new KnowledgeRequest(tenant, requestId, KnowledgeActor.user(actor.userId()), KnowledgeTargetKind.GRADE, target, action,
				ThreadDocumentService.gradeReason(reason, direction < 0), values);
	}

	/** 바꾼 뒤의 등급. 화면이 보던 것과 지금이 다르거나 바뀌는 것이 없으면 비어 있다. */
	Optional<KnowledgeGrade> next(String currentVersion, KnowledgeGrade now) {
		KnowledgeGrade next = now.pick(grade);
		return Objects.equals(currentVersion, version) && DocumentGrade.name(now.settled()).equals(expected) && now.picked() == expectedPicked
				&& Objects.equals(judgedName(now), expectedJudged) && !next.equals(now) ? Optional.of(next) : Optional.empty();
	}

	/** AI 판정의 이름. 태깅을 끈 배포라 판정하지 않으면 null이다. */
	static String judgedName(KnowledgeGrade grade) {
		return grade.judged() == null && !grade.tagging() ? null : DocumentGrade.name(grade.judged());
	}
}
