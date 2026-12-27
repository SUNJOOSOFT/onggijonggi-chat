package com.onggijonggi.api.chat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.config.YamlMapFactoryBean;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

/**
 * Class Name : AgentDefinitions.java
 * Description : 전문가 기본판 문서(resources/agents/*.md, 이슈 #533)를 서버가 뜰 때 한 번 읽는다. 형식은 같은 폴더의
 *               README.md에 있다. 문서가 빠졌거나 깨졌으면 예외를 던져 서버가 뜨지 않게 한다 — 떠 버리면 그 전문가를
 *               부를 때에야 드러난다.
 */
@Component
class AgentDefinitions {

	private static final String LOCATION = "classpath:agents/*.md";

	/** 형식 설명서. 전문가 문서가 아니라 건너뛴다. */
	private static final String README = "README.md";

	private static final Set<String> FIELDS = Set.of("key", "label", "color", "description", "handoff", "categories");

	private static final Pattern DOCUMENT = Pattern.compile("\\A---\n(.*?)\n---\n(.*)\\z", Pattern.DOTALL);

	private final Map<Agent, AgentDefinition> definitions;

	AgentDefinitions() {
		this(LOCATION);
	}

	AgentDefinitions(String locationPattern) {
		Map<Agent, AgentDefinition> loaded = new EnumMap<>(Agent.class);
		for (Resource resource : resources(locationPattern)) {
			if (README.equals(resource.getFilename())) {
				continue;
			}
			AgentDefinition definition = read(resource);
			loaded.put(definition.agent(), definition);
		}
		for (Agent agent : Agent.values()) {
			if (!loaded.containsKey(agent)) {
				throw new IllegalStateException("전문가 문서가 없다: agents/" + agent.key() + ".md");
			}
		}
		this.definitions = Collections.unmodifiableMap(loaded);
	}

	AgentDefinition get(Agent agent) {
		return definitions.get(agent);
	}

	private static Resource[] resources(String locationPattern) {
		try {
			return new PathMatchingResourcePatternResolver().getResources(locationPattern);
		} catch (IOException exception) {
			throw new IllegalStateException("전문가 문서 폴더를 읽을 수 없다: " + locationPattern, exception);
		}
	}

	private static AgentDefinition read(Resource resource) {
		String name = "agents/" + resource.getFilename();
		String text;
		try {
			// 줄바꿈이 CRLF로 체크아웃된 곳에서 빌드해도 본문과 버전이 같아야 한다.
			text = resource.getContentAsString(StandardCharsets.UTF_8).replace("\r\n", "\n");
		} catch (IOException exception) {
			throw new IllegalStateException("전문가 문서를 읽을 수 없다: " + name, exception);
		}
		Matcher document = DOCUMENT.matcher(text);
		if (!document.matches()) {
			throw new IllegalStateException("전문가 문서는 '---'로 감싼 머리말로 시작해야 한다: " + name);
		}
		Map<String, Object> header = parseHeader(name, document.group(1));
		Set<String> unknown = new TreeSet<>(header.keySet());
		unknown.removeAll(FIELDS);
		if (!unknown.isEmpty()) {
			throw new IllegalStateException("전문가 문서 머리말에 모르는 이름이 있다: " + name + " " + unknown);
		}
		Agent agent = agent(name, field(name, header, "key"));
		// 파일 이름과 key를 묶어 두면 두 문서가 같은 전문가를 가리킬 수 없다.
		if (!(agent.key() + ".md").equals(resource.getFilename())) {
			throw new IllegalStateException("전문가 문서의 파일 이름이 key와 다르다: " + name + " key=" + agent.key());
		}
		String body = document.group(2).strip();
		if (body.isEmpty()) {
			throw new IllegalStateException("전문가 문서의 본문이 비어 있다: " + name);
		}
		return new AgentDefinition(agent, field(name, header, "label"), field(name, header, "color"),
				field(name, header, "description"), handoff(name, header, agent), categories(name, header), body, sha256(body));
	}

	private static Map<String, Object> parseHeader(String name, String header) {
		try {
			YamlMapFactoryBean factory = new YamlMapFactoryBean();
			factory.setResources(new ByteArrayResource(header.getBytes(StandardCharsets.UTF_8)));
			Map<String, Object> parsed = factory.getObject();
			return parsed == null ? Map.of() : parsed;
		} catch (RuntimeException exception) {
			throw new IllegalStateException("전문가 문서 머리말을 해석할 수 없다: " + name, exception);
		}
	}

	private static String field(String name, Map<String, Object> header, String field) {
		if (header.get(field) instanceof String value && !value.isBlank()) {
			return value;
		}
		throw new IllegalStateException("전문가 문서 머리말에 " + field + "가 없거나 글자가 아니다: " + name);
	}

	/** 답변을 넘겨줄 전문가 목록(이슈 #547). 적지 않으면 빈 목록이다. */
	private static List<Agent> handoff(String name, Map<String, Object> header, Agent self) {
		if (!header.containsKey("handoff")) {
			return List.of();
		}
		if (!(header.get("handoff") instanceof List<?> keys)) {
			throw new IllegalStateException("전문가 문서 머리말의 handoff가 목록이 아니다: " + name);
		}
		List<Agent> targets = new ArrayList<>();
		for (Object key : keys) {
			Agent target = agent(name, String.valueOf(key));
			if (target == self || targets.contains(target)) {
				throw new IllegalStateException("전문가 문서 머리말의 handoff에 자기 자신이나 같은 전문가가 또 있다: " + name + " " + key);
			}
			targets.add(target);
		}
		return List.copyOf(targets);
	}

	/** 대화 요약에서 먼저 볼 분야(이슈 #532). 적지 않으면 빈 목록이다. */
	private static List<String> categories(String name, Map<String, Object> header) {
		if (!header.containsKey("categories")) {
			return List.of();
		}
		if (!(header.get("categories") instanceof List<?> values)
				|| !values.stream().allMatch(value -> value instanceof String category && !category.isBlank())) {
			throw new IllegalStateException("전문가 문서 머리말의 categories가 글자 목록이 아니다: " + name);
		}
		return values.stream().map(String.class::cast).toList();
	}

	private static Agent agent(String name, String key) {
		for (Agent agent : Agent.values()) {
			if (agent.key().equals(key)) {
				return agent;
			}
		}
		throw new IllegalStateException("전문가 문서에 sol·fin·law가 아닌 전문가가 있다: " + name + " " + key);
	}

	static String sha256(String text) {
		try {
			return HexFormat.of().formatHex(
					MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException(exception);
		}
	}

}
