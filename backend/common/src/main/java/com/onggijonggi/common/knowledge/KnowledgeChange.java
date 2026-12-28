package com.onggijonggi.common.knowledge;

import java.util.Map;
import java.util.UUID;

/**
 * Class Name : KnowledgeChange.java
 * Description : 무엇이 바뀌었나. before·after에는 속성 값(노드·전문가 표시·등급·상태 등)만 넣고, 본문은 해시만 넘긴다. 기록은 지울 수 없다.
 *               targetId는 버전이 바뀌어도 같은 값이어야 한다(지침은 버전 행이 아니라 칸을 가리킨다).
 *               workspaceNodeId는 바뀐 뒤에 놓인 노드다(삭제면 마지막에 있던 노드). 노드를 옮겼으면 before·after에 nodeId를 둘 다 넣는다.
 */
public record KnowledgeChange(UUID targetId, UUID workspaceNodeId, Map<String, Object> before, Map<String, Object> after,
		String beforeContentHash, String afterContentHash) {

	public KnowledgeChange {
		requireHash(beforeContentHash);
		requireHash(afterContentHash);
	}

	/** DB 제약에만 맡기면 PostgreSQL 오류 문구에 행 내용(본문)이 실려 서버 로그에 남는다. */
	private static void requireHash(String value) {
		if (value != null && !value.matches("[0-9a-f]{64}"))
			throw new IllegalArgumentException("본문은 SHA-256 해시(소문자 16진수 64자)로만 남긴다");
	}
}
