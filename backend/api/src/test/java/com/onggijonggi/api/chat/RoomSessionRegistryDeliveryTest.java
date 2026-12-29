package com.onggijonggi.api.chat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;
import reactor.core.Disposable;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import static com.onggijonggi.api.chat.Eventually.awaitIdle;
import static com.onggijonggi.api.chat.Eventually.eventually;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Class Name : RoomSessionRegistryDeliveryTest.java
 * Description : 누가 방에 들어오거나 나가는 바로 그 순간의 방송을 검증한다. 방 sink는 구독·해지를 부른 스레드에서도 밀린
 *               프레임을 나를 수 있어, 그동안 비우기 스레드가 낸 방송이 갈 곳을 잃거나(답변이 실패로 닫힌다) 다음에 들어온
 *               사람에게 남겨질 수 있다. 느린 연결이 끊기는 시점이 그대로인지도 함께 본다.
 *
 *               그 순간을 시간으로 맞추지 않고 래치로 만든다 — 하나도 요청하지 않는 연결이 있으면 첫 프레임이 나가지 못하고,
 *               그 연결이 나가는 스레드가 대신 나르다가 듣는 사람의 콜백에서 멈춘다.
 */
class RoomSessionRegistryDeliveryTest {

	private final RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));

	private final AtomicInteger failures = new AtomicInteger();

	RoomSessionRegistryDeliveryTest() {
		registry.onBroadcastFailure((threadId, generation) -> failures.incrementAndGet());
	}

	/** 나가는 쪽 스레드가 앞 프레임을 나르는 동안 낸 방송도 모두 순서대로 간다. 하나라도 못 넣으면 그 방의 답변이 실패로 닫힌다. */
	@Test
	void broadcastsDuringAnotherThreadsDeliveryAllArriveInOrder() throws Exception {
		HeldRoom room = holdDeliveryOnALeavingThread();
		List<String> expected = new ArrayList<>(List.of("first"));
		try {
			for (int i = 0; i < 5; i++) {
				assertThat(registry.broadcastToRoom(room.id, message(room.id, "during-" + i))).isTrue();
				expected.add("during-" + i);
			}
			room.awaitDrainerDone();
		} finally {
			room.release.countDown();
		}

		eventually(() -> assertThat(room.received).containsExactlyElementsOf(expected));
		awaitIdle(registry, room.id);
		assertThat(failures).hasValue(0);
		room.listening.dispose();
	}

	/** 마지막으로 듣던 사람이 받지 못하고 나간 프레임은 그 뒤에 구독한 사람에게 가지 않는다(이슈 #102). */
	@Test
	void framesTheLastListenerLeftBehindDoNotReachTheNextOne() throws Exception {
		HeldRoom room = holdDeliveryOnALeavingThread();
		RoomSessionRegistry.RoomMembership next = registry.join(room.id, UUID.randomUUID(), participant("next"), false);
		try {
			for (int i = 0; i < 5; i++) {
				registry.broadcastToRoom(room.id, message(room.id, "stale-" + i));
			}
			room.awaitDrainerDone();
			room.listening.dispose();
			registry.leave(room.id, room.listener, participant("listener"));
		} finally {
			room.release.countDown();
		}
		room.leaving.join(TimeUnit.SECONDS.toMillis(3));
		awaitIdle(registry, room.id);

		List<String> received = new CopyOnWriteArrayList<>();
		Disposable subscription = next.frames().subscribe(frame -> received.add(((ChatMessageFrame) frame).content()));
		registry.broadcastToRoom(room.id, message(room.id, "fresh"));

		eventually(() -> assertThat(received).contains("fresh"));
		assertThat(received).containsExactly("fresh");
		subscription.dispose();
	}

	/** 읽지 않는 연결은 연결별 버퍼(256개)를 넘긴 바로 그 프레임에서 넘침을 알리고, 같은 방의 다른 연결은 그 앞뒤를 모두 받는다. */
	@Test
	void aSlowConnectionIsCutOffAtItsOwnLimitWithoutHoldingTheRoom() {
		UUID roomId = UUID.randomUUID();
		AtomicBoolean overflowed = new AtomicBoolean();
		Sinks.One<Void> overflow = Sinks.one();
		overflow.asMono().subscribe(null, null, () -> overflowed.set(true));
		List<WsFrame> fast = new CopyOnWriteArrayList<>();
		RoomSessionRegistry.RoomMembership slow = registry.join(roomId, UUID.randomUUID(), participant("slow"), false);
		RoomSessionRegistry.RoomMembership reading = registry.join(roomId, UUID.randomUUID(), participant("fast"), false);
		ThreadWebSocketHandler.receiveRoom(slow.frames(), Mono.never(), overflow).subscribe(neverRequesting());
		ThreadWebSocketHandler.receiveRoom(reading.frames(), Mono.never(), Sinks.one()).subscribe(fast::add);

		for (int i = 0; i < 256; i++) {
			registry.broadcastToRoom(roomId, message(roomId, "m" + i));
		}
		awaitIdle(registry, roomId);
		assertThat(overflowed).isFalse();
		assertThat(fast).hasSize(256);

		registry.broadcastToRoom(roomId, message(roomId, "over"));
		awaitIdle(registry, roomId);
		assertThat(overflowed).isTrue();

		registry.broadcastToRoom(roomId, message(roomId, "after"));
		awaitIdle(registry, roomId);
		assertThat(fast).hasSize(258);
		assertThat(failures).hasValue(0);
	}

	/**
	 * 듣는 사람의 콜백이 첫 프레임에서 멈춘 방을 만든다. 누가 그 프레임을 나르는지는 sink가 정한다 — 나가는 연결의 스레드거나
	 * (sink가 프레임을 쌓아 두는 경우) 비우기 스레드다.
	 */
	private HeldRoom holdDeliveryOnALeavingThread() throws Exception {
		UUID roomId = UUID.randomUUID();
		UUID listener = UUID.randomUUID();
		RoomSessionRegistry.RoomMembership notReading =
				registry.join(roomId, UUID.randomUUID(), participant("not-reading"), false);
		RoomSessionRegistry.RoomMembership membership = registry.join(roomId, listener, participant("listener"), false);
		List<String> received = new CopyOnWriteArrayList<>();
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicReference<Thread> carrier = new AtomicReference<>();
		Disposable listening = membership.frames().subscribe(frame -> {
			received.add(((ChatMessageFrame) frame).content());
			if (carrier.compareAndSet(null, Thread.currentThread())) {
				entered.countDown();
				await(release);
			}
		});
		BaseSubscriber<WsFrame> stalled = neverRequesting();
		notReading.frames().subscribe(stalled);

		registry.broadcastToRoom(roomId, message(roomId, "first"));
		eventually(() -> assertThat(registry.idle(roomId) || entered.getCount() == 0).isTrue());
		Thread leaving = new Thread(stalled::cancel, "room-delivery-test-leaving");
		leaving.setDaemon(true);
		leaving.start();
		assertThat(entered.await(3, TimeUnit.SECONDS)).as("듣는 사람의 콜백 진입").isTrue();
		return new HeldRoom(roomId, listener, listening, received, leaving, carrier.get(), release);
	}

	private final class HeldRoom {

		final UUID id;

		final UUID listener;

		final Disposable listening;

		final List<String> received;

		final Thread leaving;

		final Thread carrier;

		final CountDownLatch release;

		HeldRoom(UUID id, UUID listener, Disposable listening, List<String> received, Thread leaving, Thread carrier,
				CountDownLatch release) {
			this.id = id;
			this.listener = listener;
			this.listening = listening;
			this.received = received;
			this.leaving = leaving;
			this.carrier = carrier;
			this.release = release;
		}

		/**
		 * 콜백을 풀기 전에 볼 것이 다 일어날 때까지 기다린다. 나가는 스레드가 나르는 중이면 비우기 스레드는 막히지 않았으므로
		 * 방송을 모두 넣어 볼 때까지, 비우기 스레드가 나르는 중이면 나가는 연결이 다 빠질 때까지다.
		 */
		void awaitDrainerDone() throws InterruptedException {
			if (carrier == leaving) {
				awaitIdle(registry, id);
			} else {
				leaving.join(TimeUnit.SECONDS.toMillis(3));
			}
		}
	}

	/** 구독만 하고 하나도 요청하지 않는 구독자 — 네트워크 쓰기가 막힌 연결이다. */
	private static BaseSubscriber<WsFrame> neverRequesting() {
		return new BaseSubscriber<>() {
			@Override
			protected void hookOnSubscribe(Subscription subscription) {
			}
		};
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await(5, TimeUnit.SECONDS);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
		}
	}

	private static ChatMessageFrame message(UUID roomId, String content) {
		return new ChatMessageFrame(roomId, UUID.randomUUID(), null, null, 0L, "someone", "누군가", content, List.of());
	}

	private static PresenceParticipant participant(String subject) {
		return new PresenceParticipant(subject, subject + " 님");
	}
}
