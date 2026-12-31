package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.onggijonggi.common.chat.domain.ThrMbr;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import com.onggijonggi.common.user.AppUser;
import com.onggijonggi.common.user.AppUserRepository;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * Class Name : ThreadMessageQueryServiceNamesTest.java
 * Description : 이름표에 쓸 발언자 이름 조회(이슈 #530)가 못 찾은 사람을 subject로 대신하지 않고 빼는지 검증한다.
 */
class ThreadMessageQueryServiceNamesTest {

	@Test
	void leavesOutPeopleWithoutANameInsteadOfExposingTheirSubject() {
		ThrMbrRepository members = mock(ThrMbrRepository.class);
		AppUserRepository users = mock(AppUserRepository.class);
		RankedDisplayNames names = mock(RankedDisplayNames.class);
		Author named = new Author("kc-named");
		Author nameless = new Author("kc-nameless");
		when(members.findAllById(any())).thenReturn(List.of(named.member, nameless.member));
		when(users.findAllById(any())).thenReturn(List.of(named.user, nameless.user));
		when(names.displayName("kc-named")).thenReturn(Mono.just(Optional.of("황정민 대리")));
		when(names.displayName("kc-nameless")).thenReturn(Mono.just(Optional.empty()));
		ThreadMessageQueryService service = new ThreadMessageQueryService(null, members, users, names, null, null, null, null, null);

		assertThat(service.namesOf(Arrays.asList(named.memberId, nameless.memberId, null)).block())
				.containsOnlyKeys(named.memberId).containsEntry(named.memberId, "황정민 대리");
	}

	/** 한 사람의 이름이 늦거나 실패해도 찾은 이름은 준다. 그만 기다려도 조회는 끊지 않는다 — 끊으면 Casbin 규칙 싣기가 함께 깨진다. */
	@Test
	void aSlowOrFailingNameCostsOnlyThatPersonAndIsNotCancelled() {
		ThrMbrRepository members = mock(ThrMbrRepository.class);
		AppUserRepository users = mock(AppUserRepository.class);
		RankedDisplayNames names = mock(RankedDisplayNames.class);
		Author named = new Author("kc-named");
		Author slow = new Author("kc-slow");
		Author failing = new Author("kc-failing");
		AtomicBoolean cancelled = new AtomicBoolean();
		when(members.findAllById(any())).thenReturn(List.of(named.member, slow.member, failing.member));
		when(users.findAllById(any())).thenReturn(List.of(named.user, slow.user, failing.user));
		when(names.displayName("kc-named")).thenReturn(Mono.just(Optional.of("황정민 대리")));
		when(names.displayName("kc-slow"))
				.thenReturn(Mono.<Optional<String>>never().doOnCancel(() -> cancelled.set(true)));
		when(names.displayName("kc-failing")).thenReturn(Mono.error(new IllegalStateException("db down")));
		ThreadMessageQueryService service = new ThreadMessageQueryService(null, members, users, names, null, null, null, null, null);

		StepVerifier.withVirtualTime(() -> service.namesOf(List.of(named.memberId, slow.memberId, failing.memberId)))
				.thenAwait(Duration.ofSeconds(2))
				.assertNext(found -> assertThat(found).containsOnlyKeys(named.memberId))
				.verifyComplete();
		assertThat(cancelled).isFalse();
	}

	private static final class Author {

		private final UUID memberId = UUID.randomUUID();

		private final ThrMbr member = mock(ThrMbr.class);

		private final AppUser user = mock(AppUser.class);

		Author(String subject) {
			UUID userId = UUID.randomUUID();
			when(member.getId()).thenReturn(memberId);
			when(member.getUserId()).thenReturn(userId);
			when(user.getId()).thenReturn(userId);
			when(user.getKeycloakSubj()).thenReturn(subject);
		}

	}

}
