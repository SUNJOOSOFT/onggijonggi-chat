package com.onggijonggi.api.chat;

import com.onggijonggi.common.authz.Tenant;
import com.onggijonggi.common.authz.TenantRepository;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.YamlMapFactoryBean;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;

/**
 * Class Name : AgentInstructionImporter.java
 * Description : 도입 담당자가 써 둔 회사 지침 파일(YAML)을 그 회사의 지침 이력이 하나도 없을 때 한 번 들여온다(이슈 #534). 그 뒤로는
 *               DB가 기준이라 파일을 바꿔도 다시 들여오지 않는다. 파일이 하나라도 틀리면 아무 칸도 들여오지 않고 로그만 남긴다.
 *               서버 시작은 막지 않는다. 지침은 회사 내부 글이라 로그에는 본문을 남기지 않는다 — 들여쓰기가 틀리면 본문 한 줄이
 *               모르는 이름이나 tnn_key의 값으로 읽히므로, 파일에서 읽은 글자는 무엇이든 로그에 싣지 않는다.
 */
@Component
class AgentInstructionImporter {

	private static final Logger log = LoggerFactory.getLogger(AgentInstructionImporter.class);

	private static final List<String> ROOT_KEYS = List.of("tnn_key", "instructions");

	private final String path;
	private final TenantRepository tenants;
	private final AgentInstructionStore store;

	AgentInstructionImporter(@Value("${app.thread.ai.instructions-path:}") String path, TenantRepository tenants,
			AgentInstructionStore store) {
		this.path = path;
		this.tenants = tenants;
		this.store = store;
	}

	/** 회사는 bootstrap(ApplicationReadyEvent)이 만들므로 그 뒤인 ACCEPTING_TRAFFIC에서 들여온다. */
	@EventListener
	void onReadiness(AvailabilityChangeEvent<ReadinessState> event) {
		if (event.getState() != ReadinessState.ACCEPTING_TRAFFIC || path.isBlank()) return;
		try {
			importOnce(Path.of(path));
		} catch (InvalidFileException exception) {
			log.error("회사 지침 파일이 올바르지 않아 들여오지 않았다: {} — {}", path, exception.getMessage());
		} catch (IOException | RuntimeException exception) {
			log.error("회사 지침을 들여오지 못했다: {}", path, exception);
		}
	}

	private void importOnce(Path file) throws IOException {
		if (!Files.isRegularFile(file)) {
			log.warn("회사 지침 파일이 없어 들여오지 않았다: {}", file);
			return;
		}
		Map<String, Object> root = parse(Files.readAllBytes(file));
		onlyKnownKeys("맨 위", root, ROOT_KEYS);
		Map<String, String> contents = contents(root.get("instructions"));
		if (contents.isEmpty()) return;

		if (!(root.get("tnn_key") instanceof String tenantKey)) throw new InvalidFileException("tnn_key가 없거나 글자가 아니다");
		Optional<Tenant> tenant = tenants.findByKey(tenantKey);
		if (tenant.isEmpty()) throw new InvalidFileException("tnn_key가 가리키는 회사가 없다. 조직 구조 설정의 tnn_key와 같아야 한다");
		if (store.importBlocking(tenant.get().getId(), contents)) {
			Map<String, Integer> lengths = new LinkedHashMap<>();
			contents.forEach((key, text) -> lengths.put(key, text.codePointCount(0, text.length())));
			log.info("회사 지침을 들여왔다(칸=글자 수): {}", lengths);
		} else {
			log.info("이미 지침 이력이 있어 회사 지침 파일을 들여오지 않았다: {}", file);
		}
	}

	/** 해석기의 오류 문구에는 틀린 줄의 원문이 실린다. 위치와 종류만 옮긴다. */
	private static Map<String, Object> parse(byte[] bytes) {
		try {
			YamlMapFactoryBean factory = new YamlMapFactoryBean();
			factory.setResources(new ByteArrayResource(bytes));
			Map<String, Object> root = factory.getObject();
			return root == null ? Map.of() : root;
		} catch (RuntimeException exception) {
			Mark mark = exception instanceof MarkedYAMLException marked ? marked.getProblemMark() : null;
			throw new InvalidFileException("YAML을 해석할 수 없다(" + exception.getClass().getSimpleName()
					+ (mark == null ? "" : ", " + (mark.getLine() + 1) + "번째 줄 " + (mark.getColumn() + 1) + "번째 칸") + ")");
		}
	}

	/** 글이 있는 칸만 담는다. 값을 비워 두거나 적지 않은 칸은 빈 글로 본다. */
	private static Map<String, String> contents(Object value) {
		if (value == null) return Map.of();
		if (!(value instanceof Map<?, ?> instructions)) throw new InvalidFileException("instructions 아래에 칸 이름이 없다");
		onlyKnownKeys("instructions", instructions, AgentInstructionStore.keys());
		Map<String, String> contents = new LinkedHashMap<>();
		for (String key : AgentInstructionStore.keys()) {
			Object content = instructions.get(key);
			if (content == null) continue;
			if (!(content instanceof String text)) throw new InvalidFileException(key + " 칸의 값이 글자가 아니다");
			String normalized;
			try {
				normalized = AgentInstructionStore.normalize(key, text);
			} catch (IllegalArgumentException tooLong) {
				throw new InvalidFileException(tooLong.getMessage());
			}
			if (!normalized.isEmpty()) contents.put(key, normalized);
		}
		return contents;
	}

	private static void onlyKnownKeys(String place, Map<?, ?> map, List<String> known) {
		long unknown = map.keySet().stream().filter(key -> !known.contains(key)).count();
		if (unknown > 0)
			throw new InvalidFileException(place + "에 모르는 이름이 " + unknown + "개 있다. 쓸 수 있는 이름은 " + known
					+ "이고, 본문은 칸 이름보다 안쪽으로 들여 쓴다");
	}

	/** 문구가 그대로 로그에 남는다. 파일에서 읽은 글자를 넣지 않는다. */
	private static final class InvalidFileException extends RuntimeException {

		InvalidFileException(String message) {
			super(message);
		}
	}
}
