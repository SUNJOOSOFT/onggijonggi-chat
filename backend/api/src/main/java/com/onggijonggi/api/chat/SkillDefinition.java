package com.onggijonggi.api.chat;

import java.util.Set;
import java.util.function.Supplier;

/**
 * Class Name : SkillDefinition.java
 * Description : 모델이 부를 수 있는 스킬 하나. 제품 내장 스킬(resources/skills의 폴더 하나, 이슈 #539)이거나 회사가 노드에 붙인 조직
 *               스킬(이슈 #540)이다.
 *
 * @param name        내장 스킬은 폴더 이름이다. 모델이 이 이름으로 부른다.
 * @param label       화면에 보이는 이름
 * @param description 언제 쓰는 스킬인지. 모델이 보고 고르도록 도구 설명에 들어간다. 한 줄이다.
 * @param common      누구나 쓰는 스킬인지. `@AI`는 이런 스킬만 쓴다.
 * @param experts     이 스킬을 쓰는 전문가
 * @param body        업무 절차 본문을 돌려준다. 조직 스킬은 부를 때 DB에서 읽어, 늦거나 실패할 수 있다.
 * @param version     내장 스킬은 본문의 SHA-256, 조직 스킬은 `<스킬 id>:<버전 번호>`. 지운 스킬의 이름은 다시 쓸 수 있어 id를 함께 적는다.
 * @param seen        본문을 읽은 답변이 물려받을 등급. 내장 스킬은 회사 자료가 아니라 없다(NONE).
 */
record SkillDefinition(String name, String label, String description, boolean common, Set<Agent> experts, Supplier<String> body,
		String version, SeenGrade seen) {

	/** 등급이 없는 스킬. */
	SkillDefinition(String name, String label, String description, boolean common, Set<Agent> experts, Supplier<String> body, String version) {
		this(name, label, description, common, experts, body, version, SeenGrade.NONE);
	}

	/** 본문을 이미 읽어 둔 스킬. */
	SkillDefinition(String name, String label, String description, boolean common, Set<Agent> experts, String body, String version) {
		this(name, label, description, common, experts, () -> body, version);
	}

	/** @param agent `@AI`면 null */
	boolean usableBy(Agent agent) {
		return common || agent != null && experts.contains(agent);
	}
}
