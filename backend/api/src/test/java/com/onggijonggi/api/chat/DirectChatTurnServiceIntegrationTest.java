package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgFile;
import com.onggijonggi.common.chat.domain.MsgIdmKey;
import com.onggijonggi.common.chat.domain.MsgStatus;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.persistence.MsgFileRepository;
import com.onggijonggi.common.chat.persistence.MsgIdmKeyRepository;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import com.onggijonggi.common.chat.persistence.ThrRepository;
import com.onggijonggi.common.user.AppUser;
import com.onggijonggi.common.user.AppUserRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Class Name : DirectChatTurnServiceIntegrationTest.java
 * Description : 같은 id로 다시 온 1:1 질문을 이어 쓰거나 다시 묻는 것(이슈 #233·#572)을 실제 DB(H2)와 실제 영속성 컨텍스트로
 *               검증한다. Mockito로 리포지토리를 전부 mock한 DirectChatTurnServiceTest는 Hibernate의 flush를 재현할 수 없어,
 *               잠근 방의 번호 채번이나 키의 변경이 저장되지 않는 것을 잡지 못한다. 요청이 겹치는 경우와 trigger는
 *               DirectChatTurnPostgresTest가 본다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class, DefaultWorkspaceFixture.class})
class DirectChatTurnServiceIntegrationTest {

	@Autowired
	private DirectChatTurnService directChatTurnService;

	@Autowired
	private MsgIdmKeyRepository msgIdmKeyRepository;

	@Autowired
	private AppUserRepository appUserRepository;

	@Autowired
	private MsgRepository msgRepository;

	@Autowired
	private ThrRepository thrRepository;

	@Autowired
	private MsgFileRepository msgFileRepository;

	@Autowired
	private MsgFileService msgFileService;

	@Autowired
	private MsgPersistenceService msgPersistenceService;

	/** 실패한 질문을 같은 id로 다시 보내면 질문은 한 줄 그대로고 답변만 새로 만든다. 파일도 그 질문에 남는다(이슈 #572). */
	@Test
	void asksAFailedQuestionAgainWithoutStoringItTwice() {
		UUID threadId = UUID.randomUUID();
		UUID userId = appUserRepository.save(new AppUser("ask-again-" + UUID.randomUUID())).getId();
		String key = UUID.randomUUID().toString();
		List<UUID> fileIds = List.of(msgFileRepository.save(new MsgFile(UUID.randomUUID(), userId, "규정.txt", "본문")).getId());
		DirectChatTurnService.StoredTurn first = directChatTurnService
				.prepareOrCreateWithPendingAgentBlocking(threadId, userId, "요약해줘", fileIds, "요약해줘", key);
		msgPersistenceService.failBlocking(first.agentMessageId(), MsgStatus.FAILED, null);

		// 옛 화면은 다시 보낼 때 첨부를 싣지 않는다.
		DirectChatTurnService.StoredTurn again = directChatTurnService
				.prepareExistingWithPendingAgentBlocking(threadId, userId, "요약해줘", List.of(), key);

		assertThat(again.replay()).isFalse();
		assertThat(again.humanMessageId()).isEqualTo(first.humanMessageId());
		assertThat(again.humanSeq()).isEqualTo(first.humanSeq());
		assertThat(again.humanCreatedAt()).isNotNull();
		assertThat(again.files()).extracting(MsgFile::getFileName).containsExactly("규정.txt");
		List<Msg> stored = msgRepository.findByThrIdOrderBySeqAsc(threadId);
		assertThat(stored).extracting(Msg::getId)
				.containsExactly(first.humanMessageId(), first.agentMessageId(), again.agentMessageId());
		assertThat(stored).extracting(Msg::getStatus)
				.containsExactly(MsgStatus.COMPLETE, MsgStatus.FAILED, MsgStatus.PENDING);
		assertThat(stored.get(2).getRplMsgId()).isEqualTo(first.humanMessageId());
		assertThat(msgFileService.byMessageBlocking(List.of(first.humanMessageId()))).containsOnlyKeys(first.humanMessageId());

		// 한 번 더 와도(앞 연결의 것이 늦게 닿음) 방금 만든 답변을 이어 본다.
		DirectChatTurnService.StoredTurn late = directChatTurnService
				.prepareExistingWithPendingAgentBlocking(threadId, userId, "요약해줘", List.of(), key);
		assertThat(late.replay()).isTrue();
		assertThat(late.agentMessageId()).isEqualTo(again.agentMessageId());
		assertThat(late.agentSeq()).isEqualTo(again.agentSeq());
	}

