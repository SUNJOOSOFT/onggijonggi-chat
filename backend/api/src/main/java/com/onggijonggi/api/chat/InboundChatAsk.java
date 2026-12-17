package com.onggijonggi.api.chat;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.UUID;

/**
 * Class Name : InboundChatAsk.java
 * Description : 이미 방에 올린 내 메시지를 그대로 AI에게 묻는다(이슈 #486). 협업방 전용이다.
 *
 *               새 사람 메시지를 만들지 않는다 — 저장된 메시지의 내용·첨부로 AI 턴만 돌린다. 서버가 작성자·멘션 없음·
 *               아직 묻지 않음을 확인하고, 어긋나면 ErrorFrame으로 거절한다.
 *
 * @param threadId 협업방
 * @param msgId 물을 메시지의 id
 * @param model 이 턴에 쓸 게이트웨이 모델 별칭. null이면 서버 기본값
 * @param turnId 클라이언트가 만든 턴 식별자. 취소·답변 매칭에 쓴다
 * @param timeZone 보낸 사람 브라우저의 시간대. null이면 서버 기본값
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record InboundChatAsk(UUID threadId, UUID msgId, String model, UUID turnId, String timeZone)
		implements InboundFrame {
}
