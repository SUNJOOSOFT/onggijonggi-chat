package com.onggijonggi.api.chat;

/**
 * Class Name : MeetingDraftModel.java
 * Description : 회의 기록의 초안을 쓰는 모델 호출(#619). 테스트가 모델 없이 초안을 만들 수 있게 나눈다.
 */
interface MeetingDraftModel {

	/** 시키는 일. schema는 답의 모양을 정한 JSON Schema다. */
	record Ask(String system, String schema, int maxTokens) { }

	/** 모델이 준 글. 비었거나 출력 한도에서 잘렸으면 ThreadSummarizer.BadOutput을, 닿지 않거나 거절하면 클라이언트의 예외를 그대로 던진다. */
	String write(String model, Ask ask, String user);
}
