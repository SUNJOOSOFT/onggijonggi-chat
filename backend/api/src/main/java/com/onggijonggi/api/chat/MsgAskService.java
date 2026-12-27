package com.onggijonggi.api.chat;

import com.onggijonggi.common.chat.domain.AthKind;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgFile;
import com.onggijonggi.common.chat.domain.MsgStatus;
import com.onggijonggi.common.chat.domain.ThrMbr;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Class Name : MsgAskService.java
 * Description : 이미 올린 메시지를 그대로 AI에게 물을 수 있는지 확인하고 질의 재료를 꺼낸다(이슈 #486).
 *
 *               물을 수 있는 메시지: 이 방의, 내가 쓴, 끝난(COMPLETE) 사람 메시지이고, AI 멘션 없이 올렸고,
 *               응한 답변(msg.rpl_msg_id)이 아직 없는 것. 응한 답변은 실패·중단된 것도 센다 — "질의한 적이 있다"로 본다.
 *               아직 대기 중인 질의는 DB에 답변 행이 없어 여기서 못 본다 — 그 틈은 dispatcher가 방 안에서 막는다.
 *
 *               블로킹이라 호출부가 이벤트 루프 밖이어야 한다.
 */
@Service
public class MsgAskService {

	/** 물을 수 없는 이유. 화면에는 {@link #message}를 그대로 보인다. */
	public enum Rejection {
		NOT_FOUND("물을 메시지를 찾을 수 없습니다."),
		NOT_AUTHOR("내가 올린 메시지만 AI에게 물을 수 있습니다."),
		HAS_MENTION("AI를 부르며 올린 메시지는 다시 물을 수 없습니다."),
		ALREADY_ASKED("이미 AI에게 물은 메시지입니다.");

		private final String message;

		Rejection(String message) {
			this.message = message;
		}

		public String message() {
			return message;
		}
	}

	/** 물을 메시지의 내용·첨부·올린 시각과 이어받은 앞 답변(이슈 #547, 없으면 null). 거절이면 rejection만 채워진다. */
	public record Target(String content, List<MsgFile> files, Instant createdAt, Handoff handoff, Rejection rejection) {
		static Target rejected(Rejection rejection) {
			return new Target(null, List.of(), null, null, rejection);
		}
	}

	private final MsgRepository msgRepository;
	private final ThrMbrRepository thrMbrRepository;
	private final MsgFileService msgFileService;
	private final MsgHandoffService msgHandoffService;

	public MsgAskService(MsgRepository msgRepository, ThrMbrRepository thrMbrRepository,
			MsgFileService msgFileService, MsgHandoffService msgHandoffService) {
		this.msgRepository = msgRepository;
		this.thrMbrRepository = thrMbrRepository;
		this.msgFileService = msgFileService;
		this.msgHandoffService = msgHandoffService;
	}

	public Target resolveBlocking(UUID threadId, UUID msgId, UUID userId) {
		Msg msg = msgRepository.findById(msgId).orElse(null);
		// 다른 방의 메시지는 있다는 사실도 알리지 않는다.
		if (msg == null || !msg.getThrId().equals(threadId) || msg.getAthKind() != AthKind.HUMAN
				|| msg.getStatus() != MsgStatus.COMPLETE) {
			return Target.rejected(Rejection.NOT_FOUND);
		}
		UUID authorUserId = msg.getThrMbrId() == null ? null
				: thrMbrRepository.findById(msg.getThrMbrId()).map(ThrMbr::getUserId).orElse(null);
		if (!userId.equals(authorUserId)) {
			return Target.rejected(Rejection.NOT_AUTHOR);
		}
		if (AiMentionParser.parse(msg.getContent()).mentioned()) {
			return Target.rejected(Rejection.HAS_MENTION);
		}
		if (msgRepository.existsByRplMsgId(msgId)) {
			return Target.rejected(Rejection.ALREADY_ASKED);
		}
		List<MsgFile> files = msgFileService.byMessageBlocking(List.of(msgId)).getOrDefault(msgId, List.of());
		return new Target(msg.getContent(), files, msg.getCreatedAt(), msgHandoffService.ofBlocking(msg), null);
	}
}
