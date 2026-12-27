package com.onggijonggi.api.chat;

import com.onggijonggi.common.chat.domain.AthKind;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgStatus;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : MsgHandoffService.java
 * Description : 화면이 이어받겠다고 한 답변(이슈 #547)이 이 방의 끝난 SOL·FIN·LAW 답변인지 확인하고, 그 답과 원 질문을 읽는다.
 *               아니면 null이다 — 보낸 메시지는 거절하지 않고 참조 없이 처리한다. 아직 저장 중인 답변(PENDING)도 기다리지 않는다.
 *
 *               블로킹이라 호출부가 이벤트 루프 밖이어야 한다.
 */
@Service
public class MsgHandoffService {

	private final MsgRepository msgRepository;
	private final ObjectMapper objectMapper;

	public MsgHandoffService(MsgRepository msgRepository, ObjectMapper objectMapper) {
		this.msgRepository = msgRepository;
		this.objectMapper = objectMapper;
	}

	/** 이미 올린 메시지가 이어받은 답변. 나중에 "AI에게 묻기"(이슈 #486)로 물어도 처음 보낼 때처럼 앞 답을 싣는다. 없으면 null이다. */
	Handoff ofBlocking(Msg message) {
		HandoffRef ref = HandoffRef.fromPylJson(objectMapper, message.getPylJson());
		return ref == null ? null : resolveBlocking(message.getThrId(), ref.msgId());
	}

	Handoff resolveBlocking(UUID threadId, UUID answerMsgId) {
		Msg answer = msgRepository.findById(answerMsgId).orElse(null);
		if (answer == null || !answer.getThrId().equals(threadId) || answer.getAthKind() != AthKind.AGENT
				|| answer.getStatus() != MsgStatus.COMPLETE) {
			return null;
		}
		Agent agent = Agent.fromPylJson(objectMapper, answer.getPylJson());
		if (agent == null) {
			return null;
		}
		// 원 질문이 같은 방인지는 msg의 외래 키(thr_id, rpl_msg_id)가 보장한다.
		Msg question = answer.getRplMsgId() == null ? null
				: msgRepository.findById(answer.getRplMsgId()).orElse(null);
		return new Handoff(new HandoffRef(answer.getId(), agent), answer, question);
	}

}
