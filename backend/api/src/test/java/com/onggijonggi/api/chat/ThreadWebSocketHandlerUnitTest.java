package com.onggijonggi.api.chat;

import com.onggijonggi.api.authz.MemberAttribute;
import com.onggijonggi.api.authz.MemberAttributes;
import com.onggijonggi.api.rag.SearchResult;
import com.onggijonggi.api.rag.ThreadDocumentSearch;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgFile;
import com.onggijonggi.common.chat.domain.MsgStatus;
import com.onggijonggi.common.chat.domain.ThrKind;
import java.security.Principal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.Answer;
import org.junit.jupiter.api.extension.ExtendWith;
import org.reactivestreams.Subscription;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.HandshakeInfo;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Class Name : ThreadWebSocketHandlerUnitTest.java
 * Description : `WebSocketSession`을 mock으로 대체해 `ThreadWebSocketHandler`의 구독·종료
 *               경로만 좁게 검증한다. receive/send가 정확히 한 번씩만 구독되는지, 사용자
 *               프로비저닝 실패 시 INTERNAL_ERROR 후 정상 종료하는지, JWT 만료 시 4000으로 닫는지,
 *               방 버퍼가 넘칠 때 커넥션은 두고 그 방 구독만 푸는지(이슈 #161)를 실제 소켓 없이 확인한다.
 */
class ThreadWebSocketHandlerUnitTest {

	private static final long WINDOW_SECONDS = 60;

	/** 다른 테스트가 한도에 걸려 엉뚱하게 실패하지 않도록 넉넉히 둔다. */
	private static final int MESSAGES_PER_WINDOW = 1000;

	@Test
	void subscribesToReceiveAndSendExactlyOnce() {
		UUID userId = UUID.randomUUID();
		AtomicInteger receiveSubscriptions = new AtomicInteger();
		RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));
		var provisioning = mock(com.onggijonggi.api.auth.UserIdentityService.class);
		WebSocketSession session = mock(WebSocketSession.class);
		HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
		Principal principal = () -> "ws-user";

		when(handshakeInfo.getPrincipal()).thenReturn(Mono.just(principal));
		when(session.getHandshakeInfo()).thenReturn(handshakeInfo);
		when(provisioning.resolveOrProvision("ws-user")).thenReturn(Mono.just(userId));
		stubTextMessages(session);
		when(session.receive()).thenReturn(Flux.defer(() -> {
			receiveSubscriptions.incrementAndGet();
			return Flux.empty();
		}));
		when(session.send(any())).thenAnswer(invocation -> Flux.from(invocation.getArgument(0)).then());
		when(session.close(any(CloseStatus.class))).thenReturn(Mono.empty());

		ThreadWebSocketHandler handler = handler(registry, provisioning);

		handler.handle(session).block();

		assertThat(receiveSubscriptions).hasValue(1);
		verify(session, times(1)).receive();
		verify(session, times(1)).send(any());
	}

	/** 커넥션 자체를 못 세운 실패라 어느 방에도 속하지 않는다 — threadId 없이 알린다(이슈 #161). */
	@Test
	void sendsInternalErrorAndClosesNormallyWhenUserProvisioningFails() {
		RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));
		var provisioning = mock(com.onggijonggi.api.auth.UserIdentityService.class);
		WebSocketSession session = mock(WebSocketSession.class);
		HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
		Principal principal = () -> "failed-user";
		AtomicReference<String> sent = new AtomicReference<>();

		when(handshakeInfo.getPrincipal()).thenReturn(Mono.just(principal));
		when(session.getHandshakeInfo()).thenReturn(handshakeInfo);
		when(provisioning.resolveOrProvision("failed-user")).thenReturn(Mono.error(new RuntimeException("db down")));
		stubTextMessages(session);
		when(session.send(any())).thenAnswer(invocation -> Flux.from(
				invocation.<org.reactivestreams.Publisher<WebSocketMessage>>getArgument(0))
				.doOnNext(message -> sent.set(message.getPayloadAsText())).then());
		when(session.close(any(CloseStatus.class))).thenReturn(Mono.empty());

		ThreadWebSocketHandler handler = handler(registry, provisioning);

		handler.handle(session).block();

		assertThat(sent.get()).contains("\"type\":\"error\"", "\"code\":\"INTERNAL_ERROR\"", "\"threadId\":null");
		verify(session).close(CloseStatus.NORMAL);
	}

	@Test
	void sendsForbiddenInsteadOfInternalErrorForInactiveUser() {
		RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));
		var provisioning = mock(com.onggijonggi.api.auth.UserIdentityService.class);
		WebSocketSession session = mock(WebSocketSession.class);
		HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
		AtomicReference<String> sent = new AtomicReference<>();

		when(handshakeInfo.getPrincipal()).thenReturn(Mono.just((Principal) () -> "inactive-user"));
		when(session.getHandshakeInfo()).thenReturn(handshakeInfo);
		when(provisioning.resolveOrProvision("inactive-user"))
				.thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
		stubTextMessages(session);
		when(session.send(any())).thenAnswer(invocation -> Flux.from(
				invocation.<org.reactivestreams.Publisher<WebSocketMessage>>getArgument(0))
				.doOnNext(message -> sent.set(message.getPayloadAsText())).then());
		when(session.close(any(CloseStatus.class))).thenReturn(Mono.empty());

		handler(registry, provisioning).handle(session).block();

		assertThat(sent.get()).contains("\"type\":\"error\"", "\"code\":\"FORBIDDEN\"");
		verify(session).close(CloseStatus.NORMAL);
	}

	@Test
	void closesWithCode4000WhenTheJwtExpires() {
		UUID userId = UUID.randomUUID();
		RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));
		var provisioning = mock(com.onggijonggi.api.auth.UserIdentityService.class);
		WebSocketSession session = mock(WebSocketSession.class);
		HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
		JwtAuthenticationToken authentication = mock(JwtAuthenticationToken.class);
		Jwt jwt = mock(Jwt.class);

		when(handshakeInfo.getPrincipal()).thenReturn(Mono.just(authentication));
		when(authentication.getToken()).thenReturn(jwt);
		when(jwt.getSubject()).thenReturn("expiring-user");
		when(jwt.getExpiresAt()).thenReturn(Instant.now().plusMillis(50));
		when(session.getHandshakeInfo()).thenReturn(handshakeInfo);
		when(provisioning.resolveOrProvision("expiring-user")).thenReturn(Mono.just(userId));
		stubTextMessages(session);
		when(session.receive()).thenReturn(Flux.never());
		when(session.send(any())).thenAnswer(invocation -> Flux.from(invocation.getArgument(0)).then());
		when(session.close(any(CloseStatus.class))).thenReturn(Mono.empty());

		ThreadWebSocketHandler handler = handler(registry, provisioning);

		handler.handle(session).block(java.time.Duration.ofSeconds(1));

		verify(session).close(argThat(status -> status.getCode() == 4000));
	}

	/**
	* 방 버퍼가 넘치면 그 방 구독만 풀고 커넥션은 닫지 않는다(이슈 #161). 커넥션 단위로 끊던 예전(1011)
	* 대로면 한 방의 폭주가 그 사용자의 모든 방을 끊는다. 구독이 풀렸다는 것은 같은 방에 남은 사람이
	* 그 사용자의 퇴장 통보를 받는 것으로 본다 — 느린 쪽 소켓은 읽지 않으므로 그쪽 프레임으로는 볼 수 없다.
	*/
	@Test
	void unsubscribesOnlyTheOverflowingRoomAndKeepsTheConnectionOpen() throws Exception {
		UUID threadId = UUID.randomUUID();
		UUID userId = UUID.randomUUID();
		RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));
		var provisioning = mock(com.onggijonggi.api.auth.UserIdentityService.class);
		WebSocketSession session = mock(WebSocketSession.class);
		HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
		Principal principal = () -> "slow-user";
		CountDownLatch slowJoined = new CountDownLatch(1);
		CountDownLatch slowLeft = new CountDownLatch(1);

		when(handshakeInfo.getPrincipal()).thenReturn(Mono.just(principal));
		when(session.getHandshakeInfo()).thenReturn(handshakeInfo);
		when(provisioning.resolveOrProvision("slow-user")).thenReturn(Mono.just(userId));
		stubTextMessages(session);
		when(session.receive()).thenReturn(Flux.just(inboundText(WsTestExchange.subscribeFrame(threadId)))
				.concatWith(Flux.never()));
		when(session.send(any())).thenAnswer(invocation -> {
			Flux.from(invocation.<org.reactivestreams.Publisher<WebSocketMessage>>getArgument(0))
					.subscribe(new BaseSubscriber<>() {
						@Override
						protected void hookOnSubscribe(Subscription subscription) {
							// 느린 네트워크 write를 재현한다. 의도적으로 demand를 요청하지 않는다.
						}
					});
			return Mono.never();
		});
		when(session.close(any(CloseStatus.class))).thenReturn(Mono.empty());

		UUID observerId = UUID.randomUUID();
		PresenceParticipant observerParticipant =
				new PresenceParticipant("observer", "지켜보는 사람");
		RoomSessionRegistry.RoomMembership observer = registry.join(threadId, observerId, observerParticipant);
		var observerSubscription = observer.frames().subscribe(frame -> {
			if (frame instanceof PresenceJoinFrame join && join.subject().equals("slow-user")) {
				slowJoined.countDown();
			}
			if (frame instanceof PresenceLeaveFrame leave && leave.subject().equals("slow-user")) {
				slowLeft.countDown();
			}
		});
		ThreadWebSocketHandler handler = handler(registry, provisioning);
		var handlerSubscription = handler.handle(session).subscribe();
		try {
			assertThat(slowJoined.await(1, TimeUnit.SECONDS)).isTrue();
			// 러너가 느려 버퍼가 차기 전에 반복이 끝나는 경우가 있어, 퇴장 통보가 올 때까지 제한 시간 안에서 계속 방송한다.
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
			for (int i = 0; slowLeft.getCount() > 0 && System.nanoTime() < deadline; i++) {
				registry.broadcastIfCurrent(threadId, observer.generation(),
						new ChatMessageFrame(threadId, UUID.randomUUID(), null, null, 0L, "someone", "누군가", "message-" + i, List.of()));
				if (i % 1000 == 999) Thread.sleep(20);
			}

			assertThat(slowLeft.await(5, TimeUnit.SECONDS)).isTrue();
			verify(session, never()).close(any(CloseStatus.class));
		} finally {
			handlerSubscription.dispose();
			observerSubscription.dispose();
			registry.leave(threadId, observerId, observerParticipant);
		}
	}

	/** 이 테스트들의 관심사는 메시지 루프라 인가는 통과시킨다 — 참가자 검증 자체는 통합 테스트가 맡는다. */
	private static ThreadMembershipService admittingMembership() {
		ThreadMembershipService membership = mock(ThreadMembershipService.class);
		when(membership.isActiveParticipant(any(), any())).thenReturn(Mono.just(true));
		when(membership.kindOf(any())).thenReturn(Mono.just(Optional.of(ThrKind.COLLAB)));
		when(membership.isActiveDirectOwner(any(), any())).thenReturn(Mono.just(true));
		when(membership.canUseDirect(any(), any(), any())).thenReturn(Mono.just(true));
		when(membership.isOpenForWriting(any())).thenReturn(Mono.just(true));
		when(membership.canEnterWorkspace(any(), any())).thenReturn(Mono.just(true));
		return membership;
	}

	/** isOpenForWriting은 정하지 않는다 — 1:1이 저장한 뒤에 방의 잠금을 DB에서 다시 보면 이 mock을 쓰는 테스트가 실패한다(이슈 #573). */
	private static ThreadMembershipService admittingDirectOwner() {
		ThreadMembershipService membership = mock(ThreadMembershipService.class);
		when(membership.isActiveParticipant(any(), any())).thenReturn(Mono.just(true));
		when(membership.isActiveDirectOwner(any(), any())).thenReturn(Mono.just(true));
		when(membership.canUseDirect(any(), any(), any())).thenReturn(Mono.just(true));
		when(membership.kindOf(any())).thenReturn(Mono.just(Optional.of(ThrKind.DIRECT)));
		return membership;
	}

	@Test
	void answersRateLimitedAndKeepsTheConnectionWhenMessagesComeTooFast() throws InterruptedException {
		UUID threadId = UUID.randomUUID();
		UUID userId = UUID.randomUUID();
		UUID clientMsgId = UUID.randomUUID();
		RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));
		var provisioning = mock(com.onggijonggi.api.auth.UserIdentityService.class);
		WebSocketSession session = mock(WebSocketSession.class);
		HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
		Principal principal = () -> "chatty-user";
		List<String> sent = new CopyOnWriteArrayList<>();
		CountDownLatch rateLimited = new CountDownLatch(1);
		Sinks.Many<WebSocketMessage> inbound = Sinks.many().unicast().onBackpressureBuffer();

		when(handshakeInfo.getPrincipal()).thenReturn(Mono.just(principal));
		when(session.getHandshakeInfo()).thenReturn(handshakeInfo);
		when(provisioning.resolveOrProvision("chatty-user")).thenReturn(Mono.just(userId));
		stubTextMessages(session);
		// 한도가 1이라 두 번째 발화부터 걸린다. 구독은 발화가 아니라 세지 않는다.
		when(session.send(any())).thenAnswer(invocation -> Flux.from(
				invocation.<org.reactivestreams.Publisher<WebSocketMessage>>getArgument(0))
				.doOnNext(message -> {
					sent.add(message.getPayloadAsText());
					if (message.getPayloadAsText().contains("\"code\":\"RATE_LIMITED\"")) {
						rateLimited.countDown();
					}
				}).then());
		when(session.close(any(CloseStatus.class))).thenReturn(Mono.empty());
		when(session.receive()).thenReturn(inbound.asFlux());

		Mono<Void> completion = handler(registry, provisioning, 1).handle(session).cache();
		completion.subscribe();
		inbound.tryEmitNext(inboundText(WsTestExchange.subscribeFrame(threadId)));
		inbound.tryEmitNext(inboundText(WsTestExchange.chatMessageFrame(threadId, "first message")));
		inbound.tryEmitNext(inboundText(WsTestExchange.chatMessageFrame(threadId, "second message", clientMsgId,
				UUID.randomUUID())));
		assertThat(rateLimited.await(2, TimeUnit.SECONDS)).isTrue();
		inbound.tryEmitComplete();
		completion.block();

		// 초과한 발화에는 RATE_LIMITED가 어느 메시지인지와 함께 돌아간다(이슈 #561).
		assertThat(sent).anyMatch(text -> text.contains("\"code\":\"RATE_LIMITED\"")
				&& text.contains("\"clientMsgId\":\"" + clientMsgId + "\""));
		// 연결은 정상 종료다 — 한도를 넘겼다고 끊지 않는다(이슈 #74). 끊으면 클라이언트가
		// 백오프로 다시 붙어 핸드셰이크 부하로 옮겨갈 뿐이다.
		verify(session, times(1)).close(CloseStatus.NORMAL);
	}

	/**
	* 구독되지 않은 첫 발화는 DIRECT bootstrap 후보다(이슈 #162) — 이 threadId가 이미 COLLAB이거나
	* 남의 것이면 DirectChatTurnService가 404를 던지고, 존재를 드러내지 않으면서 클라이언트의 기존
	* NOT_SUBSCRIBED 재구독 복구를 그대로 태우려고 이 경우도 NOT_SUBSCRIBED로 답한다.
	*/
	@Test
	void answersNotSubscribedWhenDirectBootstrapRejectsAnExistingNonDirectThread() {
		UUID threadId = UUID.randomUUID();
		UUID clientMsgId = UUID.randomUUID();
		RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));
		var provisioning = mock(com.onggijonggi.api.auth.UserIdentityService.class);
		var directChatTurnService = mock(DirectChatTurnService.class);
		WebSocketSession session = mock(WebSocketSession.class);
		HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
		Principal principal = () -> "unsubscribed-user";
		List<String> sent = new CopyOnWriteArrayList<>();

		when(handshakeInfo.getPrincipal()).thenReturn(Mono.just(principal));
		when(session.getHandshakeInfo()).thenReturn(handshakeInfo);
		when(provisioning.resolveOrProvision("unsubscribed-user")).thenReturn(Mono.just(UUID.randomUUID()));
		when(directChatTurnService.prepareOrCreateWithPendingAgentBlocking(any(), any(), any(), anyList(), any(), any()))
				.thenThrow(new org.springframework.web.server.ResponseStatusException(
						org.springframework.http.HttpStatus.NOT_FOUND));
		stubTextMessages(session);
		when(session.receive()).thenReturn(Flux.just(inboundText(WsTestExchange.chatMessageFrame(threadId, "여기요",
				clientMsgId, UUID.randomUUID()))));
		when(session.send(any())).thenAnswer(invocation -> Flux.from(
				invocation.<org.reactivestreams.Publisher<WebSocketMessage>>getArgument(0))
				.doOnNext(message -> sent.add(message.getPayloadAsText())).then());
		when(session.close(any(CloseStatus.class))).thenReturn(Mono.empty());

		handler(registry, provisioning, MESSAGES_PER_WINDOW, directChatTurnService).handle(session).block();

		assertThat(sent).singleElement().asString()
				.contains("\"code\":\"NOT_SUBSCRIBED\"", "\"threadId\":\"" + threadId + "\"",
						"\"clientMsgId\":\"" + clientMsgId + "\"");
	}

	@Test
	void directBootstrapReportsWhyItFailedAndWhichMessageItRefused() {
		assertBootstrapError(new ResponseStatusException(HttpStatus.FORBIDDEN), "FORBIDDEN", true);
		assertBootstrapError(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE), "SERVICE_UNAVAILABLE", true);
		assertBootstrapError(new CannotCreateTransactionException("db down"), "INTERNAL_ERROR", true);
		// 그 id는 이미 다른 내용으로 쓰였다 — 같은 id로는 다시 보내도 받을 수 없어 되돌려 주라고 하지 않는다(이슈 #561).
		assertBootstrapError(new IdempotencyKeyConflictException(), "IDEMPOTENCY_KEY_CONFLICT", false);
	}

	private static void assertBootstrapError(RuntimeException failure, String expectedCode, boolean namesTheMessage) {
		UUID threadId = UUID.randomUUID();
		UUID clientMsgId = UUID.randomUUID();
		RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));
		var provisioning = mock(com.onggijonggi.api.auth.UserIdentityService.class);
		var directChatTurnService = mock(DirectChatTurnService.class);
		WebSocketSession session = mock(WebSocketSession.class);
		HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
		List<String> sent = new CopyOnWriteArrayList<>();

		when(handshakeInfo.getPrincipal()).thenReturn(Mono.just((Principal) () -> "bootstrap-user"));
		when(session.getHandshakeInfo()).thenReturn(handshakeInfo);
		when(provisioning.resolveOrProvision("bootstrap-user")).thenReturn(Mono.just(UUID.randomUUID()));
		when(directChatTurnService.prepareOrCreateWithPendingAgentBlocking(any(), any(), any(), any(), any(), any()))
				.thenThrow(failure);
		stubTextMessages(session);
		when(session.receive()).thenReturn(Flux.just(inboundText(WsTestExchange.chatMessageFrame(threadId, "hello",
				clientMsgId, UUID.randomUUID()))));
		when(session.send(any())).thenAnswer(invocation -> Flux.from(
				invocation.<org.reactivestreams.Publisher<WebSocketMessage>>getArgument(0))
				.doOnNext(message -> sent.add(message.getPayloadAsText())).then());
		when(session.close(any(CloseStatus.class))).thenReturn(Mono.empty());

		handler(registry, provisioning, MESSAGES_PER_WINDOW, directChatTurnService).handle(session).block();

		assertThat(sent).singleElement().asString()
				.contains("\"code\":\"" + expectedCode + "\"", "\"threadId\":\"" + threadId + "\"",
						"\"clientMsgId\":" + (namesTheMessage ? "\"" + clientMsgId + "\"" : "null"))
				.doesNotContain("NOT_SUBSCRIBED");
	}

	/**
	* 이미 있는 1:1 방에서 질문을 저장하지 못하면 보낸 연결에만 어느 메시지인지 알린다(이슈 #569) — 화면이 그것으로 질문을 되돌려 주고
	* 입력창을 푼다. 같은 방의 다른 연결에는 그 질문이 보인 적이 없어 아무것도 보내지 않는다.
	*/
	@Test
	void tellsOnlyTheSenderWhichQuestionCouldNotBeSaved() {
		UUID threadId = UUID.randomUUID();
		UUID clientMsgId = UUID.randomUUID();
		UUID turnId = UUID.randomUUID();
		DirectChatTurnService turns = mock(DirectChatTurnService.class);
		when(turns.prepareExistingWithPendingAgentBlocking(any(), any(), any(), anyList(), any())).thenThrow(databaseDown());
		List<WsFrame> others = new CopyOnWriteArrayList<>();

		List<String> sent = askDirect(threadId, clientMsgId, turnId, turns, mock(ThreadMessageDispatcher.class), true,
				others::add);

		assertThat(sent).singleElement().asString().contains("\"type\":\"error\"", "\"code\":\"INTERNAL_ERROR\"",
				"\"threadId\":\"" + threadId + "\"", "\"traceId\":\"" + turnId + "\"",
				"\"clientMsgId\":\"" + clientMsgId + "\"");
		assertThat(others).isEmpty();
	}

	/**
	* 이미 저장된 질문을 다시 묻다 실패하면 그 오류 앞에 에코가 없다(이슈 #569). 화면은 에코를 받으면 그 질문이 닿은 것으로 보고 이력으로 더
	* 확인하지 않아, 그 사이 연결을 갈아 끼워 오류를 놓치면 답을 계속 기다린다. 구독한 방이든, 새 연결이 구독 없이 보냈든 같다.
	*/
	@Test
	void sendsNoEchoWhenAStoredQuestionCannotBeAskedAgain() {
		for (boolean subscribed : List.of(true, false)) {
			UUID threadId = UUID.randomUUID();
			UUID agentMsgId = UUID.randomUUID();
			DirectChatTurnService.StoredTurn pending = replay(threadId, agentMsgId, MsgStatus.PENDING);

			DirectChatTurnService orphaned = alreadyStored(pending);
			when(orphaned.findAgentMessage(agentMsgId)).thenReturn(Optional.of(Msg.pendingAgent(agentMsgId, threadId, 2L)));
			when(orphaned.recoverOrphanedTurnBlocking(any(), any(), any(), any(), any())).thenThrow(databaseDown());
			assertRefusedWithoutEcho("중단된 답변을 이어 다시 저장", threadId, orphaned, subscribed);

			DirectChatTurnService failed = alreadyStored(pending);
			when(failed.findAgentMessage(agentMsgId)).thenReturn(Optional.of(ended(agentMsgId, threadId, MsgStatus.FAILED)));
			var saving = when(failed.prepareExistingWithPendingAgentBlocking(any(), any(), any(), anyList(), any()));
			(subscribed ? saving.thenReturn(pending) : saving).thenThrow(databaseDown());
			assertRefusedWithoutEcho("실패로 끝난 질문을 다시 저장", threadId, failed, subscribed);

			DirectChatTurnService unreadable = alreadyStored(replay(threadId, agentMsgId, MsgStatus.COMPLETE));
			when(unreadable.findAgentMessage(agentMsgId)).thenThrow(databaseDown());
			assertRefusedWithoutEcho("저장된 답을 읽기", threadId, unreadable, subscribed);
		}
	}

	private static void assertRefusedWithoutEcho(String what, UUID threadId, DirectChatTurnService turns,
			boolean subscribed) {
		UUID clientMsgId = UUID.randomUUID();
		ThreadMessageDispatcher dispatcher = mock(ThreadMessageDispatcher.class);

		List<String> sent = askDirect(threadId, clientMsgId, UUID.randomUUID(), turns, dispatcher, subscribed,
				ignored -> {});

		assertThat(sent).as("%s, 구독=%s", what, subscribed).singleElement().asString().contains("\"type\":\"error\"",
				"\"code\":\"INTERNAL_ERROR\"", "\"clientMsgId\":\"" + clientMsgId + "\"");
		verify(dispatcher, never()).dispatch(any());
	}

	/**
	* 돌려줄 답이 있으면 질문의 에코가 그 답보다 먼저 한 번만 간다(이슈 #569). 방의 방송이 밀려 있어도 같다 — 에코를 방송하면 답이 앞질러
	* 간다. 새 대화는 에코를 봐야 그 방을 구독한 것으로 친다. 같은 방의 다른 연결에는 에코도 가지 않는다 — 갈아 끼운 새 연결이 에코만 받으면
	* 화면은 답을 놓친 줄 모른다.
	*/
	@Test
	void sendsTheEchoOnceBeforeTheAnswerItReturns() {
		for (boolean subscribed : List.of(true, false)) {
			UUID threadId = UUID.randomUUID();
			UUID agentMsgId = UUID.randomUUID();

			DirectChatTurnService complete = alreadyStored(replay(threadId, agentMsgId, MsgStatus.COMPLETE));
			when(complete.findAgentMessage(agentMsgId))
					.thenReturn(Optional.of(ended(agentMsgId, threadId, MsgStatus.COMPLETE)));
			assertEchoThenAnswer("done", threadId, agentMsgId, complete, null, subscribed);

			assertEchoThenAnswer("cancelled", threadId, agentMsgId,
					alreadyStored(replay(threadId, agentMsgId, MsgStatus.CANCELLED)), null, subscribed);

			DirectChatTurnService running = alreadyStored(replay(threadId, agentMsgId, MsgStatus.PENDING));
			assertEchoThenAnswer("streaming", threadId, agentMsgId, running,
					new ThreadMessageDispatcher.LiveAnswer("지금까지", null), subscribed);
			// 끝 프레임은 냈고 저장은 아직이다.
			assertEchoThenAnswer("done", threadId, agentMsgId, running, new ThreadMessageDispatcher.LiveAnswer("끝난 답",
					new ChatAnswerFrame(threadId, agentMsgId, UUID.randomUUID(), "test-model", 2L, "", List.of(), false,
							ChatAnswerStatus.DONE, null, null)), subscribed);
		}
	}

	/** 이미 멈춘 1:1 답변을 다시 돌려줄 때도 저장한 등급이 기밀인지 싣는다. 본 문서의 id는 싣지 않는다. */
	@Test
	void theStoppedAnswerItReturnsSaysWhetherItsStoredGradeIsSecret() {
		UUID document = UUID.randomUUID();
		String normal = "{\"grade\":\"NORMAL\",\"docs\":{\"" + document + "\":\"NORMAL\"}}";
		String secret = "{\"grade\":\"SECRET\",\"docs\":{\"" + document + "\":\"SECRET\"}}";
		for (String grade : Arrays.asList(null, normal, secret)) {
			UUID threadId = UUID.randomUUID();
			UUID agentMsgId = UUID.randomUUID();
			Msg stopped = Msg.pendingAgent(agentMsgId, threadId, 2L);
			stopped.cancel("쓰던 답", null, grade);
			DirectChatTurnService turns = alreadyStored(replay(threadId, agentMsgId, MsgStatus.CANCELLED));
			when(turns.findAgentMessage(agentMsgId)).thenReturn(Optional.of(stopped));

			List<String> sent = askDirect(threadId, UUID.randomUUID(), UUID.randomUUID(), turns, mock(ThreadMessageDispatcher.class), true,
					ignored -> {});

			assertThat(sent).filteredOn(frame -> frame.contains("\"type\":\"chat.answer\"")).as("%s", grade).singleElement().asString()
					.contains("\"status\":\"cancelled\"", "\"citations\":[]", "\"stoppedSecret\":" + secret.equals(grade))
					.doesNotContain(document.toString());
		}
	}

	private static void assertEchoThenAnswer(String status, UUID threadId, UUID agentMsgId, DirectChatTurnService turns,
			ThreadMessageDispatcher.LiveAnswer live, boolean subscribed) {
		UUID clientMsgId = UUID.randomUUID();
		ThreadMessageDispatcher dispatcher = mock(ThreadMessageDispatcher.class);
		when(dispatcher.liveAnswer(threadId, agentMsgId)).thenReturn(Optional.ofNullable(live));
		List<WsFrame> others = new CopyOnWriteArrayList<>();

		List<String> sent = askDirect(threadId, clientMsgId, UUID.randomUUID(), turns, dispatcher, subscribed, frame -> {
			others.add(frame);
			try {
				Thread.sleep(100);
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
			}
		});

		assertThat(others).as("%s, 구독=%s, 다른 연결", status, subscribed).isEmpty();
		assertThat(sent).as("%s, 구독=%s", status, subscribed).satisfiesExactly(
				echo -> assertThat(echo).contains("\"type\":\"chat.message\"", "\"clientMsgId\":\"" + clientMsgId + "\"",
						"\"content\":\"질문\""),
				answer -> assertThat(answer).contains("\"type\":\"chat.answer\"", "\"msgId\":\"" + agentMsgId + "\"",
						"\"status\":\"" + status + "\""));
	}

	/**
	* 1:1 질문 하나를 보내고, 그 응답과 방에 밀린 방송까지 다 나간 뒤 이 연결이 받은 것을 돌려준다(구독 완료와 pong은 뺀다). other는 같은
	* 방에 먼저 들어와 있는 다른 연결이 방송을 받는 자리다.
	*/
	private static List<String> askDirect(UUID threadId, UUID clientMsgId, UUID turnId, DirectChatTurnService turns,
			ThreadMessageDispatcher dispatcher, boolean subscribed, Consumer<WsFrame> other) {
		AtomicReference<RoomSessionRegistry> room = new AtomicReference<>();
		String question = WsTestExchange.chatMessageFrame(threadId, "질문", clientMsgId, turnId);
		String ping = "{\"type\":\"ping\"}";
		return runFrames(admittingDirectOwner(), ignored -> {}, mock(MsgFileService.class), mock(MsgAskService.class),
				mock(MsgHandoffService.class), turns, registry -> {
					room.set(registry);
					registry.join(threadId, UUID.randomUUID(), new PresenceParticipant("collab-member", "나"), false).frames()
							.subscribe(other);
					return dispatcher;
				}, Flux.concat(subscribed ? Flux.just(WsTestExchange.subscribeFrame(threadId), question, ping)
						: Flux.just(question, ping), Flux.never()),
				frames -> seen("\"type\":\"pong\"").test(frames) && room.get().idle(threadId))
				.stream().filter(frame -> !frame.contains("\"type\":\"room.subscribed\"")
						&& !frame.contains("\"type\":\"pong\"")).toList();
	}

	/**
	* 질문을 저장하는 사이 연결이 끊겨도 저장이 끝나면 dispatcher에 넘긴다(이슈 #573). 넘기지 않으면 답변이 PENDING에 머문다.
	*/
	@Test
	void handsOverAQuestionWhoseConnectionDropsWhileItIsBeingSaved() {
		assertHandedOverAfterDropping(true, (threadId, saving) -> {
			DirectChatTurnService turns = mock(DirectChatTurnService.class);
			when(turns.prepareExistingWithPendingAgentBlocking(any(), any(), any(), anyList(), any())).thenAnswer(saving);
			return turns;
		});
	}

	/** 첫 질문이 방을 만드는 새 대화도 같다(이슈 #573). 구독할 연결은 없지만 질문은 넘긴다. */
	@Test
	void handsOverTheFirstQuestionWhoseConnectionDropsWhileItIsBeingSaved() {
		assertHandedOverAfterDropping(false, (threadId, saving) -> {
			DirectChatTurnService turns = mock(DirectChatTurnService.class);
			when(turns.prepareOrCreateWithPendingAgentBlocking(any(), any(), any(), anyList(), any(), any()))
					.thenAnswer(saving);
			return turns;
		});
	}

	/** 고아로 보이던 답변이 그 사이 실패해 다시 묻는 저장도 같다(이슈 #573). */
	@Test
	void handsOverAFailedQuestionAskedAgainWhoseConnectionDropsWhileItIsBeingSaved() {
		assertHandedOverAfterDropping(true, (threadId, saving) -> {
			UUID agentMsgId = UUID.randomUUID();
			DirectChatTurnService turns = mock(DirectChatTurnService.class);
			when(turns.prepareExistingWithPendingAgentBlocking(any(), any(), any(), anyList(), any()))
					.thenReturn(replay(threadId, agentMsgId, MsgStatus.PENDING)).thenAnswer(saving);
			when(turns.findAgentMessage(agentMsgId)).thenReturn(Optional.of(ended(agentMsgId, threadId, MsgStatus.FAILED)));
			return turns;
		});
	}

	/** 고아를 복구해 다시 묻는 저장도 같다(이슈 #573). */
	@Test
	void handsOverARecoveredQuestionWhoseConnectionDropsWhileItIsBeingSaved() {
		assertHandedOverAfterDropping(true, (threadId, saving) -> {
			UUID agentMsgId = UUID.randomUUID();
			DirectChatTurnService turns = pendingReplay(threadId, agentMsgId);
			when(turns.findAgentMessage(agentMsgId)).thenReturn(Optional.of(Msg.pendingAgent(agentMsgId, threadId, 2L)));
			when(turns.recoverOrphanedTurnBlocking(any(), any(), any(), any(), any())).thenAnswer(saving);
			return turns;
		});
	}

	private static void assertHandedOverAfterDropping(boolean subscribed,
			BiFunction<UUID, Answer<DirectChatTurnService.StoredTurn>, DirectChatTurnService> turnsSaving) {
		UUID threadId = UUID.randomUUID();
		DirectChatTurnService.StoredTurn stored = freshTurn(threadId);
		ThreadMessageDispatcher dispatcher = mock(ThreadMessageDispatcher.class);

		dropWhileSaving(threadId, subscribed, stored, dispatcher, turnsSaving);

		ArgumentCaptor<ChatMessageCommand> dispatched = ArgumentCaptor.forClass(ChatMessageCommand.class);
		verify(dispatcher, timeout(2000)).dispatch(dispatched.capture());
		assertThat(dispatched.getValue().reservedTurn().agentMsgId()).isEqualTo(stored.agentMessageId());
	}

	/** 새로 저장한 것이 없으면 끊긴 연결은 그대로 끝난다(이슈 #573). 답변이 메모리에 없는 PENDING이어도 고아로 보고 복구하지 않는다. */
	@Test
	void justFinishesWhenTheConnectionDroppedAndNothingNewWasSaved() {
		for (boolean subscribed : List.of(true, false)) {
			UUID threadId = UUID.randomUUID();
			ThreadMessageDispatcher dispatcher = mock(ThreadMessageDispatcher.class);

			DirectChatTurnService turns = dropWhileSaving(threadId, subscribed,
					replay(threadId, UUID.randomUUID(), MsgStatus.PENDING), dispatcher, (ignored, saving) -> {
						DirectChatTurnService slow = mock(DirectChatTurnService.class);
						when(slow.prepareExistingWithPendingAgentBlocking(any(), any(), any(), anyList(), any()))
								.thenAnswer(saving);
						when(slow.prepareOrCreateWithPendingAgentBlocking(any(), any(), any(), anyList(), any(), any()))
								.thenAnswer(saving);
						return slow;
					});

			// 고아인지 다시 보는 1초가 지나도록 본다.
			verify(turns, after(1500).never()).recoverOrphanedTurnBlocking(any(), any(), any(), any(), any());
			verify(dispatcher, never()).dispatch(any());
		}
	}

	/** 1:1 질문을 보내고, 저장하는 사이 연결을 끊은 뒤에 저장을 끝낸다. 저장은 연결이 끊겨도 멈추지 않는 DB처럼 인터럽트를 받지 않는다. */
	private static DirectChatTurnService dropWhileSaving(UUID threadId, boolean subscribed,
			DirectChatTurnService.StoredTurn stored, ThreadMessageDispatcher dispatcher,
			BiFunction<UUID, Answer<DirectChatTurnService.StoredTurn>, DirectChatTurnService> turnsSaving) {
		AtomicBoolean saving = new AtomicBoolean();
		Semaphore committed = new Semaphore(0);
		AtomicReference<RoomSessionRegistry> room = new AtomicReference<>();
		DirectChatTurnService turns = turnsSaving.apply(threadId, invocation -> {
			saving.set(true);
			committed.acquireUninterruptibly();
			return stored;
		});
		String question = WsTestExchange.chatMessageFrame(threadId, "질문");
		runFrames(admittingDirectOwner(), ignored -> {}, mock(MsgFileService.class), mock(MsgAskService.class),
				mock(MsgHandoffService.class), turns, registry -> {
					room.set(registry);
					return dispatcher;
				}, Flux.concat(subscribed ? Flux.just(WsTestExchange.subscribeFrame(threadId), question)
						: Flux.just(question), Flux.never()), ignored -> saving.get());
		assertThat(saving).isTrue();
		assertThat(room.get().hasRoom(threadId)).isFalse();
		verify(dispatcher, never()).dispatch(any());

		committed.release();
		return turns;
	}

	/**
	* 저장한 질문을 넘기다 예외가 나면 그 답변을 닫고 어느 메시지인지 알린다(이슈 #573). 닫지 못해도 알린다. 이미 있는 방이든 새 대화든 같다.
	*/
	@Test
	void closesTheAnswerAndNamesTheQuestionWhenItCannotBeHandedOver() {
		for (boolean subscribed : List.of(true, false)) {
			for (boolean closable : List.of(true, false)) {
				UUID threadId = UUID.randomUUID();
				UUID clientMsgId = UUID.randomUUID();
				DirectChatTurnService.StoredTurn stored = freshTurn(threadId);
				DirectChatTurnService turns = alreadyStored(stored);
				if (!closable) {
					doThrow(databaseDown()).when(turns).failIfPendingBlocking(any());
				}
				ThreadMessageDispatcher dispatcher = mock(ThreadMessageDispatcher.class);
				when(dispatcher.dispatch(any())).thenThrow(new IllegalStateException("queue failure"));

				List<String> sent = askDirect(threadId, clientMsgId, UUID.randomUUID(), turns, dispatcher, subscribed,
						ignored -> {});

				assertThat(sent).as("구독=%s, 닫힘=%s", subscribed, closable).singleElement().asString().contains(
						"\"type\":\"error\"", "\"code\":\"INTERNAL_ERROR\"", "\"clientMsgId\":\"" + clientMsgId + "\"");
				verify(turns, times(1)).failIfPendingBlocking(stored.agentMessageId());
			}
		}
	}

	/** 대기열이 가득 차 거절되면 dispatcher가 스스로 닫는다 — 여기서 또 닫지 않는다(이슈 #573). */
	@Test
	void doesNotCloseTheAnswerTheDispatcherAlreadyRefused() {
		UUID threadId = UUID.randomUUID();
		UUID clientMsgId = UUID.randomUUID();
		DirectChatTurnService turns = alreadyStored(freshTurn(threadId));
		ThreadMessageDispatcher dispatcher = mock(ThreadMessageDispatcher.class);
		when(dispatcher.dispatch(any())).thenReturn(Optional.of(new ErrorFrame(threadId, "RATE_LIMITED",
				"이 방의 메시지 대기열이 가득 찼습니다.", "trace", clientMsgId.toString())));

		List<String> sent = askDirect(threadId, clientMsgId, UUID.randomUUID(), turns, dispatcher, true, ignored -> {});

		assertThat(sent).singleElement().asString().contains("\"code\":\"RATE_LIMITED\"",
				"\"clientMsgId\":\"" + clientMsgId + "\"");
		verify(turns, never()).failIfPendingBlocking(any());
	}

	/** 잠긴 1:1이면 저장이 거절되고, 어느 메시지인지와 함께 알린다(이슈 #573). 새 연결이 구독 없이 보냈어도 같다. */
	@Test
	void namesTheQuestionRefusedByALockedDirectRoom() {
		for (boolean subscribed : List.of(true, false)) {
			UUID threadId = UUID.randomUUID();
			UUID clientMsgId = UUID.randomUUID();
			DirectChatTurnService turns = mock(DirectChatTurnService.class);
			when(turns.prepareExistingWithPendingAgentBlocking(any(), any(), any(), anyList(), any()))
					.thenThrow(new ThreadLockedException());
			when(turns.prepareOrCreateWithPendingAgentBlocking(any(), any(), any(), anyList(), any(), any()))
					.thenThrow(new ThreadLockedException());
			ThreadMessageDispatcher dispatcher = mock(ThreadMessageDispatcher.class);

			List<String> sent = askDirect(threadId, clientMsgId, UUID.randomUUID(), turns, dispatcher, subscribed,
					ignored -> {});

			assertThat(sent).as("구독=%s", subscribed).singleElement().asString().contains("\"code\":\"THREAD_LOCKED\"",
					"\"clientMsgId\":\"" + clientMsgId + "\"");
			verify(dispatcher, never()).dispatch(any());
		}
	}

	/** 같은 id로 이미 저장된 1:1 질문. 구독한 방의 발화든 새 연결의 첫 발화든 이 결과를 받는다. */
	private static DirectChatTurnService alreadyStored(DirectChatTurnService.StoredTurn stored) {
		DirectChatTurnService turns = mock(DirectChatTurnService.class);
		when(turns.prepareExistingWithPendingAgentBlocking(any(), any(), any(), anyList(), any())).thenReturn(stored);
		when(turns.prepareOrCreateWithPendingAgentBlocking(any(), any(), any(), anyList(), any(), any()))
				.thenReturn(stored);
		return turns;
	}

	private static RuntimeException databaseDown() {
		return new CannotCreateTransactionException("db down");
	}

	/**
	* 재시도(이슈 #233)가 이미 COMPLETE인 턴을 가리키면(활성 턴도 없다 — 이 테스트의 dispatcher는
	* 방금 만들어져 아무 턴도 진행 중이지 않다) 저장된 최종 답변을 이 커넥션에만 DONE 상태
	* ChatAnswerFrame으로 돌려주고, 새 LLM 호출이나 dispatcher 큐 진입은 없다.
	*/
	@Test
	void replaysTheFinalAnswerWhenTheStoredTurnIsAlreadyComplete() throws Exception {
		UUID threadId = UUID.randomUUID();
		UUID userId = UUID.randomUUID();
		UUID humanMsgId = UUID.randomUUID();
		UUID agentMsgId = UUID.randomUUID();
		RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));
		var provisioning = mock(com.onggijonggi.api.auth.UserIdentityService.class);
		var directChatTurnService = mock(DirectChatTurnService.class);
		ThreadMembershipService membership = mock(ThreadMembershipService.class);
		when(membership.isActiveParticipant(any(), any())).thenReturn(Mono.just(true));
		when(membership.kindOf(any())).thenReturn(Mono.just(Optional.of(ThrKind.DIRECT)));
		when(membership.isActiveDirectOwner(any(), any())).thenReturn(Mono.just(true));
		when(membership.canUseDirect(any(), any(), any())).thenReturn(Mono.just(true));
		when(membership.isOpenForWriting(any())).thenReturn(Mono.just(true));
		when(directChatTurnService.prepareExistingWithPendingAgentBlocking(eq(threadId), any(), any(), anyList(), any()))
				.thenReturn(new DirectChatTurnService.StoredTurn(humanMsgId, 0L, agentMsgId, threadId, 1L, true,
						MsgStatus.COMPLETE));
		com.onggijonggi.common.chat.domain.Msg agentMsg = com.onggijonggi.common.chat.domain.Msg
				.pendingAgent(agentMsgId, threadId, 1L);
		agentMsg.complete("이전에 이미 완료된 답변");
		org.springframework.test.util.ReflectionTestUtils.setField(agentMsg, "pylJson", "{\"webNotice\":\"not_searched\"}");
		when(directChatTurnService.findAgentMessage(agentMsgId)).thenReturn(Optional.of(agentMsg));
		WebSocketSession session = mock(WebSocketSession.class);
		HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
		Principal principal = () -> "direct-user";
		List<String> sent = new CopyOnWriteArrayList<>();

		when(handshakeInfo.getPrincipal()).thenReturn(Mono.just(principal));
		when(session.getHandshakeInfo()).thenReturn(handshakeInfo);
		when(provisioning.resolveOrProvision("direct-user")).thenReturn(Mono.just(userId));
		stubTextMessages(session);
		when(session.receive()).thenReturn(sendThenCloseAfterSeeing(sent, "\"type\":\"chat.answer\"",
				inboundText(WsTestExchange.subscribeFrame(threadId)),
				inboundText(WsTestExchange.chatMessageFrame(threadId, "안녕"))));
		when(session.send(any())).thenAnswer(invocation -> Flux.from(
				invocation.<org.reactivestreams.Publisher<WebSocketMessage>>getArgument(0))
				.doOnNext(message -> sent.add(message.getPayloadAsText())).then());
		when(session.close(any(CloseStatus.class))).thenReturn(Mono.empty());

		LlmChatStreamService llm = mock(LlmChatStreamService.class);
		when(llm.streamChat(any())).thenReturn(Flux.never());
		ThreadMessageDispatcher dispatcher = new ThreadMessageDispatcher(registry, llm,
				mock(MsgPersistenceService.class), noOpDocumentSearch(), new ObjectMapper(), "test-model",
				Duration.ofSeconds(120), 20, 20, Schedulers.parallel());
		ThreadWebSocketHandler handler = new ThreadWebSocketHandler(new JsonMapper(), registry, dispatcher,
				new CollabAuthorizationRevoker(registry, dispatcher),
				provisioning, membership, directChatTurnService, noRanks(), mock(MsgFileService.class), mock(MsgAskService.class), mock(MsgHandoffService.class), Clock.systemUTC(), WINDOW_SECONDS,
				MESSAGES_PER_WINDOW);

		handler.handle(session).block();

		assertThat(sent).anyMatch(frame -> frame.contains("\"type\":\"chat.answer\"")
				&& frame.contains("\"status\":\"done\"") && frame.contains("이전에 이미 완료된 답변")
				&& frame.contains("\"msgId\":\"" + agentMsgId + "\"")
				&& frame.contains("\"askedMsgId\":\"" + humanMsgId + "\"")
				&& frame.contains("\"webNotice\":\"not_searched\""));
		assertThat(sent).anyMatch(frame -> frame.contains("\"type\":\"chat.message\"")
				&& frame.contains("\"msgId\":\"" + humanMsgId + "\""));
		verify(llm, never()).streamChat(any());
	}

	/**
	* 답하지 못한 질문은 저장된 첨부와 이번 요청이 고른 모델로 다시 묻는다(이슈 #572). 옛 화면은 다시 보낼 때 첨부를 싣지 않고, 질문이 최근
	* 문맥 밖이면 이 첨부로만 파일을 읽는다. 구독한 방이든, 새 연결이 구독 없이 보냈든 같다.
	*/
	@Test
	void asksAQuestionAgainWithItsStoredFileAndTheModelOfThisRequest() {
		for (boolean subscribed : List.of(true, false)) {
			UUID threadId = UUID.randomUUID();
			UUID humanMsgId = UUID.randomUUID();
			UUID agentMsgId = UUID.randomUUID();
			MsgFile file = new MsgFile(UUID.randomUUID(), UUID.randomUUID(), "규정.txt", "연차는 사흘 전에 신청한다.");
			DirectChatTurnService.StoredTurn again = new DirectChatTurnService.StoredTurn(humanMsgId, 1L, agentMsgId, threadId,
					5L, false, MsgStatus.PENDING, Instant.now(), Instant.now(), List.of(file));
			DirectChatTurnService turns = mock(DirectChatTurnService.class);
			when(turns.prepareExistingWithPendingAgentBlocking(eq(threadId), any(), eq("질문"), anyList(), any()))
					.thenReturn(again);
			when(turns.prepareOrCreateWithPendingAgentBlocking(eq(threadId), any(), eq("질문"), anyList(), any(), any()))
					.thenReturn(again);
			LlmChatStreamService llm = answering("새 답");
			String question = "{\"type\":\"chat.message\",\"threadId\":\"" + threadId + "\",\"content\":\"질문\","
					+ "\"clientMsgId\":\"client-1\",\"turnId\":\"" + UUID.randomUUID() + "\",\"model\":\"picked-model\"}";

			List<String> sent = runDirect(turns, llm, seen("\"status\":\"done\""), subscribed
					? List.of(WsTestExchange.subscribeFrame(threadId), question) : List.of(question));

			ArgumentCaptor<ChatStreamRequest> asked = ArgumentCaptor.forClass(ChatStreamRequest.class);
			verify(llm).streamChat(asked.capture());
			assertThat(asked.getValue().modelId()).isEqualTo("picked-model");
			assertThat(asked.getValue().messages()).anyMatch(message -> message.content().contains("연차는 사흘 전에 신청한다."));
			assertThat(errors(sent)).isEmpty();
			assertThat(echoes(sent)).singleElement().asString().contains(humanMsgId.toString(), "규정.txt");
			assertThat(sent).filteredOn(frame -> frame.contains("\"type\":\"chat.answer\"")).isNotEmpty()
					.allMatch(frame -> frame.contains("\"msgId\":\"" + agentMsgId + "\"")
							&& frame.contains("\"askedMsgId\":\"" + humanMsgId + "\""));
		}
	}

	/**
	* 새 DIRECT 방 동시 생성 경합(이슈 #162, §2.1) — 첫 시도가 PK 충돌로 실패하면
	* `prepareExistingWithPendingAgentBlocking`으로 재조회해 이어쓴다. 재조회까지 성공하면
	* bootstrap이 정상 완료돼 발화가 방송된다.
	*/
	@Test
	void retriesBootstrapWithExistingThreadAfterCreateIdCollision() throws Exception {
		UUID threadId = UUID.randomUUID();
		UUID userId = UUID.randomUUID();
		RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));
		var provisioning = mock(com.onggijonggi.api.auth.UserIdentityService.class);
		var directChatTurnService = mock(DirectChatTurnService.class);
		when(directChatTurnService.prepareOrCreateWithPendingAgentBlocking(any(), any(), any(), anyList(), any(), any()))
				.thenThrow(new org.springframework.dao.DataIntegrityViolationException("duplicate"));
		when(directChatTurnService.prepareExistingWithPendingAgentBlocking(eq(threadId), any(), any(), anyList(), any()))
				.thenReturn(new DirectChatTurnService.StoredTurn(UUID.randomUUID(), 0L, UUID.randomUUID(), threadId,
						1L, false, MsgStatus.PENDING));
		WebSocketSession session = mock(WebSocketSession.class);
		HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
		Principal principal = () -> "collision-user";

		when(handshakeInfo.getPrincipal()).thenReturn(Mono.just(principal));
		when(session.getHandshakeInfo()).thenReturn(handshakeInfo);
		when(provisioning.resolveOrProvision("collision-user")).thenReturn(Mono.just(userId));
		stubTextMessages(session);
		when(session.receive()).thenReturn(Flux.just(inboundText(WsTestExchange.chatMessageFrame(threadId, "안녕"))));
		when(session.send(any())).thenAnswer(invocation -> Flux.from(invocation.getArgument(0)).then());
		when(session.close(any(CloseStatus.class))).thenReturn(Mono.empty());

		UUID observerId = UUID.randomUUID();
		RoomSessionRegistry.RoomMembership observer =
				registry.join(threadId, observerId, new PresenceParticipant("observer", "관찰자"));
		CountDownLatch messageBroadcast = new CountDownLatch(1);
		var observerSubscription = observer.frames().subscribe(frame -> {
			if (frame instanceof ChatMessageFrame chatMessage && "안녕".equals(chatMessage.content())) {
				messageBroadcast.countDown();
			}
		});

		ThreadWebSocketHandler handler = handler(registry, provisioning, MESSAGES_PER_WINDOW, directChatTurnService);

		try {
			handler.handle(session).block();

			assertThat(messageBroadcast.await(1, TimeUnit.SECONDS)).isTrue();
			verify(directChatTurnService).prepareExistingWithPendingAgentBlocking(eq(threadId), eq(userId),
					eq("안녕"), anyList(), any());
		} finally {
			observerSubscription.dispose();
			registry.leave(threadId, observerId, new PresenceParticipant("observer", "관찰자"));
		}
	}

	/**
	* bootstrap이 성공하면 그 연결을 presence 없는 경로로 자동 구독한다(이슈 #162, §2.2) — 같은
	* 방의 다른 구독자는 이 연결의 발화를 받지만 presence.join은 전혀 받지 않는다.
	*/
	@Test
	void bootstrapSubscribesWithoutPresenceOnSuccess() throws Exception {
		UUID threadId = UUID.randomUUID();
		UUID userId = UUID.randomUUID();
		RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));
		var provisioning = mock(com.onggijonggi.api.auth.UserIdentityService.class);
		var directChatTurnService = mock(DirectChatTurnService.class);
		when(directChatTurnService.prepareOrCreateWithPendingAgentBlocking(eq(threadId), eq(userId), eq("안녕"),
				anyList(), any(), any())).thenReturn(new DirectChatTurnService.StoredTurn(UUID.randomUUID(), 0L,
				UUID.randomUUID(), threadId, 1L, false, MsgStatus.PENDING));
		WebSocketSession session = mock(WebSocketSession.class);
		HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
		Principal principal = () -> "bootstrap-user";

		when(handshakeInfo.getPrincipal()).thenReturn(Mono.just(principal));
		when(session.getHandshakeInfo()).thenReturn(handshakeInfo);
		when(provisioning.resolveOrProvision("bootstrap-user")).thenReturn(Mono.just(userId));
		stubTextMessages(session);
		when(session.receive()).thenReturn(Flux.just(inboundText(WsTestExchange.chatMessageFrame(threadId, "안녕"))));
		when(session.send(any())).thenAnswer(invocation -> Flux.from(invocation.getArgument(0)).then());
		when(session.close(any(CloseStatus.class))).thenReturn(Mono.empty());

		UUID observerId = UUID.randomUUID();
		// 방 상태(presenceEnabled)는 최초 생성자가 정하고 이후 join은 덮어쓰지 않는다
		// (RoomSessionRegistry.join) — 이 관찰자도 같은 DIRECT 방의 다른 탭이라고 보고
		// bootstrap과 똑같이 presence 없는 경로로 들어가야 방이 처음부터 올바른 상태로 만들어진다.
		RoomSessionRegistry.RoomMembership observer = registry.join(threadId, observerId,
				new PresenceParticipant("observer", "관찰자"), false);
		CountDownLatch messageBroadcast = new CountDownLatch(1);
		AtomicInteger presenceJoins = new AtomicInteger();
		var observerSubscription = observer.frames().subscribe(frame -> {
			if (frame instanceof ChatMessageFrame chatMessage && "안녕".equals(chatMessage.content())) {
				messageBroadcast.countDown();
			}
			if (frame instanceof PresenceJoinFrame) {
				presenceJoins.incrementAndGet();
			}
		});

		ThreadWebSocketHandler handler = handler(registry, provisioning, MESSAGES_PER_WINDOW, directChatTurnService);

		try {
			// 프레임 스트림이 가끔 안 끝나는 타이밍이 있어 무기한 block()이면 CI를 30분 멈춘다(#376) —
			// 끝나야 정상인 스트림이 안 끝나는 것 자체가 테스트 실패 신호이니 짧게 끊는다.
			handler.handle(session).block(Duration.ofSeconds(5));

			// 자동 구독이 실제로 걸렸다는 것은 방금 붙은 이 연결의 발화가 기존 구독자(observer)에게
			// broadcastIfCurrent로 도달한다는 것으로 확인한다 — 구독이 안 됐다면 generation이 안 맞아
			// 방송 자체가 무시된다.
			assertThat(messageBroadcast.await(1, TimeUnit.SECONDS)).isTrue();
			assertThat(presenceJoins.get()).isZero();
		} finally {
			observerSubscription.dispose();
			registry.leave(threadId, observerId, new PresenceParticipant("observer", "관찰자"));
		}
	}

	@Test
	void reconnectingToAnExistingDirectRoomSubscribesWithoutPresence() {
		UUID threadId = UUID.randomUUID();
		UUID userId = UUID.randomUUID();
		RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));
		var provisioning = mock(com.onggijonggi.api.auth.UserIdentityService.class);
		ThreadMembershipService membership = admittingDirectOwner();
		WebSocketSession session = mock(WebSocketSession.class);
		HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
		List<String> sent = new CopyOnWriteArrayList<>();

		when(handshakeInfo.getPrincipal()).thenReturn(Mono.just((Principal) () -> "direct-owner"));
		when(session.getHandshakeInfo()).thenReturn(handshakeInfo);
		when(provisioning.resolveOrProvision("direct-owner")).thenReturn(Mono.just(userId));
		stubTextMessages(session);
		when(session.receive()).thenReturn(Flux.just(inboundText(WsTestExchange.subscribeFrame(threadId))));
		when(session.send(any())).thenAnswer(invocation -> Flux.from(
				invocation.<org.reactivestreams.Publisher<WebSocketMessage>>getArgument(0))
				.doOnNext(message -> sent.add(message.getPayloadAsText())).then());
		when(session.close(any(CloseStatus.class))).thenReturn(Mono.empty());
		LlmChatStreamService llm = mock(LlmChatStreamService.class);
		when(llm.streamChat(any())).thenReturn(Flux.never());
		ThreadMessageDispatcher dispatcher = new ThreadMessageDispatcher(registry, llm,
				mock(MsgPersistenceService.class), noOpDocumentSearch(), new ObjectMapper(), "test-model",
				Duration.ofSeconds(120), 20, 20, Schedulers.parallel());
		ThreadWebSocketHandler handler = new ThreadWebSocketHandler(new JsonMapper(), registry, dispatcher,
				new CollabAuthorizationRevoker(registry, dispatcher),
				provisioning, membership, mock(DirectChatTurnService.class), noRanks(), mock(MsgFileService.class), mock(MsgAskService.class), mock(MsgHandoffService.class), Clock.systemUTC(), WINDOW_SECONDS,
				MESSAGES_PER_WINDOW);

		handler.handle(session).block();

		assertThat(sent).noneMatch(frame -> frame.contains("\"type\":\"presence."));
		// 스냅샷 대신 구독 완료를 알린다 — 선제 토큰 갱신이 새 소켓의 구독 완료를 이것으로 안다(이슈 #382).
		assertThat(sent).containsExactly(
				"{\"type\":\"room.subscribed\",\"threadId\":\"" + threadId + "\"}");
	}

	@Test
	void rejectsDirectBootstrapWithoutClientIdsBeforePersisting() {
		UUID threadId = UUID.randomUUID();
		RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));
		var provisioning = mock(com.onggijonggi.api.auth.UserIdentityService.class);
		var directChatTurnService = mock(DirectChatTurnService.class);
		WebSocketSession session = mock(WebSocketSession.class);
		HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
		List<String> sent = new CopyOnWriteArrayList<>();

		when(handshakeInfo.getPrincipal()).thenReturn(Mono.just((Principal) () -> "draft-owner"));
		when(session.getHandshakeInfo()).thenReturn(handshakeInfo);
		when(provisioning.resolveOrProvision("draft-owner")).thenReturn(Mono.just(UUID.randomUUID()));
		stubTextMessages(session);
		when(session.receive()).thenReturn(Flux.just(inboundText("{\"type\":\"chat.message\",\"threadId\":\""
				+ threadId + "\",\"content\":\"hello\"}")));
		when(session.send(any())).thenAnswer(invocation -> Flux.from(
				invocation.<org.reactivestreams.Publisher<WebSocketMessage>>getArgument(0))
				.doOnNext(message -> sent.add(message.getPayloadAsText())).then());
		when(session.close(any(CloseStatus.class))).thenReturn(Mono.empty());

		handler(registry, provisioning, MESSAGES_PER_WINDOW, directChatTurnService).handle(session).block();

		assertThat(sent).singleElement().asString().contains("\"code\":\"MALFORMED_REQUEST\"");
		verify(directChatTurnService, never()).prepareOrCreateWithPendingAgentBlocking(any(), any(), any(), anyList(),
				any(), any());
	}

	/** 참가자라도 그 협업방의 워크스페이스를 못 보면 구독을 FORBIDDEN으로 거절하고 커넥션은 둔다. */
	@Test
	void refusesCollabSubscriptionWhenTheWorkspaceIsNotVisible() {
		UUID threadId = UUID.randomUUID();
		ThreadMembershipService membership = admittingMembership();
		when(membership.canEnterWorkspace(any(), any())).thenReturn(Mono.just(false));

		List<String> sent = runFrames(membership, WsTestExchange.subscribeFrame(threadId));

		assertThat(sent).singleElement().asString().contains("\"code\":\"FORBIDDEN\"", threadId.toString());
	}

	/** 구독한 뒤에 워크스페이스를 못 보게 되면(인사이동 등) 다음 발화부터 막는다 — 참가자 재확인과 같은 자리다. */
	@Test
	void refusesCollabMessageWhenTheWorkspaceBecameInvisibleAfterSubscribing() {
		UUID threadId = UUID.randomUUID();
		UUID clientMsgId = UUID.randomUUID();
		ThreadMembershipService membership = admittingMembership();
		when(membership.canEnterWorkspace(any(), any())).thenReturn(Mono.just(true), Mono.just(false));

		List<String> sent = runFrames(membership, WsTestExchange.subscribeFrame(threadId),
				WsTestExchange.chatMessageFrame(threadId, "hello", clientMsgId, UUID.randomUUID()));

		assertThat(sent).anyMatch(frame -> frame.contains("\"code\":\"FORBIDDEN\"")
				&& frame.contains("메시지를 보낼 권한이 없습니다")
				&& frame.contains("\"clientMsgId\":\"" + clientMsgId + "\""));
		assertThat(sent).noneMatch(frame -> frame.contains("\"type\":\"chat.message\""));
	}

	@Test
	void refusesCollabSubscriptionRevokedAfterTheWorkspaceCheckStarted() {
		UUID threadId = UUID.randomUUID();
		ThreadMembershipService membership = admittingMembership();
		List<String> sent = runFrames(membership, revoker ->
				when(membership.canEnterWorkspace(any(), any())).thenReturn(Mono.fromSupplier(() -> {
					revoker.revoke("collab-member");
					return true;
				})), WsTestExchange.subscribeFrame(threadId));

		assertThat(sent).anyMatch(frame -> frame.contains("\"code\":\"FORBIDDEN\""));
		assertThat(sent).noneMatch(frame -> frame.contains("presence.snapshot"));
	}

	@Test
	void refusesCollabMessageRevokedAfterTheWorkspaceCheckStarted() {
		UUID threadId = UUID.randomUUID();
		UUID clientMsgId = UUID.randomUUID();
		ThreadMembershipService membership = admittingMembership();
		List<String> sent = runFrames(membership, revoker ->
				when(membership.canEnterWorkspace(any(), any())).thenReturn(Mono.just(true),
						Mono.fromSupplier(() -> {
							revoker.revoke("collab-member");
							return true;
						})), WsTestExchange.subscribeFrame(threadId),
				WsTestExchange.chatMessageFrame(threadId, "hello", clientMsgId, UUID.randomUUID()));

		assertThat(sent).anyMatch(frame -> frame.contains("\"code\":\"FORBIDDEN\"")
				&& frame.contains("\"clientMsgId\":\"" + clientMsgId + "\""));
		assertThat(sent).noneMatch(frame -> frame.contains("\"type\":\"chat.message\""));
	}

	/** 확인을 마친 앞 답변이 방의 에코에 실린다. 어긋나면 오류 없이 참조만 비고 메시지는 올라간다(이슈 #547). */
	@Test
	void carriesACheckedHandoffAndDropsAnUnusableOne() {
		UUID threadId = UUID.randomUUID();
		Msg answer = Msg.completedAgent(UUID.randomUUID(), threadId, 1, "재무 답");
		UUID unusable = UUID.randomUUID();
		MsgHandoffService handoffs = mock(MsgHandoffService.class);
		when(handoffs.resolveBlocking(threadId, answer.getId()))
				.thenReturn(new Handoff(new HandoffRef(answer.getId(), Agent.FIN), answer, null));

		List<String> sent = runHandoffFrames(admittingMembership(), ignored -> {}, handoffs,
				frames -> echoes(frames).size() == 2, WsTestExchange.subscribeFrame(threadId),
				handoffFrame(threadId, "이어서", "client-1", answer.getId()), handoffFrame(threadId, "그냥", "client-2", unusable));

		assertThat(errors(sent)).isEmpty();
		assertThat(echoes(sent)).hasSize(2);
		assertThat(echoes(sent).get(0)).contains("이어서", "\"handoff\":{\"msgId\":\"" + answer.getId() + "\",\"agent\":\"fin\"}");
		assertThat(echoes(sent).get(1)).contains("그냥", "\"handoff\":null");
		verify(handoffs).resolveBlocking(threadId, unusable);
	}

	/** 앞 답변을 확인하는 사이 방이 잠기거나 권한이 회수되면 메시지는 올라가지 않고, 되돌려 줄 수 있게 거절된다(이슈 #547). */
	@Test
	void refusesAHandoffWhenTheRoomClosesWhileTheAnswerIsBeingChecked() {
		java.util.concurrent.atomic.AtomicBoolean open = new java.util.concurrent.atomic.AtomicBoolean(true);
		ThreadMembershipService locking = admittingMembership();
		when(locking.isOpenForWriting(any())).thenAnswer(invocation -> Mono.just(open.get()));
		assertHandoffRefused("THREAD_LOCKED", locking, revoker -> open.set(false));

		assertHandoffRefused("FORBIDDEN", admittingMembership(), revoker -> revoker.revoke("collab-member"));
	}

	private static void assertHandoffRefused(String code, ThreadMembershipService membership,
			Consumer<CollabAuthorizationRevoker> meanwhile) {
		UUID threadId = UUID.randomUUID();
		MsgHandoffService handoffs = mock(MsgHandoffService.class);

		List<String> sent = runHandoffFrames(membership, revoker ->
				when(handoffs.resolveBlocking(any(), any())).thenAnswer(invocation -> {
					meanwhile.accept(revoker);
					return null;
				}), handoffs, seen("\"clientMsgId\":\"client-1\""), WsTestExchange.subscribeFrame(threadId),
				handoffFrame(threadId, "이어서", "client-1", UUID.randomUUID()));

		assertThat(errors(sent)).as(code).anyMatch(frame -> frame.contains("\"code\":\"" + code + "\"")
				&& frame.contains("\"clientMsgId\":\"client-1\""));
		assertThat(echoes(sent)).as(code).isEmpty();
	}

	/** 앞 답변을 읽다 DB 오류가 나면 메시지를 되돌려 주고 연결은 유지한다(이슈 #547). */
	@Test
	void returnsTheMessageWhenTheHandoffCannotBeChecked() {
		UUID threadId = UUID.randomUUID();
		MsgHandoffService handoffs = mock(MsgHandoffService.class);
		when(handoffs.resolveBlocking(any(), any())).thenThrow(new CannotCreateTransactionException("db down"));

		List<String> sent = runHandoffFrames(admittingMembership(), ignored -> {}, handoffs, seen("\"type\":\"pong\""),
				WsTestExchange.subscribeFrame(threadId), handoffFrame(threadId, "이어서", "client-1", UUID.randomUUID()),
				"{\"type\":\"ping\"}");

		assertThat(errors(sent)).singleElement().asString()
				.contains("\"code\":\"INTERNAL_ERROR\"", "\"clientMsgId\":\"client-1\"");
		assertThat(echoes(sent)).isEmpty();
		assertThat(sent).anyMatch(frame -> frame.contains("\"type\":\"pong\""));
	}

	/** 이어받은 답변이 없는 메시지와 1:1은 확인하러 DB에 가지 않는다(이슈 #547). */
	@Test
	void looksUpAHandoffOnlyForCollabMessagesThatCarryOne() {
		UUID threadId = UUID.randomUUID();
		MsgHandoffService handoffs = mock(MsgHandoffService.class);

		List<String> plain = runHandoffFrames(admittingMembership(), ignored -> {}, handoffs, frames -> !echoes(frames).isEmpty(),
				WsTestExchange.subscribeFrame(threadId), WsTestExchange.chatMessageFrame(threadId, "그냥"));
		assertThat(echoes(plain)).hasSize(1);

		DirectChatTurnService turns = mock(DirectChatTurnService.class);
		when(turns.prepareExistingWithPendingAgentBlocking(eq(threadId), any(), eq("질문"), anyList(), any()))
				.thenReturn(new DirectChatTurnService.StoredTurn(UUID.randomUUID(), 1L, UUID.randomUUID(), threadId, 2L, false,
						MsgStatus.PENDING));
		List<String> direct = runFrames(admittingDirectOwner(), ignored -> {}, mock(MsgFileService.class),
				mock(MsgAskService.class), handoffs, turns, ignored -> {},
				Flux.concat(Flux.just(WsTestExchange.subscribeFrame(threadId),
						handoffFrame(threadId, "질문", "client-1", UUID.randomUUID())), Flux.never()),
				frames -> !echoes(frames).isEmpty());
		assertThat(echoes(direct)).singleElement().asString().contains("\"handoff\":null");
		verify(handoffs, never()).resolveBlocking(any(), any());
	}

	/** 앞 답변을 이어받겠다고 올린 발화 한 장(이슈 #547). */
	private static String handoffFrame(UUID threadId, String content, String clientMsgId, UUID handoffMsgId) {
		return "{\"type\":\"chat.message\",\"threadId\":\"" + threadId + "\",\"content\":\"" + content
				+ "\",\"clientMsgId\":\"" + clientMsgId + "\",\"turnId\":\"" + UUID.randomUUID() + "\",\"handoffMsgId\":\""
				+ handoffMsgId + "\"}";
	}

	private static List<String> runHandoffFrames(ThreadMembershipService membership,
			Consumer<CollabAuthorizationRevoker> configure, MsgHandoffService handoffs,
			java.util.function.Predicate<List<String>> done, String... frames) {
		return runFrames(membership, configure, mock(MsgFileService.class), mock(MsgAskService.class), handoffs,
				mock(DirectChatTurnService.class), ignored -> {}, Flux.concat(Flux.fromArray(frames), Flux.never()), done);
	}

	/** 남이 올렸거나 이미 보낸 첨부를 실으면 그 발화만 거절하고 방송하지 않는다. */
	@Test
	void refusesAMessageCarryingAnAttachmentTheSenderCannotUse() {
		UUID threadId = UUID.randomUUID();
		UUID fileId = UUID.randomUUID();
		UUID clientMsgId = UUID.randomUUID();
		MsgFileService msgFileService = mock(MsgFileService.class);
		when(msgFileService.resolveForMessageBlocking(any(), eq(List.of(fileId)), any()))
				.thenThrow(new MsgFileRejectedException(org.springframework.http.HttpStatus.BAD_REQUEST,
						"INVALID_ATTACHMENT", "첨부 파일을 찾을 수 없습니다. 다시 올려 주세요."));

		List<String> sent = runFrames(admittingMembership(), msgFileService, WsTestExchange.subscribeFrame(threadId),
				"{\"type\":\"chat.message\",\"threadId\":\"" + threadId + "\",\"content\":\"요약해줘\","
						+ "\"clientMsgId\":\"" + clientMsgId + "\",\"attachmentIds\":[\"" + fileId + "\"]}");

		assertThat(sent).anyMatch(frame -> frame.contains("\"code\":\"INVALID_ATTACHMENT\"")
				&& frame.contains(threadId.toString()) && frame.contains("\"clientMsgId\":\"" + clientMsgId + "\""));
		assertThat(sent).noneMatch(frame -> frame.contains("\"type\":\"chat.message\""));
	}

	/** 첨부가 있으면 본문이 비어도 발화로 받고, 방송에는 파일 이름만 싣는다. */
	@Test
	void acceptsAnAttachmentOnlyMessageAndBroadcastsTheFileName() {
		UUID threadId = UUID.randomUUID();
		MsgFile file = new MsgFile(UUID.randomUUID(), UUID.randomUUID(), "규정.pdf", "추출한 본문은 방송에 안 실린다");
		MsgFileService msgFileService = mock(MsgFileService.class);
		when(msgFileService.resolveForMessageBlocking(any(), eq(List.of(file.getId())), any())).thenReturn(List.of(file));

		List<String> sent = runFramesUntil(admittingMembership(), msgFileService,
				frames -> frames.stream().anyMatch(frame -> frame.contains("\"type\":\"chat.message\"")),
				WsTestExchange.subscribeFrame(threadId),
				"{\"type\":\"chat.message\",\"threadId\":\"" + threadId + "\",\"content\":\"\","
						+ "\"attachmentIds\":[\"" + file.getId() + "\"]}");

		assertThat(sent).anyMatch(frame -> frame.contains("\"type\":\"chat.message\"")
				&& frame.contains("\"fileName\":\"규정.pdf\"") && frame.contains(file.getId().toString()));
		assertThat(sent).noneMatch(frame -> frame.contains("추출한 본문"));
		assertThat(sent).noneMatch(frame -> frame.contains("MALFORMED_REQUEST"));
	}

	/**
	* 첨부를 확인하다 DB 오류가 나면 어느 메시지인지 보낸 사람에게 알리고, 연결은 유지한다(이슈 #561). 여기서 놓치면 인바운드
	* 처리가 끝나 다른 방까지 함께 끊긴다 — 뒤이은 발화가 방에 보이는 것으로 확인한다.
	*/
	@Test
	void answersInternalErrorAndKeepsTheConnectionWhenTheAttachmentCheckFails() {
		UUID threadId = UUID.randomUUID();
		UUID clientMsgId = UUID.randomUUID();

		List<String> sent = runFramesUntil(admittingMembership(), unreachableFiles(), seen("\"type\":\"chat.message\""),
				WsTestExchange.subscribeFrame(threadId),
				attachmentMessageFrame(threadId, "요약해줘", clientMsgId, UUID.randomUUID()),
				WsTestExchange.chatMessageFrame(threadId, "다음 말"));

		assertThat(errors(sent)).singleElement().asString().contains("\"code\":\"INTERNAL_ERROR\"",
				"\"threadId\":\"" + threadId + "\"", "\"clientMsgId\":\"" + clientMsgId + "\"");
		assertThat(sent).filteredOn(frame -> frame.contains("\"type\":\"chat.message\"")).singleElement().asString()
				.contains("다음 말");
	}

	/** 1:1도 같다 — 이미 있는 방과, 첫 발화가 방을 만드는 새 대화(구독하지 않은 방) 모두(이슈 #561). */
	@Test
	void keepsTheConnectionWhenTheAttachmentCheckFailsInADirectRoom() {
		UUID threadId = UUID.randomUUID();
		UUID clientMsgId = UUID.randomUUID();
		String message = attachmentMessageFrame(threadId, "요약해줘", clientMsgId, UUID.randomUUID());
		String ping = "{\"type\":\"ping\"}";

		for (List<String> frames : List.of(List.of(WsTestExchange.subscribeFrame(threadId), message, ping),
				List.of(message, ping))) {
			List<String> sent = runFramesUntil(admittingDirectOwner(), unreachableFiles(), seen("\"type\":\"pong\""),
					frames.toArray(String[]::new));

			assertThat(errors(sent)).singleElement().asString().contains("\"code\":\"INTERNAL_ERROR\"",
					"\"threadId\":\"" + threadId + "\"", "\"clientMsgId\":\"" + clientMsgId + "\"");
			assertThat(sent).anyMatch(frame -> frame.contains("\"type\":\"pong\""));
		}
	}

	/**
	* 첨부를 실은 메시지를 다시 보내면 앞의 에코를 돌려준다(이슈 #564). 첨부는 앞의 메시지에 이미 붙어 있어, 확인부터 하면 쓸 수 없는
	* 첨부라고 거절된다.
	*/
	@Test
	void returnsTheFirstEchoForAnAttachmentMessageSentAgain() {
		UUID threadId = UUID.randomUUID();
		UUID clientMsgId = UUID.randomUUID();
		MsgFile file = new MsgFile(UUID.randomUUID(), UUID.randomUUID(), "규정.pdf", "본문");
		MsgFileService msgFileService = mock(MsgFileService.class);
		when(msgFileService.resolveForMessageBlocking(any(), eq(List.of(file.getId())), eq(clientMsgId.toString())))
				.thenReturn(List.of(file))
				.thenThrow(new MsgFileRejectedException(org.springframework.http.HttpStatus.BAD_REQUEST,
						"INVALID_ATTACHMENT", "첨부 파일을 찾을 수 없습니다. 다시 올려 주세요."));
		String message = "{\"type\":\"chat.message\",\"threadId\":\"" + threadId + "\",\"content\":\"요약해줘\","
				+ "\"clientMsgId\":\"" + clientMsgId + "\",\"attachmentIds\":[\"" + file.getId() + "\"]}";
		reactor.core.publisher.Sinks.Many<String> frames = reactor.core.publisher.Sinks.many().unicast()
				.onBackpressureBuffer();
		AtomicBoolean again = new AtomicBoolean();
		frames.tryEmitNext(WsTestExchange.subscribeFrame(threadId));
		frames.tryEmitNext(message);

		List<String> sent = runFrames(admittingMembership(), ignored -> {}, msgFileService, frames.asFlux(), seenSoFar -> {
			List<String> echoes = seenSoFar.stream().filter(frame -> frame.contains("\"type\":\"chat.message\"")).toList();
			// 첫 에코를 본 뒤에 다시 보낸다.
			if (echoes.size() == 1 && again.compareAndSet(false, true)) {
				frames.tryEmitNext(message);
			}
			return echoes.size() >= 2 || !errors(seenSoFar).isEmpty();
		});

		assertThat(errors(sent)).isEmpty();
		List<String> echoes = sent.stream().filter(frame -> frame.contains("\"type\":\"chat.message\"")).toList();
		assertThat(echoes.get(1)).isEqualTo(echoes.get(0)).contains("\"fileName\":\"규정.pdf\"");
	}

	/**
	* 앞의 것이 대기열에 있는 동안 첨부를 실어 다시 보냈는데, 첨부를 확인하는 사이 앞의 것이 올라가 첨부를 가져갔다. 쓸 수 없는
	* 첨부라고 거절하면 이미 보인 메시지를 다시 올리게 된다(이슈 #564).
	*/
	@Test
	void returnsTheEchoWhenTheFirstMessageTookTheAttachmentWhileItWasChecked() {
		UUID threadId = UUID.randomUUID();
		UUID clientMsgId = UUID.randomUUID();
		AtomicReference<ThreadMessageDispatcher> dispatcher = new AtomicReference<>();
		MsgFileService msgFileService = mock(MsgFileService.class);
		when(msgFileService.resolveForMessageBlocking(any(), any(), any())).thenAnswer(invocation -> {
			dispatcher.get().dispatch(new ChatMessageCommand(threadId, ThrKind.COLLAB, UUID.randomUUID(), "collab-member",
					"나", "요약해줘", List.of(), null, null, clientMsgId.toString(), null, UUID.randomUUID(), "앞의-것", null));
			awaitTrue(() -> dispatcher.get().shownMessage(threadId, "collab-member", clientMsgId.toString()).isPresent());
			throw new MsgFileRejectedException(org.springframework.http.HttpStatus.BAD_REQUEST, "INVALID_ATTACHMENT",
					"첨부 파일을 찾을 수 없습니다. 다시 올려 주세요.");
		});

		List<String> sent = runFrames(admittingMembership(), ignored -> {}, msgFileService, mock(MsgAskService.class),
				mock(DirectChatTurnService.class), dispatcher::set,
				Flux.concat(Flux.just(WsTestExchange.subscribeFrame(threadId),
						attachmentMessageFrame(threadId, "요약해줘", clientMsgId, UUID.randomUUID())), Flux.never()),
				seenSoFar -> echoes(seenSoFar).size() >= 2 || !errors(seenSoFar).isEmpty());

		assertThat(errors(sent)).isEmpty();
		// 앞의 것의 방송과, 다시 보낸 것에 돌려준 에코다. 같은 메시지라 화면에는 한 번 보인다.
		assertThat(echoes(sent)).hasSize(2);
		assertThat(echoes(sent).get(1)).isEqualTo(echoes(sent).get(0));
	}

	/** 방을 떠난 연결은 다시 보내도 앞의 에코를 받지 않는다 — 말할 수 없는 방이다(이슈 #564). */
	@Test
	void doesNotReturnTheFirstEchoToAConnectionThatLeftTheRoom() {
		UUID threadId = UUID.randomUUID();
		String message = "{\"type\":\"chat.message\",\"threadId\":\"" + threadId + "\",\"content\":\"한 말\","
				+ "\"clientMsgId\":\"" + UUID.randomUUID() + "\"}";
		reactor.core.publisher.Sinks.Many<String> frames = reactor.core.publisher.Sinks.many().unicast()
				.onBackpressureBuffer();
		AtomicBoolean again = new AtomicBoolean();
		frames.tryEmitNext(WsTestExchange.subscribeFrame(threadId));
		frames.tryEmitNext(message);

		List<String> sent = runFrames(admittingMembership(), ignored -> {}, mock(MsgFileService.class), frames.asFlux(),
				seenSoFar -> {
					if (seen("\"type\":\"chat.message\"").test(seenSoFar) && again.compareAndSet(false, true)) {
						frames.tryEmitNext("{\"type\":\"room.unsubscribe\",\"threadId\":\"" + threadId + "\"}");
						frames.tryEmitNext(message);
					}
					return !errors(seenSoFar).isEmpty();
				});

		assertThat(errors(sent)).singleElement().asString().contains("MALFORMED_REQUEST");
		assertThat(sent).filteredOn(frame -> frame.contains("\"type\":\"chat.message\"")).hasSize(1);
	}

	/**
	* 같은 id를 다른 방의 질문과 함께 써 저장이 부딪히면, 한 번 더 확인해 이미 쓰인 id라고 거절한다(이슈 #564). 같은 방의 같은 질문은 방에서
	* 줄을 서므로 부딪히지 않는다(DirectChatTurnPostgresTest).
	*/
	@Test
	void rejectsTheIdWhenItsSaveCollidesWithAnotherRoom() {
		UUID threadId = UUID.randomUUID();
		UUID clientMsgId = UUID.randomUUID();
		DirectChatTurnService turns = mock(DirectChatTurnService.class);
		when(turns.prepareExistingWithPendingAgentBlocking(eq(threadId), any(), eq("질문"), anyList(),
				eq(clientMsgId.toString())))
				.thenThrow(new org.springframework.dao.DataIntegrityViolationException("ux_msg_idm_key_user_key"))
				.thenThrow(new IdempotencyKeyConflictException());

		List<String> sent = runFrames(admittingDirectOwner(), ignored -> {}, mock(MsgFileService.class),
				mock(MsgAskService.class), turns,
				Flux.concat(Flux.just(WsTestExchange.subscribeFrame(threadId),
						"{\"type\":\"chat.message\",\"threadId\":\"" + threadId + "\",\"content\":\"질문\","
								+ "\"clientMsgId\":\"" + clientMsgId + "\",\"turnId\":\"" + UUID.randomUUID() + "\"}"),
						Flux.never()),
				seen("\"type\":\"error\""));

		assertThat(errors(sent)).singleElement().asString().contains("IDEMPOTENCY_KEY_CONFLICT");
	}

	/**
	* 다시 보낸 1:1 질문의 답변이 PENDING인데 메모리에 없어도 바로 고아로 보지 않는다(이슈 #564). 앞의 연결로 온 같은 질문이
	* dispatcher에 들어가기 직전이거나, 답이 막 끝나 저장하는 중일 수 있다. 바로 복구하면 살아 있는 답변을 실패로 닫고 같은 질문에 또
	* 답한다.
	*/
	@Test
	void answersFromTheLatestStateWhenATurnThatLookedOrphanedWasNot() {
		UUID threadId = UUID.randomUUID();
		UUID agentMsgId = UUID.randomUUID();
		Msg finished = Msg.pendingAgent(agentMsgId, threadId, 2L);
		finished.complete("끝난 답");
		DirectChatTurnService saving = pendingReplay(threadId, agentMsgId);
		when(saving.findAgentMessage(agentMsgId)).thenReturn(Optional.of(finished));

		List<String> saved = runDirectReplay(threadId, saving, ignored -> {}, seen("\"type\":\"chat.answer\""));

		assertThat(errors(saved)).isEmpty();
		assertThat(saved).filteredOn(frame -> frame.contains("\"type\":\"chat.answer\"")).singleElement().asString()
				.contains(agentMsgId.toString(), "\"status\":\"done\"", "끝난 답");
		assertThat(echoes(saved)).hasSize(1);
		verify(saving, never()).recoverOrphanedTurnBlocking(any(), any(), any(), any(), any());

		DirectChatTurnService starting = pendingReplay(threadId, agentMsgId);
		AtomicReference<ThreadMessageDispatcher> dispatcher = new AtomicReference<>();
		when(starting.findAgentMessage(agentMsgId)).thenAnswer(invocation -> {
			dispatcher.get().dispatch(new ChatMessageCommand(threadId, ThrKind.DIRECT, UUID.randomUUID(), "collab-member",
					"나", "질문", List.of(), null, null, "앞의-id", UUID.randomUUID(), UUID.randomUUID(), "앞의-것",
					new ChatMessageCommand.ReservedTurn(UUID.randomUUID(), 1L, agentMsgId, 2L, Instant.now(),
							Instant.now())));
			return Optional.of(Msg.pendingAgent(agentMsgId, threadId, 2L));
		});

		List<String> live = runDirectReplay(threadId, starting, dispatcher::set, seen("\"type\":\"chat.answer\""));

		assertThat(errors(live)).isEmpty();
		assertThat(live).filteredOn(frame -> frame.contains("\"type\":\"chat.answer\"")).singleElement().asString()
				.contains(agentMsgId.toString(), "\"status\":\"streaming\"");
		verify(starting, never()).recoverOrphanedTurnBlocking(any(), any(), any(), any(), any());
	}

	/** 다시 봐도 그대로면 고아다 — 한 번만 복구해 같은 질문을 다시 묻는다(이슈 #233·#572). 에코는 다시 묻는 턴의 방송 하나뿐이다(이슈 #569). */
	@Test
	void recoversATurnThatIsStillOrphanedAfterLookingAgain() {
		UUID threadId = UUID.randomUUID();
		UUID agentMsgId = UUID.randomUUID();
		DirectChatTurnService turns = pendingReplay(threadId, agentMsgId);
		DirectChatTurnService.StoredTurn fresh = freshTurn(threadId);
		when(turns.findAgentMessage(agentMsgId)).thenReturn(Optional.of(Msg.pendingAgent(agentMsgId, threadId, 2L)));
		when(turns.recoverOrphanedTurnBlocking(eq(threadId), any(), eq("질문"), any(), eq(agentMsgId))).thenReturn(fresh);

		List<String> sent = runDirect(turns, answering("새 답"), seen("\"status\":\"done\""), questionFrames(threadId));

		assertThat(errors(sent)).isEmpty();
		assertThat(sent).anyMatch(frame -> frame.contains("\"status\":\"done\"") && frame.contains("새 답")
				&& frame.contains(fresh.agentMessageId().toString()));
		assertThat(echoes(sent)).singleElement().asString().contains(fresh.humanMessageId().toString());
		verify(turns, times(1)).recoverOrphanedTurnBlocking(any(), any(), any(), any(), any());
	}

	/** 다시 본 답변이 그 사이 실패했거나 거절됐으면, 그 결과를 돌려주지 않고 다시 묻는다(이슈 #572). */
	@Test
	void asksAgainWhenTheTurnThatLookedOrphanedEndedWithoutAnAnswer() {
		for (MsgStatus status : List.of(MsgStatus.FAILED, MsgStatus.DENIED)) {
			UUID threadId = UUID.randomUUID();
			UUID agentMsgId = UUID.randomUUID();
			DirectChatTurnService.StoredTurn fresh = freshTurn(threadId);
			DirectChatTurnService turns = pendingReplay(threadId, agentMsgId, fresh);
			when(turns.findAgentMessage(agentMsgId)).thenReturn(Optional.of(ended(agentMsgId, threadId, status)));

			List<String> sent = runDirect(turns, answering("새 답"), seen("\"status\":\"done\""), questionFrames(threadId));

			assertThat(errors(sent)).as("%s", status).isEmpty();
			assertThat(sent).as("%s", status).noneMatch(frame -> frame.contains("\"msgId\":\"" + agentMsgId + "\""));
			assertThat(sent).as("%s", status).anyMatch(frame -> frame.contains("\"status\":\"done\"")
					&& frame.contains(fresh.agentMessageId().toString()));
			assertThat(echoes(sent)).as("%s", status).singleElement().asString().contains(fresh.humanMessageId().toString());
			verify(turns, never()).recoverOrphanedTurnBlocking(any(), any(), any(), any(), any());
		}
	}

	/** 답이 막 실패해 아직 저장되는 중이면 메모리에 실패한 끝 프레임이 남아 있다. 그것을 돌려주지 않고 저장된 뒤에 다시 묻는다(이슈 #572). */
	@Test
	void asksAgainWhenTheAnswerHasJustFailedAndIsStillBeingSaved() {
		UUID threadId = UUID.randomUUID();
		UUID agentMsgId = UUID.randomUUID();
		DirectChatTurnService.StoredTurn fresh = freshTurn(threadId);
		DirectChatTurnService turns = pendingReplay(threadId, agentMsgId, fresh);
		when(turns.findAgentMessage(agentMsgId)).thenReturn(Optional.of(ended(agentMsgId, threadId, MsgStatus.FAILED)));
		ThreadMessageDispatcher dispatcher = mock(ThreadMessageDispatcher.class);
		when(dispatcher.liveAnswer(threadId, agentMsgId)).thenReturn(Optional.of(new ThreadMessageDispatcher.LiveAnswer("",
				new ChatAnswerFrame(threadId, agentMsgId, UUID.randomUUID(), "test-model", 2L, "", List.of(), false,
						ChatAnswerStatus.FAILED, null, null))));
		AtomicReference<ChatMessageCommand> dispatched = new AtomicReference<>();
		when(dispatcher.dispatch(any())).thenAnswer(invocation -> {
			dispatched.set(invocation.getArgument(0));
			return Optional.empty();
		});

		List<String> sent = runFrames(admittingDirectOwner(), ignored -> {}, mock(MsgFileService.class),
				mock(MsgAskService.class), mock(MsgHandoffService.class), turns, registry -> dispatcher,
				Flux.concat(Flux.fromIterable(questionFrames(threadId)), Flux.never()), ignored -> dispatched.get() != null);

		assertThat(dispatched.get()).isNotNull();
		assertThat(dispatched.get().reservedTurn().agentMsgId()).isEqualTo(fresh.agentMessageId());
		assertThat(errors(sent)).isEmpty();
		assertThat(sent).noneMatch(frame -> frame.contains("\"type\":\"chat.answer\""));
	}

	/**
	* 복구하려는데 다른 탭이 먼저 다시 물었다(이슈 #572). 그 답변은 막 저장돼 아직 dispatcher에 들어가지 않았을 수 있으므로 또 고아로 보고
	* 닫지 않고, 처음부터 다시 본다.
	*/
	@Test
	void followsTheAnswerAnotherTabAskedForInsteadOfClosingIt() {
		UUID threadId = UUID.randomUUID();
		UUID orphanedMsgId = UUID.randomUUID();
		UUID othersMsgId = UUID.randomUUID();
		DirectChatTurnService turns = pendingReplay(threadId, orphanedMsgId);
		when(turns.findAgentMessage(orphanedMsgId)).thenReturn(Optional.of(Msg.pendingAgent(orphanedMsgId, threadId, 2L)));
		when(turns.recoverOrphanedTurnBlocking(any(), any(), any(), any(), any()))
				.thenReturn(replay(threadId, othersMsgId, MsgStatus.PENDING));
		when(turns.findAgentMessage(othersMsgId)).thenReturn(Optional.of(ended(othersMsgId, threadId, MsgStatus.COMPLETE)));

		List<String> sent = runDirect(turns, answering("새 답"), seen("\"type\":\"chat.answer\""), questionFrames(threadId));

		assertThat(errors(sent)).isEmpty();
		assertThat(sent).filteredOn(frame -> frame.contains("\"type\":\"chat.answer\"")).singleElement().asString()
				.contains(othersMsgId.toString(), "\"status\":\"done\"");
		assertThat(echoes(sent)).hasSize(1);
		verify(turns, times(1)).recoverOrphanedTurnBlocking(any(), any(), any(), any(), any());
	}

	/**
	* 다시 물을 때마다 다른 요청이 먼저 묻고 실패하는 일이 이어지면 두 번까지만 되돌아가고 어느 메시지인지 알린다(이슈 #572). 그 오류 앞에도
	* 에코가 없다(이슈 #569).
	*/
	@Test
	void stopsAskingAgainAfterTwoMoreTries() {
		UUID threadId = UUID.randomUUID();
		DirectChatTurnService turns = alreadyStored(replay(threadId, UUID.randomUUID(), MsgStatus.FAILED));

		assertRefusedWithoutEcho("두 번 다시 저장", threadId, turns, true);

		verify(turns, times(3)).prepareExistingWithPendingAgentBlocking(any(), any(), any(), anyList(), any());
	}

	/** 같은 id로 이미 저장된, 답변이 아직 PENDING인 1:1 질문. */
	private static DirectChatTurnService pendingReplay(UUID threadId, UUID agentMsgId) {
		DirectChatTurnService turns = mock(DirectChatTurnService.class);
		when(turns.prepareExistingWithPendingAgentBlocking(eq(threadId), any(), eq("질문"), anyList(), any()))
				.thenReturn(replay(threadId, agentMsgId, MsgStatus.PENDING));
		return turns;
	}

	/** 한 번 더 저장하려 하면 next를 돌려준다. */
	private static DirectChatTurnService pendingReplay(UUID threadId, UUID agentMsgId, DirectChatTurnService.StoredTurn next) {
		DirectChatTurnService turns = mock(DirectChatTurnService.class);
		when(turns.prepareExistingWithPendingAgentBlocking(eq(threadId), any(), eq("질문"), anyList(), any()))
				.thenReturn(replay(threadId, agentMsgId, MsgStatus.PENDING), next);
		return turns;
	}

	private static DirectChatTurnService.StoredTurn replay(UUID threadId, UUID agentMsgId, MsgStatus status) {
		return new DirectChatTurnService.StoredTurn(UUID.randomUUID(), 1L, agentMsgId, threadId, 2L, true, status);
	}

	/** 다시 물어 새로 만든 답변 자리. */
	private static DirectChatTurnService.StoredTurn freshTurn(UUID threadId) {
		return new DirectChatTurnService.StoredTurn(UUID.randomUUID(), 1L, UUID.randomUUID(), threadId, 4L, false,
				MsgStatus.PENDING);
	}

	private static Msg ended(UUID agentMsgId, UUID threadId, MsgStatus status) {
		Msg msg = Msg.pendingAgent(agentMsgId, threadId, 2L);
		if (status == MsgStatus.COMPLETE) {
			msg.complete("끝난 답");
		} else {
			msg.fail(status);
		}
		return msg;
	}

	private static LlmChatStreamService answering(String answer) {
		LlmChatStreamService llm = mock(LlmChatStreamService.class);
		when(llm.streamChat(any())).thenReturn(Flux.just(answer));
		return llm;
	}

	private static List<String> questionFrames(UUID threadId) {
		return List.of(WsTestExchange.subscribeFrame(threadId), WsTestExchange.chatMessageFrame(threadId, "질문"));
	}

	private static List<String> runDirect(DirectChatTurnService turns, LlmChatStreamService llm,
			java.util.function.Predicate<List<String>> done, List<String> frames) {
		return runFrames(admittingDirectOwner(), ignored -> {}, mock(MsgFileService.class), mock(MsgAskService.class),
				mock(MsgHandoffService.class), turns, llm, ignored -> {}, Flux.concat(Flux.fromIterable(frames), Flux.never()),
				done);
	}

	private static List<String> runDirectReplay(UUID threadId, DirectChatTurnService turns,
			Consumer<ThreadMessageDispatcher> onDispatcher, java.util.function.Predicate<List<String>> done) {
		return runFrames(admittingDirectOwner(), ignored -> {}, mock(MsgFileService.class), mock(MsgAskService.class), turns,
				onDispatcher, Flux.concat(Flux.just(WsTestExchange.subscribeFrame(threadId),
						WsTestExchange.chatMessageFrame(threadId, "질문")), Flux.never()), done);
	}

	/** 첨부가 없으면 첨부를 확인하러 DB에 가지 않는다 — 확인이 트랜잭션이라 빈 목록이어도 DB 연결을 얻는다(이슈 #561). */
	@Test
	void doesNotCheckAttachmentsWhenAMessageHasNone() {
		UUID threadId = UUID.randomUUID();
		MsgFileService msgFileService = unreachableFiles();

		List<String> sent = runFramesUntil(admittingMembership(), msgFileService, seen("\"type\":\"chat.message\""),
				WsTestExchange.subscribeFrame(threadId), WsTestExchange.chatMessageFrame(threadId, "첨부 없는 말"));

		assertThat(sent).anyMatch(frame -> frame.contains("첨부 없는 말"));
		verify(msgFileService, never()).resolveForMessageBlocking(any(), any(), any());
	}

	/** 처리하지 못한 메시지는 어느 방의 어떤 요청인지 로그에 남긴다. 내용은 남기지 않는다(이슈 #561). */
	@Test
	@ExtendWith(OutputCaptureExtension.class)
	void logsWhichMessageFailedWithoutItsContent(CapturedOutput output) {
		UUID threadId = UUID.randomUUID();
		UUID turnId = UUID.randomUUID();

		runFramesUntil(admittingMembership(), unreachableFiles(), seen("\"type\":\"error\""),
				WsTestExchange.subscribeFrame(threadId),
				attachmentMessageFrame(threadId, "남기면 안 되는 내용", UUID.randomUUID(), turnId));

		assertThat(output.getAll().lines()).anyMatch(line -> line.contains("ERROR")
				&& line.contains("threadId=" + threadId) && line.contains("traceId=" + turnId)
				&& line.contains("attachments=1"));
		assertThat(output.getAll()).contains("CannotCreateTransactionException").doesNotContain("남기면 안 되는 내용");
	}

	/** 받아들이기 전에 거절하면 어느 메시지인지(clientMsgId) 함께 알린다 — 화면이 내용을 되돌려 준다(이슈 #561). */
	@Test
	void namesTheMessageItRefuses() {
		ThreadMembershipService left = admittingMembership();
		when(left.isActiveParticipant(any(), any())).thenReturn(Mono.just(true), Mono.just(false));
		assertRefusalNamesTheMessage(left, "FORBIDDEN");

		ThreadMembershipService roomGone = admittingMembership();
		when(roomGone.kindOf(any())).thenReturn(Mono.just(Optional.of(ThrKind.COLLAB)), Mono.just(Optional.empty()));
		assertRefusalNamesTheMessage(roomGone, "FORBIDDEN");

		ThreadMembershipService notOwner = admittingDirectOwner();
		when(notOwner.canUseDirect(any(), any(), any())).thenReturn(Mono.just(true), Mono.just(false));
		assertRefusalNamesTheMessage(notOwner, "FORBIDDEN");

		ThreadMembershipService databaseDown = admittingMembership();
		when(databaseDown.kindOf(any())).thenReturn(Mono.just(Optional.of(ThrKind.COLLAB)),
				Mono.error(new CannotCreateTransactionException("db down")));
		assertRefusalNamesTheMessage(databaseDown, "INTERNAL_ERROR");

		ThreadMembershipService locked = admittingMembership();
		when(locked.isOpenForWriting(any())).thenReturn(Mono.just(false));
		assertRefusalNamesTheMessage(locked, "THREAD_LOCKED");
	}

	private static void assertRefusalNamesTheMessage(ThreadMembershipService membership, String code) {
		UUID threadId = UUID.randomUUID();
		UUID clientMsgId = UUID.randomUUID();

		List<String> sent = runFrames(membership, WsTestExchange.subscribeFrame(threadId),
				WsTestExchange.chatMessageFrame(threadId, "hello", clientMsgId, UUID.randomUUID()));

		assertThat(errors(sent)).singleElement().asString()
				.contains("\"code\":\"" + code + "\"", "\"clientMsgId\":\"" + clientMsgId + "\"");
	}

	/** 방 대기열에 넣다 예외가 나도 어느 메시지인지 알린다(이슈 #561). */
	@Test
	void namesTheMessageThatCouldNotBeQueued() {
		UUID threadId = UUID.randomUUID();
		UUID clientMsgId = UUID.randomUUID();
		ThreadMessageDispatcher dispatcher = mock(ThreadMessageDispatcher.class);
		when(dispatcher.dispatch(any())).thenThrow(new IllegalStateException("queue failure"));

		List<String> sent = connect(new RoomSessionRegistry(Duration.ofMillis(50)), dispatcher, "collab-member",
				Flux.concat(Flux.just(WsTestExchange.subscribeFrame(threadId),
						WsTestExchange.chatMessageFrame(threadId, "hello", clientMsgId, UUID.randomUUID())), Flux.never()),
				seen("\"type\":\"error\""));

		assertThat(errors(sent)).singleElement().asString()
				.contains("\"code\":\"INTERNAL_ERROR\"", "\"clientMsgId\":\"" + clientMsgId + "\"");
	}

	/**
	* AI를 부르기만 하고 물은 말이 없는 메시지는 방에 그대로 보인다 — 오류에 clientMsgId를 실으면 화면이 "보내지 못했다"며
	* 되돌려 줘 같은 말을 두 번 올리게 된다(이슈 #561).
	*/
	@Test
	void doesNotNameAMessageThatWasShownInTheRoom() {
		UUID threadId = UUID.randomUUID();
		UUID clientMsgId = UUID.randomUUID();

		List<String> sent = runFramesUntil(admittingMembership(), mock(MsgFileService.class),
				seen("\"type\":\"chat.message\"").and(seen("\"type\":\"error\"")), WsTestExchange.subscribeFrame(threadId),
				WsTestExchange.chatMessageFrame(threadId, "@AI", clientMsgId, UUID.randomUUID()));

		assertThat(sent).anyMatch(frame -> frame.contains("\"type\":\"chat.message\"")
				&& frame.contains("\"clientMsgId\":\"" + clientMsgId + "\""));
		assertThat(errors(sent)).singleElement().asString()
				.contains("\"code\":\"MALFORMED_REQUEST\"", "\"clientMsgId\":null");
	}

	/** `@AI`와 전문가를 섞은 메시지도 방에 보이고, 이유를 가르는 code로 알린다(이슈 #548). */
	@Test
	void namesWhyAMixedMentionWasRefusedAndStillShowsTheMessage() {
		UUID threadId = UUID.randomUUID();
		UUID clientMsgId = UUID.randomUUID();

		List<String> sent = runFramesUntil(admittingMembership(), mock(MsgFileService.class),
				seen("\"type\":\"chat.message\"").and(seen("\"type\":\"error\"")), WsTestExchange.subscribeFrame(threadId),
				WsTestExchange.chatMessageFrame(threadId, "@AI @FIN 봐줘", clientMsgId, UUID.randomUUID()));

		assertThat(sent).anyMatch(frame -> frame.contains("\"type\":\"chat.message\"")
				&& frame.contains("\"clientMsgId\":\"" + clientMsgId + "\""));
		assertThat(errors(sent)).singleElement().asString()
				.contains("\"code\":\"AI_MENTION_MIXED\"", "\"clientMsgId\":null");
	}

	/** 형식이 틀린 발화는 그대로 다시 보내도 받을 수 없어, 되돌려 주라고 하지 않는다(이슈 #561). */
	@Test
	void doesNotNameAMalformedMessage() {
		UUID threadId = UUID.randomUUID();

		List<String> sent = runFrames(admittingMembership(), WsTestExchange.subscribeFrame(threadId),
				WsTestExchange.chatMessageFrame(threadId, "   "));

		assertThat(errors(sent)).singleElement().asString()
				.contains("\"code\":\"MALFORMED_REQUEST\"", "\"clientMsgId\":null");
	}

	/**
	* 멈추려는 순간 DB 오류가 나도 연결은 유지한다(이슈 #561). 화면에는 알리지 않는다 — 답변이 계속 흐르고 중지 버튼도 남아
	* 있어 다시 누르면 된다.
	*/
	@Test
	void keepsTheConnectionWhenAStopRequestFails() {
		UUID threadId = UUID.randomUUID();
		ThreadMembershipService membership = admittingMembership();
		when(membership.kindOf(any())).thenReturn(Mono.just(Optional.of(ThrKind.COLLAB)),
				Mono.error(new CannotCreateTransactionException("db down")));

		List<String> sent = runFramesUntil(membership, mock(MsgFileService.class), seen("\"type\":\"pong\""),
				WsTestExchange.subscribeFrame(threadId),
				"{\"type\":\"chat.cancel\",\"threadId\":\"" + threadId + "\",\"turnId\":\"" + UUID.randomUUID() + "\"}",
				"{\"type\":\"ping\"}");

		assertThat(sent).anyMatch(frame -> frame.contains("\"type\":\"pong\""));
		assertThat(errors(sent)).isEmpty();
		verify(membership, times(2)).kindOf(threadId);
	}

	/** DB 연결을 얻지 못하는 첨부 확인. 실제 서비스는 트랜잭션을 여는 자리에서 같은 예외를 낸다. */
	private static MsgFileService unreachableFiles() {
		MsgFileService msgFileService = mock(MsgFileService.class);
		when(msgFileService.resolveForMessageBlocking(any(), any(), any()))
				.thenThrow(new CannotCreateTransactionException("Connection is not available"));
		return msgFileService;
	}

	/** 첨부 하나를 실은 발화 한 장. */
	private static String attachmentMessageFrame(UUID threadId, String content, UUID clientMsgId, UUID turnId) {
		return "{\"type\":\"chat.message\",\"threadId\":\"" + threadId + "\",\"content\":\"" + content
				+ "\",\"clientMsgId\":\"" + clientMsgId + "\",\"turnId\":\"" + turnId + "\",\"attachmentIds\":[\""
				+ UUID.randomUUID() + "\"]}";
	}

	private static List<String> errors(List<String> sent) {
		return sent.stream().filter(frame -> frame.contains("\"type\":\"error\"")).toList();
	}

	private static List<String> echoes(List<String> sent) {
		return sent.stream().filter(frame -> frame.contains("\"type\":\"chat.message\"")).toList();
	}

	private static void awaitTrue(java.util.function.BooleanSupplier condition) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 1000;
		while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
			Thread.sleep(5);
		}
	}

	private static java.util.function.Predicate<List<String>> seen(String marker) {
		return frames -> frames.stream().anyMatch(frame -> frame.contains(marker));
	}

	/**
	* 구독 완료를 내보내는 동안 방에 나간 프레임도 받는다. 화면은 구독 완료를 읽은 뒤의 프레임은 다 온다고 보므로, 여기서
	* 빠지면 다시 받을 길이 없다. 협업방(참여자 스냅샷)과 1:1(room.subscribed)은 같은 길을 지난다.
	*/
	@ParameterizedTest
	@EnumSource(ThrKind.class)
	void aFrameSentWhileTheSubscribedNoticeGoesOutIsNotLost(ThrKind kind) {
		UUID threadId = UUID.randomUUID();
		RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));
		Runnable leave = someoneAlreadyIn(registry, threadId, kind);
		AtomicBoolean noticeGoingOut = new AtomicBoolean();

		List<String> sent = subscribeWhile(registry, dispatcherOf(registry), threadId, kind, publisher -> Flux.from(publisher)
				.map(WebSocketMessage::getPayloadAsText)
				.doOnNext(ignored -> {
					// 첫 프레임(구독 완료)을 쓰는 중에 방송이 나가는 경우다. 다 나간 것을 보고 이어 간다.
					if (noticeGoingOut.compareAndSet(false, true)) {
						registry.broadcastToRoom(threadId, roomMessage(threadId, "구독 완료와 겹친 말"));
						Eventually.awaitIdle(registry, threadId);
						registry.broadcastToRoom(threadId, roomMessage(threadId, "그다음 말"));
					}
				}));

		assertThat(sent.get(0)).contains(subscribedNoticeOf(kind));
		assertThat(echoes(sent)).satisfiesExactly(frame -> assertThat(frame).contains("구독 완료와 겹친 말"),
				frame -> assertThat(frame).contains("그다음 말"));
		leave.run();
	}

	/**
	* 진행 중인 답의 지금 모습은 방 프레임을 받기 시작한 뒤에 읽는다 — 읽은 뒤에 나간 조각이 빠지면 답 가운데가 빈다. 내보내는 쪽이
	* 아직 붙지 못했어도 같고, 그사이 쌓인 프레임보다 구독 완료가 먼저 나간다.
	*/
	@ParameterizedTest
	@EnumSource(ThrKind.class)
	void readsTheRunningAnswerOnlyAfterRoomFramesAreBeingReceived(ThrKind kind) {
		UUID threadId = UUID.randomUUID();
		RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));
		Runnable leave = someoneAlreadyIn(registry, threadId, kind);
		CountDownLatch read = new CountDownLatch(1);
		ThreadMessageDispatcher dispatcher = mock(ThreadMessageDispatcher.class);
		when(dispatcher.snapshotFor(eq(threadId), any())).thenAnswer(invocation -> {
			registry.broadcastToRoom(threadId, roomMessage(threadId, "읽는 동안 나간 말"));
			Eventually.awaitIdle(registry, threadId);
			read.countDown();
			return List.of();
		});

		List<String> sent = subscribeWhile(registry, dispatcher, threadId, kind, publisher -> Mono.fromCallable(
						() -> read.await(5, TimeUnit.SECONDS))
				.subscribeOn(Schedulers.boundedElastic())
				.thenMany(publisher)
				.map(WebSocketMessage::getPayloadAsText));

		assertThat(sent.get(0)).contains(subscribedNoticeOf(kind));
		assertThat(echoes(sent)).singleElement().asString().contains("읽는 동안 나간 말");
		leave.run();
	}

	/**
	* 방에 등록된 뒤 방 프레임을 받기 직전에 들어온 사람도 본다. 그 입장 통보는 아직 듣지 않는 이 연결에 오지 않으므로 명단에 있어야
	* 한다. 뒤에 들어온 쪽은 자기 명단에 앞사람이 있어 빠지지 않는다.
	*/
	@Test
	void showsWhoeverJoinedJustBeforeRoomFramesAreReceived() {
		UUID threadId = UUID.randomUUID();
		PresenceParticipant other = new PresenceParticipant("other", "함께 들어온 사람");
		AtomicReference<PresenceSnapshotFrame> othersSnapshot = new AtomicReference<>();
		RoomSessionRegistry registry = beforeNewcomerReceives(room -> {
			othersSnapshot.set(room.join(threadId, UUID.randomUUID(), other).snapshot());
			Eventually.awaitIdle(room, threadId);
		});

		List<String> sent = subscribeWhile(registry, dispatcherOf(registry), threadId, ThrKind.COLLAB,
				publisher -> Flux.from(publisher).map(WebSocketMessage::getPayloadAsText));

		assertThat(othersSnapshot.get().participants()).extracting(PresenceParticipant::subject)
				.containsExactly("newcomer", "other");
		assertThat(sent.get(0)).contains("\"type\":\"presence.snapshot\"", "\"newcomer\"", "\"other\"");
		assertThat(sent.subList(1, sent.size())).noneMatch(frame -> frame.contains("\"type\":\"presence."));
	}

	/** 같은 틈에 퇴장이 확정된 사람은 명단에 없다. 퇴장 통보를 받지 못했으므로, 명단에 있으면 나간 사람이 계속 남는다. */
	@Test
	void leavesOutWhoeverWentJustBeforeRoomFramesAreReceived() {
		UUID threadId = UUID.randomUUID();
		UUID leavingConnection = UUID.randomUUID();
		PresenceParticipant leaving = new PresenceParticipant("leaving", "나가는 사람");
		CountDownLatch left = new CountDownLatch(1);
		RoomSessionRegistry registry = beforeNewcomerReceives(room -> {
			room.leave(threadId, leavingConnection, leaving);
			awaitLatch(left);
		});
		registry.join(threadId, leavingConnection, leaving);
		reactor.core.Disposable watching = registry.join(threadId, UUID.randomUUID(),
				new PresenceParticipant("watching", "지켜보는 사람")).frames()
				.filter(PresenceLeaveFrame.class::isInstance).subscribe(ignored -> left.countDown());

		List<String> sent = subscribeWhile(registry, dispatcherOf(registry), threadId, ThrKind.COLLAB,
				publisher -> Flux.from(publisher).map(WebSocketMessage::getPayloadAsText));

		assertThat(sent.get(0)).contains("\"type\":\"presence.snapshot\"", "\"newcomer\"", "\"watching\"")
				.doesNotContain("\"leaving\"");
		watching.dispose();
	}

	/** newcomer가 방에 등록된 뒤 그 방의 프레임을 받기 직전에 meanwhile이 일어나는 registry. */
	private static RoomSessionRegistry beforeNewcomerReceives(Consumer<RoomSessionRegistry> meanwhile) {
		return new RoomSessionRegistry(Duration.ofMillis(50)) {
			@Override
			public RoomMembership join(UUID threadId, UUID connectionId, PresenceParticipant participant,
					boolean presenceEnabled) {
				RoomMembership joined = super.join(threadId, connectionId, participant, presenceEnabled);
				if (!participant.subject().equals("newcomer")) {
					return joined;
				}
				return new RoomMembership(joined.generation(), joined.snapshot(), Flux.defer(() -> {
					meanwhile.accept(this);
					return joined.frames();
				}), joined.kicked(), joined.left());
			}
		};
	}

	private static void awaitLatch(CountDownLatch latch) {
		try {
			assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
		}
	}

	/** 내보내는 쪽에 붙지 못한 채 닫힌 연결도 방에서 빠진다. 남으면 그 버퍼에 방의 말이 계속 쌓인다. */
	@Test
	void stopsReceivingTheRoomWhenTheSubscriptionEndsBeforeOutboundAttaches() {
		Sinks.Many<WsFrame> room = Sinks.many().multicast().directBestEffort();
		Sinks.One<Void> left = Sinks.one();
		ThreadWebSocketHandler.receiveRoom(room.asFlux(), left.asMono(), Sinks.one());
		assertThat(room.currentSubscriberCount()).isOne();

		left.tryEmitEmpty();

		assertThat(room.currentSubscriberCount()).isZero();
	}

	/** 구독이 끝나면(강퇴·해지) 이미 쌓인 방의 말도 더 내보내지 않는다. */
	@Test
	void dropsWaitingRoomFramesWhenTheSubscriptionEnds() {
		UUID threadId = UUID.randomUUID();
		Sinks.Many<WsFrame> room = Sinks.many().multicast().directBestEffort();
		Sinks.One<Void> kicked = Sinks.one();

		StepVerifier.create(ThreadWebSocketHandler.receiveRoom(room.asFlux(), kicked.asMono(), Sinks.one()), 1)
				.then(() -> List.of("첫째", "둘째", "셋째").forEach(content -> room.tryEmitNext(roomMessage(threadId, content))))
				.expectNextCount(1)
				.then(kicked::tryEmitEmpty)
				.thenRequest(10)
				.verifyComplete();
	}

	/** 내보내는 쪽이 붙기 전에 버퍼가 차도 알린다. 모르면 화면은 빠진 말이 있는 줄 모른다. */
	@Test
	void tellsAboutOverflowEvenBeforeOutboundAttaches() {
		Sinks.Many<WsFrame> room = Sinks.many().multicast().directBestEffort();
		AtomicBoolean overflowed = new AtomicBoolean();
		Sinks.One<Void> overflow = Sinks.one();
		overflow.asMono().doOnSuccess(ignored -> overflowed.set(true)).subscribe();
		ThreadWebSocketHandler.receiveRoom(room.asFlux(), Mono.never(), overflow);

		for (int i = 0; i < 256; i++) room.tryEmitNext(roomMessage(UUID.randomUUID(), "말"));
		assertThat(overflowed).isFalse();
		room.tryEmitNext(roomMessage(UUID.randomUUID(), "넘친 말"));

		assertThat(overflowed).isTrue();
	}

	/** 방에 먼저 와 듣고 있는 사람. */
	private static Runnable someoneAlreadyIn(RoomSessionRegistry registry, UUID threadId, ThrKind kind) {
		UUID connectionId = UUID.randomUUID();
		PresenceParticipant someone = new PresenceParticipant("already-in", "먼저 온 사람");
		reactor.core.Disposable listening = registry.join(threadId, connectionId, someone, kind == ThrKind.COLLAB)
				.frames().subscribe();
		return () -> {
			listening.dispose();
			registry.leave(threadId, connectionId, someone);
		};
	}

	/** 방 하나를 구독하고, writing이 내보낸 프레임이 잠잠해질 때까지 모은다. */
	private static List<String> subscribeWhile(RoomSessionRegistry registry, ThreadMessageDispatcher dispatcher,
			UUID threadId, ThrKind kind,
			Function<org.reactivestreams.Publisher<WebSocketMessage>, Flux<String>> writing) {
		var provisioning = mock(com.onggijonggi.api.auth.UserIdentityService.class);
		when(provisioning.resolveOrProvision("newcomer")).thenReturn(Mono.just(UUID.randomUUID()));
		ThreadMembershipService membership = admittingMembership();
		when(membership.kindOf(any())).thenReturn(Mono.just(Optional.of(kind)));
		HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
		when(handshakeInfo.getPrincipal()).thenReturn(Mono.just((Principal) () -> "newcomer"));
		WebSocketSession session = mock(WebSocketSession.class);
		when(session.getHandshakeInfo()).thenReturn(handshakeInfo);
		stubTextMessages(session);
		when(session.receive()).thenReturn(Flux.just(inboundText(WsTestExchange.subscribeFrame(threadId)))
				.concatWith(Flux.never()));
		List<String> sent = new CopyOnWriteArrayList<>();
		when(session.send(any())).thenAnswer(invocation -> writing.apply(invocation.getArgument(0))
				.doOnNext(sent::add).then());
		when(session.close(any(CloseStatus.class))).thenReturn(Mono.empty());

		var handling = new ThreadWebSocketHandler(new JsonMapper(), registry, dispatcher,
				new CollabAuthorizationRevoker(registry, dispatcher), provisioning, membership,
				mock(DirectChatTurnService.class), noRanks(), mock(MsgFileService.class), mock(MsgAskService.class),
				mock(MsgHandoffService.class), Clock.systemUTC(), WINDOW_SECONDS, MESSAGES_PER_WINDOW)
				.handle(session).subscribe();
		try {
			Eventually.eventually(() -> assertThat(sent).isNotEmpty());
			Eventually.awaitIdle(registry, threadId);
			// 뒤이은 표시가 도착하면 그 앞에 나간 것은 다 온 것이다 — 빠진 것을 시간으로 기다려 확인하지 않는다.
			registry.broadcastToRoom(threadId, new ErrorFrame(threadId, "MARK", "끝", "trace"));
			Eventually.eventually(() -> assertThat(sent).anyMatch(frame -> frame.contains("\"MARK\"")));
			return List.copyOf(sent);
		} finally {
			handling.dispose();
		}
	}

	private static String subscribedNoticeOf(ThrKind kind) {
		return kind == ThrKind.COLLAB ? "\"type\":\"presence.snapshot\"" : "\"type\":\"room.subscribed\"";
	}

	private static ChatMessageFrame roomMessage(UUID threadId, String content) {
		return new ChatMessageFrame(threadId, UUID.randomUUID(), null, null, 0L, "already-in", "먼저 온 사람", content,
				List.of());
	}

	private static ThreadMessageDispatcher dispatcherOf(RoomSessionRegistry registry) {
		return new ThreadMessageDispatcher(registry, mock(LlmChatStreamService.class), mock(MsgPersistenceService.class),
				noOpDocumentSearch(), new ObjectMapper(), "test-model", Duration.ofSeconds(120), 20, 20,
				Schedulers.parallel());
	}

	/**
	* 진행 중인 답이 있는 방에 들어오면 지금까지 내용을 이 연결에만 받는다 — delta가 아니라 content로, 받는 사람이 요청자가
	* 아니면 mine=false다. 이어 오는 조각에도 받는 사람별 mine이 붙고, 서버 안에서만 드는 요청자 subject는 나가지 않는다
	* (이슈 #413 결정 3·4·12).
	*/
	@Test
	void joiningARoomWithARunningAnswerReceivesItsContentSoFarAndTheFollowingChunks() {
		UUID threadId = UUID.randomUUID();
		RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));
		Sinks.Many<String> source = Sinks.many().unicast().onBackpressureBuffer();
		LlmChatStreamService llm = mock(LlmChatStreamService.class);
		when(llm.streamChat(any())).thenReturn(source.asFlux());
		ThreadMessageDispatcher dispatcher = new ThreadMessageDispatcher(registry, llm,
				mock(MsgPersistenceService.class), noDocuments(), new ObjectMapper(), "test-model",
				Duration.ofSeconds(120), 20, 20, Schedulers.parallel());
		PresenceParticipant requester = new PresenceParticipant("requester", "요청자");
		UUID requesterConnection = UUID.randomUUID();
		registry.join(threadId, requesterConnection, requester);
		dispatcher.dispatch(new ChatMessageCommand(threadId, ThrKind.COLLAB, UUID.randomUUID(), requester.subject(),
				requester.displayName(), "@AI 질문", List.of(), null, null, null, UUID.randomUUID(), requesterConnection,
				"trace", null));
		verify(llm, org.mockito.Mockito.timeout(1000)).streamChat(any());
		source.tryEmitNext("지금까지");
		Eventually.awaitIdle(registry, threadId);

		List<String> sent = connect(registry, dispatcher, "collab-member",
				Flux.concat(Flux.just(WsTestExchange.subscribeFrame(threadId)),
						Mono.delay(Duration.ofMillis(200)).then(Mono.fromRunnable(() -> source.tryEmitNext("더")))
								.thenMany(Flux.<String>never())),
				frames -> frames.stream().anyMatch(frame -> frame.contains("\"delta\":\"더\"")));

		assertThat(sent).anyMatch(frame -> frame.contains("\"type\":\"chat.answer\"")
				&& frame.contains("\"content\":\"지금까지\"") && frame.contains("\"delta\":\"\"")
				&& frame.contains("\"mine\":false"));
		assertThat(sent).anyMatch(frame -> frame.contains("\"delta\":\"더\"") && frame.contains("\"offset\":4")
				&& frame.contains("\"mine\":false"));
		assertThat(sent).filteredOn(frame -> frame.contains("\"type\":\"chat.answer\""))
				.noneMatch(frame -> frame.contains("requesterSubject") || frame.contains("\"requester\""));
		registry.leave(threadId, requesterConnection, requester);
	}

	/**
	* 도구 실행 전 확인(이슈 #435)을 방에 실시간으로 보내면 연결마다 받는 사람이 요청자인지(mine)를 채운다 — 요청자는 true라
	* 확인 창을 띄우고, 같은 방의 다른 참여자는 false라 띄우지 않는다. 서버 안에서만 드는 요청자 subject는 나가지 않는다.
	*/
	@Test
	void aLiveToolConfirmationIsMarkedMineOnlyForTheRequester() {
		UUID threadId = UUID.randomUUID();
		RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));
		ThreadMessageDispatcher dispatcher = new ThreadMessageDispatcher(registry, mock(LlmChatStreamService.class),
				mock(MsgPersistenceService.class), noDocuments(), new ObjectMapper(), "test-model",
				Duration.ofSeconds(120), 20, 20, Schedulers.parallel());
		ToolConfirmationFrame confirmation = ToolConfirmationFrame.pending(threadId, UUID.randomUUID(), UUID.randomUUID(),
				UUID.randomUUID(), "DOCUMENT_CREATE", "회의록", Instant.now(), Duration.ofSeconds(120), null, "requester");
		String type = "\"type\":\"tool.confirmation\"";

		java.util.concurrent.CompletableFuture<List<String>> other = java.util.concurrent.CompletableFuture.supplyAsync(
				() -> connect(registry, dispatcher, "collab-member",
						Flux.concat(Flux.just(WsTestExchange.subscribeFrame(threadId)), Flux.<String>never()), seen(type)));
		List<String> requesterSent = connect(registry, dispatcher, "requester",
				Flux.concat(Flux.just(WsTestExchange.subscribeFrame(threadId)),
						Mono.delay(Duration.ofMillis(300))
								.then(Mono.fromRunnable(() -> registry.notifyRoom(threadId, confirmation)))
								.thenMany(Flux.<String>never())),
				seen(type));
		List<String> otherSent = other.join();

		assertThat(requesterSent).filteredOn(frame -> frame.contains(type)).singleElement().asString()
				.contains("\"mine\":true", "\"status\":\"PENDING\"", "\"target\":\"회의록\"")
				.doesNotContain("requesterSubject", "\"requester\"");
		assertThat(otherSent).filteredOn(frame -> frame.contains(type)).singleElement().asString()
				.contains("\"mine\":false", "\"status\":\"PENDING\"")
				.doesNotContain("requesterSubject", "\"requester\"");
	}

	/**
	* 협업방 중지는 보낸 연결이 아니라 사람으로 찾는다 — 질문한 사람이 새 연결(새로고침·다른 탭)로 들어와도 자기 턴을 멈춘다
	* (이슈 #413 결정 4). 남의 턴은 여전히 못 멈춘다(ThreadMessageDispatcherTest.ignoresACancelFromAnotherPerson).
	*/
	@Test
	void theRequesterCanStopTheirTurnFromANewConnection() {
		UUID threadId = UUID.randomUUID();
		UUID turnId = UUID.randomUUID();
		RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));
		AtomicReference<Boolean> cancelled = new AtomicReference<>(false);
		LlmChatStreamService llm = mock(LlmChatStreamService.class);
		when(llm.streamChat(any())).thenReturn(Flux.<String>never().doOnCancel(() -> cancelled.set(true)));
		ThreadMessageDispatcher dispatcher = new ThreadMessageDispatcher(registry, llm,
				mock(MsgPersistenceService.class), noDocuments(), new ObjectMapper(), "test-model",
				Duration.ofSeconds(120), 20, 20, Schedulers.parallel());
		PresenceParticipant self = new PresenceParticipant("collab-member", "나");
		UUID oldConnection = UUID.randomUUID();
		registry.join(threadId, oldConnection, self);
		dispatcher.dispatch(new ChatMessageCommand(threadId, ThrKind.COLLAB, UUID.randomUUID(), self.subject(),
				self.displayName(), "@AI 질문", List.of(), null, null, null, turnId, oldConnection, "trace", null));
		verify(llm, org.mockito.Mockito.timeout(1000)).streamChat(any());
		registry.leave(threadId, oldConnection, self);
		dispatcher.roomVacated(threadId);

		List<String> sent = connect(registry, dispatcher, "collab-member",
				Flux.concat(Flux.just(WsTestExchange.subscribeFrame(threadId),
								"{\"type\":\"chat.cancel\",\"threadId\":\"" + threadId + "\",\"turnId\":\"" + turnId + "\"}"),
						Flux.<String>never()),
				frames -> frames.stream().anyMatch(frame -> frame.contains("\"status\":\"cancelled\"")));

		assertThat(cancelled.get()).isTrue();
		assertThat(sent).anyMatch(frame -> frame.contains("\"type\":\"chat.answer\"")
				&& frame.contains("\"status\":\"cancelled\"") && frame.contains("\"mine\":true"));
	}

	/** 검색할 고정 문서가 없는 방 — 답변 턴이 문서 목록을 묻고 바로 모델을 부른다. */
	private static ThreadDocumentSearch noDocuments() {
		ThreadDocumentSearch documents = noOpDocumentSearch();
		when(documents.searchableDocuments(any(), any())).thenReturn(Mono.just(List.of()));
		return documents;
	}

	/** 한 연결을 열어 프레임을 올려보내고, done이 참이 될 때까지(최대 3초) 나간 프레임을 모은다. */
	private static List<String> connect(RoomSessionRegistry registry, ThreadMessageDispatcher dispatcher, String subject,
			Flux<String> frames, java.util.function.Predicate<List<String>> done) {
		var provisioning = mock(com.onggijonggi.api.auth.UserIdentityService.class);
		WebSocketSession session = mock(WebSocketSession.class);
		HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
		List<String> sent = new CopyOnWriteArrayList<>();
		when(handshakeInfo.getPrincipal()).thenReturn(Mono.just((Principal) () -> subject));
		when(session.getHandshakeInfo()).thenReturn(handshakeInfo);
		when(provisioning.resolveOrProvision(subject)).thenReturn(Mono.just(UUID.randomUUID()));
		stubTextMessages(session);
		when(session.receive()).thenReturn(frames.map(ThreadWebSocketHandlerUnitTest::inboundText));
		when(session.send(any())).thenAnswer(invocation -> Flux.from(
				invocation.<org.reactivestreams.Publisher<WebSocketMessage>>getArgument(0))
				.doOnNext(message -> sent.add(message.getPayloadAsText())).then());
		when(session.close(any(CloseStatus.class))).thenReturn(Mono.empty());
		reactor.core.Disposable running = new ThreadWebSocketHandler(new JsonMapper(), registry, dispatcher,
				new CollabAuthorizationRevoker(registry, dispatcher), provisioning, admittingMembership(),
				mock(DirectChatTurnService.class), noRanks(), mock(MsgFileService.class), mock(MsgAskService.class), mock(MsgHandoffService.class), Clock.systemUTC(), WINDOW_SECONDS,
				MESSAGES_PER_WINDOW)
				.handle(session).subscribe();
		long deadline = System.currentTimeMillis() + 3000;
		while (!done.test(sent) && System.currentTimeMillis() < deadline) {
			try {
				Thread.sleep(10);
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
				break;
			}
		}
		running.dispose();
		return sent;
	}

	/**
	* 거절된 "AI에게 묻기"는 그 요청의 turnId를 traceId로 싣고 연결은 유지한다(이슈 #558) — 화면이 어느 메시지를 다시 물을 수
	* 있게 할지 이 값으로 찾는다.
	*/
	@Test
	void refusesAnAskWithItsTurnIdAsTraceIdAndKeepsTheConnection() {
		MsgAskService unused = mock(MsgAskService.class);
		assertAskRefused("MALFORMED_REQUEST", admittingMembership(), unused, false);

		// 구독할 때는 통과하고, 묻는 사이에 자격을 잃은 경우다.
		ThreadMembershipService left = admittingMembership();
		when(left.isActiveParticipant(any(), any())).thenReturn(Mono.just(true), Mono.just(false));
		assertAskRefused("FORBIDDEN", left, unused, true);

		ThreadMembershipService outsideWorkspace = admittingMembership();
		when(outsideWorkspace.canEnterWorkspace(any(), any())).thenReturn(Mono.just(true), Mono.just(false));
		assertAskRefused("FORBIDDEN", outsideWorkspace, unused, true);

		for (MsgAskService.Rejection rejection : MsgAskService.Rejection.values()) {
			assertAskRefused(rejection.name(), admittingMembership(),
					answering(MsgAskService.Target.rejected(rejection)), true);
		}

		ThreadMembershipService locked = admittingMembership();
		when(locked.isOpenForWriting(any())).thenReturn(Mono.just(false));
		assertAskRefused("THREAD_LOCKED", locked,
				answering(new MsgAskService.Target("질문", List.of(), Instant.now(), null, null)), true);

		MsgAskService failing = mock(MsgAskService.class);
		when(failing.resolveBlocking(any(), any(), any())).thenThrow(new IllegalStateException("db"));
		assertAskRefused("INTERNAL_ERROR", admittingMembership(), failing, true);
	}

	/** 한도를 넘긴 "AI에게 묻기"도 그 요청의 turnId로 거절한다(이슈 #558). */
	@Test
	void refusesARateLimitedAskWithItsTurnIdAsTraceId() {
		UUID threadId = UUID.randomUUID();
		UUID turnId = UUID.randomUUID();
		List<String> frames = new java.util.ArrayList<>(List.of(WsTestExchange.subscribeFrame(threadId)));
		for (int sent = 0; sent < MESSAGES_PER_WINDOW; sent++) {
			frames.add(askFrame(threadId, UUID.randomUUID()));
		}
		frames.add(askFrame(threadId, turnId));

		List<String> sent = runFrames(admittingMembership(), ignored -> {}, mock(MsgFileService.class),
				answering(MsgAskService.Target.rejected(MsgAskService.Rejection.NOT_FOUND)),
				Flux.fromIterable(frames), null);

		assertThat(sent).filteredOn(frame -> frame.contains("\"code\":\"RATE_LIMITED\"")).singleElement()
				.asString().contains("\"traceId\":\"" + turnId + "\"");
	}

	/** 넘겨주기로 남긴 메시지에 "AI에게 묻기"를 누르면 앞 답도 함께 AI에게 간다(이슈 #547). */
	@Test
	void anAskCarriesTheAnswerTheMessageTookOver() {
		UUID threadId = UUID.randomUUID();
		Msg answer = Msg.pendingAgent(UUID.randomUUID(), threadId, 1);
		answer.complete("재무로는 괜찮습니다", null, "{\"agent\":\"fin\"}", null);
		Handoff handoff = new Handoff(new HandoffRef(answer.getId(), Agent.FIN), answer, null);
		LlmChatStreamService llm = mock(LlmChatStreamService.class);
		when(llm.streamChat(any())).thenReturn(Flux.never());

		runFrames(admittingMembership(), ignored -> {}, mock(MsgFileService.class),
				answering(new MsgAskService.Target("법률 관점에서 봐주세요", List.of(), Instant.now(), handoff, null)),
				mock(MsgHandoffService.class), mock(DirectChatTurnService.class), llm, ignored -> {},
				Flux.concat(Flux.just(WsTestExchange.subscribeFrame(threadId), askFrame(threadId, UUID.randomUUID())), Flux.never()),
				sent -> !org.mockito.Mockito.mockingDetails(llm).getInvocations().isEmpty());

		ArgumentCaptor<ChatStreamRequest> request = ArgumentCaptor.forClass(ChatStreamRequest.class);
		verify(llm).streamChat(request.capture());
		assertThat(request.getValue().messages()).extracting(ChatMessage::content)
				.anyMatch(content -> content.endsWith("재무로는 괜찮습니다"));
	}

	/** 앞 답을 이어받은 메시지로 전문가를 여럿 부르면(이슈 #548) 첫 전문가부터 모두 그 답을 받는다. */
	@Test
	void aHandoffToSeveralAgentsReachesEachOfThem() {
		UUID threadId = UUID.randomUUID();
		Msg answer = Msg.pendingAgent(UUID.randomUUID(), threadId, 1);
		answer.complete("재무로는 괜찮습니다", null, "{\"agent\":\"fin\"}", null);
		MsgHandoffService handoffs = mock(MsgHandoffService.class);
		when(handoffs.resolveBlocking(threadId, answer.getId()))
				.thenReturn(new Handoff(new HandoffRef(answer.getId(), Agent.FIN), answer, null));
		LlmChatStreamService llm = mock(LlmChatStreamService.class);
		when(llm.streamChat(any())).thenReturn(Flux.just("종합 검토"), Flux.never());

		runFrames(admittingMembership(), ignored -> {}, mock(MsgFileService.class), mock(MsgAskService.class), handoffs,
				mock(DirectChatTurnService.class), llm, ignored -> {},
				Flux.concat(Flux.just(WsTestExchange.subscribeFrame(threadId),
						handoffFrame(threadId, "@SOL @LAW 검토해줘", "client-1", answer.getId())), Flux.never()),
				sent -> org.mockito.Mockito.mockingDetails(llm).getInvocations().size() == 2);

		ArgumentCaptor<ChatStreamRequest> requests = ArgumentCaptor.forClass(ChatStreamRequest.class);
		verify(llm, times(2)).streamChat(requests.capture());
		assertThat(requests.getAllValues()).allSatisfy(request -> assertThat(request.messages())
				.extracting(ChatMessage::content).anyMatch(content -> content.endsWith("재무로는 괜찮습니다")));
	}

	private static void assertAskRefused(String code, ThreadMembershipService membership, MsgAskService asks,
			boolean subscribed) {
		UUID threadId = UUID.randomUUID();
		UUID turnId = UUID.randomUUID();
		String ping = "{\"type\":\"ping\"}";
		Flux<String> frames = subscribed
				? Flux.just(WsTestExchange.subscribeFrame(threadId), askFrame(threadId, turnId), ping)
				: Flux.just(askFrame(threadId, turnId), ping);

		List<String> sent = runFrames(membership, ignored -> {}, mock(MsgFileService.class), asks, frames, null);

		assertThat(sent).as(code).filteredOn(frame -> frame.contains("\"type\":\"error\"")).singleElement()
				.asString().contains("\"code\":\"" + code + "\"", "\"traceId\":\"" + turnId + "\"");
		assertThat(sent).as(code).anyMatch(frame -> frame.contains("\"type\":\"pong\""));
	}

	private static MsgAskService answering(MsgAskService.Target target) {
		MsgAskService asks = mock(MsgAskService.class);
		when(asks.resolveBlocking(any(), any(), any())).thenReturn(target);
		return asks;
	}

	private static String askFrame(UUID threadId, UUID turnId) {
		return "{\"type\":\"chat.ask\",\"threadId\":\"" + threadId + "\",\"msgId\":\"" + UUID.randomUUID()
				+ "\",\"turnId\":\"" + turnId + "\"}";
	}

	/** 인바운드 프레임을 차례로 넣고 나간 프레임을 모은다. */
	private static List<String> runFrames(ThreadMembershipService membership, String... frames) {
		return runFrames(membership, mock(MsgFileService.class), frames);
	}

	private static List<String> runFrames(ThreadMembershipService membership,
			Consumer<CollabAuthorizationRevoker> configure, String... frames) {
		return runFrames(membership, configure, mock(MsgFileService.class), Flux.fromArray(frames), null);
	}

	private static List<String> runFrames(ThreadMembershipService membership, MsgFileService msgFileService,
			String... frames) {
		return runFrames(membership, ignored -> {}, msgFileService, Flux.fromArray(frames), null);
	}

	/**
	* 방송은 방 워커가 비동기로 보낸다 — 입력이 끝나자마자 연결을 닫으면 방송이 닿기 전에 방을 떠난다.
	* 방송을 보려는 테스트는 연결을 열어 둔 채 done이 참이 될 때까지(최대 5초) 기다린다.
	*/
	private static List<String> runFramesUntil(ThreadMembershipService membership, MsgFileService msgFileService,
			java.util.function.Predicate<List<String>> done, String... frames) {
		return runFrames(membership, ignored -> {}, msgFileService,
				Flux.concat(Flux.fromArray(frames), Flux.never()), done);
	}

	private static List<String> runFrames(ThreadMembershipService membership,
			Consumer<CollabAuthorizationRevoker> configure, MsgFileService msgFileService, Flux<String> frames,
			java.util.function.Predicate<List<String>> done) {
		return runFrames(membership, configure, msgFileService, mock(MsgAskService.class), frames, done);
	}

	private static List<String> runFrames(ThreadMembershipService membership,
			Consumer<CollabAuthorizationRevoker> configure, MsgFileService msgFileService,
			MsgAskService msgAskService, Flux<String> frames, java.util.function.Predicate<List<String>> done) {
		return runFrames(membership, configure, msgFileService, msgAskService, mock(DirectChatTurnService.class), frames,
				done);
	}

	private static List<String> runFrames(ThreadMembershipService membership,
			Consumer<CollabAuthorizationRevoker> configure, MsgFileService msgFileService,
			MsgAskService msgAskService, DirectChatTurnService directChatTurnService, Flux<String> frames,
			java.util.function.Predicate<List<String>> done) {
		return runFrames(membership, configure, msgFileService, msgAskService, directChatTurnService, ignored -> {},
				frames, done);
	}

	/** onDispatcher는 이 연결 밖에서 온 메시지를 흉내 낼 dispatcher를 받는다. */
	private static List<String> runFrames(ThreadMembershipService membership,
			Consumer<CollabAuthorizationRevoker> configure, MsgFileService msgFileService,
			MsgAskService msgAskService, DirectChatTurnService directChatTurnService,
			Consumer<ThreadMessageDispatcher> onDispatcher, Flux<String> frames,
			java.util.function.Predicate<List<String>> done) {
		return runFrames(membership, configure, msgFileService, msgAskService, mock(MsgHandoffService.class),
				directChatTurnService, onDispatcher, frames, done);
	}

	private static List<String> runFrames(ThreadMembershipService membership,
			Consumer<CollabAuthorizationRevoker> configure, MsgFileService msgFileService,
			MsgAskService msgAskService, MsgHandoffService msgHandoffService, DirectChatTurnService directChatTurnService,
			Consumer<ThreadMessageDispatcher> onDispatcher, Flux<String> frames,
			java.util.function.Predicate<List<String>> done) {
		LlmChatStreamService llm = mock(LlmChatStreamService.class);
		when(llm.streamChat(any())).thenReturn(Flux.never());
		return runFrames(membership, configure, msgFileService, msgAskService, msgHandoffService, directChatTurnService, llm,
				onDispatcher, frames, done);
	}

	private static List<String> runFrames(ThreadMembershipService membership,
			Consumer<CollabAuthorizationRevoker> configure, MsgFileService msgFileService,
			MsgAskService msgAskService, MsgHandoffService msgHandoffService, DirectChatTurnService directChatTurnService,
			LlmChatStreamService llm, Consumer<ThreadMessageDispatcher> onDispatcher, Flux<String> frames,
			java.util.function.Predicate<List<String>> done) {
		return runFrames(membership, configure, msgFileService, msgAskService, msgHandoffService, directChatTurnService,
				registry -> {
					ThreadMessageDispatcher dispatcher = new ThreadMessageDispatcher(registry, llm,
							mock(MsgPersistenceService.class), noDocuments(), new ObjectMapper(), "test-model",
							Duration.ofSeconds(120), 20, 20, Schedulers.parallel());
					onDispatcher.accept(dispatcher);
					return dispatcher;
				}, frames, done);
	}

	private static List<String> runFrames(ThreadMembershipService membership,
			Consumer<CollabAuthorizationRevoker> configure, MsgFileService msgFileService,
			MsgAskService msgAskService, MsgHandoffService msgHandoffService, DirectChatTurnService directChatTurnService,
			java.util.function.Function<RoomSessionRegistry, ThreadMessageDispatcher> dispatcherOf, Flux<String> frames,
			java.util.function.Predicate<List<String>> done) {
		RoomSessionRegistry registry = new RoomSessionRegistry(Duration.ofMillis(50));
		var provisioning = mock(com.onggijonggi.api.auth.UserIdentityService.class);
		WebSocketSession session = mock(WebSocketSession.class);
		HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
		List<String> sent = new CopyOnWriteArrayList<>();
		when(handshakeInfo.getPrincipal()).thenReturn(Mono.just((Principal) () -> "collab-member"));
		when(session.getHandshakeInfo()).thenReturn(handshakeInfo);
		when(provisioning.resolveOrProvision("collab-member")).thenReturn(Mono.just(UUID.randomUUID()));
		stubTextMessages(session);
		when(session.receive()).thenReturn(frames.map(ThreadWebSocketHandlerUnitTest::inboundText));
		when(session.send(any())).thenAnswer(invocation -> Flux.from(
				invocation.<org.reactivestreams.Publisher<WebSocketMessage>>getArgument(0))
				.doOnNext(message -> sent.add(message.getPayloadAsText())).then());
		when(session.close(any(CloseStatus.class))).thenReturn(Mono.empty());
		ThreadMessageDispatcher dispatcher = dispatcherOf.apply(registry);
		CollabAuthorizationRevoker revoker = new CollabAuthorizationRevoker(registry, dispatcher);
		configure.accept(revoker);
		Mono<Void> handling = new ThreadWebSocketHandler(new JsonMapper(), registry, dispatcher,
				revoker, provisioning, membership,
				directChatTurnService, noRanks(), msgFileService, msgAskService, msgHandoffService,
				// 한도는 분마다 새로 센다 — 시계를 세워, 도는 사이 분이 바뀌어도 결과가 같게 한다.
				Clock.fixed(Instant.now(), java.time.ZoneOffset.UTC), WINDOW_SECONDS,
				MESSAGES_PER_WINDOW)
				.handle(session);
		if (done == null) {
			handling.block();
			return sent;
		}
		reactor.core.Disposable running = handling.subscribe();
		long deadline = System.currentTimeMillis() + 5000;
		while (!done.test(sent) && System.currentTimeMillis() < deadline) {
			try {
				Thread.sleep(10);
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
				break;
			}
		}
		running.dispose();
		return sent;
	}

	/** 배정이 없는 표시 이름 — 이 테스트들은 이름을 보지 않는다. 직급 붙이기는 RankedDisplayNamesTest가 맡는다. */
	private static RankedDisplayNames noRanks() {
		return new RankedDisplayNames(mock(com.onggijonggi.api.auth.keycloak.KeycloakAdminClient.class),
				mock(com.onggijonggi.api.authz.MemberAttributes.class));
	}

	/** 클라이언트가 올려보내는 텍스트 프레임 한 장. */
	private static WebSocketMessage inboundText(String json) {
		return new WebSocketMessage(WebSocketMessage.Type.TEXT,
				DefaultDataBufferFactory.sharedInstance.wrap(
						json.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
	}

	/**
	* 프레임들을 올려보낸 뒤, 나간 프레임에 marker가 보일 때까지(최대 3초) 닫지 않는 클라이언트.
	* 방 프레임은 registry의 비우기 스레드에서 오므로(#405), 올려보내자마자 닫으면 종료 사유가
	* 같은 outbound에서 아직 전달 중인 답을 끊을 수 있다. 실제 클라이언트도 닫은 뒤에는 답을 못 받는다.
	*/
	private static Flux<WebSocketMessage> sendThenCloseAfterSeeing(List<String> sent, String marker,
			WebSocketMessage... frames) {
		Mono<WebSocketMessage> untilSeen = Flux.interval(Duration.ofMillis(5))
				.filter(ignored -> sent.stream().anyMatch(frame -> frame.contains(marker)))
				.next()
				.timeout(Duration.ofSeconds(3), Mono.just(0L))
				.then(Mono.empty());
		return Flux.just(frames).concatWith(untilSeen);
	}

	/** 나가는 프레임을 실제 메시지로 만들게 한다 — mock의 기본값(null)이면 직렬화 단계에서 NPE가 난다. */
	private static void stubTextMessages(WebSocketSession session) {
		when(session.textMessage(anyString())).thenAnswer(invocation -> new WebSocketMessage(
				WebSocketMessage.Type.TEXT, DefaultDataBufferFactory.sharedInstance.wrap(
						invocation.<String>getArgument(0).getBytes(java.nio.charset.StandardCharsets.UTF_8))));
	}

	private static ThreadWebSocketHandler handler(RoomSessionRegistry registry,
			com.onggijonggi.api.auth.UserIdentityService provisioning) {
		return handler(registry, provisioning, MESSAGES_PER_WINDOW);
	}

	/** 레이트리밋(#74)이 관심사인 테스트만 한도를 좁혀 준다. */
	private static ThreadWebSocketHandler handler(RoomSessionRegistry registry,
			com.onggijonggi.api.auth.UserIdentityService provisioning, int messagesPerWindow) {
		return handler(registry, provisioning, messagesPerWindow, mock(DirectChatTurnService.class));
	}

	/** DIRECT bootstrap(이슈 #162)이 관심사인 테스트만 이 서비스를 직접 stub한다. */
	private static ThreadWebSocketHandler handler(RoomSessionRegistry registry,
			com.onggijonggi.api.auth.UserIdentityService provisioning, int messagesPerWindow,
			DirectChatTurnService directChatTurnService) {
		LlmChatStreamService llm = mock(LlmChatStreamService.class);
		when(llm.streamChat(any())).thenReturn(Flux.never());
		ThreadMessageDispatcher dispatcher = new ThreadMessageDispatcher(registry, llm,
				mock(MsgPersistenceService.class), noOpDocumentSearch(), new ObjectMapper(), "test-model",
				Duration.ofSeconds(120), 20, 20, Schedulers.parallel());
		return new ThreadWebSocketHandler(new JsonMapper(), registry, dispatcher,
				new CollabAuthorizationRevoker(registry, dispatcher), provisioning,
				admittingMembership(), directChatTurnService, noRanks(), mock(MsgFileService.class), mock(MsgAskService.class), mock(MsgHandoffService.class), Clock.systemUTC(), WINDOW_SECONDS, messagesPerWindow);
	}

	/** 이 파일의 테스트는 RAG 검색을 다루지 않는다 — 항상 근거 없음으로 답해서 messages를 안
	 * 건드리게 한다(이슈 #347 도입분). */
	private static ThreadDocumentSearch noOpDocumentSearch() {
		ThreadDocumentSearch documents = mock(ThreadDocumentSearch.class);
		when(documents.search(any(), any(), any(), any(), any())).thenReturn(Mono.just(
				new SearchResult(SearchResult.Status.NO_EVIDENCE, SearchResult.Reason.NO_PINNED_DOCUMENTS, "", false,
						List.of())));
		return documents;
	}

}
