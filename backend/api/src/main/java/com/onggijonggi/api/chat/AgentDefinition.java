package com.onggijonggi.api.chat;

import java.util.List;

/**
 * Class Name : AgentDefinition.java
 * Description : 전문가 한 명의 제품 기본판(resources/agents의 문서 하나, 이슈 #533).
 *
 * @param agent 멘션 키(머리말 key)
 * @param label 화면에 보이는 이름. 색·설명·handoff와 함께 프론트 상수와 같아야 한다(agent-definitions.test.ts가 본다).
 * @param handoff 이 전문가의 답변을 넘겨줄 전문가들(이슈 #547). 화면이 이 순서로 버튼을 두고, 비어 있으면 버튼이 없다.
 * @param categories 대화 요약에서 먼저 볼 안건의 분야(이슈 #532). 비어 있으면 번호 순서로 본다.
 * @param systemPrompt 문서 본문. 모델에 그대로 보낸다.
 * @param version 본문의 SHA-256. 머리말만 바뀌면 그대로다 — 답이 달라질 변경만 구분하기 위해서다.
 */
record AgentDefinition(Agent agent, String label, String color, String description, List<Agent> handoff,
		List<String> categories, String systemPrompt, String version) {
}
