package com.onggijonggi.api.chat;

import java.util.ArrayList;
import java.util.List;

/**
 * Class Name : FrontSystemPrompt.java
 * Description : 맨 앞 시스템 메시지를 구획 순서대로 조립한다(이슈 #534). 시스템 메시지를 여러 개 두면 모델마다 다루는 방식이 달라 하나로
 *               합친다. 회사 지침이 없으면 지침에 관한 말도 넣지 않는다.
 */
final class FrontSystemPrompt {

	/** 바꿀 수 있는 것을 함께 적는다. 적지 않으면 회사가 넓힌 역할 범위가 기본판의 역할 범위에 진다. */
	static final String PRODUCT_RULES_FIRST = "아래 회사 지침으로 말투, 보고 형식, 사내 용어, 업무 관점, 역할 범위를 바꿀 수 있다. "
			+ "제품 규칙(근거와 출처, 보안 등)과 부딪히면 제품 규칙을 따른다.";

	private FrontSystemPrompt() {
	}

	/**
	 * @param collab       협업방인지. 이름표를 붙이지 않는 1:1에는 형식 안내와 회의록 안내를 넣지 않는다.
	 * @param minutesGuide 회의록 안내. 대화를 읽는 도구가 없으면 null이다.
	 * @param expert       부른 전문가의 기본판. `@AI`와 1:1은 null이다.
	 * @return 넣을 것이 없으면 null
	 */
	static String of(boolean collab, String minutesGuide, AgentDefinition expert, AgentInstructions instructions) {
		List<String> sections = new ArrayList<>();
		if (collab) sections.add(SpeakerLabels.GUIDE);
		if (!instructions.isEmpty()) sections.add(PRODUCT_RULES_FIRST);
		if (collab && minutesGuide != null) sections.add(minutesGuide);
		// 제목에 [ ]를 쓰지 않는다. 형식 안내가 [ ]를 보낸 사람과 시각 표시로 설명한다.
		if (instructions.common() != null) sections.add("회사 공통 지침:\n" + instructions.common().content());
		if (expert != null) sections.add(expert.systemPrompt());
		if (instructions.expert() != null)
			sections.add("회사가 @" + expert.label() + "에 덧붙인 지침:\n" + instructions.expert().content());
		return sections.isEmpty() ? null : String.join("\n\n", sections);
	}
}
