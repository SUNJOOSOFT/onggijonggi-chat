package com.onggijonggi.api.chat;

import com.onggijonggi.common.document.Grade;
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
	 * @param grading 보안 등급. blocked가 null이 아니면 사용 중이어도 답변에 쓰이지 않는다
	 */
	public record Skill(UUID id, UUID nodeId, String name, List<String> agents, String status, boolean shadowed, int version, String label,
			String description, String body, KnowledgeDocumentView.Grading grading, Instant updatedAt) { }

	/** 회사 전체에서 관리자가 볼 것. 승인을 기다리는 초안(오래된 것부터)과 등급을 확인할 스킬이다. */
	public record Review(List<Draft> drafts, List<Attention> attention) { }

	/** 승인을 기다리는 초안 하나. 노드가 꺼졌으면 다른 노드로 옮겨야 승인할 수 있다. */
	public record Draft(UUID id, UUID nodeId, String nodeName, boolean nodeActive, String label, Instant createdAt) { }

	/** 등급을 확인할 스킬 하나. */
	public record Attention(UUID skillId, UUID nodeId, String label, KnowledgeNodesView.Kind kind) { }

	/**
	 * 초안을 열었을 때 보이는 것.
	 *
	 * @param nodeActive 노드가 꺼졌으면 다른 노드로 옮겨야 승인할 수 있다
	 * @param suggestedGrade 초안을 만든 답변이 물려받은 등급. 추천일 뿐이고 등급은 관리자가 고른다
	 * @param userId 초안을 부탁한 사람. 이름을 못 찾으면 userName이 null이다
	 */
	public record DraftDetail(Skill skill, String nodeName, boolean nodeActive, Grade suggestedGrade, Room room, UUID userId, String userName,
			Instant createdAt) {

		DraftDetail withUserName(String name) {
			return new DraftDetail(skill, nodeName, nodeActive, suggestedGrade, room, userId, name, createdAt);
		}
	}

	/** 초안이 나온 방. 보는 관리자가 그 방에 들어갈 수 있을 때만 title이 있다. */
	public record Room(RoomState state, String title) { }

	public enum RoomState { VISIBLE, HIDDEN, DELETED }

	/** 저장·되돌리기로 만든 버전 번호와 지금의 스킬. 화면이 언제부터 쓰이는지를 skill로 알린다. */
	public record Saved(int version, Skill skill) { }

	/** 버전 하나. restoredFrom은 되돌리기로 만든 버전이면 글을 가져온 버전이고, 이름을 못 찾으면 userName이 null이다. */
	public record Version(int version, String label, String description, String body, Integer restoredFrom, UUID userId, String userName,
			Instant createdAt) {

		Version withUserName(String name) {
			return new Version(version, label, description, body, restoredFrom, userId, name, createdAt);
		}
	}
}
