package com.onggijonggi.api.chat;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.onggijonggi.common.document.Grade;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Class Name : KnowledgeMemoriesView.java
 * Description : 기억 관리 화면([기억] 탭, #542)의 응답들. 이름을 찾지 못한 사람은 이름이 null이다. 완전 삭제된 글도 null이다.
 */
public final class KnowledgeMemoriesView {

	private KnowledgeMemoriesView() {
	}

	/**
	 * 기억 한 건.
	 *
	 * @param nodeActive 꺼진 노드면 false다. 그 노드로는 승인할 수 없다
	 * @param agents 이 기억을 쓰는 전문가 표시. common·sol·fin·law
	 * @param status DB의 상태 그대로다. 기한이 지난 후보는 배경 작업이 EXPIRED로 바꾸기 전까지 CANDIDATE다
	 * @param usable 지금 답변에 쓰일 수 있는가. 대체됐어도 endsAt까지는 쓰인다
	 * @param reason 반려한 이유
	 * @param userName 저장을 요청한(고친 기억이면 고친) 사람
	 * @param approvedAt 확정된 때. 확정된 적이 없으면 null이다
	 * @param endsAt 새 기억으로 대체돼 쓰이지 않게 되는 때
	 * @param expiresAt 승인을 기다리는 기한. 후보가 아니면 null이다
	 * @param expiring 기한이 7일 안인가
	 * @param replaces 대체했거나(후보면 대체하려는) 이전 기억이 있는가
	 * @param previousFact 그 문장. 완전 삭제됐으면 null이다
	 * @param previousNodeId 그 기억이 아직 쓰이면 붙어 있는 노드. 같은 노드로 확정해야 대체된다
	 * @param together 후보가 그 기억을 대체하면 이 기억을 쓸 전문가. 이전 기억이 없으면 null이다
	 * @param share 이전 기억을 대체하지 않고 함께 쓰게 해 달라는 요청인가(#617). 승인되면 이전 기억을 together가 쓰고 이 행은 REPLACED로 끝난다
	 * @param revives 취소하면 대체했던 기억이 다시 쓰이는가
	 * @param uses 쓰인 답변 수
	 * @param grade 저장할 때 정한 보안 등급(#545). 등급이 생기기 전에 저장했으면 null이다
	 */
	public record Item(UUID id, UUID nodeId, String nodeName, boolean nodeActive, List<String> agents, String fact, String status, boolean usable, String reason,
			UUID userId, String userName, Instant createdAt, Instant approvedAt, Instant startsAt, Instant endsAt, Instant expiresAt, boolean expiring,
			boolean replaces, String previousFact, UUID previousNodeId, List<String> together, boolean share, boolean revives, int uses, Instant lastUsedAt, Grade grade) {

		/** 배포 전에 열어 둔 화면은 이 칸이 없으면 통째로 멈춘다. */
		@JsonProperty(value = "agent", access = JsonProperty.Access.READ_ONLY)
		String agent() {
			return agents.get(0);
		}

		Item withUserName(String name) {
			return new Item(id, nodeId, nodeName, nodeActive, agents, fact, status, usable, reason, userId, name, createdAt, approvedAt, startsAt, endsAt, expiresAt,
					expiring, replaces, previousFact, previousNodeId, together, share, revives, uses, lastUsedAt, grade);
		}
	}

	/** 승인을 기다리는 것. 회사 전체이고, 꺼진 노드의 것도 있다. */
	public record Waiting(List<Item> candidates, List<Objection> objections) {
	}

	/**
	 * @param reason 틀린 이유. 고칠 문장이 다른 곳에서 완전 삭제됐으면 null이다
	 * @param proposed 고칠 문장. 적지 않았으면 null이다
	 */
	public record Objection(UUID id, Item memory, String reason, String proposed, UUID userId, String userName, Instant createdAt) {
	}

	/** @param waiting 후보와 열린 이의 요청 @param nodes 노드에 바로 붙어 쓰이는 기억 수. 없는 노드는 빠진다 */
	public record Counts(int waiting, Map<UUID, Integer> nodes) {
	}

	/**
	 * 원문과 앞뒤 대화. 어느 방인지는 알리지 않는다.
	 *
	 * @param deleted 방이나 원문이 지워졌는가
	 * @param meeting 회의 기록에서 온 기억이면 그 줄을 어떻게 적었는가(#619). 아니면 null이다
	 */
	public record Source(boolean deleted, List<Message> messages, Meeting meeting) {
	}

	/** 대화에서 정한 글, 원문 없이 사람이 회의 기록에 직접 쓴 글. */
	public enum Meeting {
		DISCUSSED, WRITTEN
	}

	/**
	 * @param agent 답한 전문가. 사람이 썼으면 null이고, 전문가를 고르지 않은 AI면 ai다
	 * @param origin 기억해 달라고 한 메시지인가. 회의 기록에서 왔으면 그것을 정한 메시지이고, 직접 쓴 것이면 회의록을 부탁한 메시지다
	 */
	public record Message(UUID userId, String userName, String agent, String content, Instant createdAt, boolean origin) {
	}

	/** @param checked 끝까지 확인했는가. false면 찾지 못했다고 없는 것이 아니다 */
	public record SimilarMemories(boolean checked, List<Item> memories) {
	}

	/**
	 * 기억의 등급이 어디서 왔는지(#545). 저장을 부를 때까지 그 답변이 본 것이다. 등급이 생기기 전에 저장했으면 비어 있다.
	 *
	 * @param others 문서 하나하나로 보이지 않는 것. 종류마다 한 줄이고 없는 종류는 빠진다
	 * @param raised 기억의 등급이 저장할 때 적힌 것들의 등급보다 높은가. 읽을 때의 등급이 판정으로 낮아졌거나 남긴 근거를 읽지 못한 것이고, 어느 것 때문인지는 모른다
	 */
	public record Grounds(List<GroundDocument> documents, List<GroundGroup> others, boolean raised) {
	}

	/**
	 * @param title 지워진 문서면 null이다
	 * @param saved 저장할 때의 등급. 판정 전이었으면 PENDING이다
	 * @param now 지금 등급. 방과 함께 사라진 문서면 null이다
	 */
	public record GroundDocument(GroundKind kind, String title, String saved, String now) {
	}

	/**
	 * 정해지지 않은 것이 있고 기밀이 없으면 등급은 PENDING이다.
	 *
	 * @param grade 저장할 때의 등급 가운데 가장 높은 것
	 * @param now 지금 등급 가운데 가장 높은 것. HIDDEN_DOCUMENT에만 있고 나머지는 null이다
	 */
	public record GroundGroup(GroundKind kind, int count, String grade, String now) {
	}

	/** HIDDEN_DOCUMENT는 보는 관리자가 들어갈 수 없는 방의 문서다. 지워졌는지도 알리지 않는다. */
	public enum GroundKind {
		THREAD_DOCUMENT, KNOWLEDGE_DOCUMENT, HIDDEN_DOCUMENT, MEMORY, SKILL
	}

	/** 서류철의 관련 부분. @param checked SimilarMemories와 같다 */
	public record RelatedDocuments(boolean checked, List<Excerpt> documents) {
	}

	public record Excerpt(UUID documentId, String title, int version, String nodeName, String loc, String content) {
	}

	/** @param total 모두 센 수. answers에는 최근 것만 있다 */
	public record Uses(int total, List<Use> answers) {
	}

	/**
	 * @param agent 답한 전문가. 고르지 않은 AI거나 답변이 지워졌으면 null이다
	 * @param title roomState가 VISIBLE일 때만 있다. threadId도 같다
	 */
	public record Use(Instant usedAt, String agent, MemorySource.RoomState roomState, UUID threadId, String title) {
	}

	/** @param lineage 대체로 이어진 기억. 오래된 것부터이고 이 기억도 들어 있다 */
	public record History(List<Version> lineage, List<KnowledgeDocumentView.Event> events) {
	}

	/** 값의 뜻은 Item과 같다. */
	public record Version(UUID id, List<String> agents, String fact, String status, boolean usable, Instant startsAt, Instant endsAt, Instant expiresAt) {
	}
}
