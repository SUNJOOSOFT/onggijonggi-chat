package com.onggijonggi.api.chat;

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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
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

	private static final Logger log = LoggerFactory.getLogger(MsgPersistenceService.class);

	/** 1:1 방이 닫힌 답변 행에 남기는 것과 같은 상태 — 대기열 초과 DENIED, 취소 CANCELLED, 방 닫힘 FAILED(이슈 #505). */
	private static final Set<MsgStatus> ENDED_BEFORE_START = Set.of(MsgStatus.DENIED, MsgStatus.CANCELLED, MsgStatus.FAILED);

	private final MsgRepository msgRepository;
	private final ThrRepository thrRepository;
	private final ThrMbrRepository thrMbrRepository;
	private final MsgFileService msgFileService;
	private final JdbcTemplate jdbc;

	public MsgPersistenceService(MsgRepository msgRepository, ThrRepository thrRepository,
			ThrMbrRepository thrMbrRepository, MsgFileService msgFileService, JdbcTemplate jdbc) {
		this.msgRepository = msgRepository;
		this.thrRepository = thrRepository;
		this.thrMbrRepository = thrMbrRepository;
		this.msgFileService = msgFileService;
		this.jdbc = jdbc;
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
	* clientMsgId는 보낸 화면이 이력에서 자기 메시지를 알아보는 값이다(이슈 #564). 없으면 null.
	* pylJson은 이어받은 앞 전문가 답변이다(HandoffRef, 이슈 #547). 없으면 null.
	*/
	@Transactional
	public Optional<Msg> persistHumanMessageBlocking(UUID msgId, long seq, UUID thrId, UUID userId,
			String content, List<UUID> fileIds, String clientMsgId, String pylJson) {
		Optional<ThrMbr> member = thrMbrRepository.findByThrIdAndUserIdAndStatus(thrId, userId, ThrMbrStatus.ACTIVE);
		if (member.isEmpty()) {
			return Optional.empty();
		}
		Msg saved = msgRepository.save(Msg.human(msgId, thrId, seq, member.get().getId(), content, clientMsgId, pylJson));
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
			String content, List<UUID> fileIds, String clientMsgId, String pylJson, int contextLimit) {
		List<Msg> priorContext = recentCompleteContextBlocking(thrId, contextLimit);
		persistHumanMessageBlocking(msgId, seq, thrId, userId, content, fileIds, clientMsgId, pylJson);
		return priorContext;
	}

	/**
	* 오래된 것부터(시간순) 반환한다 — LLM 프롬프트에 그대로 이어 붙일 수 있게. contextLimit이
	* 0이면(문맥 끄기) 쿼리 없이 빈 리스트를 바로 반환한다 — PageRequest는 pageSize 1 이상을
	* 요구해 0을 그대로 넘기면 예외가 난다.
	*/
	@Transactional
	public List<Msg> recentCompleteContextBlocking(UUID thrId, int contextLimit) {
		if (contextLimit == 0) {
			return List.of();
		}
		List<Msg> recent = new ArrayList<>(msgRepository.findByThrIdAndStatusOrderBySeqDesc(thrId,
				MsgStatus.COMPLETE, PageRequest.of(0, contextLimit)));
		Collections.reverse(recent);
		return recent;
	}

	/**
	* 이 방의 사람 메시지 ids 가운데 AI가 답하지 못하고 끝난 요청 — 응한 답변(rpl_msg_id)이 있고 그 답변이 모두
	* DENIED·FAILED·CANCELLED인 것(이슈 #482). 짝 답변은 COMPLETE가 아니라 문맥에서 빠지는데 요청만 남으면, 다음 턴의 모델이
	* 그 예전 요청까지 한꺼번에 처리하려 했다. 답변이 하나라도 COMPLETE이거나 아직 PENDING(지금 턴)이면 넣지 않는다.
	* 응한 답변이 없는 메시지(AI에게 묻지 않은 대화, 답변이 요청을 가리키기 전에 쌓인 메시지)도 넣지 않는다.
	*
	* 협업방에서 답변이 시작되기 전에 끝난 요청은 답변 행 대신 msg_ans_end에 적혀 있어 그것도 넣는다(이슈 #505).
	* 그 뒤 "AI에게 묻기"(#486)로 다시 물어 답을 받았거나 지금 답하는 중이면 마찬가지로 넣지 않는다.
	*
	* 두 조회를 한 트랜잭션으로 묶지 않는다 — 기록 조회가 실패해도(기록 표가 아직 없는 DB 등) 답변 행 기준의 거르기는 그대로
	* 하려는 것이다. PostgreSQL은 트랜잭션 안의 실패가 그 뒤 조회까지 막는다.
	*/
	public Set<UUID> unansweredRequestIdsBlocking(UUID thrId, Collection<UUID> humanMsgIds) {
		if (humanMsgIds.isEmpty()) {
			return Set.of();
		}
		Set<UUID> ended = new HashSet<>(endedBeforeStartIds(thrId, humanMsgIds));
		Set<UUID> answeredOrRunning = new HashSet<>();
		for (MsgRepository.ReplyStatus reply : msgRepository.findByThrIdAndRplMsgIdIn(thrId, humanMsgIds)) {
			if (reply.getStatus() == MsgStatus.COMPLETE || reply.getStatus() == MsgStatus.PENDING) {
				answeredOrRunning.add(reply.getRplMsgId());
			} else {
				ended.add(reply.getRplMsgId());
			}
		}
		ended.removeAll(answeredOrRunning);
		return ended;
	}

	/** ids 가운데 답변이 시작되기 전에 끝났다고 적힌 요청(이슈 #505). 테이블 전체가 아니라 그 방 안에서 찾게 방으로 좁힌다. */
	private List<UUID> endedBeforeStartIds(UUID thrId, Collection<UUID> humanMsgIds) {
		List<Object> args = new ArrayList<>();
		args.add(thrId);
		args.addAll(humanMsgIds);
		String placeholders = String.join(",", Collections.nCopies(humanMsgIds.size(), "?"));
		try {
			return jdbc.queryForList("select msg_id from msg_ans_end where thr_id = ? and msg_id in (" + placeholders + ")",
					UUID.class, args.toArray());
		} catch (DataAccessException e) {
			log.warn("시작 전에 끝난 요청 조회 실패 — 답변 행만으로 거른다 thrId={}", thrId, e);
			return List.of();
		}
	}

	/**
	* 협업방 AI 요청이 답변을 시작하기 전에 끝났다고 적는다(이슈 #505). 이 방에 이미 저장된 사람 메시지에만 적는다 — 저장이
	* 건너뛰어졌거나(보낸 사람이 그 사이 방을 나감) 다른 방·AI의 메시지면 아무것도 넣지 않는다. 이미 적혀 있으면(다시 물은
	* 요청이 또 시작 전에 끝남) 이번 결과로 바꾼다 — 한 문장의 upsert라 같은 요청의 기록이 겹쳐도 키가 충돌하지 않는다.
	*/
	@Transactional
	public void markRequestEndedBlocking(UUID thrId, UUID msgId, MsgStatus status) {
		if (!ENDED_BEFORE_START.contains(status)) {
			throw new IllegalArgumentException("시작 전에 끝난 요청의 상태가 아니다: " + status);
		}
		jdbc.update("""
				insert into msg_ans_end(msg_id, tnn_id, thr_id, status)
				select m.id, m.tnn_id, m.thr_id, ? from msg m where m.id = ? and m.thr_id = ? and m.ath_kind = 'HUMAN'
				on conflict (msg_id) do update set status = excluded.status, ended_at = now()""",
				status.name(), msgId, thrId);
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
	 * agentJson은 답변이 무엇으로 만들어졌는지를 직렬화한 것이다(AnswerTrace, 이슈 #357·#534).
	 * gradeJson은 답할 때 본 방 문서들의 등급이다(SeenGrade, 이슈 #544). */
	@Transactional
	public void completeBlocking(UUID msgId, String content, String citationsJson, String agentJson, String gradeJson) {
		completeBlocking(msgId, content, citationsJson, agentJson, gradeJson, List.of());
	}

	/** memories는 답변에 쓴 기억이다. 답변과 한 트랜잭션으로 쓰인 기록(knw_mem_use, 이슈 #541)을 남긴다. */
	@Transactional
	public void completeBlocking(UUID msgId, String content, String citationsJson, String agentJson, String gradeJson,
			List<UUID> memories) {
		msgRepository.findById(msgId).ifPresent(msg -> {
			msg.complete(content, citationsJson, agentJson, gradeJson);
			msgRepository.save(msg);
			memories.forEach(memory -> jdbc.update("insert into knw_mem_use(mem_id, msg_id) values (?, ?)", memory, msgId));
		});
	}

	@Transactional
	public void failBlocking(UUID msgId, MsgStatus terminalStatus, String agentJson) {
		msgRepository.findById(msgId).ifPresent(msg -> {
			msg.fail(terminalStatus, agentJson);
			msgRepository.save(msg);
		});
	}

	/** 중단된 답변을 그때까지의 내용과 함께 CANCELLED로 닫는다(이슈 #160). 못 찾으면 조용히 넘어간다. 시작하기 전에 중단된 답변은 gradeJson이 null이다. */
	@Transactional
	public void cancelBlocking(UUID msgId, String partialContent, String agentJson, String gradeJson) {
		msgRepository.findById(msgId).ifPresent(msg -> {
			msg.cancel(partialContent, agentJson, gradeJson);
			msgRepository.save(msg);
		});
	}

}
