package com.onggijonggi.api.chat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : LoadSkillTool.java
 * Description : 협업방 AI 턴에 붙이는 스킬 불러오기 도구(이슈 #539). 설명에는 스킬의 이름과 언제 쓰는지만 싣고, 본문은 모델이 부를 때 준다.
 *               쓸 수 있는 스킬이 전문가마다 달라 설명도 턴마다 다르다 — 그래서 @Tool이 아니라 ToolCallback을 직접 만든다.
 *               불러온 스킬은 답변 추적(AnswerTrace)에 남는다. 도구는 여러 스레드에서 겹쳐 불릴 수 있고 턴을 끝내는 스레드가 기록을 읽어,
 *               기록을 만지는 메서드를 동기화한다.
 */
final class LoadSkillTool implements ToolCallback {

	static final String NAME = "loadSkill";

	/** 설명까지 싣는 스킬 수. 그 뒤는 이름만 싣는다. */
	static final int MAX_DESCRIBED = 30;

	static final String PRODUCT_RULES_FIRST = "다음은 업무 절차 안내다. 제품 규칙(근거, 출처, 웹, 발언자 형식)과 부딪히면 제품 규칙을 따른다.";

	private static final String ALREADY_LOADED = "이미 불러왔다. 위의 안내를 따른다.";

	private static final String INPUT_SCHEMA = """
			{"type":"object","properties":{"name":{"type":"string","description":"불러올 스킬의 이름. 쓸 수 있는 스킬 목록에 있는 그대로 쓴다."}},\
			"required":["name"],"additionalProperties":false}""";

	private final List<SkillDefinition> skills;
	private final ObjectMapper json;
	private final ToolDefinition definition;

	/** 이 턴에서 본문을 돌려준 스킬의 이름과 버전, 부른 순서대로. */
	private final Map<String, String> loaded = new LinkedHashMap<>();

	/** @param skills 이 턴에서 쓸 수 있는 스킬. 비어 있으면 도구를 만들지 않는다. */
	LoadSkillTool(List<SkillDefinition> skills, ObjectMapper json) {
		this.skills = skills;
		this.json = json;
		this.definition = ToolDefinition.builder().name(NAME).description(description(skills)).inputSchema(INPUT_SCHEMA).build();
	}

	@Override
	public ToolDefinition getToolDefinition() {
		return definition;
	}

	/** 문맥은 쓰지 않는다. 기본 구현에 맡기면 부를 때마다 도구를 점검하라는 로그가 남는다. */
	@Override
	public String call(String toolInput, ToolContext toolContext) {
		return call(toolInput);
	}

	@Override
	public synchronized String call(String toolInput) {
		SkillDefinition skill = find(toolInput).orElse(null);
		if (skill == null) {
			return "그런 이름의 스킬은 없다. 쓸 수 있는 스킬: "
					+ skills.stream().map(SkillDefinition::name).collect(Collectors.joining(", "))
					+ ". 요청에 맞는 것이 있으면 그 이름 그대로 다시 부르고, 없으면 스킬 없이 답한다.";
		}
		if (loaded.putIfAbsent(skill.name(), skill.version()) != null) return ALREADY_LOADED;
		return PRODUCT_RULES_FIRST + "\n\n" + skill.body();
	}

	/** 진행 표시에 보일 스킬 이름. 쓸 수 없는 이름이면 null이다 — 모델이 쓴 글을 방에 내보내지 않는다. */
	String labelOf(String toolInput) {
		return find(toolInput).map(SkillDefinition::label).orElse(null);
	}

	synchronized Map<String, String> loaded() {
		return new LinkedHashMap<>(loaded);
	}

	private Optional<SkillDefinition> find(String toolInput) {
		String name = ToolActivity.argument(toolInput, "name", json);
		return skills.stream().filter(skill -> skill.name().equals(name)).findFirst();
	}

	private static String description(List<SkillDefinition> skills) {
		StringBuilder text = new StringBuilder("정해진 업무 절차(스킬)의 안내를 불러온다. 요청이 아래 스킬의 설명과 맞으면 답을 쓰기 전에 먼저 이 도구를 불러 그 절차를 따른다. "
				+ "맞는 스킬이 없으면 부르지 않는다.\n쓸 수 있는 스킬:");
		for (int i = 0; i < skills.size(); i++) {
			SkillDefinition skill = skills.get(i);
			text.append("\n- ").append(skill.name());
			if (i < MAX_DESCRIBED) text.append(": ").append(skill.description());
		}
		return text.toString();
	}
}
