package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.onggijonggi.common.authz.WorkspaceNode;
import com.onggijonggi.common.chat.domain.AthKind;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgIdmKey;
import com.onggijonggi.common.chat.domain.MsgStatus;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.domain.ThrKind;
import com.onggijonggi.common.chat.domain.ThrMbr;
import com.onggijonggi.common.chat.domain.ThrMbrRole;
import com.onggijonggi.common.chat.domain.ThrMbrStatus;
import com.onggijonggi.common.chat.persistence.MsgIdmKeyRepository;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import com.onggijonggi.common.chat.persistence.ThrRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Class Name : DirectChatTurnServiceTest.java
 * Description : DIRECT 첫 발화의 원자 구성 요소와 기존 방의 두 seq 예약·소유자 404 은닉,
 *               그리고 idempotency 재시도·충돌·고아 복구(이슈 #233)를 저장소 단위에서 고정한다.
 *               실제 트랜잭션 원자성은 PostgreSQL migration/통합 검증이 맡는다.
 */
@ExtendWith(MockitoExtension.class)
class DirectChatTurnServiceTest {

	@Mock
	private ThrRepository thrRepository;
	@Mock
	private ThrMbrRepository thrMbrRepository;
	@Mock
	private MsgRepository msgRepository;
	@Mock
	private MsgIdmKeyRepository msgIdmKeyRepository;
	@Mock
	private ThreadWorkspaceService threadWorkspaceService;
	@Mock
	private MsgFileService msgFileService;

	private DirectChatTurnService service;

	@BeforeEach
	void setUp() {
		service = new DirectChatTurnService(thrRepository, thrMbrRepository, msgRepository, msgIdmKeyRepository,
				threadWorkspaceService, msgFileService);
	}

	@Test
	void createsDirectThreadOwnerHumanMessageAndPendingAgentAndReservesAgentSequence() {
		UUID threadId = UUID.randomUUID();
		UUID userId = UUID.randomUUID();
		when(thrRepository.findByIdForSeqUpdate(threadId)).thenReturn(Optional.empty());
		when(thrRepository.save(any(Thr.class))).thenAnswer(invocation -> invocation.getArgument(0));
		when(thrMbrRepository.save(any(ThrMbr.class))).thenAnswer(invocation -> invocation.getArgument(0));
		when(msgRepository.save(any(Msg.class))).thenAnswer(invocation -> invocation.getArgument(0));
		UUID tenantId = UUID.randomUUID();
		WorkspaceNode root = WorkspaceNode.root(tenantId, "기본");
		WorkspaceNode common = WorkspaceNode.common(tenantId, root.getId(), root.getPath(), "공용");
		when(threadWorkspaceService.directPlacementBlocking(userId)).thenReturn(common);

		DirectChatTurnService.StoredTurn turn = service.prepareOrCreateWithPendingAgentBlocking(threadId, userId,
				"안녕", List.of(), "안녕", "key-1");

		ArgumentCaptor<Thr> thread = ArgumentCaptor.forClass(Thr.class);
		verify(thrRepository).save(thread.capture());
		assertThat(thread.getValue().getKind()).isEqualTo(ThrKind.DIRECT);
		assertThat(thread.getValue().getDrcOwnUserId()).isEqualTo(userId);
		assertThat(thread.getValue().getNextSeq()).isEqualTo(2);

		ArgumentCaptor<ThrMbr> owner = ArgumentCaptor.forClass(ThrMbr.class);
		verify(thrMbrRepository).save(owner.capture());
		assertThat(owner.getValue().getRole()).isEqualTo(ThrMbrRole.OWNER);
		assertThat(owner.getValue().getStatus()).isEqualTo(ThrMbrStatus.ACTIVE);

		ArgumentCaptor<Msg> messages = ArgumentCaptor.forClass(Msg.class);
		verify(msgRepository, times(2)).save(messages.capture());
		assertThat(messages.getAllValues()).extracting(Msg::getSeq).containsExactly(0L, 1L);
		assertThat(messages.getAllValues()).extracting(Msg::getThrId).containsOnly(threadId);
		assertThat(messages.getAllValues()).extracting(Msg::getAthKind).containsExactly(AthKind.HUMAN, AthKind.AGENT);
		assertThat(messages.getAllValues().get(1).getStatus()).isEqualTo(MsgStatus.PENDING);
		// 에코를 놓친 화면이 이력에서 자기 질문을 알아보게 질문 행에만 남긴다(이슈 #564).
		assertThat(messages.getAllValues()).extracting(Msg::getClientMsgId).containsExactly("key-1", null);
		assertThat(turn.threadId()).isEqualTo(threadId);
		assertThat(turn.agentSeq()).isEqualTo(1L);
		assertThat(turn.replay()).isFalse();

		ArgumentCaptor<MsgIdmKey> savedKey = ArgumentCaptor.forClass(MsgIdmKey.class);
		verify(msgIdmKeyRepository).save(savedKey.capture());
		assertThat(savedKey.getValue().getKey()).isEqualTo("key-1");
		assertThat(savedKey.getValue().getContent()).isEqualTo("안녕");
	}

	@Test
	void rejectsCollabOrAnotherUsersThreadWithoutLeakingItsKind() {
		UUID threadId = UUID.randomUUID();
		UUID ownerId = UUID.randomUUID();
		UUID actorId = UUID.randomUUID();
		Thr collab = Thr.collab(ownerId, "협업방");
		when(msgIdmKeyRepository.findByUserIdAndKey(actorId, "key-1")).thenReturn(Optional.empty());
		when(thrRepository.findByIdForSeqUpdate(threadId)).thenReturn(Optional.of(collab));

		assertThatThrownBy(() -> service.prepareExistingWithPendingAgentBlocking(threadId, actorId, "안녕", List.of(), "key-1"))
				.isInstanceOfSatisfying(ResponseStatusException.class,
						status -> assertThat(status.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
	}

	/** 같은 키·같은 content로 재시도하면 새로 저장하지 않고 기존 값을 replay=true로 돌려준다. */
	@Test
	void replaysStoredTurnForTheSameKeyAndContentWithoutSavingAgain() {
		UUID threadId = UUID.randomUUID();
		UUID userId = UUID.randomUUID();
		UUID humanMsgId = UUID.randomUUID();
		UUID agentMsgId = UUID.randomUUID();
		MsgIdmKey existing = new MsgIdmKey(userId, "key-1", "안녕", threadId, humanMsgId, 0L, agentMsgId, 1L);
		Msg agentMsg = Msg.pendingAgent(agentMsgId, threadId, 1L);
		agentMsg.complete("답변");
		when(thrRepository.findByIdForSeqUpdate(threadId)).thenReturn(Optional.of(Thr.direct(threadId, userId, "안녕")));
		when(msgIdmKeyRepository.findByUserIdAndKey(userId, "key-1")).thenReturn(Optional.of(existing));
		when(msgRepository.findById(agentMsgId)).thenReturn(Optional.of(agentMsg));

		DirectChatTurnService.StoredTurn turn = service.prepareExistingWithPendingAgentBlocking(threadId, userId,
				"안녕", List.of(), "key-1");

		assertThat(turn.replay()).isTrue();
		assertThat(turn.humanMessageId()).isEqualTo(humanMsgId);
		assertThat(turn.agentMessageId()).isEqualTo(agentMsgId);
		assertThat(turn.agentStatus()).isEqualTo(MsgStatus.COMPLETE);
		verify(msgRepository, never()).save(any());
	}

	/** 같은 키에 다른 content가 오면 클라이언트 버그·키 재사용 실수로 보고 거절한다(순수 방어용). */
	@Test
	void rejectsTheSameKeyWithDifferentContent() {
		UUID threadId = UUID.randomUUID();
		UUID userId = UUID.randomUUID();
		MsgIdmKey existing = new MsgIdmKey(userId, "key-1", "안녕", threadId, UUID.randomUUID(), 0L,
				UUID.randomUUID(), 1L);
		when(msgIdmKeyRepository.existsByUserIdAndKey(userId, "key-1")).thenReturn(true);
		when(msgIdmKeyRepository.findByUserIdAndKey(userId, "key-1")).thenReturn(Optional.of(existing));

		assertThatThrownBy(
				() -> service.prepareExistingWithPendingAgentBlocking(threadId, userId, "다른 내용", List.of(), "key-1"))
				.isInstanceOf(IdempotencyKeyConflictException.class);
	}

	/**
	 * 같은 사용자가 같은 clientMsgId를 다른 스레드에 재사용하면(정상 경로에서는 안 나오지만)
	 * 엉뚱한 스레드의 메시지·답변이 섞여 들어가는 걸 막는다 — content 불일치와 같은 충돌로
	 * 다룬다.
	 */
	@Test
	void rejectsTheSameKeyUsedForADifferentThread() {
		UUID threadId = UUID.randomUUID();
		UUID otherThreadId = UUID.randomUUID();
		UUID userId = UUID.randomUUID();
		MsgIdmKey existing = new MsgIdmKey(userId, "key-1", "안녕", otherThreadId, UUID.randomUUID(), 0L,
				UUID.randomUUID(), 1L);
		when(msgIdmKeyRepository.existsByUserIdAndKey(userId, "key-1")).thenReturn(true);
		when(msgIdmKeyRepository.findByUserIdAndKey(userId, "key-1")).thenReturn(Optional.of(existing));

		assertThatThrownBy(() -> service.prepareExistingWithPendingAgentBlocking(threadId, userId, "안녕", List.of(), "key-1"))
				.isInstanceOf(IdempotencyKeyConflictException.class);
	}

	/**
	* 고아 복구는 방을 잠그고, 그 답변을 조건부로 닫고, 그 뒤에 키와 답변을 읽는다(이슈 #572). 잠그기 전에 읽으면 동시에 온 둘이 답변을 하나씩
	* 만들고, 닫기 전에 읽으면 옛 상태를 본다.
	*/
	@Test
	void locksTheRoomAndClosesTheOrphanBeforeReadingTheStoredQuestion() {
		UUID threadId = UUID.randomUUID();
		UUID userId = UUID.randomUUID();
		UUID orphanedAgentMsgId = UUID.randomUUID();
		Msg human = Msg.human(UUID.randomUUID(), threadId, 0L, UUID.randomUUID(), "안녕", "key-1");
		Msg orphaned = Msg.pendingAgent(orphanedAgentMsgId, threadId, 1L, human.getId());
		orphaned.fail(MsgStatus.FAILED);
		MsgIdmKey stored = new MsgIdmKey(userId, "key-1", "안녕", threadId, human.getId(), 0L, orphanedAgentMsgId, 1L);
		Thr thread = Thr.direct(threadId, userId, "안녕");
		thread.reserveSeqBlock(2);
		when(thrRepository.findByIdForSeqUpdate(threadId)).thenReturn(Optional.of(thread));
		when(msgIdmKeyRepository.findByUserIdAndKey(userId, "key-1")).thenReturn(Optional.of(stored));
		when(msgRepository.findById(orphanedAgentMsgId)).thenReturn(Optional.of(orphaned));
		when(msgRepository.findById(human.getId())).thenReturn(Optional.of(human));
		when(thrMbrRepository.findByThrIdAndUserIdAndRoleAndStatus(threadId, userId, ThrMbrRole.OWNER,
				ThrMbrStatus.ACTIVE)).thenReturn(Optional.of(new ThrMbr(threadId, userId, ThrMbrRole.OWNER, userId)));
		when(msgRepository.save(any(Msg.class))).thenAnswer(invocation -> invocation.getArgument(0));

		DirectChatTurnService.StoredTurn fresh = service.recoverOrphanedTurnBlocking(threadId, userId, "안녕",
				"key-1", orphanedAgentMsgId);

		assertThat(fresh.replay()).isFalse();
		assertThat(fresh.humanMessageId()).isEqualTo(human.getId());
		assertThat(fresh.agentSeq()).isEqualTo(2L);
		assertThat(stored.getAgentMsgId()).isEqualTo(fresh.agentMessageId());
		var order = inOrder(thrRepository, msgRepository, msgIdmKeyRepository);
		order.verify(thrRepository).findByIdForSeqUpdate(threadId);
		order.verify(msgRepository).failIfPending(eq(orphanedAgentMsgId), any());
		order.verify(msgIdmKeyRepository).findByUserIdAndKey(userId, "key-1");
		order.verify(msgRepository).findById(orphanedAgentMsgId);
	}

	/**
	* 첫 질문과 다시 보낸 것이 엇갈려, 잠글 때는 없던 방이 키를 볼 때는 있다(이슈 #572). 키를 불러오기 전에 방을 잠근다 — 잠그기 전에
	* 불러온 키는 기다리는 동안 다른 요청이 새 답변을 가리키게 고쳐도 옛 답변을 가리킨다.
	*/
	@Test
	void locksTheRoomThatAppearedAfterTheFirstLookBeforeReadingTheStoredQuestion() {
		UUID threadId = UUID.randomUUID();
		UUID userId = UUID.randomUUID();
		UUID agentMsgId = UUID.randomUUID();
		when(thrRepository.findByIdForSeqUpdate(threadId)).thenReturn(Optional.empty(),
				Optional.of(Thr.direct(threadId, userId, "안녕")));
		when(msgIdmKeyRepository.existsByUserIdAndKey(userId, "key-1")).thenReturn(true);
		when(msgIdmKeyRepository.findByUserIdAndKey(userId, "key-1")).thenReturn(Optional.of(
				new MsgIdmKey(userId, "key-1", "안녕", threadId, UUID.randomUUID(), 0L, agentMsgId, 1L)));
		when(msgRepository.findById(agentMsgId)).thenReturn(Optional.of(Msg.pendingAgent(agentMsgId, threadId, 1L)));

		DirectChatTurnService.StoredTurn turn = service.prepareOrCreateWithPendingAgentBlocking(threadId, userId, "안녕",
				List.of(), "안녕", "key-1");

		assertThat(turn.replay()).isTrue();
		assertThat(turn.agentMessageId()).isEqualTo(agentMsgId);
		var order = inOrder(thrRepository, msgRepository, msgIdmKeyRepository);
		order.verify(thrRepository).findByIdForSeqUpdate(threadId);
		order.verify(msgIdmKeyRepository).existsByUserIdAndKey(userId, "key-1");
		order.verify(thrRepository).findByIdForSeqUpdate(threadId);
		order.verify(msgIdmKeyRepository).findByUserIdAndKey(userId, "key-1");
		order.verify(msgRepository).findById(agentMsgId);
	}

}
