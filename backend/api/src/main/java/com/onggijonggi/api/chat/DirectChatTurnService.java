package com.onggijonggi.api.chat;

import com.onggijonggi.common.authz.WorkspaceNode;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgFile;
import com.onggijonggi.common.chat.domain.MsgIdmKey;
import com.onggijonggi.common.chat.domain.MsgStatus;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.domain.ThrKind;
import com.onggijonggi.common.chat.domain.ThrMbr;
import com.onggijonggi.common.chat.domain.ThrMbrRole;
import com.onggijonggi.common.chat.domain.ThrMbrStatus;
import com.onggijonggi.common.chat.domain.ThrStatus;
import com.onggijonggi.common.chat.persistence.MsgIdmKeyRepository;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import com.onggijonggi.common.chat.persistence.ThrRepository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Class Name : DirectChatTurnService.java
 * Description : WS 1:1 발화를 공용 thr/msg에 저장한다. 새 DIRECT Thread·OWNER 참여·HUMAN·PENDING
 *               AGENT 메시지를 하나의 트랜잭션으로 만들고, 기존 Thread에서는 행 잠금으로 HUMAN·
 *               AGENT 두 seq를 함께 예약한다. FIFO 초과 턴을 즉시 DENIED로 전이하려면 AGENT
 *               PENDING 행이 미리 있어야 해서, HUMAN 저장과 항상 같은 트랜잭션에서 만든다
 *               (이슈 #162).
 *
 *               idempotencyKey(= 인바운드의 clientMsgId, 이슈 #233) 하나에 질문은 한 줄이고, 답하지 못하고
 *               끝난 것(FAILED·DENIED)이 아닌 답변은 많아야 하나다. 이미 쓰인 키로 다시 오면 질문을 또
 *               저장하지 않는다 — 답변이 만드는 중이거나 끝났으면 그 결과를 그대로 돌려주고
 *               (StoredTurn.replay()=true), 답하지 못하고 끝났으면 같은 질문에 새 답변 자리를 만든다
 *               (이슈 #572). 화면은 질문마다 새 id를 만들어 같은 id는 늘 같은 질문이므로 키는 만료되지 않는다.
 *
 *               이 약속은 방 행 잠금으로 지킨다 — 잠근 뒤에 키와 답변 상태를 읽어야, 동시에 온 다시 시도의
 *               뒤의 것이 앞의 것이 만든 PENDING을 본다. 잠그기 전에 읽으면 둘 다 실패를 보고 답변을 하나씩
 *               만든다.
 *
 *               이 클래스는 DB만 보므로 그 AGENT 턴이 지금 메모리에서 실제로 진행 중인지는 판단하지 못한다 —
 *               그 판단은 호출부(ThreadWebSocketHandler·ThreadMessageDispatcher)의 몫이다
 *               (recoverOrphanedTurnBlocking 참고).
 */
@Service
public class DirectChatTurnService {

	private final ThrRepository thrRepository;
	private final ThrMbrRepository thrMbrRepository;
	private final MsgRepository msgRepository;
	private final MsgIdmKeyRepository msgIdmKeyRepository;
	private final ThreadWorkspaceService threadWorkspaceService;
	private final MsgFileService msgFileService;

	public DirectChatTurnService(ThrRepository thrRepository, ThrMbrRepository thrMbrRepository,
			MsgRepository msgRepository, MsgIdmKeyRepository msgIdmKeyRepository,
			ThreadWorkspaceService threadWorkspaceService, MsgFileService msgFileService) {
		this.thrRepository = thrRepository;
		this.thrMbrRepository = thrMbrRepository;
		this.msgRepository = msgRepository;
		this.msgIdmKeyRepository = msgIdmKeyRepository;
		this.threadWorkspaceService = threadWorkspaceService;
		this.msgFileService = msgFileService;
	}

	/**
	* WS bootstrap 전용 — HUMAN·PENDING AGENT를 같은 트랜잭션에서 만든다(이슈 #162). fileIds는 HUMAN에 붙일
	* 첨부이고 같은 트랜잭션에서 붙인다. 이미 저장한 질문이면 그때 붙였으므로 다시 붙이지 않는다.
	*/
	@Transactional
	public StoredTurn prepareOrCreateWithPendingAgentBlocking(UUID threadId, UUID userId, String content,
			List<UUID> fileIds, String title, String idempotencyKey) {
		Optional<Thr> locked = thrRepository.findByIdForSeqUpdate(threadId);
		return continueStored(locked, threadId, userId, content, idempotencyKey)
				.orElseGet(() -> locked
						.map(thread -> appendToExisting(thread, userId, content, fileIds, idempotencyKey))
						.orElseGet(() -> create(threadId, userId, content, fileIds, title, idempotencyKey)));
	}

	/** 이미 있는 방의 발화와, WS bootstrap의 PK 경합 재시도가 쓴다. 새 DIRECT 생성의 PK 경합 뒤엔 이 경로만 재시도한다.
	 * 타인·COLLAB은 모두 404다. */
	@Transactional
	public StoredTurn prepareExistingWithPendingAgentBlocking(UUID threadId, UUID userId, String content,
			List<UUID> fileIds, String idempotencyKey) {
		Optional<Thr> locked = thrRepository.findByIdForSeqUpdate(threadId);
		return continueStored(locked, threadId, userId, content, idempotencyKey)
				.orElseGet(() -> appendToExisting(locked.orElseThrow(DirectChatTurnService::notFound), userId, content,
						fileIds, idempotencyKey));
	}

	/**
	* 서버 재시작 등으로 이전 시도의 AGENT 턴이 메모리 어디에도 없이 DB에만 PENDING으로 남은
	* (고아) 경우를 복구한다(이슈 #233). 그 답변을 FAILED로 닫고 같은 질문에 새 답변 자리를 만든다. 호출부가
	* "PENDING인데 메모리엔 없다"를 이미 확인한 뒤에만 불러야 한다.
	*
	* 그 사이 답이 끝났거나 다른 요청이 먼저 복구했으면 아무것도 닫지 않고 지금 결과를 replay=true로 돌려준다.
	*/
	@Transactional
	public StoredTurn recoverOrphanedTurnBlocking(UUID threadId, UUID userId, String content, String idempotencyKey,
			UUID orphanedAgentMsgId) {
		Optional<Thr> locked = thrRepository.findByIdForSeqUpdate(threadId);
		// 답변을 읽기 전에 닫는다 — 영속성 컨텍스트를 비우지 않으므로(잠근 방의 채번이 사라진다) 뒤에 닫으면 옛 상태를 본다.
		msgRepository.failIfPending(orphanedAgentMsgId, Instant.now());
		return continueStored(locked, threadId, userId, content, idempotencyKey)
				.orElseThrow(DirectChatTurnService::notFound);
	}

	/**
	* 이 키로 저장한 질문이 있으면 이어 쓴다. 답변이 FAILED·DENIED면 다시 묻고, 그 밖(PENDING·COMPLETE·CANCELLED)이면 저장된
	* 결과를 replay=true로 돌려준다 — 사용자가 멈춘 것은 되살리지 않는다. 저장한 질문이 없으면 비어 있다.
	*
	* content가 다르거나 threadId가 다르면(같은 사용자가 같은 clientMsgId를 다른 스레드에 재사용하는 경우 — 정상 경로에서는
	* 안 나오지만, 우연·오용 모두 이 방으로 다른 방의 메시지·답변이 섞여 들어가는 걸 막는다)
	* 클라이언트 버그·키 재사용 실수로 보고 거절한다.
	*/
	private Optional<StoredTurn> continueStored(Optional<Thr> locked, UUID threadId, UUID userId, String content,
			String idempotencyKey) {
		Optional<Thr> room = locked;
		if (room.isEmpty()) {
			// 잠글 때는 방이 없었는데 키가 있으면 그 사이 앞의 저장이 방을 만든 것이다. 키를 불러오기 전에 잠근다 — 불러온 뒤에
			// 기다리면 그 사이 키가 새 답변을 가리키게 돼도 옛 답변을 본다.
			if (!msgIdmKeyRepository.existsByUserIdAndKey(userId, idempotencyKey)) {
				return Optional.empty();
			}
			room = thrRepository.findByIdForSeqUpdate(threadId);
		}
		Optional<MsgIdmKey> existing = msgIdmKeyRepository.findByUserIdAndKey(userId, idempotencyKey);
		if (existing.isEmpty()) {
			return Optional.empty();
		}
		MsgIdmKey key = existing.get();
		if (!key.getContent().equals(content) || !key.getThrId().equals(threadId)) {
			throw new IdempotencyKeyConflictException();
		}
		Thr thread = room.orElseThrow(DirectChatTurnService::notFound);
		MsgStatus status = msgRepository.findById(key.getAgentMsgId()).orElseThrow(DirectChatTurnService::notFound)
				.getStatus();
		if (status == MsgStatus.FAILED || status == MsgStatus.DENIED) {
			return Optional.of(askAgain(thread, userId, key));
		}
		return Optional.of(new StoredTurn(key.getHumanMsgId(), key.getHumanSeq(), key.getAgentMsgId(),
				key.getThrId(), key.getAgentSeq(), true, status));
	}

	/** 답하지 못하고 끝난 질문에 새 답변 자리를 만든다(이슈 #572). 끝난 답변 행은 바꿀 수 없어(msg_block_terminal_update) 그대로 둔다. */
	private StoredTurn askAgain(Thr thread, UUID userId, MsgIdmKey key) {
		activeOwner(thread, userId);
		Msg human = msgRepository.findById(key.getHumanMsgId()).orElseThrow(DirectChatTurnService::notFound);
		long agentSeq = thread.reserveSeqBlock(1);
		Msg agent = msgRepository.save(Msg.pendingAgent(UUID.randomUUID(), thread.getId(), agentSeq, human.getId()));
		key.answerWith(agent.getId(), agentSeq);
		List<MsgFile> files = msgFileService.byMessageBlocking(List.of(human.getId()))
				.getOrDefault(human.getId(), List.of());
		return new StoredTurn(human.getId(), human.getSeq(), agent.getId(), thread.getId(), agentSeq, false,
				MsgStatus.PENDING, human.getCreatedAt(), agent.getCreatedAt(), files);
	}

	/**
	 * 새 1:1은 common에 둔다. 판정이 켜져 있는데 요청자의 common을 정할 수 없으면(배정 없음 등) 403을 반환한다(#299).
	 * 판정이 꺼져 있어도 유일한 ACTIVE Tenant의 common에 둔다 — 정할 수 없으면 503을 반환한다. 모든 Thread는
	 * Tenant·워크스페이스에 놓여야 한다(절체 뒤 NOT NULL).
	 */
	private StoredTurn create(UUID threadId, UUID userId, String content, List<UUID> fileIds, String title,
			String idempotencyKey) {
		Thr direct = Thr.direct(threadId, userId, title);
		WorkspaceNode common = threadWorkspaceService.directPlacementBlocking(userId);
		direct.placeIn(common.getTenantId(), common.getId());
		Thr thread = thrRepository.save(direct);
		ThrMbr owner = thrMbrRepository.save(new ThrMbr(threadId, userId, ThrMbrRole.OWNER, userId));
		return persistTurn(thread, owner, content, fileIds, userId, idempotencyKey);
	}

	private StoredTurn appendToExisting(Thr thread, UUID userId, String content, List<UUID> fileIds,
			String idempotencyKey) {
		return persistTurn(thread, activeOwner(thread, userId), content, fileIds, userId, idempotencyKey);
	}

	/**
	* 이 방에 새로 저장할 수 있는 소유자인지 본다. LOCKED·ARCHIVED인지도 저장하는 트랜잭션 안에서 본다(이슈 #573) — 저장한 뒤에 보면
	* 그 방에 답변 없는 질문이 남고, 확인하다 DB 오류가 나면 저장한 질문을 dispatcher에 넘기지 못한다.
	*/
	private ThrMbr activeOwner(Thr thread, UUID userId) {
		if (thread.getKind() != ThrKind.DIRECT || !userId.equals(thread.getDrcOwnUserId())) {
			throw notFound();
		}
		ThrMbr owner = thrMbrRepository.findByThrIdAndUserIdAndRoleAndStatus(thread.getId(), userId,
				ThrMbrRole.OWNER, ThrMbrStatus.ACTIVE).orElseThrow(DirectChatTurnService::notFound);
		if (thread.getStatus() != ThrStatus.ACTIVE) {
			throw new ThreadLockedException();
		}
		return owner;
	}

	private StoredTurn persistTurn(Thr thread, ThrMbr owner, String content, List<UUID> fileIds, UUID userId,
			String idempotencyKey) {
		long humanSeq = thread.reserveSeqBlock(2);
		long agentSeq = humanSeq + 1;
		UUID humanMsgId = UUID.randomUUID();
		UUID agentMsgId = UUID.randomUUID();
		Msg human = msgRepository.save(Msg.human(humanMsgId, thread.getId(), humanSeq, owner.getId(), content,
				idempotencyKey));
		msgFileService.attachBlocking(userId, humanMsgId, fileIds);
		Msg agent = msgRepository.save(Msg.pendingAgent(agentMsgId, thread.getId(), agentSeq, humanMsgId));
		msgIdmKeyRepository.save(new MsgIdmKey(userId, idempotencyKey, content, thread.getId(), humanMsgId, humanSeq,
				agentMsgId, agentSeq));
		return new StoredTurn(humanMsgId, humanSeq, agentMsgId, thread.getId(), agentSeq, false, MsgStatus.PENDING,
				human.getCreatedAt(), agent.getCreatedAt(), null);
	}

	/** dispatcher에 넘기지 못한 답변을 닫는다(이슈 #573). 그 사이 끝났거나 다른 요청이 먼저 닫았으면 그대로 둔다. */
	@Transactional
	public void failIfPendingBlocking(UUID agentMsgId) {
		msgRepository.failIfPending(agentMsgId, Instant.now());
	}

	private static ResponseStatusException notFound() {
		return new ResponseStatusException(HttpStatus.NOT_FOUND);
	}

	/** replay 응답 구성용(이슈 #233) — 이미 COMPLETE인 AGENT 메시지의 저장된 내용을 그대로 돌려준다. */
	public Optional<Msg> findAgentMessage(UUID agentMsgId) {
		return msgRepository.findById(agentMsgId);
	}

	/**
	* 스트림 완료 시 어느 PENDING AGENT 메시지를 COMPLETE로 닫을지 caller에게 전달한다.
	* humanMessageId·humanSeq는 WS dispatcher가 방송 프레임을 이미 저장된 값과 맞추는 데 쓴다(이슈 #162).
	*
	* replay가 true면 이 결과는 새로 저장된 게 아니라 기존 idempotency key가 가리키던 값이다
	* (이슈 #233) — 호출부가 agentStatus로 그 AGENT 턴이 이미 끝났는지(COMPLETE·CANCELLED) 아직 PENDING인지 보고
	* 재접속 응답을 분기한다. false면 새로 저장한 질문이거나 다시 묻는 질문이고, 어느 쪽이든 답변을 새로 만들어야 한다.
	* humanCreatedAt·agentCreatedAt은 두 행이 저장된 시각이다(이슈 #417) — 화면이 보낸 시각을 보이는 데 쓴다. 이미 저장돼 있던 결과(replay)는
	* 행을 다시 읽지 않아 모른다(null).
	* files는 다시 묻는 질문에 저장돼 있던 첨부다(이슈 #572) — 화면이 다시 보내며 첨부를 싣지 않아도 파일과 함께 묻는다. 그 밖에는
	* null이고 이번 요청의 첨부를 쓴다.
	*/
	public record StoredTurn(UUID humanMessageId, long humanSeq, UUID agentMessageId, UUID threadId, long agentSeq,
			boolean replay, MsgStatus agentStatus, Instant humanCreatedAt, Instant agentCreatedAt, List<MsgFile> files) {

		/** 저장 시각을 모르는 결과(replay). */
		public StoredTurn(UUID humanMessageId, long humanSeq, UUID agentMessageId, UUID threadId, long agentSeq,
				boolean replay, MsgStatus agentStatus) {
			this(humanMessageId, humanSeq, agentMessageId, threadId, agentSeq, replay, agentStatus, null, null, null);
		}

		/** 답변의 상태를 다시 읽은 것(이슈 #564). */
		StoredTurn withAgentStatus(MsgStatus status) {
			return new StoredTurn(humanMessageId, humanSeq, agentMessageId, threadId, agentSeq, replay, status,
					humanCreatedAt, agentCreatedAt, files);
		}
	}

}
