package com.onggijonggi.common.knowledge;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import tools.jackson.databind.json.JsonMapper;

/**
 * Class Name : KnowledgeHash.java
 * Description : 기록의 해시 사슬과 요청 지문이 함께 쓰는 계산. 형식을 바꾸면 이미 남은 기록이 모두 어긋난 것으로 보인다.
 */
final class KnowledgeHash {

	private static final JsonMapper JSON = new JsonMapper();

	private KnowledgeHash() {
	}

	/**
	 * 칸마다 {@code <UTF-8 바이트 수>:<글자>;}, null은 {@code -;}로 이어 붙인 글자의 SHA-256(소문자 16진수). 길이를 앞에 두어
	 * 칸 경계가 밀리거나 null과 빈 글자가 섞여도 같은 입력이 되지 않는다.
	 */
	static String of(Object... columns) {
		StringBuilder input = new StringBuilder();
		for (Object column : columns) {
			if (column == null) {
				input.append("-;");
				continue;
			}
			String text = column.toString();
			input.append(text.getBytes(StandardCharsets.UTF_8).length).append(':').append(text).append(';');
		}
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.toString().getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException impossible) {
			throw new IllegalStateException(impossible);
		}
	}

	/**
	 * 내용이 같으면 늘 같은 글자가 되게 바꾼다. null은 null이다. NUL 글자(코드 0)가 있으면 거부한다. json 칸에 저장은 되지만 PostgreSQL이
	 * 그 값을 꺼내지 못해 회사의 기록 조회가 계속 실패하고, 남은 행은 고칠 수 없다.
	 */
	static String json(Map<String, Object> values) {
		return values == null ? null : JSON.writeValueAsString(ordered(values));
	}

	/** Map은 키로, Set은 원소의 글자로 정렬한다(중첩 포함). Set의 순회 순서는 JVM을 띄울 때마다 달라질 수 있다. */
	private static Object ordered(Object value) {
		if (value instanceof Map<?, ?> map) {
			Map<String, Object> sorted = new TreeMap<>();
			map.forEach((key, item) -> sorted.put(requireNoNul(key.toString()), ordered(item)));
			return sorted;
		}
		if (value instanceof Set<?> set)
			return set.stream().map(KnowledgeHash::ordered).sorted(Comparator.comparing(JSON::writeValueAsString)).toList();
		if (value instanceof Collection<?> list) return list.stream().map(KnowledgeHash::ordered).toList();
		return value instanceof String text ? requireNoNul(text) : value;
	}

	private static String requireNoNul(String text) {
		if (text.indexOf('\0') >= 0) throw new IllegalArgumentException("기록할 값에 NUL 글자가 있다");
		return text;
	}
}
