package com.onggijonggi.api.chat;

import com.onggijonggi.common.document.Grade;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Class Name : GradeProperties.java
 * Description : 방 문서 등급 설정(app.document.grade.*, #544). 태깅 주소·모델은 ETL과 같은 값을 받아 태깅이 켜졌는지만 본다(부르지 않는다).
 *               환경 변수가 빈 값으로 넘어오면 기본값을 쓴다.
 */
@ConfigurationProperties("app.document.grade")
public record GradeProperties(
		@DefaultValue("") String taggingUrl,
		@DefaultValue("") String taggingModel,
		/** 태깅이 꺼진 배포와, 판정 없이 지워진 문서에 쓰는 등급. */
		Grade fallback,
		/** 화면에 보이는 이름. 낮은 등급부터 셋이다. */
		List<String> names) {

	public GradeProperties {
		if (fallback == null) fallback = Grade.INTERNAL;
		names = names == null ? List.of() : names.stream().map(String::strip).filter(name -> !name.isEmpty()).toList();
		if (names.isEmpty()) names = List.of("일반", "대외비", "기밀");
		if (names.size() != Grade.values().length)
			throw new IllegalArgumentException("등급 이름(app.document.grade.names, compose는 DOCUMENT_GRADE_NAMES)은 낮은 등급부터 "
					+ Grade.values().length + "개여야 한다: " + names);
	}

	/** ETL의 TaggingProperties.enabled와 같은 기준이다. */
	boolean taggingEnabled() {
		return !taggingUrl.isBlank() && !taggingModel.isBlank();
	}

	Map<Grade, String> displayNames() {
		Map<Grade, String> named = new EnumMap<>(Grade.class);
		for (Grade grade : Grade.values()) named.put(grade, names.get(grade.ordinal()));
		return named;
	}
}
