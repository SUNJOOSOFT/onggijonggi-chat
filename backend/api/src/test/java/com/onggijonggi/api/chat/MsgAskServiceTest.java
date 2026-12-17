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
	private final MsgAskService service = new MsgAskService(msgs, mbrs, files);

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

	@Test
	void rejectsAMessageSentWithAMention() {
		stored("@AI 이거 요약해줘", mbrId, threadId);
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
