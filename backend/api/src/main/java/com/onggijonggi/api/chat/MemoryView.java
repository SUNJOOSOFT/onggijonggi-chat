package com.onggijonggi.api.chat;

import java.util.UUID;

/**
 * Class Name : MemoryView.java
 * Description : 답변이 저장한 기억 한 건(#541). 답변 아래 확인 문구를 화면이 이 값으로 그린다 — 모델이 쓴 글에 맡기지 않는다.
 *               WS chat.answer의 끝 프레임과 이력(MsgItem)이 같은 모양을 쓴다.
 * @param agent 전문가 표시. common·sol·fin·law
 * @param status CANDIDATE·CONFIRMED·REPLACED·REJECTED·CANCELLED·EXPIRED
 * @param cancellable 받는 사람이 취소할 수 있는가. 실제 취소 때 서버가 다시 확인한다
 */
public record MemoryView(UUID id, String agent, String nodeName, String fact, String status, boolean cancellable) {

	MemoryView notCancellable() {
		return new MemoryView(id, agent, nodeName, fact, status, false);
	}
}