	/** 다시 묻거나 고아를 복구하며 받은 번호가 방에 남는다 — 남지 않으면 다음 질문이 같은 번호를 받아 저장되지 않는다(이슈 #572). */
	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void theNextQuestionGetsANewNumberAfterAskingAgain(boolean orphaned) {
		UUID threadId = UUID.randomUUID();
		UUID userId = appUserRepository.save(new AppUser("next-seq-" + UUID.randomUUID())).getId();
		String key = UUID.randomUUID().toString();
		DirectChatTurnService.StoredTurn first = directChatTurnService
				.prepareOrCreateWithPendingAgentBlocking(threadId, userId, "질문", List.of(), "질문", key);
		if (orphaned) {
			directChatTurnService.recoverOrphanedTurnBlocking(threadId, userId, "질문", key, first.agentMessageId());
		} else {
			msgPersistenceService.failBlocking(first.agentMessageId(), MsgStatus.FAILED, null);
			directChatTurnService.prepareExistingWithPendingAgentBlocking(threadId, userId, "질문", List.of(), key);
		}

		directChatTurnService.prepareExistingWithPendingAgentBlocking(threadId, userId, "다음 질문", List.of(),
				UUID.randomUUID().toString());

		assertThat(msgRepository.findByThrIdOrderBySeqAsc(threadId)).extracting(Msg::getSeq)
				.containsExactly(0L, 1L, 2L, 3L, 4L);
	}

	/** 한참 뒤에 다시 와도 같은 질문이다(이슈 #572) — 답하지 못했으면 다시 묻고, 답했으면 저장된 답을 준다. 예전에는 5분이 지나면 질문을 또 저장했다. */
	@Test
	void aQuestionStaysTheSameQuestionHoweverLateItIsSentAgain() {
		UUID threadId = UUID.randomUUID();
		UUID userId = appUserRepository.save(new AppUser("late-retry-" + UUID.randomUUID())).getId();
		String key = UUID.randomUUID().toString();
		DirectChatTurnService.StoredTurn first = directChatTurnService
				.prepareOrCreateWithPendingAgentBlocking(threadId, userId, "질문", List.of(), "질문", key);
		MsgIdmKey stored = msgIdmKeyRepository.findByUserIdAndKey(userId, key).orElseThrow();
		ReflectionTestUtils.setField(stored, "createdAt", Instant.now().minus(Duration.ofMinutes(6)));
		msgIdmKeyRepository.save(stored);

		DirectChatTurnService.StoredTurn recovered = directChatTurnService.recoverOrphanedTurnBlocking(threadId, userId,
				"질문", key, first.agentMessageId());
		msgPersistenceService.failBlocking(recovered.agentMessageId(), MsgStatus.FAILED, null);
		DirectChatTurnService.StoredTurn again = directChatTurnService
				.prepareOrCreateWithPendingAgentBlocking(threadId, userId, "질문", List.of(), "질문", key);
		msgPersistenceService.completeBlocking(again.agentMessageId(), "답", null, null, null);
		DirectChatTurnService.StoredTurn answered = directChatTurnService
				.prepareExistingWithPendingAgentBlocking(threadId, userId, "질문", List.of(), key);

		assertThat(List.of(recovered, again)).extracting(DirectChatTurnService.StoredTurn::replay).containsOnly(false);
		assertThat(answered.replay()).isTrue();
		assertThat(answered.agentStatus()).isEqualTo(MsgStatus.COMPLETE);
		assertThat(answered.agentMessageId()).isEqualTo(again.agentMessageId());
		assertThat(List.of(recovered, again, answered)).extracting(DirectChatTurnService.StoredTurn::humanMessageId)
				.containsOnly(first.humanMessageId());
	}

	/** 답하지 못하고 끝난 것만 다시 묻는다. 만드는 중이거나 답했거나 사용자가 멈춘 것은 저장된 결과를 준다(이슈 #572). */
	@ParameterizedTest
	@EnumSource(MsgStatus.class)
	void asksAgainOnlyWhenTheAnswerEndedWithoutOne(MsgStatus status) {
		UUID threadId = UUID.randomUUID();
		UUID userId = appUserRepository.save(new AppUser("by-status-" + UUID.randomUUID())).getId();
		String key = UUID.randomUUID().toString();
		DirectChatTurnService.StoredTurn first = directChatTurnService
				.prepareOrCreateWithPendingAgentBlocking(threadId, userId, "질문", List.of(), "질문", key);
		switch (status) {
			case COMPLETE -> msgPersistenceService.completeBlocking(first.agentMessageId(), "답", null, null, null);
			case CANCELLED -> msgPersistenceService.cancelBlocking(first.agentMessageId(), "쓰던 답", null, null);
			case FAILED, DENIED -> msgPersistenceService.failBlocking(first.agentMessageId(), status, null);
			case PENDING -> { }
		}

		DirectChatTurnService.StoredTurn again = directChatTurnService
				.prepareExistingWithPendingAgentBlocking(threadId, userId, "질문", List.of(), key);

		boolean askedAgain = status == MsgStatus.FAILED || status == MsgStatus.DENIED;
		assertThat(again.replay()).isEqualTo(!askedAgain);
		assertThat(again.agentStatus()).isEqualTo(askedAgain ? MsgStatus.PENDING : status);
		assertThat(again.agentMessageId().equals(first.agentMessageId())).isEqualTo(!askedAgain);
		assertThat(msgRepository.findByThrIdOrderBySeqAsc(threadId)).hasSize(askedAgain ? 3 : 2);
	}

