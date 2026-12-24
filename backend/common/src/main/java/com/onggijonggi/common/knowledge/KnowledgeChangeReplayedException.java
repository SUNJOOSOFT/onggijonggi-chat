package com.onggijonggi.common.knowledge;

/**
 * Class Name : KnowledgeChangeReplayedException.java
 * Description : 같은 요청이 이미 기록되어 있다. 변경까지 되돌리려고 던진다. 앞 결과는 새 트랜잭션에서 KnowledgeAuditWriter.replayed로 찾는다.
 */
public class KnowledgeChangeReplayedException extends RuntimeException {

	KnowledgeChangeReplayedException() {
		super("이미 처리한 요청이라 변경을 되돌린다.");
	}
}
