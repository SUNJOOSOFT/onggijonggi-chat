package com.onggijonggi.api.chat;

import java.util.UUID;

/**
 * Class Name : MemorySource.java
 * Description : 답변에 쓰인 기억이 어디서 나왔는지(#541). 근거의 기억을 눌렀을 때만 읽는다. 나온 방의 제목과 주소는 보는 사람이 그 방을 볼 수
 *               있을 때만 있다.
 * @param requester 기억해 달라고 한 사람의 이름. 찾지 못하면 null이다
 * @param threadId roomState가 VISIBLE일 때만 있다
 * @param title roomState가 VISIBLE일 때만 있다
 */
public record MemorySource(String requester, RoomState roomState, UUID threadId, String title) {

	public enum RoomState {
		VISIBLE, HIDDEN, DELETED
	}
}
