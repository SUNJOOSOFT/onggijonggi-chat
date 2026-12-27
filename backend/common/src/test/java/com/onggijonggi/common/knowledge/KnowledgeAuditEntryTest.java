package com.onggijonggi.common.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.lang.reflect.RecordComponent;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Class Name : KnowledgeAuditEntryTest.java
 * Description : 지식 변경 기록(#543)의 해시 형식과 요청 지문을 DB 없이 확인한다. 이미 남은 기록을 다시 계산해 맞추는 값이라 형식이
 *               바뀌면 실패해야 한다. 고정값은 코드가 아니라 sha256sum으로 따로 계산했다.
 */
class KnowledgeAuditEntryTest {

	private static final KnowledgeActor PERSON = KnowledgeActor.user(id(4));

	// ------------------------------------------------------------------ 기록 해시

	@Test
	void theHashFormatIsFixed() {
		assertThat(entry().expectedHash()).isEqualTo("8056920dc399dc71861dbf538f2b8999eb7ee2cfe59b29b530061a1a9f59be72");
		assertThat(KnowledgeHash.of()).as("빈 입력의 SHA-256")
				.isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
	}

	/** 칸을 하나씩 바꿔 본다. 칸을 더하고 해시에 넣는 것을 잊어도 여기서 걸린다. */
	@Test
	void everyColumnExceptTheHashItselfChangesTheHash() throws Exception {
		RecordComponent[] columns = KnowledgeAuditEntry.class.getRecordComponents();
		for (int index = 0; index < columns.length; index++) {
			Object[] values = values(entry());
			values[index] = other(values[index], columns[index].getType());
			String changed = create(values).expectedHash();
			if (columns[index].getName().equals("hash")) assertThat(changed).isEqualTo(entry().expectedHash());
			else assertThat(changed).as(columns[index].getName()).isNotEqualTo(entry().expectedHash());
		}
	}

	@Test
	void nullAndEmptyAndShiftedBoundariesAreDifferentInputs() {
		assertThat(KnowledgeHash.of("a", null)).isNotEqualTo(KnowledgeHash.of("a", ""));
		assertThat(KnowledgeHash.of(null, "a")).isNotEqualTo(KnowledgeHash.of("a", null));
		assertThat(KnowledgeHash.of("ab", "c")).isNotEqualTo(KnowledgeHash.of("a", "bc"));
		assertThat(KnowledgeHash.of("a;1:b")).isNotEqualTo(KnowledgeHash.of("a", "b"));
	}

	// ------------------------------------------------------------------ 요청 지문

	@Test
	void theFingerprintFormatIsFixed() {
		assertThat(request(PERSON, KnowledgeTargetKind.FOLDER, id(2), "CHANGED", null, Map.of("grade", "공통")).fingerprint())
				.isEqualTo("59951c9dab576bd75d4e98b0fc427bc6ef51d5b62b710f72d43bb69e678c0f5e");
	}

	@Test
	void anyDifferenceInTheRequestChangesTheFingerprint() {
		Map<String, Object> values = Map.of("grade", "TEAM");
		List<String> fingerprints = List.of(
				request(PERSON, KnowledgeTargetKind.FOLDER, id(2), "CHANGED", null, values).fingerprint(),
				request(KnowledgeActor.user(id(9)), KnowledgeTargetKind.FOLDER, id(2), "CHANGED", null, values).fingerprint(),
				request(KnowledgeActor.system(KnowledgeActor.Source.ETL), KnowledgeTargetKind.FOLDER, id(2), "CHANGED", null, values).fingerprint(),
				request(KnowledgeActor.system(KnowledgeActor.Source.SCHEDULE), KnowledgeTargetKind.FOLDER, id(2), "CHANGED", null, values).fingerprint(),
				request(PERSON, KnowledgeTargetKind.SKILL, id(2), "CHANGED", null, values).fingerprint(),
				request(PERSON, KnowledgeTargetKind.FOLDER, id(9), "CHANGED", null, values).fingerprint(),
				request(PERSON, KnowledgeTargetKind.FOLDER, null, "CHANGED", null, values).fingerprint(),
				request(PERSON, KnowledgeTargetKind.FOLDER, id(2), "DELETED", null, values).fingerprint(),
				request(PERSON, KnowledgeTargetKind.FOLDER, id(2), "CHANGED", "이유", values).fingerprint(),
				request(PERSON, KnowledgeTargetKind.FOLDER, id(2), "CHANGED", null, Map.of("grade", "COMMON")).fingerprint());
		assertThat(fingerprints).doesNotHaveDuplicates();
	}

	/** Set.of의 순회 순서는 JVM을 띄울 때마다 달라진다. BFF가 재시작된 뒤의 정상 재전송이 409가 되면 안 된다. */
	@Test
	void theOrderOfSetsAndMapKeysDoesNotChangeTheFingerprint() {
		Map<String, Object> forward = new LinkedHashMap<>();
		forward.put("experts", new LinkedHashSet<>(List.of("sol", "fin", "law")));
		forward.put("nested", List.of(new LinkedHashSet<>(List.of(map("b", 1, "a", 2), map("a", 3, "b", null)))));
		Map<String, Object> backward = new LinkedHashMap<>();
		backward.put("nested", List.of(new LinkedHashSet<>(List.of(map("b", null, "a", 3), map("a", 2, "b", 1)))));
		backward.put("experts", new LinkedHashSet<>(List.of("law", "fin", "sol")));

		assertThat(KnowledgeHash.json(forward))
				.isEqualTo("{\"experts\":[\"fin\",\"law\",\"sol\"],\"nested\":[[{\"a\":2,\"b\":1},{\"a\":3,\"b\":null}]]}")
				.isEqualTo(KnowledgeHash.json(backward));
		assertThat(fingerprint(forward)).isEqualTo(fingerprint(backward));
		// 목록은 순서도 내용이다.
		assertThat(fingerprint(Map.of("order", List.of(1, 2)))).isNotEqualTo(fingerprint(Map.of("order", List.of(2, 1))));
	}

	// ------------------------------------------------------------------ 들어오면 안 되는 값

	@Test
	void contentIsRefusedWhereAHashBelongsAndDoesNotLeakIntoTheMessage() {
		String content = "주민등록번호가 잘못 들어간 기억 문장";
		assertThatIllegalArgumentException().isThrownBy(() -> new KnowledgeChange(id(2), null, null, null, content, null))
				.withMessageNotContaining(content);
		assertThatIllegalArgumentException().isThrownBy(() -> new KnowledgeChange(id(2), null, null, null, null, content))
				.withMessageNotContaining(content);
	}

	/** 남으면 고칠 수 없는데 PostgreSQL이 그 값을 꺼내지 못한다. 역슬래시로 풀어 적은 글자는 그냥 글자다. */
	@Test
	void valuesWithANulCharacterAreRefused() {
		for (Map<String, Object> values : List.of(Map.<String, Object>of("title", "규정\0집"), Map.<String, Object>of("ti\0tle", "규정집"),
				Map.<String, Object>of("nested", List.of(Map.of("title", "\0")))))
			assertThatIllegalArgumentException().isThrownBy(() -> KnowledgeHash.json(values));
		assertThat(KnowledgeHash.json(Map.of("title", "\\u0000"))).isEqualTo("{\"title\":\"\\\\u0000\"}");
	}

	@Test
	void theReasonIsLimitedTo500Characters() {
		assertThat(request(PERSON, KnowledgeTargetKind.SKILL, id(2), "CHANGED", "가".repeat(500), Map.of()).reason()).hasSize(500);
		assertThatIllegalArgumentException()
				.isThrownBy(() -> request(PERSON, KnowledgeTargetKind.SKILL, id(2), "CHANGED", "가".repeat(501), Map.of()));
	}

	@Test
	void anActorIsEitherAPersonOrTheSystem() {
		assertThatIllegalArgumentException().isThrownBy(() -> KnowledgeActor.user(null));
		assertThatIllegalArgumentException().isThrownBy(() -> KnowledgeActor.system(null));
		assertThatIllegalArgumentException().isThrownBy(() -> new KnowledgeActor(id(4), KnowledgeActor.Source.ETL));
	}

	private static KnowledgeAuditEntry entry() {
		return new KnowledgeAuditEntry(id(1), 2, "FOLDER", id(2), id(3), "CHANGED", "USER", id(4), null, "등급 조정",
				"{\"grade\":\"TEAM\"}", "{\"grade\":\"COMMON\"}", null, "a".repeat(64), id(5), "b".repeat(64),
				Instant.parse("2026-12-24T01:02:03.456789Z"), "c".repeat(64), "d".repeat(64));
	}

	private static KnowledgeRequest request(KnowledgeActor actor, KnowledgeTargetKind kind, UUID target, String action, String reason,
			Map<String, Object> values) {
		return new KnowledgeRequest(id(1), id(5), actor, kind, target, action, reason, values);
	}

	private static String fingerprint(Map<String, Object> values) {
		return request(PERSON, KnowledgeTargetKind.FOLDER, id(2), "CHANGED", null, values).fingerprint();
	}

	private static Object[] values(KnowledgeAuditEntry entry) throws Exception {
		RecordComponent[] columns = KnowledgeAuditEntry.class.getRecordComponents();
		Object[] values = new Object[columns.length];
		for (int index = 0; index < columns.length; index++) values[index] = columns[index].getAccessor().invoke(entry);
		return values;
	}

	private static KnowledgeAuditEntry create(Object[] values) throws Exception {
		Class<?>[] types = Arrays.stream(KnowledgeAuditEntry.class.getRecordComponents()).map(RecordComponent::getType).toArray(Class[]::new);
		return KnowledgeAuditEntry.class.getDeclaredConstructor(types).newInstance(values);
	}

	/** 시각은 DB가 보존하는 가장 작은 단위인 1마이크로초만 바꾼다. */
	private static Object other(Object value, Class<?> type) {
		if (type == UUID.class) return id(99);
		if (type == long.class) return (long) value + 1;
		if (type == Instant.class) return ((Instant) value).plus(1, ChronoUnit.MICROS);
		return value + "x";
	}

	private static Map<String, Object> map(String firstKey, Object first, String secondKey, Object second) {
		Map<String, Object> values = new LinkedHashMap<>();
		values.put(firstKey, first);
		values.put(secondKey, second);
		return values;
	}

	private static UUID id(int number) {
		return new UUID(0, number);
	}
}
