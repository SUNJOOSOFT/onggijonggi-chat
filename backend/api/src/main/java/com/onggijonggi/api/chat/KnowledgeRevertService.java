package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.chat.KnowledgeAuditView.Revert;
import com.onggijonggi.common.document.KnowledgeGrade;
import com.onggijonggi.common.knowledge.KnowledgeAuditEntry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : KnowledgeRevertService.java
 * Description : [이 변경 되돌리기](#546). 기록 한 줄이 어느 기능의 것인지 찾아 그 기능에 맡긴다. 여기서 지식의 표를 직접 고치지 않는다.
 *               방 문서의 등급은 방의 것이라 되돌리지 않는다. 호출부는 boundedElastic에서 실행한다.
 */
@Service
class KnowledgeRevertService {

	private static final String REVIEWED = "REVIEWED";

	private final JdbcTemplate jdbc;
	private final ObjectMapper json;
	private final AgentInstructionStore instructions;
	private final KnowledgeDocumentService documents;
	private final KnowledgeSkillService skills;
	private final ThreadMemoryService memories;

	KnowledgeRevertService(JdbcTemplate jdbc, ObjectMapper json, AgentInstructionStore instructions, KnowledgeDocumentService documents,
			KnowledgeSkillService skills, ThreadMemoryService memories) {
		this.jdbc = jdbc;
		this.json = json;
		this.instructions = instructions;
		this.documents = documents;
		this.skills = skills;
		this.memories = memories;
	}

	/** 기록마다(순번) 되돌릴 수 있는가. 기능마다 한 번에 읽는다. */
	Map<Long, Revert> states(UUID tenant, List<KnowledgeAuditEntry> entries) {
		Map<Long, Revert> states = new HashMap<>();
		Map<KnowledgeReverter, List<RecordedChange>> mine = new HashMap<>();
		for (KnowledgeAuditEntry entry : entries) {
			RecordedChange change = RecordedChange.of(entry, json);
			KnowledgeReverter reverter = reverter(change);
			states.put(entry.seq(), refusal(change));
			if (reverter != null) mine.computeIfAbsent(reverter, key -> new ArrayList<>()).add(change);
		}
		mine.forEach((reverter, changes) -> states.putAll(reverter.revertStates(tenant, changes)));
		return states;
	}

	/** @param reason 기억이면 쓰지 않고 버린다. 나머지는 없으면 400이다 */
	void revert(String tenantKey, CurrentActor actor, long seq, UUID requestId, String reason) {
		RecordedChange change = jdbc.query("select " + KnowledgeAuditEntry.COLUMNS + " from knw_adt where seq = ?"
				+ " and tnn_id = (select id from tnn where tnn_key = ? and status = 'ACTIVE')", KnowledgeAuditEntry.MAPPER, seq, tenantKey)
				.stream().findFirst().map(entry -> RecordedChange.of(entry, json))
				.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
		KnowledgeReverter reverter = reverter(change);
		if (reverter == null) throw KnowledgeRevertException.unavailable();
		// 기억의 변경 기록에는 글을 남기지 않는다(#526). 이유에 틀린 문장이 섞이면 완전 삭제로도 지울 수 없다.
		String why = reverter == memories ? null : ThreadDocumentService.gradeReason(reason, true);
		reverter.revert(new KnowledgeRevert(change, actor, requestId, why));
	}

	/** 이 기록을 되돌릴 기능. 없으면 null이다. */
	private KnowledgeReverter reverter(RecordedChange change) {
		if (change.action().equals(REVIEWED)) return null;
		return switch (change.entry().targetKind()) {
			case "INSTRUCTION" -> instructions;
			case "FOLDER" -> documents;
			case "SKILL" -> skills;
			case "MEMORY" -> memories;
			case "GRADE" -> switch (String.valueOf(RecordedChange.text(change.after(), "of"))) {
				case KnowledgeGrade.DOCUMENT -> documents;
				case KnowledgeGrade.SKILL -> skills;
				default -> null;
			};
			default -> null;
		};
	}

	private static Revert refusal(RecordedChange change) {
		if (change.action().equals(REVIEWED)) return Revert.NONE;
		return change.grade() ? Revert.ROOM : Revert.UNSUPPORTED;
	}
}
