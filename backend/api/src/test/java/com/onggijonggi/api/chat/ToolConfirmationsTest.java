package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Class Name : ToolConfirmationsTest.java
 * Description : 도구 실행 전 확인의 기다림이 시간 초과·취소로 끝나고, 끝난 확인에는 더 결정할 수 없는지 본다(이슈 #435).
 *               확인·거절·요청자 검사는 ThreadMessageDispatcherTest가 실제 턴으로 본다.
 */
class ToolConfirmationsTest {

	private final UUID threadId = UUID.randomUUID();

	@Test
	void expiresWhenNobodyDecidesInTime() {
		ToolConfirmations confirmations = new ToolConfirmations();
		ToolConfirmations.Pending pending = confirmations.open(threadId, "kc-1");

		assertThat(pending.await(Duration.ofMillis(10))).isEqualTo(ToolConfirmations.Decision.EXPIRED);
		assertThat(confirmations.size()).isZero();
		// 끝난 확인에 늦게 온 결정은 없는 것으로 본다.
		assertThatExceptionOfType(ToolConfirmations.ConfirmationNotFound.class)
				.isThrownBy(() -> confirmations.decide(threadId, pending.id(), "kc-1", true));
	}

	@Test
	void aDecisionMadeBeforeWaitingIsKept() {
		ToolConfirmations confirmations = new ToolConfirmations();
		ToolConfirmations.Pending pending = confirmations.open(threadId, "kc-1");

		assertThat(confirmations.decide(threadId, pending.id(), "kc-1", true)).isTrue();

		assertThat(pending.await(Duration.ofMillis(10))).isEqualTo(ToolConfirmations.Decision.CONFIRMED);
	}

	@Test
	void cancellingDoesNotOverrideAnEarlierDecision() {
		ToolConfirmations confirmations = new ToolConfirmations();
		ToolConfirmations.Pending pending = confirmations.open(threadId, "kc-1");

		confirmations.decide(threadId, pending.id(), "kc-1", false);
		pending.cancel();

		assertThat(pending.await(Duration.ofMillis(10))).isEqualTo(ToolConfirmations.Decision.REJECTED);
	}
}
