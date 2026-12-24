package com.onggijonggi.common.document;

import static com.onggijonggi.common.document.Grade.INTERNAL;
import static com.onggijonggi.common.document.Grade.NORMAL;
import static com.onggijonggi.common.document.Grade.SECRET;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Class Name : DocumentGradeTest.java
 * Description : AI 판정·사람이 정한 등급·확인한 판정으로 최종 등급을 정하는 규칙(#544)을 확인한다.
 */
class DocumentGradeTest {

	@Test
	void theFinalGradeIsTheHigherOfTheJudgedAndTheHumanGrade() {
		assertThat(settled(INTERNAL, null, null)).isEqualTo(INTERNAL);
		assertThat(settled(INTERNAL, SECRET, null)).isEqualTo(SECRET);
		assertThat(settled(SECRET, INTERNAL, null)).isEqualTo(SECRET);
	}

	@Test
	void anUnjudgedDocumentIsPendingUnlessAPersonSaidSecret() {
		assertThat(settled(null, null, null)).isNull();
		assertThat(settled(null, INTERNAL, null)).as("판정이 더 높을 수 있다").isNull();
		assertThat(settled(null, SECRET, null)).isEqualTo(SECRET);
	}

	@Test
	void aLoweredGradeHoldsUntilTheAiJudgesHigherThanWhatWasChecked() {
		assertThat(settled(SECRET, INTERNAL, "SECRET")).isEqualTo(INTERNAL);
		assertThat(settled(INTERNAL, NORMAL, "SECRET")).as("더 낮은 판정은 풀지 않는다").isEqualTo(NORMAL);
		assertThat(settled(SECRET, NORMAL, "INTERNAL")).as("확인한 것보다 높은 판정").isEqualTo(SECRET);
		assertThat(settled(null, INTERNAL, "SECRET")).as("다시 만드는 동안에도 유지한다").isEqualTo(INTERNAL);
		assertThat(settled(null, NORMAL, "INTERNAL")).as("새 판정이 기밀일 수 있다").isNull();
	}

	/** 보지 않은 판정을 미리 승인한 것으로 치지 않는다. */
	@Test
	void aGradeLoweredBeforeTheFirstJudgementEndsWithThatJudgement() {
		DocumentGrade lowered = new DocumentGrade(null, null, null).changedTo(NORMAL);

		assertThat(lowered.checked()).isEqualTo(DocumentGrade.PENDING);
		assertThat(lowered.settled()).isEqualTo(NORMAL);
		assertThat(settled(SECRET, lowered.human(), lowered.checked())).isEqualTo(SECRET);
		assertThat(settled(NORMAL, INTERNAL, DocumentGrade.PENDING)).isEqualTo(INTERNAL);
	}

	@Test
	void aHumanGradeEqualToTheJudgedOneSurvivesALowerRejudgement() {
		DocumentGrade same = new DocumentGrade(INTERNAL, SECRET, null).changedTo(INTERNAL);

		assertThat(same).isEqualTo(new DocumentGrade(INTERNAL, INTERNAL, null));
		assertThat(settled(NORMAL, same.human(), same.checked())).isEqualTo(INTERNAL);
	}

	@Test
	void onlyAChangeBelowTheJudgedGradeRemembersWhatWasChecked() {
		assertThat(new DocumentGrade(SECRET, null, null).changedTo(INTERNAL)).isEqualTo(new DocumentGrade(SECRET, INTERNAL, "SECRET"));
		assertThat(new DocumentGrade(SECRET, NORMAL, "SECRET").changedTo(SECRET)).isEqualTo(new DocumentGrade(SECRET, SECRET, null));
		assertThat(new DocumentGrade(null, null, null).changedTo(SECRET)).isEqualTo(new DocumentGrade(null, SECRET, null));
	}

	private static Grade settled(Grade judged, Grade human, String checked) {
		return new DocumentGrade(judged, human, checked).settled();
	}
}
