package com.onggijonggi.api.chat;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Class Name : AgentInstructionException.java
 * Description : 회사 지침·역할 설명의 저장이 거부된 이유(이슈 #535). 관리자가 무엇을 고칠지 알 수 있게 이유마다 code를 붙인다.
 *               문구에 지침 본문을 싣지 않는다.
 */
public class AgentInstructionException extends ResponseStatusException {

	private final String code;

	private AgentInstructionException(HttpStatus status, String code, String reason) {
		super(status, reason);
		this.code = code;
	}

	/** 보고 고친 버전 뒤에 다른 저장이 있었다. */
	static AgentInstructionException versionConflict() {
		return new AgentInstructionException(HttpStatus.CONFLICT, "INSTRUCTION_VERSION_CONFLICT", "다른 관리자가 먼저 저장했습니다.");
	}

	static AgentInstructionException tooLong() {
		return new AgentInstructionException(HttpStatus.BAD_REQUEST, "INSTRUCTION_TOO_LONG", "지침이 글자 수 상한을 넘었습니다.");
	}

	/** PostgreSQL의 text에 담을 수 없는 NUL 문자가 있다. */
	static AgentInstructionException invalidCharacter() {
		return new AgentInstructionException(HttpStatus.BAD_REQUEST, "INSTRUCTION_INVALID_CHARACTER", "지침에 저장할 수 없는 문자가 있습니다.");
	}

	static AgentInstructionException invalidRole() {
		return new AgentInstructionException(HttpStatus.BAD_REQUEST, "AGENT_ROLE_INVALID", "역할 설명은 한 줄이고 글자 수 상한이 있으며 보이지 않는 제어 문자를 쓸 수 없습니다.");
	}

	public String getCode() {
		return code;
	}
}
