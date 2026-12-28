package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgStatus;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : MsgHandoffServiceTest.java
 * Description : 이어받을 수 있는 답변의 조건을 검증한다(이슈 #547) — 이 방의 끝난 SOL·FIN·LAW 답변만 되고, 나머지는 참조 없이 보낸다.
 */
class MsgHandoffServiceTest {

	private final ObjectMapper json = new ObjectMapper();
	private final UUID threadId = UUID.randomUUID();
	private final MsgRepository msgs = mock(MsgRepository.class);
	private final MsgHandoffService service = new MsgHandoffService(msgs, json);
	private final Msg question = stored(Msg.human(UUID.randomUUID(), threadId, 1, UUID.randomUUID(), "@FIN 장비 사도 돼?"));

	@Test
	void takesOverAFinishedAgentAnswerWithItsQuestion() {
		Msg answer = answer(threadId, question.getId());
		answer.complete("재무로는 괜찮습니다", null, new AnswerTrace(Agent.FIN, null, null, null).toPylJson(json), null);

		Handoff handoff = service.resolveBlocking(threadId, answer.getId());

		assertThat(handoff.ref()).isEqualTo(new HandoffRef(answer.getId(), Agent.FIN));
		assertThat(handoff.messages()).containsExactly(question, answer);
	}

	/** 응한 요청을 적기 전(#486 이전)의 답변은 원 질문을 모른다. 앞 답만 이어받는다. */
	@Test
	void takesOverAnOldAnswerWithoutItsQuestion() {
		Msg answer = answer(threadId, null);
		answer.complete("재무로는 괜찮습니다", null, new AnswerTrace(Agent.FIN, null, null, null).toPylJson(json), null);

		assertThat(service.resolveBlocking(threadId, answer.getId()).messages()).containsExactly(answer);
	}

	/** 저장 중(PENDING)인 답변도 기다리지 않고 참조 없이 보낸다. */
	@Test
	void ignoresEverythingElse() {
		String fin = new AnswerTrace(Agent.FIN, null, null, null).toPylJson(json);
		Msg elsewhere = answer(UUID.randomUUID(), null);
		elsewhere.complete("다른 방의 답", null, fin, null);
		Msg plainAi = answer(threadId, question.getId());
		plainAi.complete("@AI의 답", null, null, null);
		Msg saving = answer(threadId, question.getId());
		Msg failed = answer(threadId, question.getId());
		failed.fail(MsgStatus.FAILED, fin);
		Msg denied = answer(threadId, question.getId());
		denied.fail(MsgStatus.DENIED, fin);
		Msg cancelled = answer(threadId, question.getId());
		cancelled.cancel("쓰다 만 답", fin, null);
		// 이어받은 사람 메시지도 pyl_json에 전문가가 적혀 있다.
		Msg human = stored(Msg.human(UUID.randomUUID(), threadId, 9, UUID.randomUUID(), "위 FIN 답변 봐주세요", null,
				HandoffRef.toPylJson(json, new HandoffRef(UUID.randomUUID(), Agent.FIN))));

		for (Msg msg : new Msg[] { elsewhere, plainAi, saving, failed, denied, cancelled, human }) {
			assertThat(service.resolveBlocking(threadId, msg.getId())).as(msg.getContent() + msg.getStatus()).isNull();
		}
		assertThat(service.resolveBlocking(threadId, UUID.randomUUID())).isNull();
	}

	private Msg answer(UUID inThread, UUID questionId) {
		return stored(Msg.pendingAgent(UUID.randomUUID(), inThread, 2, questionId));
	}

	private Msg stored(Msg msg) {
		when(msgs.findById(msg.getId())).thenReturn(Optional.of(msg));
		return msg;
	}

}
