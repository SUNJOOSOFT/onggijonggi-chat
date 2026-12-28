package com.onggijonggi.api.chat;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Class Name : SkillDefinitions.java
 * Description : 제품 내장 스킬(resources/skills/<name>/SKILL.md, 이슈 #539)을 서버가 뜰 때 한 번 읽는다. 형식은 같은 폴더의 README.md에
 *               있다. 스킬이 하나도 없는 것은 괜찮고, 있는 스킬이 깨졌으면 예외를 던져 서버가 뜨지 않게 한다.
 *               배포본은 jar라 파일 시스템이 아니라 클래스패스 자원 목록으로 본다.
 */
@Component
class SkillDefinitions {

	/** 여러 전문가를 부르면 첫 전문가만 회의록을 쓰므로(이슈 #548), 뒤 전문가의 목록에서 뺄 때 이 이름을 쓴다. */
	static final String MEETING_MINUTES = "meeting-minutes";

	private static final String ROOT = "classpath:skills/";

	private static final String KIND = "스킬 문서";
	private static final String FILE = "SKILL.md";

	/** 표준에는 있지만 본문 글만 쓰므로 받지 않는 폴더. 조용히 무시하면 스킬이 반쪽만 동작한다. */
	private static final List<String> FORBIDDEN_FOLDERS = List.of("scripts", "references", "assets");

	/** license·compatibility·allowed-tools는 표준이라 받지만 쓰지 않는다. */
	private static final Set<String> FIELDS = Set.of("name", "description", "metadata", "license", "compatibility", "allowed-tools");

	private static final Pattern NAME = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");
	static final int MAX_NAME_LENGTH = 64;
	static final int MAX_DESCRIPTION_LENGTH = 1024;

	static final String COMMON = "common";

	/** 이름순. */
	private final List<SkillDefinition> definitions;

	@Autowired
	SkillDefinitions(@Value("${app.thread.ai.skill.max-body-chars:6000}") int maxBodyChars) {
		this(ROOT, maxBodyChars);
	}

	/** @param root 스킬 폴더들이 있는 자리. `/`로 끝난다. */
	SkillDefinitions(String root, int maxBodyChars) {
		for (String forbidden : FORBIDDEN_FOLDERS) {
			for (Resource resource : resources(root + "*/" + forbidden + "/**")) {
				throw new IllegalStateException("스킬 폴더에 " + forbidden + "/를 둘 수 없다. 본문 글만 쓴다: " + resource.getDescription());
			}
		}
		// 묶음 폴더 안에 한 단계 더 깊게 둔 스킬은 아래 목록에 걸리지 않아 조용히 빠진다.
		for (Resource resource : resources(root + "*/*/**/" + FILE)) {
			throw new IllegalStateException("스킬은 skills/<이름>/" + FILE + "처럼 한 단계로만 둔다: " + resource.getDescription());
		}
		// SKILL.md를 잘못 적은 폴더(skill.md)도 조용히 빠지지 않게, 폴더에 있는 파일을 모두 보고 SKILL.md를 찾는다.
		Map<String, Resource> documents = new TreeMap<>();
		for (Resource resource : resources(root + "*/*")) {
			String[] path = path(resource);
			String folder = path[path.length - 2];
			documents.putIfAbsent(folder, null);
			if (FILE.equals(path[path.length - 1])) {
				documents.put(folder, resource);
			}
		}
		List<SkillDefinition> loaded = new ArrayList<>();
		documents.forEach((folder, resource) -> {
			if (resource == null) {
				throw new IllegalStateException("스킬 폴더에 " + FILE + "가 없다: skills/" + folder);
			}
			loaded.add(read(folder, resource, maxBodyChars));
		});
		this.definitions = List.copyOf(loaded);
	}

	/**
	 * 그 전문가가 쓸 수 있는 스킬. 자기 표시가 있는 것과 공통이고, 이름순이다.
	 *
	 * @param agent `@AI`면 null이고 공통만 돌려준다
	 */
	List<SkillDefinition> usableBy(Agent agent) {
		return definitions.stream().filter(skill -> skill.usableBy(agent)).toList();
	}

	/** 내장 스킬의 이름인가. 조직 스킬(이슈 #540)은 이 이름을 쓸 수 없고, 겹치면 내장 스킬이 쓰인다. */
	boolean contains(String name) {
		return definitions.stream().anyMatch(skill -> skill.name().equals(name));
	}

	static boolean validName(String name) {
		return name.length() <= MAX_NAME_LENGTH && NAME.matcher(name).matches();
	}

	private static List<Resource> resources(String pattern) {
		try {
			List<Resource> found = new ArrayList<>();
			for (Resource resource : new PathMatchingResourcePatternResolver().getResources(pattern)) {
				// jar에는 폴더 자체가 `이름/` 항목으로 들어 있어 한 단계 아래 파일을 찾는 패턴에도 걸린다.
				if (!pattern.endsWith("/*") || !resource.getURL().getPath().endsWith("/")) {
					found.add(resource);
				}
			}
			return found;
		} catch (FileNotFoundException noFolder) {
			return List.of();
		} catch (IOException exception) {
			throw new IllegalStateException("스킬 폴더를 읽을 수 없다: " + pattern, exception);
		}
	}

	/** 폴더 이름은 뒤에서 센다. 앞부분(설치 위치, jar 안의 자리)은 띄우는 방식마다 다르다. */
	private static String[] path(Resource resource) {
		try {
			return StringUtils.uriDecode(resource.getURL().getPath(), StandardCharsets.UTF_8).split("/");
		} catch (IOException exception) {
			throw new IllegalStateException("스킬 폴더를 읽을 수 없다: " + resource.getDescription(), exception);
		}
	}

	private static SkillDefinition read(String folder, Resource resource, int maxBodyChars) {
		FrontMatterDocument document = FrontMatterDocument.read(KIND, "skills/" + folder + "/" + FILE, resource);
		document.rejectFieldsOtherThan(FIELDS);
		String name = document.field("name");
		if (!name.equals(folder)) {
			throw broken(document, "name이 폴더 이름과 다르다");
		}
		if (!validName(name)) {
			throw broken(document, "name은 영문 소문자·숫자·하이픈 " + MAX_NAME_LENGTH + "자까지이고, 하이픈은 글자 사이에 하나씩만 쓴다");
		}
		String description = oneLine(document.field("description"));
		if (description.length() > MAX_DESCRIPTION_LENGTH) {
			throw broken(document, "description이 " + MAX_DESCRIPTION_LENGTH + "자를 넘는다");
		}
		if (!(document.header().get("metadata") instanceof Map<?, ?> metadata)) {
			throw broken(document, "metadata가 없거나 항목 묶음이 아니다");
		}
		String label = oneLine(document.field(metadata, "label"));
		Set<String> experts = experts(document, document.field(metadata, "experts"));
		if (document.body().length() > maxBodyChars) {
			throw broken(document, "본문이 " + maxBodyChars + "자를 넘는다(" + document.body().length() + "자)");
		}
		Set<Agent> agents = EnumSet.noneOf(Agent.class);
		for (Agent agent : Agent.values()) {
			if (experts.contains(agent.key())) agents.add(agent);
		}
		return new SkillDefinition(name, label, description, experts.contains(COMMON), agents, document.body(),
				AgentDefinitions.sha256(document.body()));
	}

	/** 쉼표로 나눈 전문가 표시. 표준이 metadata 값을 글자로 두라고 해서 목록으로 받지 않는다. */
	private static Set<String> experts(FrontMatterDocument document, String value) {
		Set<String> allowed = new HashSet<>(Set.of(COMMON));
		for (Agent agent : Agent.values()) allowed.add(agent.key());
		Set<String> experts = new HashSet<>();
		for (String expert : value.split(",", -1)) {
			if (!allowed.contains(expert.strip()) || !experts.add(expert.strip())) {
				throw broken(document, "metadata.experts는 common·sol·fin·law를 쉼표로 나눠 한 번씩만 적는다");
			}
		}
		return experts;
	}

	private static IllegalStateException broken(FrontMatterDocument document, String reason) {
		return new IllegalStateException(KIND + "의 " + reason + ": " + document.name());
	}

	/** 도구 설명의 목록이 스킬마다 한 줄이라, YAML 여러 줄 글도 한 줄로 만든다. */
	private static String oneLine(String text) {
		return text.strip().replaceAll("\\s+", " ");
	}
}
