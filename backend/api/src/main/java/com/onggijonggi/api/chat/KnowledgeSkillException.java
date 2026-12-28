package com.onggijonggi.api.chat;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Class Name : KnowledgeSkillException.java
 * Description : 조직 스킬(이슈 #540)의 변경이 거부된 이유. 관리자가 무엇을 고칠지 알 수 있게 이유마다 code를 붙인다. 문구에 스킬의 글을 싣지
 *               않는다.
 */
public class KnowledgeSkillException extends ResponseStatusException {

	private final String code;

	private KnowledgeSkillException(HttpStatus status, String code, String reason) {
		super(status, reason);
		this.code = code;
	}

	/** 보고 고친 버전 뒤에 다른 저장이 있었다. */
	static KnowledgeSkillException versionConflict() {
		return new KnowledgeSkillException(HttpStatus.CONFLICT, "SKILL_VERSION_CONFLICT", "다른 관리자가 먼저 저장했습니다.");
	}

	/** 이미 그 상태이거나 초안이라 지금은 바꿀 수 없다. 다시 조회하면 달라진다. */
	static KnowledgeSkillException stateConflict() {
		return new KnowledgeSkillException(HttpStatus.CONFLICT, "SKILL_STATE_CONFLICT", "스킬 상태가 바뀌어 요청을 처리할 수 없습니다.");
	}

	static KnowledgeSkillException nameTaken() {
		return new KnowledgeSkillException(HttpStatus.CONFLICT, "SKILL_NAME_TAKEN", "이 회사에 같은 이름의 스킬이 이미 있습니다.");
	}

	/** 제품 내장 스킬(이슈 #539)의 이름이다. */
	static KnowledgeSkillException nameReserved() {
		return new KnowledgeSkillException(HttpStatus.CONFLICT, "SKILL_NAME_RESERVED", "제품 기본 스킬이 쓰는 이름입니다.");
	}

	/** ROOT이거나 비활성인 노드에는 스킬을 붙이거나 다시 쓸 수 없다. */
	static KnowledgeSkillException nodeNotAttachable() {
		return new KnowledgeSkillException(HttpStatus.CONFLICT, "SKILL_NODE_NOT_ATTACHABLE", "스킬을 쓸 수 없는 워크스페이스입니다.");
	}

	static KnowledgeSkillException invalidName() {
		return invalid("SKILL_NAME_INVALID", "name은 영문 소문자·숫자·하이픈이고 글자 수 상한이 있습니다.");
	}

	static KnowledgeSkillException invalidLabel() {
		return invalid("SKILL_LABEL_INVALID", "이름은 비울 수 없고, 한 줄이며 글자 수 상한이 있습니다.");
	}

	static KnowledgeSkillException invalidDescription() {
		return invalid("SKILL_DESCRIPTION_INVALID", "설명은 비울 수 없고, 한 줄이며 글자 수 상한이 있습니다.");
	}

	static KnowledgeSkillException invalidBody() {
		return invalid("SKILL_BODY_INVALID", "본문은 비울 수 없고, 글자 수 상한이 있으며 제어 문자를 쓸 수 없습니다.");
	}

	private static KnowledgeSkillException invalid(String code, String reason) {
		return new KnowledgeSkillException(HttpStatus.BAD_REQUEST, code, reason);
	}

	public String getCode() {
		return code;
	}
}
