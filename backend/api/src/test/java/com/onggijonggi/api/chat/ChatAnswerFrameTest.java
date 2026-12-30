package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * Class Name : ChatAnswerFrameTest.java
 * Description : 답변 프레임의 받는 사람별 mine 채우기와, 서버 안에서만 드는 요청자 subject가 직렬화되지 않는 것을
 *               검증한다(이슈 #413).
 */
class ChatAnswerFrameTest {

	private static ChatAnswerFrame streaming(String requesterSubject) {
		return new ChatAnswerFrame(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "m", 1L, "조각", List.of(), false,
				ChatAnswerStatus.STREAMING, null, null, 0, null, null, requesterSubject);
	}

	@Test
	void fillsMineForEachRecipientOnlyWhenTheRequesterIsKnown() {
		ChatAnswerFrame frame = streaming("requester");

		assertThat(frame.forRecipient("requester").mine()).isTrue();
		assertThat(frame.forRecipient("someone-else").mine()).isFalse();
		assertThat(frame.forRecipient("requester")).usingRecursiveComparison().ignoringFields("mine").isEqualTo(frame);
		ChatAnswerFrame unknown = streaming(null);
		assertThat(unknown.forRecipient("requester")).isSameAs(unknown);
	}

	/** 방 전체가 한 프레임을 나눠 받으므로, 저장한 사람(요청자)에게만 취소하거나(이슈 #541) 고를 수 있다고(이슈 #617) 알린다. */
	@Test
	void onlyTheRequesterMayCancelTheSavedMemories() {
		MemoryView memory = new MemoryView(UUID.randomUUID(), List.of("fin"), "재무팀", "기준은 500만 원이다", "CONFIRMED", false, true, false);
		MemoryChoiceView choice = new MemoryChoiceView(1, "기준은 700만 원이다", List.of("fin"), null, List.of(), false, true);
		ChatAnswerFrame frame = new ChatAnswerFrame(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "m", 1L, "", List.of(), false,
				ChatAnswerStatus.DONE, null, null, null, "답", null, "requester", null, null, List.of(memory), false,
				new SkillDraftView(UUID.randomUUID(), "acme", "품의 확인", true), true, WebNotice.FAILED, true, false, List.of(choice));

		assertThat(frame.forRecipient("requester").memoryChoices()).containsExactly(choice);
		assertThat(frame.forRecipient("someone-else").memoryChoices()).containsExactly(choice.notChoosable());
		assertThat(choice.notChoosable().choosable()).isFalse();
		assertThat(frame.forRecipient("requester").memories()).containsExactly(memory);
		assertThat(frame.forRecipient("someone-else").memories()).containsExactly(memory.notCancellable());
		assertThat(frame.forRecipient("someone-else").skillDraft()).as("초안은 모두에게 같다").isEqualTo(frame.skillDraft());
		assertThat(frame.forRecipient("someone-else").nothingDrafted()).isTrue();
		assertThat(frame.forRecipient("someone-else").webNotice()).isEqualTo(WebNotice.FAILED);
		assertThat(frame.forRecipient("someone-else").stoppedSecret()).isTrue();
	}

	/** 회의록 표시는 요청자만이 아니라 방의 모두에게 같다(이슈 #619). */
	@Test
	void everyRecipientSeesTheMinutesMark() {
		ChatAnswerFrame frame = new ChatAnswerFrame(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "m", 1L, "", List.of(), false,
				ChatAnswerStatus.DONE, null, null, null, "답", null, "requester", null, null, List.of(), false, null, false, null, false, true, List.of());

		assertThat(frame.forRecipient("requester").minutes()).isTrue();
		assertThat(frame.forRecipient("someone-else").minutes()).isTrue();
		assertThat(streaming("requester").forRecipient("requester").minutes()).isFalse();
	}

	@Test
	void neverSerializesTheRequesterSubject() {
		String json = new JsonMapper().writeValueAsString(streaming("secret-subject").forRecipient("secret-subject"));

		assertThat(json).doesNotContain("secret-subject").doesNotContain("requesterSubject").contains("\"mine\":true")
				.contains("\"offset\":0");
	}

	/** 이력(MsgItem)의 createdAt과 같은 ISO-8601 문자열로 나가고, 받는 사람별 복사본에도 askedMsgId와 함께 남는다(이슈 #417, #486). */
	@Test
	void serializesTheCreationTimeAsIsoAndKeepsItForEachRecipient() {
		Instant created = Instant.parse("2026-12-10T05:41:07Z");
		UUID asked = UUID.randomUUID();
		ChatAnswerFrame frame = new ChatAnswerFrame(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "m", 1L, "조각",
				List.of(), false, ChatAnswerStatus.STREAMING, null, null, 0, null, null, "requester", asked, created);

		for (String recipient : List.of("requester", "someone-else")) {
			assertThat(frame.forRecipient(recipient).createdAt()).isEqualTo(created);
			assertThat(frame.forRecipient(recipient).askedMsgId()).isEqualTo(asked);
		}
		assertThat(new JsonMapper().writeValueAsString(frame.forRecipient("requester")))
				.contains("\"createdAt\":\"2026-12-10T05:41:07Z\"");
		assertThat(new JsonMapper().writeValueAsString(streaming(null))).contains("\"createdAt\":null");
	}
}
