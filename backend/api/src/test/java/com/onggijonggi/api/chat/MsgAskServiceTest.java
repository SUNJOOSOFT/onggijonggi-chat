package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgFile;
import com.onggijonggi.common.chat.domain.ThrMbr;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : MsgAskServiceTest.java
 * Description : 이미 올린 메시지를 AI에게 물을 수 있는 조건을 검증한다(이슈 #486) — 이 방의 내가 쓴 메시지일 것, 멘션 없이
 *               올렸을 것, 응한 답변이 아직 없을 것.
 */
class MsgAskServiceTest {

	private final UUID threadId = UUID.randomUUID();
	private final UUID msgId = UUID.randomUUID();
	private final UUID userId = UUID.randomUUID();
	private final UUID mbrId = UUID.randomUUID();
	private final MsgRepository msgs = mock(MsgRepository.class);
	private final ThrMbrRepository mbrs = mock(ThrMbrRepository.class);
	private final MsgFileService files = mock(MsgFileService.class);
	private final MsgAskService service = new MsgAskService(msgs, mbrs, files, new MsgHandoffService(msgs, new ObjectMapper()));

	private void stored(String content, UUID authorMbrId, UUID inThread) {
		Msg msg = Msg.human(msgId, inThread, 1L, authorMbrId, content);
		when(msgs.findById(msgId)).thenReturn(Optional.of(msg));
	}

	private void author(UUID user) {
		ThrMbr member = mock(ThrMbr.class);
		when(member.getUserId()).thenReturn(user);
		when(mbrs.findById(mbrId)).thenReturn(Optional.of(member));
	}

	@Test
	void letsTheAuthorAskTheirOwnUnmentionedUnansweredMessage() {
		stored("이거 요약해줘", mbrId, threadId);
		author(userId);
		MsgFile file = mock(MsgFile.class);
		when(files.byMessageBlocking(List.of(msgId))).thenReturn(Map.of(msgId, List.of(file)));

		MsgAskService.Target target = service.resolveBlocking(threadId, msgId, userId);

		assertThat(target.rejection()).isNull();
		assertThat(target.content()).isEqualTo("이거 요약해줘");
		assertThat(target.files()).containsExactly(file);
		assertThat(target.handoff()).isNull();
	}

	/** 멘션을 지우고 보낸 넘겨주기를 나중에 물어도 앞 답과 원 질문을 싣는다(이슈 #547). */
	@Test
	void carriesTheAnswerThatTheMessageTookOver() {
		ObjectMapper json = new ObjectMapper();
		Msg question = Msg.human(UUID.randomUUID(), threadId, 1L, mbrId, "@FIN 장비 사도 돼?");
		Msg answer = Msg.pendingAgent(UUID.randomUUID(), threadId, 2L, question.getId());
		answer.complete("재무로는 괜찮습니다", null, new AnswerTrace(Agent.FIN, null, null, null).toPylJson(json), null);
		HandoffRef ref = new HandoffRef(answer.getId(), Agent.FIN);
		Msg msg = Msg.human(msgId, threadId, 3L, mbrId, "법률 관점에서 봐주세요", null, HandoffRef.toPylJson(json, ref));
		for (Msg stored : List.of(question, answer, msg)) {
			when(msgs.findById(stored.getId())).thenReturn(Optional.of(stored));
		}
		author(userId);

		Handoff handoff = service.resolveBlocking(threadId, msgId, userId).handoff();

		assertThat(handoff.ref()).isEqualTo(ref);
		assertThat(handoff.messages()).containsExactly(question, answer);
	}

	@Test
	void rejectsAMessageFromAnotherThreadWithoutRevealingIt() {
		stored("내용", mbrId, UUID.randomUUID());
		author(userId);

		assertThat(service.resolveBlocking(threadId, msgId, userId).rejection())
				.isEqualTo(MsgAskService.Rejection.NOT_FOUND);
	}

	@Test
	void rejectsAnyoneButTheAuthor() {
		stored("내용", mbrId, threadId);
		author(UUID.randomUUID());

		assertThat(service.resolveBlocking(threadId, msgId, userId).rejection())
				.isEqualTo(MsgAskService.Rejection.NOT_AUTHOR);
	}

	/** 멘션이 있으면 보낼 때 이미 AI를 불렀거나 거절됐다. 전문가를 여럿 불렀어도(이슈 #548) 같다. */
	@ParameterizedTest
	@ValueSource(strings = { "@AI 이거 요약해줘", "@SOL @FIN 이거 요약해줘", "@AI @FIN 이거 요약해줘" })
	void rejectsAMessageSentWithAMention(String content) {
		stored(content, mbrId, threadId);
		author(userId);

		assertThat(service.resolveBlocking(threadId, msgId, userId).rejection())
				.isEqualTo(MsgAskService.Rejection.HAS_MENTION);
	}

	@Test
	void rejectsAMessageThatAnAnswerAlreadyReplied() {
		stored("내용", mbrId, threadId);
		author(userId);
		when(msgs.existsByRplMsgId(msgId)).thenReturn(true);

		assertThat(service.resolveBlocking(threadId, msgId, userId).rejection())
				.isEqualTo(MsgAskService.Rejection.ALREADY_ASKED);
	}

	@Test
	void rejectsAMissingMessage() {
		when(msgs.findById(msgId)).thenReturn(Optional.empty());

		assertThat(service.resolveBlocking(threadId, msgId, userId).rejection())
				.isEqualTo(MsgAskService.Rejection.NOT_FOUND);
	}
}
