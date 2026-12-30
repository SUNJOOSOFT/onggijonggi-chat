package com.onggijonggi.api.chat;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.UUID;

/**
 * Class Name : MemoryView.java
 * Description : 답변이 저장한 기억 한 건(#541). 답변 아래 확인 문구를 화면이 이 값으로 그린다 — 모델이 쓴 글에 맡기지 않는다.
 *               WS chat.answer의 끝 프레임과 이력(MsgItem)이 같은 모양을 쓴다.
 * @param agents 이 기억을 쓰는 전문가 표시(#617). common·sol·fin·law
 * @param status CANDIDATE·CONFIRMED·REPLACED·REJECTED·CANCELLED·EXPIRED
 * @param secret 기밀 근거에서 나온 기억인가(#545). 노드의 관리자가 저장해도 회사 관리자의 승인을 기다린다
 * @param cancellable 받는 사람이 취소할 수 있는가. 실제 취소 때 서버가 다시 확인한다
 * @param share 다른 전문가의 기억을 함께 쓰게 해 달라는 요청인가(#617). agents는 더할 전문가이고 fact는 그 기억의 문장이다. 승인돼 함께 쓰는
 *              동안 CONFIRMED이고, 그 뒤 그 기억이 끝났거나 전문가가 다시 빠졌으면 CANCELLED다
 */
public record MemoryView(UUID id, List<String> agents, String nodeName, String fact, String status, boolean secret, boolean cancellable, boolean share) {

	/** 배포 전에 열어 둔 화면은 이 칸이 없으면 답변 프레임을 통째로 버린다. */
	@JsonProperty(value = "agent", access = JsonProperty.Access.READ_ONLY)
	String agent() {
		return agents.get(0);
	}

	MemoryView notCancellable() {
		return new MemoryView(id, agents, nodeName, fact, status, secret, false, share);
	}
}
