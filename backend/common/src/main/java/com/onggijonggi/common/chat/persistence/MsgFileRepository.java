package com.onggijonggi.common.chat.persistence;

import com.onggijonggi.common.chat.domain.MsgFile;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Class Name : MsgFileRepository.java
 * Description : msg_file JPA 레포지토리.
 */
public interface MsgFileRepository extends JpaRepository<MsgFile, UUID> {

	/** 이력·AI 문맥에 붙일 첨부를 메시지 여러 개에 대해 한 번에 읽는다. 순서는 올린 순서다. */
	List<MsgFile> findByMsgIdInOrderByCreatedAtAsc(Collection<UUID> msgIds);

	/** 첨부가 붙은 메시지와 그 파일 이름(이슈 #531). 본문 글자(file_text)는 길 수 있어 읽지 않는다. */
	interface AttachedName {
		UUID getMsgId();

		String getFileName();
	}

	/** 메시지 여러 개의 첨부 이름만 올린 순서로 읽는다(이슈 #531). */
	@Query("select f.msgId as msgId, f.fileName as fileName from MsgFile f where f.msgId in :msgIds order by f.createdAt")
	List<AttachedName> findNamesByMsgIds(@Param("msgIds") Collection<UUID> msgIds);

	/** 메시지 여러 개에 붙은 첨부 본문의 글자 수(이슈 #532). 본문은 읽지 않는다. */
	@Query("select coalesce(sum(length(f.fileText)), 0) from MsgFile f where f.msgId in :msgIds")
	long sumTextLength(@Param("msgIds") Collection<UUID> msgIds);

	/** 보내지 않고 남은 첨부를 지운다. 원본(msg_file_org)은 DB cascade로 함께 지워진다. */
	@Modifying
	@Query("delete from MsgFile f where f.msgId is null and f.createdAt < :before")
	int deleteUnsentBefore(@Param("before") Instant before);

}
