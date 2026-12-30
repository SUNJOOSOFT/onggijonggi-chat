package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Class Name : ToolConfirmationFrameTest.java
 * Description : 확인 요청이 보내는 순간의 남은 시간(expiresInMs)을 맞게 싣는지 본다(이슈 #435). 화면은 이 값을 받은
 *               때부터 스스로 세므로, PC 시계가 틀려도 남은 초가 맞게 보이려면 이 값이 보내는 순간 기준이어야 한다.
 */
class ToolConfirmationFrameTest {

	private static final Instant OPENED = Instant.parse("2026-12-28T08:00:00Z");

	@Test
	void aNewConfirmationCarriesTheWholeWaitingTime() {
		ToolConfirmationFrame frame = pending(Duration.ofSeconds(120));

		assertThat(frame.status()).isEqualTo(ToolConfirmationFrame.Status.PENDING);
		assertThat(frame.expiresAt()).isEqualTo(OPENED.plusSeconds(120));
		assertThat(frame.expiresInMs()).isEqualTo(120_000L);
	}

	/** 다시 보낼 때는 그때 남은 시간으로 고친다. 마감 시각은 그대로고, 이미 지났으면 음수가 아니라 0이다. */
	@Test
	void sendingAgainLaterCarriesOnlyTheTimeThatIsLeft() {
		ToolConfirmationFrame frame = pending(Duration.ofSeconds(120));

		ToolConfirmationFrame later = frame.sentAt(OPENED.plusSeconds(100));
		assertThat(later.expiresInMs()).isEqualTo(20_000L);
		assertThat(later.expiresAt()).isEqualTo(frame.expiresAt());
		assertThat(frame.sentAt(OPENED.plusSeconds(150)).expiresInMs()).isZero();
	}

	/** 끝난 상태(만들기·만들지 않기·시간 초과·중지)에는 남은 시간이 없다. */
	@Test
	void aFinishedConfirmationHasNoTimeLeft() {
		ToolConfirmationFrame frame = pending(Duration.ofSeconds(120));

		for (ToolConfirmationFrame.Status status : new ToolConfirmationFrame.Status[] {
				ToolConfirmationFrame.Status.CONFIRMED, ToolConfirmationFrame.Status.REJECTED,
				ToolConfirmationFrame.Status.EXPIRED, ToolConfirmationFrame.Status.CANCELLED }) {
			ToolConfirmationFrame finished = frame.withStatus(status);
			assertThat(finished.expiresInMs()).as(status.name()).isZero();
			assertThat(finished.sentAt(OPENED).expiresInMs()).as(status.name()).isZero();
		}
	}

	/** 받는 사람을 채워도 남은 시간은 그대로다. */
	@Test
	void fillingTheRecipientKeepsTheTimeLeft() {
		ToolConfirmationFrame later = pending(Duration.ofSeconds(120)).sentAt(OPENED.plusSeconds(30));

		assertThat(later.forRecipient("requester").expiresInMs()).isEqualTo(90_000L);
		assertThat(later.forRecipient("requester").mine()).isTrue();
		assertThat(later.forRecipient("someone-else").mine()).isFalse();
	}

	private static ToolConfirmationFrame pending(Duration timeout) {
		return ToolConfirmationFrame.pending(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				"DOCUMENT_CREATE", "회의록", OPENED, timeout, null, "requester");
	}
}
