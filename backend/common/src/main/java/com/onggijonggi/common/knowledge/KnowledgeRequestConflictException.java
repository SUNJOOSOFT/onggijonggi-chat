package com.onggijonggi.common.knowledge;

/**
 * Class Name : KnowledgeRequestConflictException.java
 * Description : 이미 쓰인 요청 키에 다른 내용이 왔다. BFF는 409(IDEMPOTENCY_KEY_CONFLICT)로 답하고 문구를 그대로 보인다.
 */
public class KnowledgeRequestConflictException extends RuntimeException {

	public KnowledgeRequestConflictException() {
		super("이미 다른 요청 내용으로 사용된 요청 키입니다.");
	}
}
