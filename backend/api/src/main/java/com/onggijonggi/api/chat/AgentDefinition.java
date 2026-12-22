package com.onggijonggi.api.chat;

/**
 * Class Name : AgentDefinition.java
 * Description : 전문가 한 명의 제품 기본판(resources/agents의 문서 하나, 이슈 #533).
 *
 * @param agent 멘션 키(머리말 key)
 * @param label 화면에 보이는 이름. 색·설명과 함께 프론트 상수와 같아야 한다(agent-definitions.test.ts가 본다).
 * @param systemPrompt 문서 본문. 모델에 그대로 보낸다.
 * @param version 본문의 SHA-256. 머리말만 바뀌면 그대로다 — 답이 달라질 변경만 구분하기 위해서다.
 */
record AgentDefinition(Agent agent, String label, String color, String description, String systemPrompt,
		String version) {
}
