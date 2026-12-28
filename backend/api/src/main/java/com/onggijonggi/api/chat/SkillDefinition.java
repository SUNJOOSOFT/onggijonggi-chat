package com.onggijonggi.api.chat;

import java.util.Set;

/**
 * Class Name : SkillDefinition.java
 * Description : 제품 내장 스킬 하나(resources/skills의 폴더 하나, 이슈 #539).
 *
 * @param name        폴더 이름. 모델이 이 이름으로 부른다.
 * @param label       화면에 보이는 이름
 * @param description 언제 쓰는 스킬인지. 모델이 보고 고르도록 도구 설명에 들어간다. 한 줄이다.
 * @param common      누구나 쓰는 스킬인지. `@AI`는 이런 스킬만 쓴다.
 * @param experts     이 스킬을 쓰는 전문가
 * @param body        업무 절차 본문. 모델에 그대로 돌려준다.
 * @param version     본문의 SHA-256
 */
record SkillDefinition(String name, String label, String description, boolean common, Set<Agent> experts, String body,
		String version) {

	/** @param agent `@AI`면 null */
	boolean usableBy(Agent agent) {
		return common || agent != null && experts.contains(agent);
	}
}
