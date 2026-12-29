package com.onggijonggi.common.chat.persistence;

import com.onggijonggi.common.chat.domain.AthKind;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgStatus;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Class Name : MsgRepository.java
 * Description : msg JPA 레포지토리. 정렬은 seq가 정본이다(created_at은 동률이 될 수 있다,
 *               V11__message.sql 참고). ux_msg_thr_seq 인덱스와 같은 순서.
 */
public interface MsgRepository extends JpaRepository<Msg, UUID> {

	/** 이 사람 메시지에 응한 답변(AGENT)이 한 줄이라도 있는지(이슈 #486). 실패·중단된 답변도 센다. */
	boolean existsByRplMsgId(UUID rplMsgId);

	/** ids 가운데 응한 답변이 있는 사람 메시지의 id(이슈 #486). */
	@org.springframework.data.jpa.repository.Query("select distinct m.rplMsgId from Msg m where m.rplMsgId in :ids")
	List<UUID> findAnsweredMsgIds(@org.springframework.data.repository.query.Param("ids") java.util.Collection<UUID> ids);

	/** 답변의 상태와 그 답변이 응한 사람 메시지(rpl_msg_id) — 답 없이 끝난 요청을 가리는 데만 쓴다(이슈 #482). */
	interface ReplyStatus {
		UUID getRplMsgId();

		MsgStatus getStatus();
	}

	/** 이 방에서 ids 가운데 어느 사람 메시지에 응한 답변들의 상태(이슈 #482). 본문은 읽지 않는다. 테이블 전체가 아니라 그 방 안에서 찾게 방으로 좁힌다. */
	List<ReplyStatus> findByThrIdAndRplMsgIdIn(UUID thrId, java.util.Collection<UUID> ids);

	/**
	* 아직 답하는 중(PENDING)인 답변만 FAILED로 닫는다(이슈 #572). 읽고 나서 저장하지 않고 조건을 문장 안에 둔다 — 그 사이 답이 끝났으면
	* 끝난 답을 그대로 둔다. 영속성 컨텍스트를 비우지 않으므로 이 답변을 읽기 전에 불러야 한다.
	*/
	@Modifying
	@Query("""
			update Msg m set m.status = com.onggijonggi.common.chat.domain.MsgStatus.FAILED, m.completedAt = :now
			where m.id = :id and m.status = com.onggijonggi.common.chat.domain.MsgStatus.PENDING""")
	int failIfPending(@Param("id") UUID id, @Param("now") Instant now);

	List<Msg> findByThrIdOrderBySeqAsc(UUID thrId);

	/**
	* 재접속 따라잡기용(이슈 #190) — 클라이언트가 마지막으로 받은 seq 이후만 돌려준다.
	*
	* seq는 블록 예약이 남긴 구멍 때문에 연속하지 않는다. 그래서 "빠진 번호를 채운다"가 아니라
	* "이 번호보다 큰 것을 준다"로 정의한다 — 구멍이 있어도 호출부가 멈추지 않는다.
	*/
	List<Msg> findByThrIdAndSeqGreaterThanOrderBySeqAsc(UUID thrId, long seq);

	/**
	* 방 진입 때 가장 최근 메시지부터 pageable.getPageSize()개를 역순으로 가져온다(이슈 #480). 호출부가 뒤집어
	* 시간순으로 돌려준다.
	*/
	List<Msg> findByThrIdOrderBySeqDesc(UUID thrId, Pageable pageable);

	/**
	* 위로 스크롤해 이전 이력을 이어 받을 때(이슈 #480) — 이 seq보다 작은 것 중 가장 최근부터 역순으로 가져온다.
	* seq에 구멍이 있어도 "이 번호보다 작은 것"으로 정의해 멈추지 않는다(afterSeq와 같은 이유).
	*/
	List<Msg> findByThrIdAndSeqLessThanOrderBySeqDesc(UUID thrId, long seq, Pageable pageable);

