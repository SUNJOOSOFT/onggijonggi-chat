package com.onggijonggi.common.knowledge;

import com.onggijonggi.common.authz.AuthorizationActorKind;
import java.util.UUID;

/**
 * Class Name : KnowledgeActor.java
 * Description : 지식을 바꾼 이. 사람이면 userId만, 시스템이면 source만 있다. 시스템은 행위자를 하나로 두고 출처로만 가른다.
 */
public record KnowledgeActor(UUID userId, Source source) {

	/** 시스템 변경의 출처(knw_adt.src_kind). DB는 값이 있는지만 보므로 새 출처는 여기에만 더한다. */
	public enum Source {
		ETL,
		SCHEDULE,
		/** 설치 파일에서 처음 한 번 들여옴. */
		IMPORT
	}

	public KnowledgeActor {
		if ((userId == null) == (source == null)) throw new IllegalArgumentException("행위자는 사람이나 시스템 중 하나여야 한다");
	}

	public static KnowledgeActor user(UUID userId) {
		return new KnowledgeActor(userId, null);
	}

	public static KnowledgeActor system(Source source) {
		return new KnowledgeActor(null, source);
	}

	AuthorizationActorKind kind() {
		return userId == null ? AuthorizationActorKind.SYSTEM : AuthorizationActorKind.USER;
	}
}
