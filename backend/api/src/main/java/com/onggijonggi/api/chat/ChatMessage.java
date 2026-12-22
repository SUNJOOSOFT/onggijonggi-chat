package com.onggijonggi.api.chat;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;

/**
 * Class Name : ChatMessage.java
 * Description : 대화 메시지 최소 스키마. AI SDK UI 메시지의 id/parts/createdAt 등 잉여 필드는
 *               클라이언트가 전송 전 트리밍하므로 서버는 role/content만 받는다.
 * @param role 메시지 역할(user|assistant|system)
 * @param content 메시지 본문
 * @param byOtherAgent 다른 전문가의 답을 user로 넘긴 것(이슈 #530). 사람이 쓴 글이 아니라, 여기 든 주소는 웹 읽기
 *                     허락 목록에 넣지 않는다
 */
public record ChatMessage(
		@NotBlank String role,
		@NotBlank String content,
		boolean byOtherAgent
) {

	/** 요청 JSON(문서 검색의 history)도 이 생성자로만 읽는다 — byOtherAgent는 서버가 정하는 값이라 밖에서 받지 않는다. */
	@JsonCreator
	public ChatMessage(@JsonProperty("role") String role, @JsonProperty("content") String content) {
		this(role, content, false);
	}

}
