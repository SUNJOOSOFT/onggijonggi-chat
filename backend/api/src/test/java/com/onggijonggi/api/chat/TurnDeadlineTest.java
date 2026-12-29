package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import reactor.test.scheduler.VirtualTimeScheduler;

/**
 * Class Name : TurnDeadlineTest.java
 * Description : 턴 시간 제한이 제때 끝나고, 멈춘 동안 흐른 시간은 빼고 남은 시간만큼 다시 재는지 본다(이슈 #435).
 */
class TurnDeadlineTest {

	@Test
	void expiresAfterTheLimit() {
		VirtualTimeScheduler clock = VirtualTimeScheduler.create();
		TurnDeadline deadline = new TurnDeadline(Duration.ofSeconds(10), clock);
		AtomicBoolean expired = watch(deadline);

		deadline.start();
		clock.advanceTimeBy(Duration.ofSeconds(9));
		assertThat(expired).isFalse();
		clock.advanceTimeBy(Duration.ofSeconds(1));
		assertThat(expired).isTrue();
	}

	@Test
	void timeSpentPausedDoesNotCount() {
		VirtualTimeScheduler clock = VirtualTimeScheduler.create();
		TurnDeadline deadline = new TurnDeadline(Duration.ofSeconds(10), clock);
		AtomicBoolean expired = watch(deadline);

		deadline.start();
		clock.advanceTimeBy(Duration.ofSeconds(4));
		deadline.pause();
		clock.advanceTimeBy(Duration.ofMinutes(5));
		assertThat(expired).isFalse();

		deadline.resume();
		clock.advanceTimeBy(Duration.ofSeconds(5));
		assertThat(expired).isFalse();
		clock.advanceTimeBy(Duration.ofSeconds(1));
		assertThat(expired).isTrue();
	}

	@Test
	void overlappingPausesResumeOnlyWhenAllAreReleased() {
		VirtualTimeScheduler clock = VirtualTimeScheduler.create();
		TurnDeadline deadline = new TurnDeadline(Duration.ofSeconds(10), clock);
		AtomicBoolean expired = watch(deadline);

		deadline.start();
		deadline.pause();
		deadline.pause();
		deadline.resume();
		clock.advanceTimeBy(Duration.ofMinutes(1));
		assertThat(expired).isFalse();

		deadline.resume();
		clock.advanceTimeBy(Duration.ofSeconds(10));
		assertThat(expired).isTrue();
	}

	private static AtomicBoolean watch(TurnDeadline deadline) {
		AtomicBoolean expired = new AtomicBoolean();
		deadline.expired().doOnSuccess(ignored -> expired.set(true)).subscribe();
		return expired;
	}
}
