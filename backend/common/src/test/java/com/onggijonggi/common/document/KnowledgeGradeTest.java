package com.onggijonggi.common.document;

import static com.onggijonggi.common.document.Grade.INTERNAL;
import static com.onggijonggi.common.document.Grade.NORMAL;
import static com.onggijonggi.common.document.Grade.SECRET;
import static org.assertj.core.api.Assertions.assertThat;

import com.onggijonggi.common.document.KnowledgeGrade.Block;
import org.junit.jupiter.api.Test;

/**
 * Class Name : KnowledgeGradeTest.java
 * Description : 서류철의 최종 등급과 검색에 쓰이는 조건(#545)을 확인한다 — 태깅을 켠 배포와 끈 배포, 낮추기, 판정 전, COMMON의 기밀.
 */
class KnowledgeGradeTest {

	@Test
	void withTaggingTheJudgmentIsAwaitedAndTheHigherGradeWins() {
		assertThat(on(null, NORMAL).blocked()).isEqualTo(Block.JUDGING);
		assertThat(on(null, NORMAL).settled()).isNull();
		assertThat(on(null, SECRET).blocked()).as("기밀을 골랐어도 판정을 기다린다").isEqualTo(Block.JUDGING);
		assertThat(on(SECRET, NORMAL).blocked()).isNull();
		assertThat(on(SECRET, NORMAL).settled()).isEqualTo(SECRET);
		assertThat(on(NORMAL, INTERNAL).settled()).isEqualTo(INTERNAL);
	}

	@Test
	void withoutTaggingThePickedGradeIsUsedAtOnce() {
		assertThat(off(null, NORMAL).blocked()).isNull();
		assertThat(off(null, NORMAL).settled()).isEqualTo(NORMAL);
		assertThat(off(SECRET, NORMAL).settled()).as("태깅을 끄기 전의 판정은 남는다").isEqualTo(SECRET);
	}

	@Test
	void aDocumentWithoutAPickedGradeHasNoFinalGrade() {
		for (KnowledgeGrade grade : new KnowledgeGrade[] {on(null, null), on(SECRET, null), off(null, null)}) {
			assertThat(grade.blocked()).isEqualTo(Block.NOT_PICKED);
			assertThat(grade.settled()).isNull();
			assertThat(grade.raised()).isFalse();
		}
		assertThat(on(SECRET, null).known()).isEqualTo(SECRET);
		assertThat(on(null, null).known()).isNull();
	}

	@Test
	void loweringHoldsUntilAHigherJudgment() {
		KnowledgeGrade lowered = on(INTERNAL, INTERNAL).pick(NORMAL);
		assertThat(lowered.settled()).isEqualTo(NORMAL);
		assertThat(lowered.raised()).isFalse();
		assertThat(lowered.judge(NORMAL).settled()).isEqualTo(NORMAL);
		assertThat(lowered.judge(SECRET).settled()).isEqualTo(SECRET);
		assertThat(lowered.judge(SECRET).raised()).isTrue();
	}

	/** 방 문서와 다르다. 판정 전에 고른 등급은 판정을 건너뛰지 못한다. */
	@Test
	void pickingBeforeTheJudgmentIsNotLowering() {
		KnowledgeGrade picked = on(null, SECRET).pick(NORMAL);
		assertThat(picked.checked()).isNull();
		assertThat(picked.settled()).isNull();
		assertThat(picked.blocked()).isEqualTo(Block.JUDGING);
		assertThat(picked.judge(SECRET).settled()).isEqualTo(SECRET);
	}

	@Test
	void aSecretDocumentInCommonIsNotSearched() {
		assertThat(common(SECRET, NORMAL).blocked()).isEqualTo(Block.SECRET_IN_COMMON);
		assertThat(common(SECRET, NORMAL).pick(NORMAL).blocked()).as("이유를 적고 낮췄다").isNull();
		assertThat(common(INTERNAL, INTERNAL).blocked()).isNull();
		assertThat(common(null, SECRET).blocked()).as("판정이 나와도 옮겨야 한다").isEqualTo(Block.SECRET_IN_COMMON);
		assertThat(common(null, NORMAL).blocked()).isEqualTo(Block.JUDGING);
	}

	private static KnowledgeGrade on(Grade judged, Grade picked) { return new KnowledgeGrade(judged, picked, null, true, false); }
	private static KnowledgeGrade off(Grade judged, Grade picked) { return new KnowledgeGrade(judged, picked, null, false, false); }
	private static KnowledgeGrade common(Grade judged, Grade picked) { return new KnowledgeGrade(judged, picked, null, true, true); }
}
