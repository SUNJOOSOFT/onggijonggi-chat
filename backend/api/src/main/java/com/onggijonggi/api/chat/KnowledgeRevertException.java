package com.onggijonggi.api.chat;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Class Name : KnowledgeRevertException.java
 * Description : 지식 변경을 되돌릴 수 없는 이유(#546). 앞 값이 지금의 규칙(꺼진 조직, COMMON의 기밀 등)을 어겨 거절되는 것은 각 기능의
 *               예외가 알린다.
 */
public class KnowledgeRevertException extends ResponseStatusException {

	private final String code;

	private KnowledgeRevertException(String code, String reason) {
		super(HttpStatus.CONFLICT, reason);
		this.code = code;
	}

	/** 지금 상태가 그 기록의 "바뀐 뒤"와 다르다. */
	static KnowledgeRevertException changed() {
		return new KnowledgeRevertException("KNOWLEDGE_REVERT_CHANGED", "그 뒤에 다시 바뀌었습니다. 관리 화면에서 확인해 주세요.");
	}

	/** 등록이나 삭제처럼 되돌리는 길이 없는 기록이다. 화면은 단추 대신 이유를 보이므로 목록이 옛것일 때만 온다. */
	static KnowledgeRevertException unavailable() {
		return new KnowledgeRevertException("KNOWLEDGE_REVERT_UNAVAILABLE", "되돌릴 수 없는 변경입니다.");
	}

	public String getCode() {
		return code;
	}
}