	/** 파일을 붙인 질문의 에코를 놓치고 같은 id로 다시 보내면, 첨부를 거절하지 않고 앞의 저장을 이어 쓴다(이슈 #564). */
	@Test
	void continuesAStoredQuestionWithItsFilesWhenItIsSentAgain() {
		UUID threadId = UUID.randomUUID();
		UUID userId = appUserRepository.save(new AppUser("resend-files-" + UUID.randomUUID())).getId();
		String key = UUID.randomUUID().toString();
		List<UUID> fileIds = List.of(msgFileRepository.save(new MsgFile(UUID.randomUUID(), userId, "규정.txt", "본문")).getId());
		DirectChatTurnService.StoredTurn first = directChatTurnService
				.prepareOrCreateWithPendingAgentBlocking(threadId, userId, "요약해줘", fileIds, "요약해줘", key);

		assertThat(msgFileService.resolveForMessageBlocking(userId, fileIds, key)).extracting(MsgFile::getFileName)
				.containsExactly("규정.txt");
		DirectChatTurnService.StoredTurn again = directChatTurnService
				.prepareExistingWithPendingAgentBlocking(threadId, userId, "요약해줘", fileIds, key);

		assertThat(again.replay()).isTrue();
		assertThat(again.humanMessageId()).isEqualTo(first.humanMessageId());
		assertThat(msgRepository.findByThrIdOrderBySeqAsc(threadId)).extracting(Msg::getId)
				.containsExactly(first.humanMessageId(), first.agentMessageId());
	}

	/** 고아를 복구해도 질문은 그대로고 파일도 그 질문에 남는다(이슈 #572). */
	@Test
	void recoversAnOrphanedAnswerUnderTheSameQuestion() {
		UUID threadId = UUID.randomUUID();
		UUID userId = appUserRepository.save(new AppUser("orphan-files-" + UUID.randomUUID())).getId();
		String key = UUID.randomUUID().toString();
		List<UUID> fileIds = List.of(msgFileRepository.save(new MsgFile(UUID.randomUUID(), userId, "규정.txt", "본문")).getId());
		DirectChatTurnService.StoredTurn orphaned = directChatTurnService
				.prepareOrCreateWithPendingAgentBlocking(threadId, userId, "요약해줘", fileIds, "요약해줘", key);

		DirectChatTurnService.StoredTurn fresh = directChatTurnService.recoverOrphanedTurnBlocking(threadId, userId,
				"요약해줘", key, orphaned.agentMessageId());

		assertThat(fresh.replay()).isFalse();
		assertThat(fresh.files()).extracting(MsgFile::getFileName).containsExactly("규정.txt");
		assertThat(msgFileService.byMessageBlocking(List.of(orphaned.humanMessageId()))).containsOnlyKeys(orphaned.humanMessageId());
		List<Msg> stored = msgRepository.findByThrIdOrderBySeqAsc(threadId);
		assertThat(stored).extracting(Msg::getId)
				.containsExactly(orphaned.humanMessageId(), orphaned.agentMessageId(), fresh.agentMessageId());
		assertThat(stored).extracting(Msg::getStatus)
				.containsExactly(MsgStatus.COMPLETE, MsgStatus.FAILED, MsgStatus.PENDING);
		assertThat(stored.get(1).getCompletedAt()).isNotNull();
	}

