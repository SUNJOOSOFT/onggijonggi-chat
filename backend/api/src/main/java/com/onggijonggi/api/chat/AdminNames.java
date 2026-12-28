package com.onggijonggi.api.chat;

import com.onggijonggi.common.user.AppUser;
import com.onggijonggi.common.user.AppUserRepository;
import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Class Name : AdminNames.java
 * Description : 전문가 지식 관리 화면(#535·#538)의 이력에 보일 사람 이름. 못 찾거나 늦는 사람은 결과에서 뺀다 — Keycloak이 느리거나
 *               멈춰도 이력은 보여야 한다. cache()를 두는 이유는 ThreadMessageQueryService.namesOf와 같다.
 */
@Component
class AdminNames {

	private static final int CONCURRENCY = 8;

	/** 이름을 모으는 상한. 그때까지 찾은 이름만 보인다. */
	private static final Duration LIMIT = Duration.ofSeconds(2);

	private final RankedDisplayNames names;
	private final AppUserRepository users;

	AdminNames(RankedDisplayNames names, AppUserRepository users) {
		this.names = names;
		this.users = users;
	}

	/** Keycloak subject → 이름. */
	Mono<Map<String, String>> ofSubjects(Collection<String> subjects) {
		return Flux.fromStream(() -> subjects.stream().distinct())
				.flatMap(subject -> names.displayName(subject)
						.flatMap(Mono::justOrEmpty)
						.map(name -> Map.entry(subject, name))
						.onErrorComplete()
						.cache(), CONCURRENCY)
				.take(LIMIT)
				.collectMap(Map.Entry::getKey, Map.Entry::getValue);
	}

	/** app_user id → 이름. */
	Mono<Map<UUID, String>> ofUsers(Collection<UUID> ids) {
		return Mono.fromCallable(() -> users.findAllById(new HashSet<>(ids)))
				.subscribeOn(Schedulers.boundedElastic())
				.flatMap((List<AppUser> found) -> ofSubjects(found.stream().map(AppUser::getKeycloakSubj).toList())
						.map(bySubject -> found.stream().filter(user -> bySubject.containsKey(user.getKeycloakSubj()))
								.collect(Collectors.toMap(AppUser::getId, user -> bySubject.get(user.getKeycloakSubj())))));
	}
}
