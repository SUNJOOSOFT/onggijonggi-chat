package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.chat.KnowledgeAuditView.Revert;
import com.onggijonggi.common.knowledge.KnowledgeActor;
import com.onggijonggi.common.knowledge.KnowledgeChange;
import com.onggijonggi.common.knowledge.KnowledgeRequest;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Class Name : KnowledgeRevert.java
 * Description : [이 변경 되돌리기] 요청 하나(#546). 되돌리기도 보통 변경과 같은 동작으로 기록하고, 바뀐 뒤 값에 되돌린 기록의 순번을 더한다.
 *               그래야 위험 신호와 거르기가 그대로 통하고, 되돌린 것을 같은 규칙으로 다시 되돌릴 수 있다.
 */
record KnowledgeRevert(RecordedChange change, CurrentActor actor, UUID requestId, String reason) {

	/** 바뀐 뒤 값에서 되돌린 기록의 순번. */
	static final String REVERTED_SEQ = "revertedSeq";

	/** 요청의 값은 되돌릴 기록의 순번뿐이다. 동작도 그 기록에서만 정해 재전송의 지문이 같다. */
	KnowledgeRequest request(String action) {
		return new KnowledgeRequest(change.entry().tenantId(), requestId, KnowledgeActor.user(actor.userId()),
				KnowledgeTargetKind.valueOf(change.entry().targetKind()), change.entry().targetId(), action, reason,
				Map.of(REVERTED_SEQ, change.entry().seq()));
	}

	KnowledgeChange mark(KnowledgeChange made) {
		Map<String, Object> after = new HashMap<>(made.after());
		after.put(REVERTED_SEQ, change.entry().seq());
		return new KnowledgeChange(made.targetId(), made.workspaceNodeId(), made.before(), after, made.beforeContentHash(), made.afterContentHash());
	}

	/** 되돌릴 수 없으면 그 이유로 거절한다. */
	static void require(Revert state) {
		if (state == Revert.PROCESSING) throw ThreadDocumentException.processing();
		if (state == Revert.CHANGED || state == Revert.SUCCEEDED) throw KnowledgeRevertException.changed();
		if (state != Revert.AVAILABLE) throw KnowledgeRevertException.unavailable();
	}
}
