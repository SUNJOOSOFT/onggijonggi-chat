package com.onggijonggi.api.chat;

import com.onggijonggi.common.chat.domain.AthKind;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgFile;
import com.onggijonggi.common.chat.domain.MsgStatus;
import com.onggijonggi.common.chat.domain.ThrMbr;
import com.onggijonggi.common.chat.domain.ThrMbrStatus;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import com.onggijonggi.common.chat.persistence.ThrRepository;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Class Name : MsgPersistenceService.java
 * Description : msg(V11__message.sql) 저장 로직(03·CORE, 이슈 #18). 전부 블로킹 JPA 호출이라
 *               메서드 이름에 Blocking을 붙인다 — 호출부(ThreadMessageDispatcher)가
 *               Mono.fromCallable(...).subscribeOn(boundedElastic())로 감싸야 함을 이름으로
 *               드러내기 위함이다. 협업방 경로의 seq는 호출부(ThreadMessageDispatcher)가 블록으로
 *               미리 예약해 넘긴다(이슈 #190) — 방송 프레임에 seq를 실어야 해서 저장을 기다릴 수
 *               없기 때문이다. 그래서 이 클래스는 협업 메시지의 채번을 더 이상 하지 않고,
 *               예약해놓고 쓰지 않은 번호가 구멍으로 남는 것을 전제한다.
 */
@Service
public class MsgPersistenceService {

	private final MsgRepository msgRepository;
	private final ThrRepository thrRepository;
	private final ThrMbrRepository thrMbrRepository;
	private final MsgFileService msgFileService;

	public MsgPersistenceService(MsgRepository msgRepository, ThrRepository thrRepository,
			ThrMbrRepository thrMbrRepository, MsgFileService msgFileService) {
		this.msgRepository = msgRepository;
		this.thrRepository = thrRepository;
		this.thrMbrRepository = thrMbrRepository;
		this.msgFileService = msgFileService;
	}

	/**
	* seq를 n개 한 번에 예약한다(이슈 #190). 돌려주는 값은 블록의 첫 seq다.
	*
	* 방 워커만 부르므로 방 단위로 직렬이고, 예약한 번호를 메모리에서 하나씩 꺼내 쓰는 동안에는
	* DB를 다시 부르지 않는다 — 방송 전에 DB를 기다리지 않게 하려는 것이 이 메서드의 존재 이유다.
	*/
	@Transactional
	public long allocateSeqBlockBlocking(UUID thrId, int size) {
		return thrRepository.findByIdForSeqUpdate(thrId)
				.orElseThrow(() -> new IllegalStateException("thr not found: " + thrId))
				.reserveSeqBlock(size);
	}

	/**
	* 호출자가 이미 방을 나갔거나 참가자가 아니면(참여 상태가 그 사이 바뀐 경우) 조용히 건너뛴다 —
	* 방송은 이미 끝난 뒤라 저장을 막을 이유가 없고, thr_mbr_id 없이는 msg_human_has_participant를
	* 지킬 수 없기 때문이다.
	*
	* id·seq는 호출부가 방송 프레임에 실은 값 그대로여야 한다 — 화면에 보인 것과 이력이 같은
	* 메시지를 가리켜야 하기 때문이다(이슈 #190). fileIds는 같은 트랜잭션에서 이 메시지에 붙인다.
	*/
	@Transactional
	public Optional<Msg> persistHumanMessageBlocking(UUID msgId, long seq, UUID thrId, UUID userId,
			String content, List<UUID> fileIds) {
		Optional<ThrMbr> member = thrMbrRepository.findByThrIdAndUserIdAndStatus(thrId, userId, ThrMbrStatus.ACTIVE);
		if (member.isEmpty()) {
			return Optional.empty();
		}
		Msg saved = msgRepository.save(Msg.human(msgId, thrId, seq, member.get().getId(), content));
		msgFileService.attachBlocking(userId, msgId, fileIds);
		return Optional.of(saved);
	}

	/**
	* @AI 멘션에 쓸 LLM 문맥을 이번에 보낸 메시지 저장 전에 먼저 읽어, 방금 보낸 메시지가 문맥에
	* 중복으로 끼는 걸 막는다(이슈 #100). 한 트랜잭션으로 묶어 "조회 후 저장" 순서를 보장한다 —
	* 별개의 두 호출로 나누면 그 사이에 순서가 뒤집힐 수 있다.
	*/
	@Transactional
	public List<Msg> persistHumanMessageAndFetchContextBlocking(UUID msgId, long seq, UUID thrId, UUID userId,
			String content, List<UUID> fileIds, int contextLimit) {
		List<Msg> priorContext = recentCompleteContextBlocking(thrId, contextLimit);
		persistHumanMessageBlocking(msgId, seq, thrId, userId, content, fileIds);
		return priorContext;
	}

	/**
	* 오래된 것부터(시간순) 반환한다 — LLM 프롬프트에 그대로 이어 붙일 수 있게. contextLimit이
	* 0이면(문맥 끄기) 쿼리 없이 빈 리스트를 바로 반환한다 — PageRequest는 pageSize 1 이상을
	* 요구해 0을 그대로 넘기면 예외가 난다.
	* AI가 답하지 못하고 끝난 요청(응한 답변이 모두 실패·거절·취소)은 뺀다(이슈 #482) — 짝 답변은 COMPLETE가 아니라 원래 빠지는데
	* 요청만 남으면, 다음 턴의 모델이 그 예전 요청까지 한꺼번에 처리하려 했다. 답변이 응한 요청은 rpl_msg_id로 안다
	* (#487부터 1:1·협업방 모두 남긴다). AI에게 묻지 않은 사람 메시지는 응한 답변이 없어 그대로 둔다.
	*/
	@Transactional
	public List<Msg> recentCompleteContextBlocking(UUID thrId, int contextLimit) {
		if (contextLimit == 0) {
			return List.of();
		}
		List<Msg> recent = new ArrayList<>(msgRepository.findByThrIdAndStatusOrderBySeqDesc(thrId,
				MsgStatus.COMPLETE, PageRequest.of(0, contextLimit)));
		Collections.reverse(recent);
		Set<UUID> unanswered = unansweredRequests(recent);
		if (!unanswered.isEmpty()) {
			recent.removeIf(msg -> unanswered.contains(msg.getId()));
		}
		return recent;
	}

	/**
	* 문맥의 사람 메시지 가운데, 응한 답변이 있지만 그 답변이 모두 답하지 못하고 끝난(DENIED·FAILED·CANCELLED) 것.
	* 답변 하나라도 COMPLETE이거나 아직 진행 중(PENDING — 지금 턴, 대기 중인 턴)이면 남긴다. 다시 물어 답을 받은 요청도 남는다.
	*/
	private Set<UUID> unansweredRequests(List<Msg> context) {
		List<UUID> humans = context.stream().filter(msg -> msg.getAthKind() == AthKind.HUMAN).map(Msg::getId).toList();
		if (humans.isEmpty()) {
			return Set.of();
		}
		Set<UUID> ended = new HashSet<>();
		Set<UUID> answeredOrRunning = new HashSet<>();
		for (MsgRepository.ReplyStatus reply : msgRepository.findByRplMsgIdIn(humans)) {
			if (reply.getStatus() == MsgStatus.COMPLETE || reply.getStatus() == MsgStatus.PENDING) {
				answeredOrRunning.add(reply.getRplMsgId());
			} else {
				ended.add(reply.getRplMsgId());
			}
		}
		ended.removeAll(answeredOrRunning);
		return ended;
	}

	/** 문맥 메시지들에 붙은 첨부 — AI 프롬프트에 텍스트를 끼우는 데 쓴다. */
	public Map<UUID, List<MsgFile>> filesByMessageBlocking(Collection<UUID> msgIds) {
		return msgFileService.byMessageBlocking(msgIds);
	}

	@Transactional
	public Msg createPendingAgentMessageBlocking(UUID msgId, long seq, UUID thrId, UUID rplMsgId) {
		return msgRepository.save(Msg.pendingAgent(msgId, thrId, seq, rplMsgId));
	}

	/** msgId 행이 이미 없거나(DB 문제로 저장이 안 됐던 경우) 다른 이유로 못 찾으면 조용히 넘어간다.
	 * citationsJson은 방 문서 검색(#344)으로 찾은 근거를 직렬화한 것이다(이슈 #347) — 없으면 null.
	 * agentJson은 협업방 역할별 에이전트 표시를 직렬화한 것이다(이슈 #357) — `@AI`로 답했으면 null. */
	@Transactional
	public void completeBlocking(UUID msgId, String content, String citationsJson, String agentJson) {
		msgRepository.findById(msgId).ifPresent(msg -> {
			msg.complete(content, citationsJson, agentJson);
			msgRepository.save(msg);
		});
	}

	@Transactional
	public void failBlocking(UUID msgId, MsgStatus terminalStatus, String agentJson) {
		msgRepository.findById(msgId).ifPresent(msg -> {
			msg.fail(terminalStatus, agentJson);
			msgRepository.save(msg);
		});
	}

	/** 중단된 답변을 그때까지의 내용과 함께 CANCELLED로 닫는다(이슈 #160). 못 찾으면 조용히 넘어간다. */
	@Transactional
	public void cancelBlocking(UUID msgId, String partialContent, String agentJson) {
		msgRepository.findById(msgId).ifPresent(msg -> {
			msg.cancel(partialContent, agentJson);
			msgRepository.save(msg);
		});
	}

}
