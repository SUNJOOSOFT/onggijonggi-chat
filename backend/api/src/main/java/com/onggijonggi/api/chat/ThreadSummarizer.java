package com.onggijonggi.api.chat;

/**
 * Class Name : ThreadSummarizer.java
 * Description : 협업방 대화 묶음을 요약하는 모델 호출(이슈 #532). 테스트가 모델 없이 배치를 돌릴 수 있게 나눈다.
 */
interface ThreadSummarizer {

	/** 모델이 준 글. 비었거나 출력 한도에서 잘렸으면 BadOutput을, 닿지 않거나 거절하면 클라이언트의 예외를 그대로 던진다. */
	String summarize(String system, String user);

	/** 응답은 왔지만 요약으로 쓸 수 없다. */
	final class BadOutput extends RuntimeException {
		BadOutput(String message) {
			super(message);
		}
	}

}
