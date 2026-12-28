package com.onggijonggi.api.authz;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Class Name : RbacStateConflictException.java
 * Description : Workspace·부여·org-unit 관리(#260)가 현재 권한 구성 상태 때문에 거부될 때 쓴다 — 선언 리소스 보호, 마지막 직접
 *               ADMIN, 남은 협업방, 활성 배정이 남은 org-unit, 중복 key·이름 등. 참여자 상태 충돌(PARTICIPANT_STATE_CONFLICT)과
 *               원인이 달라 GlobalExceptionHandler가 별도 코드(RBAC_STATE_CONFLICT)를 붙인다. 409라 ResponseStatusException을 잇는다.
 *               서류철이나 확정 기억, 스킬이 붙은 노드의 비활성화는 무엇을 치워야 하는지 알려 주려고 코드를 따로 둔다(#536·#540).
 */
public class RbacStateConflictException extends ResponseStatusException {

	private final String code;

	public RbacStateConflictException() {
		this("RBAC_STATE_CONFLICT", "권한 구성 상태 때문에 요청을 처리할 수 없습니다.");
	}

	private RbacStateConflictException(String code, String reason) {
		super(HttpStatus.CONFLICT, reason);
		this.code = code;
	}

	/** 비활성화하려는 노드나 그 하위 노드에 서류철이나 확정 기억(#541)이 붙어 있다. 옮기거나 지우거나 취소해야 풀린다. */
	static RbacStateConflictException knowledgeAttached() {
		return new RbacStateConflictException("WORKSPACE_HAS_KNOWLEDGE", "서류철이나 확정 기억이 붙어 있는 워크스페이스는 비활성화할 수 없습니다.");
	}

	/** 비활성화하려는 노드나 그 하위 노드에 사용 중인 스킬이 붙어 있다. */
	static RbacStateConflictException skillAttached() {
		return new RbacStateConflictException("WORKSPACE_HAS_SKILL", "사용 중인 스킬이 붙어 있는 워크스페이스는 비활성화할 수 없습니다.");
	}

	public String getCode() {
		return code;
	}
}
