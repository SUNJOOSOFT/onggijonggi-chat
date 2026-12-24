package com.onggijonggi.common.knowledge;

import java.util.Map;
import java.util.UUID;

/**
 * Class Name : KnowledgeRequest.java
 * Description : 누가 무엇을 하려고 했나. 한 번 만들어 replayed와 record에 같은 것을 넘긴다. 요청 키 하나는 기록 한 줄이다.
 *               targetId는 새로 만드는 요청만 null이다. 이미 있는 대상이면 꼭 넣는다 — 같은 키로 다른 대상을 바꾸는 요청을 이 값으로 가린다.
 *               values에는 요청에 담겨 온 값만 글자·숫자·목록처럼 단순한 값으로 넣는다. 서버가 계산한 값(버전 번호, 새 id 등)은 시도마다
 *               달라 정상 재전송이 409가 된다. 지문은 영구히 남아 짧은 글을 추측할 수 있으므로, 기억 문장은 원문도 salt 없는 해시도 넣지 않는다.
 */
public record KnowledgeRequest(UUID tenantId, UUID key, KnowledgeActor actor, KnowledgeTargetKind targetKind, UUID targetId,
		String action, String reason, Map<String, Object> values) {

	private static final int MAX_REASON_LENGTH = 500;

	public KnowledgeRequest {
		if (reason != null && reason.length() > MAX_REASON_LENGTH)
			throw new IllegalArgumentException("이유는 " + MAX_REASON_LENGTH + "자까지다");
	}

	/** 같은 키에 같은 내용이 다시 왔는지 가리는 값. */
	String fingerprint() {
		return KnowledgeHash.of(actor.kind(), actor.userId(), actor.source(), targetKind, targetId, action, reason, KnowledgeHash.json(values));
	}
}
