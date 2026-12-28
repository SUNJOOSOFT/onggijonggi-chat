package com.onggijonggi.api.chat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Class Name : KnowledgeSkillsView.java
 * Description : 조직 스킬 관리 API의 응답(이슈 #540). 노드 하나에 바로 붙은 스킬과, 화면이 보내기 전에 확인할 글자 수 상한이다.
 */
public record KnowledgeSkillsView(int nameMaxLength, int labelMaxLength, int descriptionMaxLength, int bodyMaxLength, List<Skill> skills) {

	/**
	 * 스킬 하나와 지금 쓰는 버전의 글.
	 *
	 * @param status ACTIVE(사용), DISABLED(사용 안 함), DRAFT(초안)
	 * @param shadowed 제품 내장 스킬과 이름이 같아 답변에 쓰이지 않는가
	 */
	public record Skill(UUID id, UUID nodeId, String name, List<String> agents, String status, boolean shadowed, int version, String label,
			String description, String body, Instant updatedAt) { }

	/** 저장·되돌리기로 만든 버전 번호. */
	public record Saved(int version) { }

	/** 버전 하나. restoredFrom은 되돌리기로 만든 버전이면 글을 가져온 버전이고, 이름을 못 찾으면 userName이 null이다. */
	public record Version(int version, String label, String description, String body, Integer restoredFrom, UUID userId, String userName,
			Instant createdAt) {

		Version withUserName(String name) {
			return new Version(version, label, description, body, restoredFrom, userId, name, createdAt);
		}
	}
}
