package com.onggijonggi.common.chat.persistence;

import com.onggijonggi.common.chat.domain.MsgAnsEnd;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Class Name : MsgAnsEndRepository.java
 * Description : msg_ans_end JPA 레포지토리(이슈 #505).
 */
public interface MsgAnsEndRepository extends JpaRepository<MsgAnsEnd, UUID> {

	/** 이 방에서 ids 가운데 답변이 시작되기 전에 끝난 요청의 id. 테이블 전체가 아니라 그 방 안에서 찾게 방으로 좁힌다. */
	@Query("select e.msgId from MsgAnsEnd e where e.thrId = :thrId and e.msgId in :ids")
	List<UUID> findEndedMsgIds(@Param("thrId") UUID thrId, @Param("ids") Collection<UUID> ids);

}
