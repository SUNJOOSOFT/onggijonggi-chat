package com.onggijonggi.api.chat;

import java.util.UUID;

/**
 * Class Name : ChatQueuedFrame.java
 * Description : 아직 시작하지 않은 {@code @AI} 턴의 상태를 방에 알린다(이슈 #160).
 *
 *               방마다 AI 턴은 한 번에 하나라(ThreadMessageDispatcher) 앞 턴이 있으면 뒤 턴은
 *               기다린다. 이 신호가 없으면 화면은 "느린 응답"과 "대기 중"을 구분하지 못한다.
 *
 *               queued — 앞 턴이 있어 기다리기 시작했다. 방에 막 들어온 연결에도 기다리는 턴마다 보낸다(이슈 #551).
 *               턴이 실제로 시작되면 이 프레임으로 따로 알리지 않는다 — 협업방은 같은 turnId를 단
 *               chat.activity(THINKING)가, 1:1은 chat.answer가 오는 것이 곧 시작이다.
 *               cancelled — 시작하기 전에 끝났다(중지·권한 회수·방 종료). 시작한 턴의 중지는 chat.answer(cancelled)가 알린다.
 *
 *               방 전체에 보낸다. 턴을 부른 발화의 chat.message 에코에도 같은 turnId가 실려 있어,
 *               다른 참여자의 화면도 이 값으로 말풍선을 찾는다. 전문가를 여럿 불렀으면 첫 턴만 그렇고, 나머지는
 *               askedMsgId로 잇는다(이슈 #548).
 *
 * @param turnId 이 턴을 부른 발화에 클라이언트가 실은 턴 식별자. 전문가를 여럿 부른 발화(이슈 #548)의 둘째 턴부터는 서버가 만든 값이다
 * @param status 기다리기 시작했는지, 시작 전에 취소됐는지
 * @param agent 부른 역할 에이전트. {@code @AI}거나 1:1이면 null이다. 협업방이 기다리는 자리에 이름을 붙이는 데 쓴다(이슈 #551)
 * @param askedMsgId 이 턴이 답할 메시지 id. 1:1이거나, 서버가 처리하기 전에 방이 닫힌 {@code @AI} 메시지면 null이다.
 *        이미 올라온 메시지를 묻는 턴(이슈 #486)은 에코가 없어 turnId만으로는 어느 메시지인지 알 수 없다
 */
public record ChatQueuedFrame(UUID threadId, UUID turnId, ChatQueuedStatus status, Agent agent, UUID askedMsgId)
		implements WsFrame {
}
