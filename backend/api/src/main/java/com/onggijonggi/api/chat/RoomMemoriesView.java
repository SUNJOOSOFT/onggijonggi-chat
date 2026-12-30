package com.onggijonggi.api.chat;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Class Name : RoomMemoriesView.java
 * Description : 방 기억 목록(#542). 이 방의 답변에 쓰일 수 있는 기억과, 보는 사람이 이 방에서 남긴 저장 요청과 이의 요청이다. 완전 삭제된 글은 null이다.
 * @param savable 이 방에서 기억을 남길 수 있는가. 모든 협업방이 쓰는 노드의 방이거나 저장이 꺼진 배포면 false다
 */
public record RoomMemoriesView(boolean savable, List<Usable> memories, List<Request> requests, List<Objection> objections) {

	/**
	 * 틀렸다고 할 때 바로 거두거나 고치는가(노드의 관리자), 이의 요청을 남기는가. WITHDRAW는 바로 거둘 수만 있고 고치려면 이의 요청을 남긴다 —
	 * 기밀이거나 등급이 없는 기억의 새 문장은 회사 관리자가 확인한다(#545). 누를 때 서버가 다시 확인한다.
	 */
	public enum Action {
		DIRECT, WITHDRAW, OBJECT
	}

	/**
	 * @param nodeId 붙은 노드. 바꿀 때 보고 있던 노드로 다시 보낸다
	 * @param agents 이 기억을 쓰는 전문가 표시. common·sol·fin·law
	 * @param startsOn 아직 시작하지 않은 사실의 적용 시작일. 이미 적용 중이면 null이다
	 * @param endsOn 이미 새 기억으로 대체돼 이날부터 쓰이지 않는다. 대체되지 않았으면 null이다
	 * @param status 바꿀 때 보고 있던 상태로 다시 보낸다
	 * @param action 대체된 기억은 바꿀 수 없어 null이다
	 * @param revives 더 쓰지 않으면 다시 쓰이는 이전 기억의 문장. 바로 거둘 수 있을 때만 있다
	 * @param objected 내가 남긴 이의 요청이 처리를 기다리는가
	 */
	public record Usable(UUID id, UUID nodeId, List<String> agents, String nodeName, String fact, LocalDate savedOn, LocalDate startsOn, LocalDate endsOn, String status,
			Action action, String revives, boolean objected) {

		/** 배포 전에 열어 둔 화면이 읽는다(MemoryView와 같다). */
		@JsonProperty(value = "agent", access = JsonProperty.Access.READ_ONLY)
		String agent() {
			return agents.get(0);
		}
	}

	/**
	 * 내가 저장을 요청한 기억.
	 * @param status CANDIDATE·CONFIRMED·REJECTED·EXPIRED. fact가 null이면 완전 삭제된 것이다
	 * @param reason 반려한 이유
	 * @param expiresOn 승인을 기다리는 기한. 끝났으면 null이다
	 * @param replaces 승인되면 대체할 이전 기억이 지금 쓰이는가. 그 기억을 쓰던 전문가는 이어서 쓴다
	 * @param share 다른 전문가의 기억을 함께 쓰게 해 달라는 요청인가(#617). 뜻은 MemoryView와 같다. 대체하지 않으므로 replaces는 false다
	 */
	public record Request(UUID id, List<String> agents, String nodeName, String fact, String status, String reason, LocalDate savedOn, LocalDate expiresOn,
			boolean replaces, boolean share) {

		@JsonProperty(value = "agent", access = JsonProperty.Access.READ_ONLY)
		String agent() {
			return agents.get(0);
		}
	}

	/**
	 * 내가 남긴 이의 요청.
	 * @param fact 틀렸다고 한 기억의 문장
	 * @param reason 틀린 이유. 고칠 문장이 다른 곳에서 완전 삭제됐으면 처리 전이라도 null이다
	 * @param proposed 고칠 문장. 적지 않았으면 null이다
	 * @param status OPEN·ACCEPTED·REJECTED
	 * @param answer 받아들이지 않은 이유
	 */
	public record Objection(UUID id, String fact, String reason, String proposed, String status, String answer, LocalDate savedOn) {
	}
}
