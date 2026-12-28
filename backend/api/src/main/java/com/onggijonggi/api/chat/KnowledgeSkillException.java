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

	/** 관리자가 초안을 보는 사이 다른 조직으로 옮겨졌다. 승인하면 그 조직에서 바로 쓰이므로, 어디인지 다시 보게 한다. */
	static KnowledgeSkillException draftMoved() {
		return new KnowledgeSkillException(HttpStatus.CONFLICT, "SKILL_DRAFT_MOVED", "초안이 다른 워크스페이스로 옮겨졌습니다.");
	}

	static KnowledgeSkillException alreadyThere() {
		return new KnowledgeSkillException(HttpStatus.CONFLICT, "SKILL_ALREADY_THERE", "스킬이 이미 그 워크스페이스에 있습니다.");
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

	/** 기밀 스킬은 모든 협업방에서 쓰이는 COMMON에 둘 수 없다. 만들기, 승인, 이동이 함께 쓴다. */
	static KnowledgeSkillException secretInCommon() {
		return new KnowledgeSkillException(HttpStatus.CONFLICT, "SKILL_SECRET_IN_COMMON", "기밀 스킬은 모든 협업방에서 쓰이는 워크스페이스에 둘 수 없습니다.");
	}

	/** 이 방에서 만든 초안이 승인을 기다리는 채로 너무 많다. */
	static KnowledgeSkillException tooManyDrafts() {
		return new KnowledgeSkillException(HttpStatus.CONFLICT, "SKILL_DRAFT_LIMIT",
				"이 방에서 만든 초안이 이미 많이 승인을 기다리고 있습니다. 회사 관리자가 확인한 뒤에 다시 만들 수 있습니다.");
	}

	/** 중지한 뒤에 늦게 온 초안이다. 끝난 답변에는 확인 문구를 보일 수 없다. */
	static KnowledgeSkillException answerEnded() {
		return new KnowledgeSkillException(HttpStatus.CONFLICT, "SKILL_DRAFT_ENDED", "답변이 이미 끝났습니다.");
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
