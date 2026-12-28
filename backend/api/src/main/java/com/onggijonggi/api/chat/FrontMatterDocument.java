package com.onggijonggi.api.chat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.config.YamlMapFactoryBean;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;

/**
 * Class Name : FrontMatterDocument.java
 * Description : `---`로 감싼 YAML 머리말과 본문으로 된 제품 문서 하나. 전문가 기본판(이슈 #533)과 내장 스킬(이슈 #539)이 함께 쓴다.
 *               형식이 틀리면 예외를 던진다.
 *
 * @param kind 오류 문구에 적는 문서 종류("전문가 문서")
 * @param name 오류 문구에 적는 문서 위치("agents/fin.md")
 * @param body 앞뒤 빈 줄을 뺀 본문. 비어 있지 않다.
 */
record FrontMatterDocument(String kind, String name, Map<String, Object> header, String body) {

	private static final Pattern DOCUMENT = Pattern.compile("\\A---\n(.*?)\n---\n(.*)\\z", Pattern.DOTALL);

	static FrontMatterDocument read(String kind, String name, Resource resource) {
		String text;
		try {
			// 줄바꿈이 CRLF로 체크아웃된 곳에서 빌드해도 본문과 버전이 같아야 한다.
			text = resource.getContentAsString(StandardCharsets.UTF_8).replace("\r\n", "\n");
		} catch (IOException exception) {
			throw new IllegalStateException(kind + "를 읽을 수 없다: " + name, exception);
		}
		Matcher document = DOCUMENT.matcher(text);
		if (!document.matches()) {
			throw new IllegalStateException(kind + "는 '---'로 감싼 머리말로 시작해야 한다: " + name);
		}
		String body = document.group(2).strip();
		if (body.isEmpty()) {
			throw new IllegalStateException(kind + "의 본문이 비어 있다: " + name);
		}
		return new FrontMatterDocument(kind, name, parseHeader(kind, name, document.group(1)), body);
	}

	void rejectFieldsOtherThan(Set<String> known) {
		Set<String> unknown = new TreeSet<>(header.keySet());
		unknown.removeAll(known);
		if (!unknown.isEmpty()) {
			throw new IllegalStateException(kind + " 머리말에 모르는 이름이 있다: " + name + " " + unknown);
		}
	}

	String field(String field) {
		return field(header, field);
	}

	/** header 안의 맵(metadata)에서 읽을 때는 그 맵을 넘긴다. */
	String field(Map<?, ?> fields, String field) {
		if (fields.get(field) instanceof String value && !value.isBlank()) {
			return value;
		}
		throw new IllegalStateException(kind + " 머리말에 " + field + "가 없거나 글자가 아니다: " + name);
	}

	private static Map<String, Object> parseHeader(String kind, String name, String header) {
		try {
			YamlMapFactoryBean factory = new YamlMapFactoryBean();
			factory.setResources(new ByteArrayResource(header.getBytes(StandardCharsets.UTF_8)));
			Map<String, Object> parsed = factory.getObject();
			return parsed == null ? Map.of() : parsed;
		} catch (RuntimeException exception) {
			throw new IllegalStateException(kind + " 머리말을 해석할 수 없다: " + name, exception);
		}
	}
}
