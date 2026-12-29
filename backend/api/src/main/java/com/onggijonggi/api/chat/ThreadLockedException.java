package com.onggijonggi.api.chat;

/**
 * Class Name : ThreadLockedException.java
 * Description : 잠기거나 보관된 1:1 방에 질문을 저장하려 한 경우(이슈 #573). 저장하는 트랜잭션 안에서 던져 질문도 키도 남지 않는다.
 *               ThreadWebSocketHandler가 THREAD_LOCKED로 바꿔 돌려준다.
 */
public class ThreadLockedException extends RuntimeException {

	public ThreadLockedException() {
		super("잠기거나 보관된 방에는 저장할 수 없습니다.");
	}

}
