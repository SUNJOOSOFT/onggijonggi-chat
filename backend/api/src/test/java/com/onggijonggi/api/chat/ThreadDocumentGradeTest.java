package com.onggijonggi.api.chat;

import static com.onggijonggi.common.document.Grade.INTERNAL;
import static com.onggijonggi.common.document.Grade.NORMAL;
import static com.onggijonggi.common.document.Grade.SECRET;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.onggijonggi.common.document.DocumentGrade;
import com.onggijonggi.common.document.Grade;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/**
 * Class Name : ThreadDocumentGradeTest.java
 * Description : 누가 어떤 등급으로 바꿀 수 있는지(#544)와 등급 배포 설정의 기본값을 DB 없이 확인한다.
 */
class ThreadDocumentGradeTest {

	private static final DocumentGrade JUDGED = new DocumentGrade(INTERNAL, null, null);
	private static final DocumentGrade RAISED = new DocumentGrade(INTERNAL, SECRET, null);
	private static final DocumentGrade UNJUDGED = new DocumentGrade(null, null, null);

	@Test
	void theUploaderOrOwnerOnlyRaises() {
		assertThat(targets(JUDGED, true, false, false)).containsExactly(SECRET);
		assertThat(targets(new DocumentGrade(NORMAL, null, null), true, false, false)).containsExactly(INTERNAL, SECRET);
		assertThat(targets(UNJUDGED, true, false, false)).as("판정 전에는 기밀로만").containsExactly(SECRET);
		assertThat(targets(JUDGED, false, false, false)).as("그 밖의 참여자").isEmpty();
	}

	@Test
	void whoeverRaisedItReturnsItOnlyAsFarAsTheJudgedGrade() {
		assertThat(targets(RAISED, true, true, false)).containsExactly(INTERNAL);
		assertThat(targets(RAISED, true, false, false)).as("남이 올린 등급").isEmpty();
		assertThat(targets(RAISED, false, true, false)).as("올린 사람도 방장도 아니게 됐다").isEmpty();
	}

	@Test
	void onlyAManagerGoesBelowTheJudgedGrade() {
		assertThat(targets(RAISED, false, false, true)).containsExactly(NORMAL, INTERNAL);
		assertThat(targets(JUDGED, false, false, true)).as("올리기는 올린 사람과 방장의 일이다").containsExactly(NORMAL);
		assertThat(targets(UNJUDGED, false, false, true)).containsExactly(NORMAL, INTERNAL);
		assertThat(targets(UNJUDGED, true, false, true)).containsExactly(NORMAL, INTERNAL, SECRET);
	}

	@Test
	void blankSettingsFallBackToTheDefaults() {
		GradeProperties blank = bind(Map.of("app.document.grade.tagging-url", "", "app.document.grade.tagging-model", "",
				"app.document.grade.fallback", "", "app.document.grade.names", ""));

		assertThat(blank).isEqualTo(bind(Map.of("app.document.grade.tagging-url", "")));
		assertThat(blank.taggingEnabled()).isFalse();
		assertThat(blank.fallback()).isEqualTo(INTERNAL);
		assertThat(blank.displayNames()).containsExactly(Map.entry(NORMAL, "일반"), Map.entry(INTERNAL, "대외비"), Map.entry(SECRET, "기밀"));
	}

	@Test
	void theDeploymentNamesTheGradesAndPicksTheFallback() {
		GradeProperties set = bind(Map.of("app.document.grade.tagging-url", "http://llm", "app.document.grade.tagging-model", "m",
				"app.document.grade.fallback", "SECRET", "app.document.grade.names", "공개, 사내용,극비"));

		assertThat(set.taggingEnabled()).isTrue();
		assertThat(set.fallback()).isEqualTo(SECRET);
		assertThat(set.displayNames().values()).containsExactly("공개", "사내용", "극비");
		assertThatThrownBy(() -> bind(Map.of("app.document.grade.names", "공개,극비"))).hasRootCauseInstanceOf(IllegalArgumentException.class);
	}

	private static List<Grade> targets(DocumentGrade now, boolean uploaderOrOwner, boolean setByMe, boolean manager) {
		return ThreadDocumentService.gradeTargets(now, uploaderOrOwner, setByMe, null, manager);
	}

	private static GradeProperties bind(Map<String, String> values) {
		return new Binder(new MapConfigurationPropertySource(values)).bindOrCreate("app.document.grade", GradeProperties.class);
	}
}
