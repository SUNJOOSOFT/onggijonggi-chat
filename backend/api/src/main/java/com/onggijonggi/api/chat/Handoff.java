package com.onggijonggi.api.chat;

import com.onggijonggi.common.chat.domain.Msg;
import java.util.List;

/**
 * Class Name : Handoff.java
 * Description : 확인을 마친 넘겨주기(이슈 #547). 확인할 때 읽은 두 메시지를 턴까지 들고 가, 문맥 창 밖이어도 모델에 싣는다.
 *
 * @param ref 메시지에 남길 참조
 * @param answer 앞 전문가의 답
 * @param question 앞 답이 응한 요청. 응한 요청을 적기 전(#486 이전)의 옛 답변이면 null이다
 */
record Handoff(HandoffRef ref, Msg answer, Msg question) {

	/** 모델에 반드시 싣는 메시지. */
	List<Msg> messages() {
		return question == null ? List.of(answer) : List.of(question, answer);
	}

}
