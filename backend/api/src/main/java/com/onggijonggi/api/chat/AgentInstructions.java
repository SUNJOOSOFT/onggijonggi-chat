package com.onggijonggi.api.chat;

/**
 * Class Name : AgentInstructions.java
 * Description : 답변 하나에 들어가는 회사 지침(이슈 #534). 저장한 적이 없거나 비운 칸은 null이다.
 *
 * @param common 회사 공통 지침
 * @param expert 부른 전문가의 추가 지침. `@AI`와 1:1은 늘 null이다.
 */
record AgentInstructions(Text common, Text expert) {

	record Text(int version, String content) {
	}
}