	/**
	* 잠긴 1:1에는 질문도 키도 남지 않는다(이슈 #573). 실패한 질문을 다시 묻거나 고아를 복구하는 것도 새 답변을 남기므로 같다. 이미 저장된
	* 결과는 잠긴 뒤에도 돌려준다.
	*/
	@Test
	void savesNothingInALockedRoomButStillReturnsWhatIsStored() {
		UUID threadId = UUID.randomUUID();
		UUID userId = appUserRepository.save(new AppUser("locked-" + UUID.randomUUID())).getId();
		DirectChatTurnService.StoredTurn answered = directChatTurnService
				.prepareOrCreateWithPendingAgentBlocking(threadId, userId, "질문", List.of(), "질문", "답한 것");
		msgPersistenceService.completeBlocking(answered.agentMessageId(), "답", null, null, null);
		DirectChatTurnService.StoredTurn failed = directChatTurnService
				.prepareExistingWithPendingAgentBlocking(threadId, userId, "질문", List.of(), "실패한 것");
		msgPersistenceService.failBlocking(failed.agentMessageId(), MsgStatus.FAILED, null);
		DirectChatTurnService.StoredTurn orphaned = directChatTurnService
				.prepareExistingWithPendingAgentBlocking(threadId, userId, "질문", List.of(), "고아");
		Thr thread = thrRepository.findById(threadId).orElseThrow();
		thread.lock();
		thrRepository.save(thread);

		assertThatThrownBy(() -> directChatTurnService.prepareExistingWithPendingAgentBlocking(threadId, userId, "질문",
				List.of(), "새 질문")).isInstanceOf(ThreadLockedException.class);
		assertThatThrownBy(() -> directChatTurnService.prepareOrCreateWithPendingAgentBlocking(threadId, userId, "질문",
				List.of(), "질문", "새 질문")).isInstanceOf(ThreadLockedException.class);
		assertThatThrownBy(() -> directChatTurnService.prepareExistingWithPendingAgentBlocking(threadId, userId, "질문",
				List.of(), "실패한 것")).isInstanceOf(ThreadLockedException.class);
		assertThatThrownBy(() -> directChatTurnService.recoverOrphanedTurnBlocking(threadId, userId, "질문", "고아",
				orphaned.agentMessageId())).isInstanceOf(ThreadLockedException.class);

		assertThat(msgIdmKeyRepository.existsByUserIdAndKey(userId, "새 질문")).isFalse();
		assertThat(msgRepository.findByThrIdOrderBySeqAsc(threadId)).extracting(Msg::getStatus).containsExactly(
				MsgStatus.COMPLETE, MsgStatus.COMPLETE, MsgStatus.COMPLETE, MsgStatus.FAILED, MsgStatus.COMPLETE,
				MsgStatus.PENDING);
		assertThat(thrRepository.findById(threadId).orElseThrow().getNextSeq()).isEqualTo(6L);

		DirectChatTurnService.StoredTurn again = directChatTurnService.prepareExistingWithPendingAgentBlocking(threadId,
				userId, "질문", List.of(), "답한 것");
		assertThat(again.replay()).isTrue();
		assertThat(again.agentStatus()).isEqualTo(MsgStatus.COMPLETE);
		assertThat(again.agentMessageId()).isEqualTo(answered.agentMessageId());
	}

	/** dispatcher에 넘기지 못한 답변은 아직 PENDING일 때만 실패로 닫고, 같은 id로 다시 보내면 같은 질문을 다시 묻는다(이슈 #573). */
	@Test
	void closesAnAnswerThatWasNotHandedOverOnlyWhileItIsPending() {
		UUID threadId = UUID.randomUUID();
		UUID userId = appUserRepository.save(new AppUser("undispatched-" + UUID.randomUUID())).getId();
		DirectChatTurnService.StoredTurn undispatched = directChatTurnService
				.prepareOrCreateWithPendingAgentBlocking(threadId, userId, "질문", List.of(), "질문", "못 넘긴 것");
		DirectChatTurnService.StoredTurn answered = directChatTurnService
				.prepareExistingWithPendingAgentBlocking(threadId, userId, "질문", List.of(), "답한 것");
		msgPersistenceService.completeBlocking(answered.agentMessageId(), "답", null, null, null);

		directChatTurnService.failIfPendingBlocking(undispatched.agentMessageId());
		directChatTurnService.failIfPendingBlocking(answered.agentMessageId());

		assertThat(msgRepository.findById(undispatched.agentMessageId()).orElseThrow()).satisfies(msg -> {
			assertThat(msg.getStatus()).isEqualTo(MsgStatus.FAILED);
			assertThat(msg.getCompletedAt()).isNotNull();
		});
		assertThat(msgRepository.findById(answered.agentMessageId()).orElseThrow().getStatus()).isEqualTo(MsgStatus.COMPLETE);
		DirectChatTurnService.StoredTurn again = directChatTurnService.prepareExistingWithPendingAgentBlocking(threadId,
				userId, "질문", List.of(), "못 넘긴 것");
		assertThat(again.replay()).isFalse();
		assertThat(again.humanMessageId()).isEqualTo(undispatched.humanMessageId());
	}

}