	/**
	* @AI 멘션 시 LLM 문맥으로 쓸 최근 메시지를 역순으로 최대 pageable.getPageSize()개 가져온다
	* (이슈 #100). status로 COMPLETE만 걸러 PENDING·FAILED·CANCELLED·DENIED는 문맥에서
	* 제외한다 — 내용이 비어있거나 신뢰할 수 없다.
	*/
	List<Msg> findByThrIdAndStatusOrderBySeqDesc(UUID thrId, MsgStatus status, Pageable pageable);

	/** 위험 발화 사후 검증 배치가 커서 이후의 사람 발화만 스캔한다(#28) — AGENT·SYSTEM은 대상이 아니다. */
	List<Msg> findByThrIdAndAthKindAndSeqGreaterThanOrderBySeqAsc(UUID thrId, AthKind athKind, long seq);

	/**
	* 위험 발화 사후 검증 배치가 기존에 커서 없음 기본값 결함으로 건너뛴 방의 seq=0 발화를
	* 소급 검사한다(이슈 #234). 사람 메시지 저장이 fire-and-forget이라 채번·방송은 됐어도
	* 이 행이 없을 수 있다 — 그 경우 빈 Optional을 그대로 돌려준다.
	*/
	Optional<Msg> findByThrIdAndAthKindAndSeq(UUID thrId, AthKind athKind, long seq);

	/**
	* 대화 구간 읽기(이슈 #531)의 대상 — 이 방의 끝난 사람·AI 메시지만. 입퇴장·승인 같은 SYSTEM 줄과 답하는 중이거나 실패·중지된
	* 답변은 들어오지 않는다. from은 포함하고 to는 포함하지 않으며, 번호(seq)는 양끝을 포함한다. exceptId는 지금 답하는 요청이다.
	* 순서와 개수는 pageable이 정한다 — 앞에서부터도, 최근부터도 읽는다.
	*/
	@Query("""
			select m from Msg m where m.thrId = :thrId
			and m.status = com.onggijonggi.common.chat.domain.MsgStatus.COMPLETE
			and m.athKind in (com.onggijonggi.common.chat.domain.AthKind.HUMAN, com.onggijonggi.common.chat.domain.AthKind.AGENT)
			and m.id <> :exceptId and m.seq between :fromSeq and :toSeq and m.createdAt >= :from and m.createdAt < :to""")
	List<Msg> findConversation(@Param("thrId") UUID thrId,
			@Param("fromSeq") long fromSeq,
			@Param("toSeq") long toSeq,
			@Param("from") Instant from,
			@Param("to") Instant to,
			@Param("exceptId") UUID exceptId, Pageable pageable);

	/** 대화 구간의 크기와 양끝(이슈 #531). 메시지가 없으면 total이 0이고 나머지는 null이다. */
	interface ConversationExtent {
		long getTotal();

		Long getFirstSeq();

		Long getLastSeq();

		Instant getFirstAt();

		Instant getLastAt();
	}

	/** {@link #findConversation}과 같은 조건의 메시지가 몇 개이고 어디부터 어디까지인지(이슈 #531). 본문은 읽지 않는다. */
	@Query("""
			select count(m) as total, min(m.seq) as firstSeq, max(m.seq) as lastSeq,
			min(m.createdAt) as firstAt, max(m.createdAt) as lastAt from Msg m where m.thrId = :thrId
			and m.status = com.onggijonggi.common.chat.domain.MsgStatus.COMPLETE
			and m.athKind in (com.onggijonggi.common.chat.domain.AthKind.HUMAN, com.onggijonggi.common.chat.domain.AthKind.AGENT)
			and m.id <> :exceptId and m.seq between :fromSeq and :toSeq and m.createdAt >= :from and m.createdAt < :to""")
	ConversationExtent findConversationExtent(@Param("thrId") UUID thrId,
			@Param("fromSeq") long fromSeq,
			@Param("toSeq") long toSeq,
			@Param("from") Instant from,
			@Param("to") Instant to,
			@Param("exceptId") UUID exceptId);

}
