package com.onggijonggi.api.chat;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.onggijonggi.api.auth.FixedWindowRateLimiter;
import com.onggijonggi.api.auth.JwtDisplayNames;
import com.onggijonggi.api.auth.WsSubProtocolBearerTokenConverter;
import com.onggijonggi.api.auth.UserIdentityService;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgFile;
import com.onggijonggi.common.chat.domain.ThrKind;
import java.security.Principal;
import java.time.Duration;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.util.concurrent.Queues;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : ThreadWebSocketHandler.java
 * Description : 협업 채팅 WebSocket 연결의 수신·송신 수명과 프레임 처리를 담당한다.
 *
 *               커넥션은 사용자(탭)당 하나이고 여러 방을 나른다(이슈 #161). 수명은 두 층으로 갈린다 —
 *               커넥션(인증·토큰 만료·종료)과 그 위에 room.subscribe로 거는 방별 구독(참가자 확인·방
 *               버퍼·강제 해지)이다. 방 하나에서 일어난 일(참여자 제거, 버퍼 넘침)은 그 구독만 풀고
 *               커넥션과 다른 방은 건드리지 않는다.
 */
@Component
public class ThreadWebSocketHandler implements WebSocketHandler {

	private static final Logger log = LoggerFactory.getLogger(ThreadWebSocketHandler.class);

	/** 방 하나가 이 커넥션 앞에 쌓아 둘 수 있는 프레임 수. 커넥션이 아니라 방마다 따로 센다(이슈 #161) —
	 * 한 버퍼를 공유하면 한 방의 폭주가 그 사용자의 모든 방을 끊는다. */
	private static final int ROOM_BUFFER_SIZE = 256;

	/** DIRECT 자동 생성 제목 상한(#158/#159와 동일). */
	private static final int TITLE_MAX_LENGTH = 50;

	/** 답변이 DB에는 PENDING인데 메모리에 없을 때, 고아로 단정하기 전에 기다리는 시간(이슈 #564). */
	private static final Duration ORPHAN_RECHECK_DELAY = Duration.ofSeconds(1);

	/** 다시 보낸 1:1 질문을 답하다 저장 단계로 되돌아가는 횟수의 상한(이슈 #572). 다른 탭이 먼저 다시 물은 것이 또 실패하는 일이
	 * 이어지면 끝나지 않는다. */
	private static final int MAX_DIRECT_REPREPARES = 2;

	private static final CloseStatus TOKEN_EXPIRED = new CloseStatus(4000, "token expired");

	/** 종료 사유가 정해진 뒤 session.send(outbound)가 스스로 완료돼 정상 close로 이어질 시간(이슈 #181).
	 * 이 안에 안 끝나면(느린 소비자처럼 backpressure로 send가 막힌 경우) 직접 close로 넘어간다 —
	 * 그 경로의 close 프레임은 degraded일 수 있으나 그 상황은 클라이언트가 읽지 않는 상태다. */
	private static final Duration CLOSE_DRAIN_GRACE_PERIOD = Duration.ofMillis(500);

	/** 입력 중 알림의 창당 한도. 클라이언트는 입력하는 동안 몇 초에 한 번만 보내므로(use-collab-room.ts)
	 * 정상 사용으로는 닿지 않는다. 넘친 프레임은 오류 없이 버린다 — 부가 정보라 알릴 가치가 없다. */
	private static final int TYPING_PER_WINDOW = 60;

	private static final Set<String> SERVER_ONLY_TYPES = Set.of("chat.answer", "presence.join",
			"presence.leave", "presence.snapshot", "error", "system.notice", "chat.queued", "pong",
			"room.subscribed");

	private final ObjectMapper objectMapper;

	private final RoomSessionRegistry roomSessionRegistry;

	private final ThreadMessageDispatcher threadMessageDispatcher;

	private final CollabAuthorizationRevoker collabAuthorizationRevoker;

	private final UserIdentityService userIdentityService;

	private final ThreadMembershipService threadMembershipService;

	private final DirectChatTurnService directChatTurnService;
	private final RankedDisplayNames rankedDisplayNames;

	private final MsgFileService msgFileService;
	private final MsgAskService msgAskService;
	private final MsgHandoffService msgHandoffService;

	/**
	 * 이 핸들러만 쓰는 버킷이다(이슈 #74). 핸드셰이크 한도(WsSecurityConfig)와 나누는 이유는
	 * 성격이 달라서다 — 핸드셰이크는 끊길 때마다 한 번이고 메시지는 대화 중 연속 발화다.
	 * 세는 단위는 연결이 아니라 sub다. 연결 단위로 세면 소켓을 끊었다 붙이는 것만으로 카운터가
	 * 초기화되는데, 클라이언트가 백오프로 자동 재연결하므로(ws-connection.ts) 도배를 막지 못하면서
	 * 핸드셰이크 부하만 늘린다. 방 종류로도 나누지 않는다 — 한 sub의 모든 방 발화가 한 버킷이다.
	 */
	private final FixedWindowRateLimiter messageRateLimiter;

	/** 입력 중 알림은 발화 한도({@link #messageRateLimiter})와 따로 센다 — 같이 세면 입력하는 동안 보낸
	 * 알림이 정작 메시지 전송을 막는다. */
	private final FixedWindowRateLimiter typingRateLimiter;

	public ThreadWebSocketHandler(ObjectMapper objectMapper, RoomSessionRegistry roomSessionRegistry,
			ThreadMessageDispatcher threadMessageDispatcher, CollabAuthorizationRevoker collabAuthorizationRevoker,
			UserIdentityService userIdentityService,
			ThreadMembershipService threadMembershipService, DirectChatTurnService directChatTurnService,
			RankedDisplayNames rankedDisplayNames, MsgFileService msgFileService, MsgAskService msgAskService,
			MsgHandoffService msgHandoffService, Clock rateLimitClock,
			@Value("${app.ratelimit.window-seconds:60}") long rateLimitWindowSeconds,
			@Value("${app.ratelimit.ws-message-per-minute:60}") int wsMessagePerMinute) {
		this.objectMapper = objectMapper;
		this.roomSessionRegistry = roomSessionRegistry;
		this.threadMessageDispatcher = threadMessageDispatcher;
		this.collabAuthorizationRevoker = collabAuthorizationRevoker;
		this.userIdentityService = userIdentityService;
		this.threadMembershipService = threadMembershipService;
		this.directChatTurnService = directChatTurnService;
		this.rankedDisplayNames = rankedDisplayNames;
		this.msgFileService = msgFileService;
		this.msgAskService = msgAskService;
		this.msgHandoffService = msgHandoffService;
		this.messageRateLimiter =
				new FixedWindowRateLimiter(rateLimitClock, rateLimitWindowSeconds, wsMessagePerMinute);
		this.typingRateLimiter =
				new FixedWindowRateLimiter(rateLimitClock, rateLimitWindowSeconds, TYPING_PER_WINDOW);
	}

	@Override
	public List<String> getSubProtocols() {
		return List.of(WsSubProtocolBearerTokenConverter.PROTOCOL_NAME);
	}

	@Override
	public Mono<Void> handle(WebSocketSession session) {
		return session.getHandshakeInfo().getPrincipal()
				.map(ThreadWebSocketHandler::sessionInfoOf)
				.defaultIfEmpty(new SessionInfo("EMPTY", "EMPTY", null))
				.flatMap(info -> userIdentityService.resolveOrProvision(info.subject())
						.onErrorMap(UserProvisioningFailure::new)
						// 말풍선·접속 중에 보일 이름은 연결할 때 한 번 정한다(직급이 바뀌면 다시 연결해야 반영된다).
						// 직급을 못 읽으면 이름만 쓴다 — 표시 이름 때문에 연결이 끊기면 안 된다.
						.flatMap(userId -> rankedDisplayNames.withRank(info.subject(), info.displayName())
								.onErrorReturn(info.displayName())
								.flatMap(displayName -> handleConnection(session, new Connection(UUID.randomUUID(), userId,
										new PresenceParticipant(info.subject(), displayName)), info.tokenExpiresAt())))
						.onErrorResume(UserProvisioningFailure.class, error -> {
							String traceId = newTraceId();
					if (error.getCause() instanceof ResponseStatusException status
							&& status.getStatusCode().value() == 403) {
						return sendErrorAndClose(session, "FORBIDDEN",
								"이 연결을 사용할 권한이 없습니다.", traceId);
					}
							log.error("WebSocket user provisioning failed traceId={}", traceId, error.getCause());
							return sendErrorAndClose(session, "INTERNAL_ERROR",
									"WebSocket 세션을 초기화하지 못했습니다.", traceId);
						}));
	}

	private Mono<Void> handleConnection(WebSocketSession session, Connection connection, Instant tokenExpiresAt) {
		// 종료 사유 하나로 수렴한다 — 클라이언트가 먼저 닫든(peer close), 서버가 토큰 만료로 끊든
		// 모두 여기에 CloseStatus를 넣는다. outbound는 이걸로 끊기고, 실제 session.close()는
		// send(outbound)가 완료된 뒤 단 한 곳(lifecycle)에서 이 사유로 불린다. session.close()가 살아
		// 있는 session.send()와 같은 채널에서 경합하면 CloseWebSocketFrame이 이중 해제돼(refCnt: 0,
		// decrement: 1) 종료 핸드셰이크가 깨지고 클라이언트가 close code를 받지 못한다(이슈 #181).
		Sinks.One<CloseStatus> closeReason = Sinks.one();

		// [#181 계측] 핸드셰이크 통과 시점에 토큰이 exp 대비 몇 초 남았는지 — 근-만료 토큰 무한
		// 재발급(이슈 #181) 원인 규명용, 로그 레벨 debug. 실서버 배포 후 원인이 확정되면 제거한다
		// (진행 상황은 이슈 #181 코멘트에 남긴다 — docs/는 로컬 전용이라 팀 공유가 안 된다).
		Instant now = Instant.now();
		long skewSeconds = tokenExpiresAt == null ? Long.MIN_VALUE
				: Duration.between(now, tokenExpiresAt).toSeconds();
		log.debug("[#181] WS admit connectionId={} sub={} tokenExp={} now={} skewSeconds={}",
				connection.id(), connection.actor().subject(), tokenExpiresAt, now, skewSeconds);

		// session.receive()는 outbound와 분리해 독립 구독한다 — outbound를 사유로 끊을 때
		// session.receive()가 함께 취소되면 Reactor Netty 채널이 즉시 무너져, 뒤이은
		// session.close(status)의 close 프레임이 코드 없이 나가거나(클라이언트 1005) 아예 못
		// 나간다(이슈 #181). 인바운드 처리 결과 프레임은 커넥션 sink로 옮겨 outbound에 실어 보낸다.
		Mono<Void> inboundPump = session.receive()
				.concatMap(message -> handleInbound(message, connection))
				.doOnNext(connection::send)
				// 클라이언트/피어가 먼저 닫으면 receive()가 끝난다 — 정상 종료(1000)로 수렴시킨다.
				.doFinally(ignored -> closeReason.tryEmitValue(CloseStatus.NORMAL))
				.then();

		// outbound는 인바운드 응답·방별 통보와 구독한 방들의 방송으로만 구성한다. session.receive()는
		// 여기 없다 — closeReason으로 이 flux가 끊겨도 인바운드 구독은 살아 있어 채널이 온전하다.
		// WebSocketSession.send()는 세션당 한 번만 구독할 수 있어(Reactor Netty 제약), 나중에 걸리는
		// 구독도 새 send()가 아니라 이 스트림에 끼워 넣는다.
		Flux<WebSocketMessage> outbound = connection.outbound()
				.takeUntilOther(closeReason.asMono())
				.map(frame -> session.textMessage(serialize(frame)));

		// 서버발 종료 트리거 — session.close()는 부르지 않고 closeReason에 사유만 넣는다.
		Mono<Void> tokenExpiry = tokenExpiresAt == null
				? Mono.never()
				: Mono.delay(durationUntil(tokenExpiresAt))
						.doOnNext(ignored -> closeReason.tryEmitValue(TOKEN_EXPIRED))
						.then();

		// 정상 종료 경로 — send(outbound)가 완료된(= outbound가 사유로 끊긴) 뒤에 그 사유로 한 번
		// 닫는다. 이 시점엔 session.send()가 살아 있지 않고 session.receive()는 독립 구독이라,
		// 채널이 온전한 상태에서 close 프레임이 나간다(정확한 close code).
		Mono<Void> cleanClose = session.send(outbound)
				.then(closeReason.asMono())
				.flatMap(session::close);
		// 안전장치 — send가 backpressure로 끝나지 않으면(느린 소비자) 사유 확정 후 잠깐 기다렸다가
		// 직접 닫는다. cleanClose에 우선권을 주는 지연이다.
		Mono<Void> forceClose = closeReason.asMono()
				.delayElement(CLOSE_DRAIN_GRACE_PERIOD)
				.flatMap(session::close);
		Mono<Void> lifecycle = Mono.firstWithSignal(cleanClose, forceClose);

		// 트리거·inboundPump는 side-effect만 낸다. 스스로 이겨서는 안 되므로(그러면 lifecycle이
		// 취소돼 close가 안 불린다) then(Mono.never())로 매달아 둔다 — lifecycle이 닫고 완료하면
		// firstWithSignal이 함께 취소한다.
		return Mono.firstWithSignal(lifecycle, inboundPump.then(Mono.never()), tokenExpiry.then(Mono.never()))
				.doFinally(signal -> {
					// [#181 계측] 연결 수명 — 근-만료 토큰 무한 재발급(이슈 #181) 원인 규명용. 실서버
					// 배포 후 원인이 확정되면 제거한다(진행 상황은 이슈 #181 코멘트에 남긴다).
					log.debug("[#181] WS session end connectionId={} signal={} livedMs={}",
							connection.id(), signal, Duration.between(now, Instant.now()).toMillis());
					// 닫힘 표시를 먼저 한다 — 이 뒤에 끝나는 구독 요청은 스스로 방에서 빠진다(subscribe).
					connection.markClosed();
					// 비게 된 방을 알리기만 한다 — AI 작업은 연결과 떨어져 끝까지 간다(이슈 #413).
					roomSessionRegistry.leaveAll(connection.id(), connection.actor())
							.forEach((threadId, generation) -> threadMessageDispatcher.roomVacated(threadId));
				});
	}

	/**
	* 인바운드 프레임 하나를 처리한다. 파싱은 두 걸음이다 — 먼저 type만 읽어 서버 전용 타입을 조용히
	* 거르고(#157: 위조해 보내도 오류를 돌려주지 않는다), 그다음 InboundFrame 화이트리스트로 읽는다.
	* 한 걸음으로 합치면 서버 전용 타입이 화이트리스트에 없다는 이유로 MALFORMED_REQUEST를 받게 된다.
	*
	* 방을 알 수 없는 형식 오류는 threadId 없이(커넥션 전역으로) 돌려준다.
	*/
	private Mono<WsFrame> handleInbound(WebSocketMessage message, Connection connection) {
		String traceId = newTraceId();
		String payload = textPayload(message);
		if (payload == null) {
			return Mono.just(malformed(null, traceId));
		}

		InboundFrame inbound;
		try {
			if (SERVER_ONLY_TYPES.contains(objectMapper.readValue(payload, InboundEnvelope.class).type())) {
				return Mono.empty();
			}
			inbound = objectMapper.readValue(payload, InboundFrame.class);
		} catch (Exception error) {
			log.debug("Malformed WebSocket frame connectionId={} traceId={}", connection.id(), traceId, error);
			return Mono.just(malformed(null, traceId));
		}

		// Java 17이라 sealed 타입의 switch 패턴 매칭을 쓸 수 없다. 분기를 빠뜨려도 컴파일러가 못
		// 잡고 마지막 malformed로 떨어지므로, InboundFrame에 타입을 더할 때 여기를 함께 본다.
		if (inbound instanceof InboundChatMessage chatMessage) {
			return handleChatMessage(chatMessage, connection, traceIdOf(chatMessage.turnId(), traceId));
		}
		if (inbound instanceof InboundChatAsk ask) {
			return handleChatAsk(ask, connection, traceIdOf(ask.turnId(), traceId));
		}
		if (inbound instanceof InboundChatCancel cancel) {
			return handleCancel(cancel, connection, traceIdOf(cancel.turnId(), traceId));
		}
		if (inbound instanceof InboundRoomSubscribe subscribe) {
			return handleSubscribe(subscribe.threadId(), connection, traceId);
		}
		if (inbound instanceof InboundRoomUnsubscribe unsubscribe) {
			return handleUnsubscribe(unsubscribe.threadId(), connection, traceId);
		}
		if (inbound instanceof InboundChatTyping typing) {
			return handleTyping(typing, connection, traceId);
		}
		if (inbound instanceof InboundPing) {
			// 주기적으로 묻고 무응답이면 다시 붙는 판단은 클라이언트가 한다(ws-connection.ts) — 서버는 답만 한다.
			return Mono.just(new PongFrame());
		}
		return Mono.just(malformed(null, traceId));
	}

	/**
	* 입력 중 알림을 방에 전한다. 구독하지 않은 방·1:1 방·한도 초과는 조용히 버린다 — 응답을 기다리는
	* 요청이 아니라서 오류를 돌려줘도 클라이언트가 할 일이 없다. 참가자 재확인은 하지 않는다. 구독 중이면
	* 참가자이고, 빠지면 구독이 강제로 풀린다(이슈 #135).
	*/
	private Mono<WsFrame> handleTyping(InboundChatTyping typing, Connection connection, String traceId) {
		if (typing.threadId() == null) {
			return Mono.just(malformed(null, traceId));
		}
		PresenceParticipant actor = connection.actor();
		if (!typingRateLimiter.tryAcquire(actor.subject())) {
			return Mono.empty();
		}
		roomSessionRegistry.notifyTyping(connection.id(),
				new ChatTypingFrame(typing.threadId(), actor.subject(), actor.displayName(), typing.active()));
		return Mono.empty();
	}

	/**
	* 이미 올린 내 메시지를 그대로 AI에게 묻는다(이슈 #486). 협업방만 받는다. chat.message와 같은 한도·구독·참가자·워크스페이스·
	* 잠금 확인을 거치고, 거기에 더해 작성자·멘션 없음·아직 묻지 않음을 확인한다. 어긋나면 이 프레임만 거절한다.
	* 같은 메시지를 동시에 두 번 물어도 한 번만 질의되게 하는 마지막 확인은 dispatcher가 방 안에서 한다.
	*/
	private Mono<WsFrame> handleChatAsk(InboundChatAsk inbound, Connection connection, String traceId) {
		UUID threadId = inbound.threadId();
		if (threadId == null || inbound.msgId() == null || inbound.turnId() == null) {
			return Mono.just(malformed(threadId, traceId));
		}
		PresenceParticipant actor = connection.actor();
		if (!messageRateLimiter.tryAcquire(actor.subject())) {
			return Mono.just(new ErrorFrame(threadId, "RATE_LIMITED",
					"메시지를 너무 빠르게 보내고 있습니다. 잠시 후 다시 시도해 주세요.", traceId));
		}
		if (roomSessionRegistry.generationFor(threadId, connection.id()).isEmpty()) {
			return Mono.just(malformed(threadId, traceId));
		}
		long authorizationEpoch = collabAuthorizationRevoker.epoch(actor.subject());
		ErrorFrame forbidden = new ErrorFrame(threadId, "FORBIDDEN", "이 방에 메시지를 보낼 권한이 없습니다.", traceId);
		return Mono.zip(threadMembershipService.isActiveParticipant(threadId, connection.userId()),
						threadMembershipService.kindOf(threadId))
				.flatMap(check -> {
					if (!check.getT1() || check.getT2().filter(kind -> kind == ThrKind.COLLAB).isEmpty()) {
						return Mono.just((WsFrame) forbidden);
					}
					return threadMembershipService.canEnterWorkspace(threadId, actor.subject())
							.flatMap(inWorkspace -> !inWorkspace
									? Mono.just((WsFrame) forbidden)
									: Mono.fromCallable(() -> msgAskService.resolveBlocking(threadId, inbound.msgId(),
												connection.userId()))
											.subscribeOn(Schedulers.boundedElastic())
											.flatMap(target -> target.rejection() != null
													? Mono.just((WsFrame) new ErrorFrame(threadId, target.rejection().name(),
															target.rejection().message(), traceId))
													: rejectIfLocked(new ChatMessageCommand(threadId, ThrKind.COLLAB,
															connection.userId(), actor.subject(), actor.displayName(),
															target.content(), target.files(), inbound.model(),
															inbound.timeZone(), null, inbound.turnId(), connection.id(),
															traceId, null, inbound.msgId(), target.createdAt(), target.handoff()), traceId,
															authorizationEpoch)));
				})
				.onErrorResume(error -> {
					log.error("WebSocket ask failed threadId={} traceId={}", threadId, traceId, error);
					return Mono.just(new ErrorFrame(threadId, "INTERNAL_ERROR", "메시지를 처리하지 못했습니다.", traceId));
				});
	}

	private Mono<WsFrame> handleChatMessage(InboundChatMessage inbound, Connection connection, String traceId) {
		UUID threadId = inbound.threadId();
		boolean hasAttachments = inbound.attachmentIds() != null && !inbound.attachmentIds().isEmpty();
		if (threadId == null || inbound.content() == null || (inbound.content().isBlank() && !hasAttachments)) {
			return Mono.just(malformed(threadId, traceId));
		}

		// 한도를 넘으면 이 프레임만 버리고 연결은 유지한다(이슈 #74). DIRECT bootstrap 예외도 이
		// 한도를 그대로 받는다(이슈 #162, §2.1) — 구독 없이 반복 시도해도 DB를 무한히 못 두드린다.
		PresenceParticipant actor = connection.actor();
		if (!messageRateLimiter.tryAcquire(actor.subject())) {
			log.debug("WebSocket message rate limited threadId={} traceId={}", threadId, traceId);
			return Mono.just(new ErrorFrame(threadId, "RATE_LIMITED",
					"메시지를 너무 빠르게 보내고 있습니다. 잠시 후 다시 시도해 주세요.", traceId, inbound.clientMsgId()));
		}

		// 방금 방에 보인 메시지를 다시 보냈으면 그때의 에코를 이 연결에만 돌려준다(이슈 #564) — 끊긴 사이 에코를 놓친 화면이 다시
		// 보낸 것이라, 또 올리면 방에 두 번 보인다. 첨부는 앞의 메시지에 이미 붙어 아래 확인에서 거절되므로 그 전에 본다.
		Optional<WsFrame> shown = shownEcho(inbound, connection);
		if (shown.isPresent()) {
			return Mono.just(shown.get());
		}

		// 첨부는 방송 프레임에 이름을 실어야 해서 저장 전에 확인한다. 본인이 올렸고 아직 다른 발화에
		// 실리지 않은 것만 받는다 — 아니면 이 프레임만 거절하고 연결은 유지한다.
		// 첨부가 없으면 부르지 않는다 — 트랜잭션이라 빈 목록으로 불러도 DB 연결을 얻는다(이슈 #561).
		Mono<List<MsgFile>> resolved = hasAttachments
				? Mono.fromCallable(() -> msgFileService.resolveForMessageBlocking(connection.userId(),
								inbound.attachmentIds(), inbound.clientMsgId()))
						.subscribeOn(Schedulers.boundedElastic())
				: Mono.just(List.of());
		return resolved
				.flatMap(files -> routeChatMessage(inbound, files, connection, actor, traceId))
				// 대기열에 있던 앞의 메시지가 첨부를 확인하는 사이에 올라가 첨부를 가져갔을 수 있다 — 그러면 거절이 아니라 그 에코다.
				.onErrorResume(MsgFileRejectedException.class, error -> Mono.just(shownEcho(inbound, connection)
						.orElseGet(() -> new ErrorFrame(threadId, error.getCode(), error.getMessage(), traceId,
								inbound.clientMsgId()))))
				// 여기서 놓치면 인바운드 처리 전체가 에러로 끝나 이 연결의 다른 방까지 끊긴다(이슈 #561).
				.onErrorResume(error -> {
					log.error("WebSocket chat message failed threadId={} traceId={} connectionId={} attachments={}",
							threadId, traceId, connection.id(), hasAttachments ? inbound.attachmentIds().size() : 0, error);
					return Mono.just(new ErrorFrame(threadId, "INTERNAL_ERROR", "메시지를 처리하지 못했습니다.", traceId,
							inbound.clientMsgId()));
				});
	}

	/** 이 메시지가 방금 방에 보였으면 그때의 에코. 구독 중인 연결에만 준다 — 나갔거나 권한을 잃은 뒤에는 방의 글을 돌려주지 않는다. */
	private Optional<WsFrame> shownEcho(InboundChatMessage inbound, Connection connection) {
		if (inbound.clientMsgId() == null
				|| roomSessionRegistry.generationFor(inbound.threadId(), connection.id()).isEmpty()) {
			return Optional.empty();
		}
		String subject = connection.actor().subject();
		return threadMessageDispatcher.shownMessage(inbound.threadId(), subject, inbound.clientMsgId())
				.map(message -> message.forRecipient(subject));
	}

	private Mono<WsFrame> routeChatMessage(InboundChatMessage inbound, List<MsgFile> files, Connection connection,
			PresenceParticipant actor, String traceId) {
		UUID threadId = inbound.threadId();
		// 구독하지 않은 방에는 원래 말할 수 없다(이슈 #161). 단, 구독되지 않은 첫 발화는 DIRECT
		// bootstrap 후보다(이슈 #162) — 그 경로로 넘긴다.
		if (roomSessionRegistry.generationFor(threadId, connection.id()).isEmpty()) {
			if (inbound.clientMsgId() == null || inbound.turnId() == null) {
				return Mono.just(malformed(threadId, traceId));
			}
			return detached(bootstrapDirect(threadId, connection, actor, inbound, files, traceId));
		}
		long authorizationEpoch = collabAuthorizationRevoker.epoch(actor.subject());

		// kind는 dispatcher가 DIRECT·COLLAB을 가르는 데 필요하다(이슈 #162) — 참가자 재확인과
		// 함께 조회해 왕복을 하나 더 늘리지 않는다.
		return Mono.zip(threadMembershipService.isActiveParticipant(threadId, connection.userId()),
						threadMembershipService.kindOf(threadId))
				.flatMap(check -> {
					boolean participant = check.getT1();
					Optional<ThrKind> kind = check.getT2();
					if (!participant) {
						return Mono.just(new ErrorFrame(threadId, "FORBIDDEN",
								"이 방에 메시지를 보낼 권한이 없습니다.", traceId, inbound.clientMsgId()));
					}
					if (kind.isEmpty()) {
						return Mono.just(new ErrorFrame(threadId, "FORBIDDEN",
								"이 방에 메시지를 보낼 권한이 없습니다.", traceId, inbound.clientMsgId()));
					}
					if (kind.get() == ThrKind.DIRECT) {
						if (inbound.clientMsgId() == null || inbound.turnId() == null) {
							return Mono.just(malformed(threadId, traceId));
						}
						return threadMembershipService.canUseDirect(threadId, connection.userId(), actor.subject())
								.flatMap(owner -> owner
										? detached(prepareDirectTurn(threadId, connection.userId(), inbound.content(),
												fileIdsOf(files), inbound.clientMsgId())
								.flatMap(stored -> stored.replay()
										? handleDirectReplay(threadId, connection, actor, inbound, files, traceId, stored)
										: dispatchDirect(threadId, connection, actor, inbound, files, traceId, stored))
								.onErrorResume(IdempotencyKeyConflictException.class,
										error -> Mono.just(idempotencyConflict(threadId, traceId)))
								.onErrorResume(ThreadLockedException.class,
										error -> Mono.just(threadLocked(threadId, traceId, inbound.clientMsgId())))
								.onErrorResume(error -> reportDirectReserveFailure(threadId, inbound, traceId, error)))
										: Mono.just(new ErrorFrame(threadId, "FORBIDDEN",
												"이 방에 메시지를 보낼 권한이 없습니다.", traceId, inbound.clientMsgId())));
					}
					// 구독 뒤에 워크스페이스를 못 보게 된 사람(인사이동 등)도 참가자 재확인과 같은 이유로 여기서 막는다.
					return threadMembershipService.canEnterWorkspace(threadId, actor.subject())
							.flatMap(inWorkspace -> inWorkspace
									? handoffOf(threadId, inbound.handoffMsgId())
											.flatMap(handoff -> rejectIfLocked(new ChatMessageCommand(threadId, kind.get(),
													connection.userId(), actor.subject(), actor.displayName(), inbound.content(),
													files, inbound.model(), inbound.timeZone(), inbound.clientMsgId(),
													inbound.turnId(), connection.id(), traceId, null, null, null,
													handoff.orElse(null)), traceId, authorizationEpoch))
									: Mono.just(new ErrorFrame(threadId, "FORBIDDEN",
											"이 방에 메시지를 보낼 권한이 없습니다.", traceId, inbound.clientMsgId())));
				})
				.onErrorResume(error -> {
					log.error("WebSocket membership re-check failed threadId={} traceId={}",
							threadId, traceId, error);
					return Mono.just(new ErrorFrame(threadId, "INTERNAL_ERROR",
							"메시지를 처리하지 못했습니다.", traceId, inbound.clientMsgId()));
				});
	}

	/**
	* 1:1 질문을 저장해 dispatcher에 넘기는 일을 연결과 떼어 놓는다(이슈 #573). 연결이 끊기면 인바운드 처리가 취소되는데, 저장한 뒤
	* 넘기기 전에 취소되면 답변이 PENDING에 머문다. 저장된 결과를 돌려줄 차례면 연결이 닫힌 뒤에는 하지 않는다(answerDirectReplay).
	*
	* 저장이 커밋된 뒤 넘길 때까지 DB를 읽지 않는다 — 사이가 벌어지면 다시 온 같은 질문이 살아 있는 답변을 고아로 본다(recheckOrphan).
	*/
	private static Mono<WsFrame> detached(Mono<WsFrame> work) {
		return Mono.defer(() -> {
			Mono<WsFrame> running = work.cache();
			running.subscribe();
			return running;
		});
	}

	/** 이어받겠다고 한 앞 전문가 답변(이슈 #547)을 확인한다. 어긋나면 비운다 — 참조 없는 일반 멘션으로 보낸다. */
	private Mono<Optional<Handoff>> handoffOf(UUID threadId, UUID answerMsgId) {
		if (answerMsgId == null) {
			return Mono.just(Optional.empty());
		}
		return Mono.fromCallable(() -> Optional.ofNullable(msgHandoffService.resolveBlocking(threadId, answerMsgId)))
				.subscribeOn(Schedulers.boundedElastic());
	}

	/**
	* 기존 DIRECT 방에 이어 쓰는 발화마다 HUMAN·PENDING AGENT를 미리 예약한다(이슈 #162) — dispatcher가
	* 이 값을 그대로 재사용해 중복 PENDING·seq를 만들지 않는다. bootstrap(첫 발화)은 별도 경로에서
	* 이미 예약을 마친 뒤에만 이 핸들러로 들어오므로 여기서는 "기존 방 이어쓰기"만 다룬다.
	*
	* idempotencyKey가 이미 쓰인 적 있으면(이슈 #233) 질문을 또 저장하지 않는다. 답하지 못하고 끝난 질문이면(FAILED·DENIED) 새 답변
	* 자리를 만들어 새 질문처럼 StoredTurn.replay()=false로 돌려주고(이슈 #572), 그 밖에는 저장된 결과를 replay()=true로 돌려준다 —
	* 호출부가 그 경우를 보고 별도로 분기한다.
	*
	* 같은 방에 같은 질문이 겹쳐 오면 서비스가 방 행을 잠그고 키를 읽으므로 부딪히지 않는다 — 뒤의 것이 기다렸다가 앞의 결과를 본다.
	* 같은 키를 다른 방에 함께 쓴 때만 줄을 서지 않아 키에서 부딪힌다. 한 번 더 하면 앞의 키를 보고 IdempotencyKeyConflictException으로
	* 거절한다 — 저장 실패로 알리지 않으려고 다시 한다.
	*/
	private Mono<DirectChatTurnService.StoredTurn> prepareDirectTurn(UUID threadId, UUID userId, String content,
			List<UUID> fileIds, String idempotencyKey) {
		Mono<DirectChatTurnService.StoredTurn> turn = Mono
				.fromCallable(() -> directChatTurnService.prepareExistingWithPendingAgentBlocking(threadId, userId,
						content, fileIds, idempotencyKey))
				.subscribeOn(Schedulers.boundedElastic());
		return turn.onErrorResume(DataIntegrityViolationException.class, error -> turn);
	}

	private static List<UUID> fileIdsOf(List<MsgFile> files) {
		return files.stream().map(MsgFile::getId).toList();
	}

	private static ChatMessageCommand.ReservedTurn toReservedTurn(DirectChatTurnService.StoredTurn stored) {
		return new ChatMessageCommand.ReservedTurn(stored.humanMessageId(), stored.humanSeq(),
				stored.agentMessageId(), stored.agentSeq(), stored.humanCreatedAt(), stored.agentCreatedAt());
	}

	private static ErrorFrame idempotencyConflict(UUID threadId, String traceId) {
		return new ErrorFrame(threadId, "IDEMPOTENCY_KEY_CONFLICT", "이미 다른 내용으로 쓰인 요청 id입니다.", traceId);
	}

	private static ErrorFrame threadLocked(UUID threadId, String traceId, String clientMsgId) {
		return new ErrorFrame(threadId, "THREAD_LOCKED", "잠기거나 보관된 방에는 메시지를 보낼 수 없습니다.", traceId,
				clientMsgId);
	}

	/**
	* replay 응답(이슈 #233) — AGENT 턴의 현재 상태에 따른 답을 질문의 에코와 함께 이 커넥션에만
	* 돌려준다(answerAfterEcho). 잠금 확인·dispatcher 큐를 거치지 않는다 — 새 발화가 아니라 기존 결과를
	* 돌려주는 것뿐이라 FIFO·레이트리밋(#74)을 소모하지 않는다.
	*
	* 그 턴이 아직 살아있으면(진행 중이거나 FIFO 대기 중이거나 워커가 아직 안 꺼낸 —
	* ThreadMessageDispatcher.liveAnswer 참고) 지금까지 누적된 내용(대기 중이면 빈 문자열)을 content에 담아 보낸다 —
	* 화면은 content로 앞부분을 맞추고 이어 오는 조각은 위치로 붙인다(이슈 #413). 이미 끝났으면(COMPLETE·CANCELLED)
	* 저장된 결과를 보낸다. DB는 PENDING인데 메모리 어디에도(활성·대기·인플라이트) 없으면 잠깐 뒤 다시 보고(recheckOrphan),
	* 그대로면(서버 재시작 등으로 진짜 고아) 복구해 다시 묻는다. 그 사이 답하지 못하고 끝났으면(FAILED·DENIED) 실패를 돌려주지 않고
	* 저장 단계로 돌아가 다시 묻는다(이슈 #572). 다시 묻는 질문의 에코는 새 발화처럼 dispatcher가 방송한다.
	*/
	private Mono<WsFrame> handleDirectReplay(UUID threadId, Connection connection, PresenceParticipant actor,
			InboundChatMessage inbound, List<MsgFile> files, String traceId, DirectChatTurnService.StoredTurn stored) {
		return answerDirectReplay(threadId, connection, actor, inbound, files, traceId, stored, false, 0);
	}

	/**
	* 저장돼 있거나 흐르는 답을 돌려주며 그 바로 앞에 질문의 에코를 보낸다(이슈 #569). 화면은 에코를 받으면 그 질문이 닿은 것으로 보고
	* 이력으로 더 확인하지 않는다. 그래서 에코만 먼저 방송하면, 그 사이 연결을 갈아 끼운 화면은 에코만 새 연결로 받고 옛 연결로 간 답이나
	* 오류를 놓친 줄 모른다. 방송은 다른 스레드가 내보내 답보다 늦을 수도 있어 답과 같은 길로 보낸다 — 다른 탭은 처음 물을 때의 방송이나
	* 이력으로 이미 받는다.
	*/
	private static WsFrame answerAfterEcho(ChatAnswerFrame answer, Connection connection, PresenceParticipant actor,
			InboundChatMessage inbound, List<MsgFile> files, DirectChatTurnService.StoredTurn stored) {
		connection.send(new ChatMessageFrame(inbound.threadId(), stored.humanMessageId(), inbound.clientMsgId(),
				inbound.turnId(), stored.humanSeq(), actor.subject(), actor.displayName(), inbound.content(),
				files.stream().map(MsgFileView::from).toList(), false, stored.humanCreatedAt(), null));
		return answer;
	}

	/** 답변의 지금 상태로 답한다. rechecked는 고아로 보인 이 답변을 이미 다시 봤다는 뜻이고, reprepares는 저장 단계로 되돌아간 횟수다. */
	private Mono<WsFrame> answerDirectReplay(UUID threadId, Connection connection, PresenceParticipant actor,
			InboundChatMessage inbound, List<MsgFile> files, String traceId,
			DirectChatTurnService.StoredTurn stored, boolean rechecked, int reprepares) {
		if (connection.isClosed()) {
			// 돌려줄 곳이 없다. 고아로 보여도 복구하지 않는다 — 저장이 늦은 답변을 고아로 잘못 볼 수 있다.
			return Mono.empty();
		}
		// 지금까지 내용은 delta가 아니라 content에 싣는다(이슈 #413 결정 12) — delta에 실으면 이어 오는 조각과 겹쳐
		// 글자가 두 번 보였다(이슈 #413). 화면은 content로 앞부분을 맞추고 조각은 위치(offset)로 이어 붙인다.
		// 이미 끝 프레임을 냈지만 다음 턴으로 넘어가기 전이면 그 끝 프레임으로 답한다 — 흐르는 중으로 답하면 끝 프레임이
		// 이미 지나가 화면이 "생성 중"에 머문다(이슈 #413).
		// 실패로 끝났으면 저장되는 짧은 사이일 뿐이다 — 실패를 돌려주지 않고 아래에서 저장된 상태를 보고 다시 묻는다(이슈 #572).
		Optional<ThreadMessageDispatcher.LiveAnswer> live =
				threadMessageDispatcher.liveAnswer(threadId, stored.agentMessageId())
						.filter(answer -> answer.endFrame() == null
								|| answer.endFrame().status() != ChatAnswerStatus.FAILED);
		if (live.isPresent()) {
			if (live.get().endFrame() != null) {
				return Mono.just(answerAfterEcho(live.get().endFrame().forRecipient(actor.subject()), connection, actor,
						inbound, files, stored));
			}
			return Mono.just(answerAfterEcho(new ChatAnswerFrame(threadId, stored.agentMessageId(), inbound.turnId(),
					threadMessageDispatcher.resolveModelId(inbound.model()), stored.agentSeq(), "", List.of(), false,
					ChatAnswerStatus.STREAMING, null, null, null, live.get().content(), true, null,
					stored.humanMessageId(), null), connection, actor, inbound, files, stored));
		}

		return switch (stored.agentStatus()) {
			case COMPLETE -> Mono
					.fromCallable(() -> directChatTurnService.findAgentMessage(stored.agentMessageId()))
					.subscribeOn(Schedulers.boundedElastic())
					.map(msg -> answerAfterEcho(new ChatAnswerFrame(threadId, stored.agentMessageId(), inbound.turnId(),
							threadMessageDispatcher.resolveModelId(inbound.model()), stored.agentSeq(), "",
							msg.map(m -> Citation.fromSrcJson(objectMapper, m.getSrcJson())).orElse(List.of()), false,
							ChatAnswerStatus.DONE, null, null, null, msg.map(Msg::getContent).orElse(""), true, null,
							stored.humanMessageId(), null, List.of(), false, null, false,
							msg.map(m -> AnswerTrace.webNotice(objectMapper, m.getPylJson())).orElse(null)),
							connection, actor, inbound, files, stored));
			case CANCELLED -> Mono
					.fromCallable(() -> directChatTurnService.findAgentMessage(stored.agentMessageId()))
					.subscribeOn(Schedulers.boundedElastic())
					.map(msg -> answerAfterEcho(new ChatAnswerFrame(threadId, stored.agentMessageId(), inbound.turnId(),
							threadMessageDispatcher.resolveModelId(inbound.model()), stored.agentSeq(), "", List.of(), false,
							ChatAnswerStatus.CANCELLED, null, null, null, null, null, null, stored.humanMessageId(), null,
							List.of(), false, null, false, null,
							msg.map(m -> SeenGrade.secret(objectMapper, m.getGrdJson())).orElse(false)),
							connection, actor, inbound, files, stored));
			case FAILED, DENIED -> reprepare(threadId, connection, actor, inbound, files, traceId,
					prepareDirectTurn(threadId, connection.userId(), inbound.content(), fileIdsOf(files),
							inbound.clientMsgId()),
					reprepares);
			case PENDING -> rechecked
					? reprepare(threadId, connection, actor, inbound, files, traceId,
							recoverOrphanedDirect(threadId, connection.userId(), inbound, stored), reprepares)
					: recheckOrphan(threadId, connection, actor, inbound, files, traceId, stored,
							reprepares);
		};
	}

	/**
	* 저장 단계로 돌아가 그 결과로 잇는다(이슈 #572). 다시 묻게 됐으면 dispatcher에 넘기고, 다른 요청이 먼저 다시 물었으면(replay) 그
	* 답변의 상태를 처음부터 다시 본다 — 막 저장돼 아직 dispatcher에 들어가지 않았을 수 있어 고아 확인도 새로 한다.
	*/
	private Mono<WsFrame> reprepare(UUID threadId, Connection connection, PresenceParticipant actor,
			InboundChatMessage inbound, List<MsgFile> files, String traceId,
			Mono<DirectChatTurnService.StoredTurn> preparing, int reprepares) {
		if (reprepares >= MAX_DIRECT_REPREPARES) {
			log.warn("1:1 질문을 다시 묻지 못했다 — 답변이 되풀이해 끝났다 threadId={} traceId={}", threadId, traceId);
			return Mono.just(new ErrorFrame(threadId, "INTERNAL_ERROR", "메시지를 처리하지 못했습니다.", traceId,
					inbound.clientMsgId()));
		}
		return preparing
				.flatMap(stored -> stored.replay()
						? answerDirectReplay(threadId, connection, actor, inbound, files, traceId, stored,
								false, reprepares + 1)
						: dispatchDirect(threadId, connection, actor, inbound, files, traceId, stored));
	}

	/**
	* PENDING인데 메모리에 없다고 다 고아는 아니다(이슈 #564) — 앞의 연결로 온 같은 질문이 저장을 마치고 dispatcher에 들어가기
	* 직전이거나, 답이 끝나 결과를 저장하는 중일 수 있다. 바로 복구하면 살아 있는 답변을 실패로 닫고 같은 질문에 또 답한다.
	* 잠깐 뒤 상태를 다시 읽고, 그대로일 때만 복구한다.
	*/
	private Mono<WsFrame> recheckOrphan(UUID threadId, Connection connection, PresenceParticipant actor,
			InboundChatMessage inbound, List<MsgFile> files, String traceId,
			DirectChatTurnService.StoredTurn stored, int reprepares) {
		return Mono.delay(ORPHAN_RECHECK_DELAY)
				.then(Mono.fromCallable(() -> directChatTurnService.findAgentMessage(stored.agentMessageId()))
						.subscribeOn(Schedulers.boundedElastic()))
				.flatMap(found -> answerDirectReplay(threadId, connection, actor, inbound, files, traceId,
						found.map(message -> stored.withAgentStatus(message.getStatus())).orElse(stored), true, reprepares));
	}

	/**
	* DB는 PENDING인데 메모리상 활성 턴이 어디에도 없는(서버 재시작 등으로 고아가 된) 경우를
	* 복구한다(이슈 #233) — 그 답변을 FAILED로 닫고 같은 질문에 새 답변 자리를 만든다.
	*/
	private Mono<DirectChatTurnService.StoredTurn> recoverOrphanedDirect(UUID threadId, UUID userId,
			InboundChatMessage inbound, DirectChatTurnService.StoredTurn orphaned) {
		return Mono.fromCallable(() -> directChatTurnService.recoverOrphanedTurnBlocking(threadId, userId,
						inbound.content(), inbound.clientMsgId(), orphaned.agentMessageId()))
				.subscribeOn(Schedulers.boundedElastic());
	}

	/** 새로 저장했거나 다시 묻는 1:1 질문을 dispatcher에 넘긴다. 모델은 이번 요청이 고른 것이다 — 바꾼 모델로 다시 묻는다(이슈 #572). */
	private Mono<WsFrame> dispatchDirect(UUID threadId, Connection connection, PresenceParticipant actor,
			InboundChatMessage inbound, List<MsgFile> requested, String traceId,
			DirectChatTurnService.StoredTurn stored) {
		List<MsgFile> files = stored.files() == null ? requested : stored.files();
		return dispatch(new ChatMessageCommand(threadId, ThrKind.DIRECT, connection.userId(), actor.subject(),
				actor.displayName(), inbound.content(), files, inbound.model(), inbound.timeZone(),
				inbound.clientMsgId(), inbound.turnId(), connection.id(), traceId, toReservedTurn(stored)), traceId, -1);
	}

	/**
	* 1:1 질문이나 다시 물을 답변 자리를 저장하지 못했다고 보낸 연결에만, 어느 메시지인지와 함께 알린다(이슈 #569). 화면은 그 질문을
	* 되돌려 주고 입력창을 푼다. 실은 저장됐더라도(커밋 직후 끊김 등) 같은 id로 다시 보내면 그 질문을 이어 쓴다.
	*/
	private static Mono<WsFrame> reportDirectReserveFailure(UUID threadId, InboundChatMessage inbound, String traceId,
			Throwable error) {
		log.error("DIRECT 발화 저장 실패 threadId={} traceId={}", threadId, traceId, error);
		return Mono.just(new ErrorFrame(threadId, "INTERNAL_ERROR", "메시지를 처리하지 못했습니다.", traceId,
				inbound.clientMsgId()));
	}

	/**
	* 구독되지 않은 첫 chat.message에만 여는 DIRECT bootstrap 경로다(이슈 #162, §2.1). 요청자가
	* 소유할 수 있는 새·기존 DIRECT 방을 원자적으로 만들거나 재확인한 뒤, 성공하면 이 연결을 presence
	* 없는 경로로 자동 구독하고 같은 발화를 정상 dispatch로 흘려보낸다. 클라이언트 sessionId 충돌
	* (동시 최초 생성)은 #159와 같은 패턴으로 재조회해 이어 쓴다.
	*
	* 기존 방이 COLLAB이거나 남의 것이면 DirectChatTurnService가 404를 던진다 — 존재를 드러내지
	* 않으면서도 클라이언트의 기존 NOT_SUBSCRIBED 재구독 복구 경로를 그대로 태우려고 이 경우도
	* NOT_SUBSCRIBED로 답한다. 진짜 권한이 없으면 뒤이은 room.subscribe가 기존 FORBIDDEN으로
	* 마무리한다 — 새 오류 의미를 만들지 않는다.
	*/
	private Mono<WsFrame> bootstrapDirect(UUID threadId, Connection connection, PresenceParticipant actor,
			InboundChatMessage inbound, List<MsgFile> files, String traceId) {
		// 첨부만 보낸 첫 발화는 본문이 비어 있어 첫 파일 이름을 제목으로 쓴다.
		String title = titleFor(inbound.content().isBlank() && !files.isEmpty()
				? files.get(0).getFileName() : inbound.content());
		List<UUID> fileIds = fileIdsOf(files);
		return Mono
				.fromCallable(() -> directChatTurnService.prepareOrCreateWithPendingAgentBlocking(threadId,
						connection.userId(), inbound.content(), fileIds, title, inbound.clientMsgId()))
				.subscribeOn(Schedulers.boundedElastic())
				.onErrorResume(DataIntegrityViolationException.class,
						error -> Mono.fromCallable(() -> directChatTurnService
										.prepareExistingWithPendingAgentBlocking(threadId, connection.userId(),
												inbound.content(), fileIds, inbound.clientMsgId()))
								.subscribeOn(Schedulers.boundedElastic()))
				.flatMap(stored -> completeBootstrap(threadId, connection, actor, inbound, files, traceId, stored))
				.onErrorResume(IdempotencyKeyConflictException.class,
						error -> Mono.just(idempotencyConflict(threadId, traceId)))
				.onErrorResume(ThreadLockedException.class,
						error -> Mono.just(threadLocked(threadId, traceId, inbound.clientMsgId())))
				.onErrorResume(ResponseStatusException.class, error -> {
					int status = error.getStatusCode().value();
					if (status == HttpStatus.NOT_FOUND.value())
						return Mono.just(notSubscribed(threadId, traceId, inbound.clientMsgId()));
					if (status == HttpStatus.FORBIDDEN.value())
						return Mono.just(new ErrorFrame(threadId, "FORBIDDEN", "이 방에 메시지를 보낼 권한이 없습니다.", traceId,
								inbound.clientMsgId()));
					if (status == HttpStatus.SERVICE_UNAVAILABLE.value())
						return Mono.just(new ErrorFrame(threadId, "SERVICE_UNAVAILABLE", "대화 서비스를 사용할 수 없습니다.", traceId,
								inbound.clientMsgId()));
					return Mono.error(error);
				})
				.onErrorResume(error -> {
					log.error("DIRECT bootstrap 실패 threadId={} traceId={}", threadId, traceId, error);
					return Mono.just(new ErrorFrame(threadId, "INTERNAL_ERROR", "방을 시작하지 못했습니다.", traceId,
							inbound.clientMsgId()));
				});
	}

	/**
	* bootstrap 트랜잭션 성공 뒤 자동 구독하고 같은 발화를 dispatch로 흘려보낸다(이슈 #162). 그 사이 연결이 닫혔거나 구독하지 못해도
	* 저장한 질문은 넘긴다(이슈 #573).
	*/
	private Mono<WsFrame> completeBootstrap(UUID threadId, Connection connection, PresenceParticipant actor,
			InboundChatMessage inbound, List<MsgFile> files, String traceId,
			DirectChatTurnService.StoredTurn stored) {
		try {
			subscribe(connection, threadId, false);
		} catch (RuntimeException error) {
			log.error("DIRECT 자동 구독 실패 threadId={} traceId={}", threadId, traceId, error);
		}
		if (stored.replay()) {
			return handleDirectReplay(threadId, connection, actor, inbound, files, traceId, stored);
		}
		return dispatchDirect(threadId, connection, actor, inbound, files, traceId, stored);
	}

	/** DIRECT 자동 생성 제목 — 첫 HUMAN 발화를 trim하고 50자를 넘으면 자른다(#158/#159와 동일 규칙). */
	private static String titleFor(String content) {
		String trimmed = content.trim();
		return trimmed.length() > TITLE_MAX_LENGTH ? trimmed.substring(0, TITLE_MAX_LENGTH) : trimmed;
	}

	/**
	* DB에서는 방 종류와 1:1의 소유자만 본다 — 멈출 대상은 메모리에 있는 턴이고, 누가 불렀는지도 디스패처가
	* 들고 있다. 보낸 연결이 아니라 사람(subject)으로 찾아, 요청한 사람은 방을 떠났다 돌아와도 멈출 수 있다(이슈 #413). 참가자 재확인을 하지 않는 이유도 같다: 방에서 빠진 사람이 자기가 띄운 턴을 거두는 것을
	* 막을 이유가 없다. 발화 빈도 제한(#74)에도 세지 않는다 — 발화가 아니고 비용도 없다.
	*
	* 이 커넥션이 구독하지 않은 방의 취소는 찾을 턴이 없는 것과 같다 — 조용히 넘어간다.
	*
	* DB 오류로 멈추지 못하면 로그만 남기고 연결은 유지한다(이슈 #561). 화면에는 알리지 않는다 — 중지 버튼이 남아 있어 다시
	* 누르면 되고, 오류를 보내면 1:1 화면이 "다시 시도"를 붙여 질문을 또 보내게 한다.
	*/
	private Mono<WsFrame> handleCancel(InboundChatCancel inbound, Connection connection, String traceId) {
		if (inbound.threadId() == null || inbound.turnId() == null) {
			return Mono.just(malformed(inbound.threadId(), traceId));
		}
		Optional<UUID> generation = roomSessionRegistry.generationFor(inbound.threadId(), connection.id());
		if (generation.isEmpty()) {
			return Mono.empty();
		}
		return threadMembershipService.kindOf(inbound.threadId())
				.<WsFrame>flatMap(kind -> {
					if (kind.filter(value -> value == ThrKind.DIRECT).isPresent()) {
						return threadMembershipService.isActiveDirectOwner(inbound.threadId(), connection.userId())
								.flatMap(owner -> owner
										? Mono.<WsFrame>fromRunnable(() -> threadMessageDispatcher.cancel(inbound.threadId(),
												inbound.turnId(), connection.actor().subject()))
										: Mono.just(new ErrorFrame(inbound.threadId(), "FORBIDDEN",
												"이 방의 AI 응답을 취소할 권한이 없습니다.", traceId)));
					}
					if (kind.isPresent()) {
						threadMessageDispatcher.cancel(inbound.threadId(), inbound.turnId(), connection.actor().subject());
					}
					return Mono.empty();
				})
				.onErrorResume(error -> {
					log.error("WebSocket cancel failed threadId={} traceId={}", inbound.threadId(), traceId, error);
					return Mono.empty();
				});
	}

	/**
	* 방 하나를 이 커넥션에 건다(이슈 #161). 인가는 여기서 한 번 하고, 발화마다 다시 한다
	* (handleChatMessage) — 구독 뒤에 참가자에서 빠진 사람이 같은 구독으로 계속 말할 수 없게.
	* 협업방은 참가자이면서 그 방의 워크스페이스를 볼 수 있어야 한다. 못 보는 경우도 같은 FORBIDDEN이다.
	*
	* 참가자가 아니면 FORBIDDEN을 그 방 threadId로 돌려주고 커넥션은 유지한다 — 다른 방 구독까지 끊을
	* 이유가 없다. 화면(room-state.ts)은 이 코드를 받으면 그 방을 닫고 다시 구독하지 않는다.
	*
	* 인바운드는 커넥션마다 순서대로 처리되므로(concatMap), 이 Mono가 끝나야 뒤따라 온 발화가 처리된다
	* — 클라이언트는 구독 프레임 바로 뒤에 발화를 이어 보내도 된다.
	*/
	private Mono<WsFrame> handleSubscribe(UUID threadId, Connection connection, String traceId) {
		if (threadId == null) {
			return Mono.just(malformed(null, traceId));
		}
		if (roomSessionRegistry.generationFor(threadId, connection.id()).isPresent()) {
			return Mono.empty();
		}
		long authorizationEpoch = collabAuthorizationRevoker.epoch(connection.actor().subject());
		return threadMembershipService.isActiveParticipant(threadId, connection.userId())
				.flatMap(participant -> participant
						? threadMembershipService.kindOf(threadId).flatMap(kind -> {
							if (kind.filter(value -> value == ThrKind.DIRECT).isPresent()) {
								return threadMembershipService.canUseDirect(threadId, connection.userId(),
												connection.actor().subject())
										.flatMap(owner -> owner
												? Mono.<WsFrame>fromRunnable(() -> subscribe(connection, threadId, false))
												: Mono.just(new ErrorFrame(threadId, "FORBIDDEN", "이 방에 들어갈 권한이 없습니다.", traceId)));
							}
							if (kind.isEmpty()) {
								return Mono.just(new ErrorFrame(threadId, "FORBIDDEN", "이 방에 들어갈 권한이 없습니다.", traceId));
							}
							return threadMembershipService.canEnterWorkspace(threadId, connection.actor().subject())
									.flatMap(inWorkspace -> inWorkspace
											? Mono.<WsFrame>defer(() -> {
												boolean current = collabAuthorizationRevoker.ifCurrent(
														connection.actor().subject(), authorizationEpoch, () -> {
															subscribe(connection, threadId);
															return null;
														}).current();
												return current ? Mono.empty()
														: Mono.just(new ErrorFrame(threadId, "FORBIDDEN",
																"이 방에 들어갈 권한이 없습니다.", traceId));
											})
											: Mono.just(new ErrorFrame(threadId, "FORBIDDEN", "이 방에 들어갈 권한이 없습니다.",
													traceId)));
						})
						: Mono.just(new ErrorFrame(threadId, "FORBIDDEN", "이 방에 들어갈 권한이 없습니다.", traceId)))
				.onErrorResume(error -> {
					log.error("WebSocket room subscription failed threadId={} traceId={}", threadId, traceId, error);
					return Mono.just(new ErrorFrame(threadId, "INTERNAL_ERROR", "방 구독을 처리하지 못했습니다.",
							traceId));
				});
	}

	/** COLLAB 구독 진입점 — presence 방송을 켠 채로 {@link #subscribe(Connection, UUID, boolean)}를 부른다. */
	private void subscribe(Connection connection, UUID threadId) {
		subscribe(connection, threadId, true);
	}

	/**
	* 방에 등록하고 그 방의 프레임을 이 커넥션 outbound에 끼워 넣는다. 참여자 스냅샷(#26)은 방송이
	* 아니라 이 구독의 값이라 방 버퍼 밖에서 맨 앞에 붙인다 — 클라이언트는 이것을 구독 완료로 읽는다.
	* 그래서 방 프레임은 이것을 내보내기 전에 이미 받고 있어야 한다({@link #receiveRoom}). 명단은 받기 시작한 뒤에 다시 뜬다 —
	* 등록할 때의 명단에는 등록하고 받기 시작하기 전에 들어온 사람이 빠지고 나간 사람이 남는다. 그 통보도 받지 못한다.
	* presenceEnabled가 false면(DIRECT, 이슈 #162) presence 자체가 없는 방이라 스냅샷을 붙이지
	* 않는다 — 붙이면 클라이언트가 참가자 0명짜리 presence 상태를 만들어야 하는 의미 없는 부담이 된다.
	* 대신 구독 완료만 알리는 {@link RoomSubscribedFrame}을 붙인다(이슈 #382).
	*
	* 강제 해지(kicked)는 registry의 방 대기열을 비우는 스레드에서, 버퍼 넘침은 그 스레드가 방 프레임을
	* 내보내는 중에 온다(이슈 #405 — registry는 잠금을 쥔 채 내보내지 않는다). 그 스레드가 이 방의 남은
	* 대기열을 계속 비우도록 해지 처리는 스레드를 옮겨서 한다.
	*/
	private void subscribe(Connection connection, UUID threadId, boolean presenceEnabled) {
		RoomSessionRegistry.RoomMembership membership =
				roomSessionRegistry.join(threadId, connection.id(), connection.actor(), presenceEnabled);
		if (connection.isClosed()) {
			// 멤버십 조회가 도는 사이 커넥션이 끝났다 — 끝날 때 돈 leaveAll이 이 방을 못 봤을 수 있다.
			leaveRoom(connection, threadId);
			return;
		}

		Sinks.One<Void> overflow = Sinks.one();
		// 입력 중 알림은 본인(같은 사람의 다른 탭 포함)에게 돌려보내지 않는다 — 방송은 sink 하나를 방 전체가
		// 공유하므로 받는 쪽에서 거른다. 한 사람에게만 가는 오류(이슈 #557)도 여기서 거르고, 같은 까닭으로 답변 프레임의
		// "내가 요청한 턴인지"(mine)도 여기서 채운다(이슈 #413). 도구 실행 전 확인(이슈 #435)도 같은 방식으로 요청자인지 채운다.
		String subject = connection.actor().subject();
		Mono<Void> ended = Mono.firstWithSignal(membership.left(), membership.kicked());
		Flux<WsFrame> roomFrames = receiveRoom(membership.frames()
				.filter(frame -> !(frame instanceof ChatTypingFrame typing && typing.subject().equals(subject))
						&& !(frame instanceof ErrorFrame error && !error.isFor(subject)))
				.map(frame -> frame instanceof ChatAnswerFrame answer ? answer.forRecipient(subject)
						: frame instanceof ChatMessageFrame message ? message.forRecipient(subject)
						: frame instanceof ToolConfirmationFrame confirmation ? confirmation.forRecipient(subject) : frame),
				ended, overflow);
		connection.attach(roomFrames.startWith(presenceEnabled
				? roomSessionRegistry.snapshotOf(threadId).orElse(membership.snapshot())
				: new RoomSubscribedFrame(threadId)));
		// 진행 중인 답의 지금 모습(지금까지 내용·실행 중 도구·생각 중)을 이 연결에만 보낸다(이슈 #413). 방 프레임을 받기
		// 시작한 뒤에 읽어야 그 사이 조각을 잃지 않는다 — 겹치는 범위는 화면이 위치로 버린다.
		threadMessageDispatcher.snapshotFor(threadId, subject).forEach(connection::send);

		membership.kicked()
				.publishOn(Schedulers.parallel())
				.doOnSuccess(ignored -> {
					log.debug("Unsubscribing evicted connection threadId={} connectionId={}", threadId,
							connection.id());
					endSubscription(connection, threadId, membership.left(), new ErrorFrame(threadId, "FORBIDDEN",
							"참여자 명단에서 제외되어 이 방 구독이 해지됐습니다.", newTraceId()));
				})
				.subscribe();
		overflow.asMono()
				.publishOn(Schedulers.parallel())
				.doOnSuccess(ignored -> {
					log.warn("Unsubscribing slow room consumer threadId={} connectionId={}", threadId,
							connection.id());
					endSubscription(connection, threadId, membership.left(), notSubscribed(threadId, newTraceId(), null));
				})
				.subscribe();
	}

	/**
	 * 서버가 이 방 구독만 푼다(참여자 제거·버퍼 넘침). 방에서 빼고, 그 연결의 left 신호가 실제로 온 뒤에
	 * 사유를 그 방 threadId로 알린다. 버퍼 넘침이면 이 연결의 방 버퍼(receiveRoom)에 아직 나가지 않은 프레임이
	 * 남아 있고, 방 프레임은 left가 와야 끊긴다 — left는 방 대기열로 나가므로(이슈 #405) 사유를 먼저 보내면 끊기기
	 * 전 방 프레임이 사유 뒤에 도착할 수 있다. 강퇴는 kicked가 이미 프레임을 끊어 순서 차이가 없지만 같은 길로
	 * 보낸다. 순서는 "남은 방 프레임 → 해지(프레임 끊김) → 사유"다.
	 */
	private void endSubscription(Connection connection, UUID threadId, Mono<Void> left, ErrorFrame reason) {
		left.subscribe(null, null, () -> connection.send(reason));
		leaveRoom(connection, threadId);
	}

	private Mono<WsFrame> handleUnsubscribe(UUID threadId, Connection connection, String traceId) {
		if (threadId == null) {
			return Mono.just(malformed(null, traceId));
		}
		leaveRoom(connection, threadId);
		return Mono.empty();
	}

	/** 방의 마지막 연결이 빠지면 소켓이 끊길 때와 똑같이 방이 비었다고 알린다 — AI 작업은 끝까지 간다(이슈 #413). */
	private void leaveRoom(Connection connection, UUID threadId) {
		roomSessionRegistry.leave(threadId, connection.id(), connection.actor())
				.ifPresent(generation -> threadMessageDispatcher.roomVacated(threadId));
	}

	/**
	* 입장 인가는 구독할 때 한 번뿐이라, 그 뒤에 참가자에서 빠진 사람이 같은 구독으로 계속 말할 수
	* 있다. 그래서 메시지마다 다시 확인한다. LOCKED·ARCHIVED로 바뀐 방도 같은 이유로 여기서
	* 재확인한다(#131) — 잠긴 뒤에도 기존 대화는 계속 읽히지만 새 메시지는 막는다. 연결은 닫지
	* 않는다 — 형식이 틀린 프레임을 에러 프레임만 돌려주고 넘어가는 것과 같은 처리다. 이미 걸린
	* 구독으로 방송이 계속 가는 것(받기)은 이슈 #135가 다룬다.
	*
	* 협업방만 여기서 본다. 1:1은 질문을 먼저 저장하므로 저장하는 트랜잭션 안에서 본다(DirectChatTurnService, 이슈 #573).
	*/
	private Mono<WsFrame> rejectIfLocked(ChatMessageCommand command, String traceId, long authorizationEpoch) {
		return threadMembershipService.isOpenForWriting(command.threadId())
				.flatMap(open -> open
						? dispatch(command, traceId, authorizationEpoch)
						: Mono.just(threadLocked(command.threadId(), traceId, command.clientMsgId())));
	}

	/**
	* 재확인 자체가 실패할 수도 있다(DB 장애 등) — 구독 시점 검사(handleSubscribe)가 같은 조회를
	* onErrorResume으로 감싸는 것과 같은 이유로, 여기서도 에러를 그대로 흘려보내지 않는다.
	* 흘려보내면 이 Mono가 합쳐지는 인바운드 처리 전체가 에러로 끝나 연결이 비정상 종료된다 —
	* "형식 오류는 연결을 유지한다"는 위 설계 의도와 반대가 된다.
	*
	* 1:1은 질문과 답변 자리가 이미 저장돼 있어, 넘기다 예외가 나면 그 답변을 닫고 나서 알린다(이슈 #573). 대기열이 가득 차 돌려받은
	* 오류는 dispatcher가 스스로 닫은 것이라 여기서 닫지 않는다.
	*/
	private Mono<WsFrame> dispatch(ChatMessageCommand command, String traceId, long authorizationEpoch) {
		try {
			if (command.kind() == ThrKind.COLLAB) {
				CollabAuthorizationRevoker.GuardedResult<Optional<ErrorFrame>> result = collabAuthorizationRevoker.ifCurrent(
						command.fromSubject(), authorizationEpoch,
						() -> threadMessageDispatcher.dispatch(command));
				if (!result.current()) {
					return Mono.just(new ErrorFrame(command.threadId(), "FORBIDDEN",
							"이 방에 메시지를 보낼 권한이 없습니다.", traceId, command.clientMsgId()));
				}
				return Mono.justOrEmpty(result.value());
			}
			return Mono.justOrEmpty(threadMessageDispatcher.dispatch(command));
		} catch (RuntimeException error) {
			log.error("WebSocket room broadcast failed threadId={} traceId={}",
					command.threadId(), traceId, error);
			WsFrame failed = new ErrorFrame(command.threadId(), "INTERNAL_ERROR",
					"메시지를 방송하지 못했습니다.", traceId, command.clientMsgId());
			return command.reservedTurn() == null ? Mono.just(failed)
					: closeUndispatched(command.reservedTurn().agentMsgId()).thenReturn(failed);
		}
	}

	/** 닫지 못해도 로그만 남긴다 — 같은 id로 다시 보내면 고아로 보고 복구한다(recheckOrphan). */
	private Mono<Void> closeUndispatched(UUID agentMsgId) {
		return Mono.<Void>fromRunnable(() -> directChatTurnService.failIfPendingBlocking(agentMsgId))
				.subscribeOn(Schedulers.boundedElastic())
				.doOnError(error -> log.error("넘기지 못한 1:1 답변을 닫지 못했다 msgId={}", agentMsgId, error))
				.onErrorComplete();
	}

	/** 커넥션 자체를 세우지 못한 실패라 threadId가 없다(커넥션 전역). */
	private Mono<Void> sendErrorAndClose(WebSocketSession session, String code, String message, String traceId) {
		ErrorFrame frame = new ErrorFrame(null, code, message, traceId);
		return session.send(Mono.just(session.textMessage(serialize(frame))))
				.then(Mono.defer(() -> session.close(CloseStatus.NORMAL)))
				.doOnError(error -> log.debug("Failed to send WebSocket error frame traceId={}", traceId, error))
				.onErrorResume(ignored -> Mono.empty());
	}

	private ErrorFrame malformed(UUID threadId, String traceId) {
		return new ErrorFrame(threadId, "MALFORMED_REQUEST", "WebSocket 프레임 형식이 올바르지 않습니다.", traceId);
	}

	/**
	* 이 커넥션에 그 방 구독이 없다(이슈 #161). 구독하지 않은 방에 보낸 발화에도, 버퍼가 넘쳐 서버가
	* 구독을 푼 때에도 같은 코드로 알린다 — 클라이언트는 둘 다 "다시 구독하고 따라잡는다"로 답하면 된다.
	* 버퍼가 넘친 때는 거절한 발화가 없어 clientMsgId가 null이다.
	*/
	private ErrorFrame notSubscribed(UUID threadId, String traceId, String clientMsgId) {
		return new ErrorFrame(threadId, "NOT_SUBSCRIBED", "이 방을 구독하고 있지 않습니다.", traceId, clientMsgId);
	}

	private String serialize(WsFrame frame) {
		try {
			return objectMapper.writeValueAsString(frame);
		} catch (Exception error) {
			throw new IllegalStateException("WebSocket frame serialization failed", error);
		}
	}

	/**
	* 방 프레임을 부르는 즉시 받기 시작해 쌓아 두고, 돌려준 스트림이 구독되면 온 순서대로 내보낸다. outbound가 구독할 때
	* 받기 시작하면 그 앞에 붙인 구독 완료를 내보내는 동안 방에 나간 프레임이 버려진다 — 화면은 구독됐다고 알고 있어 찾으러
	* 오지도 않는다.
	*
	* 구독이 끝나면(ended) 쌓인 것을 버리고 바로 끊는다. 받는 쪽에도 걸어야 outbound에 붙지 못한 채 닫힌 연결의 버퍼가
	* 방에 남지 않는다. 넘치면 overflow로 알린다.
	*/
	static Flux<WsFrame> receiveRoom(Flux<WsFrame> frames, Mono<Void> ended, Sinks.One<Void> overflow) {
		Sinks.Many<WsFrame> buffer = Sinks.many().unicast()
				.onBackpressureBuffer(Queues.<WsFrame>get(ROOM_BUFFER_SIZE).get());
		frames.takeUntilOther(ended).subscribe(frame -> {
			Sinks.EmitResult result = buffer.tryEmitNext(frame);
			// 끝난 구독이 아닌데 넣지 못했으면 이 연결은 프레임을 잃었다 — 구독을 풀어 다시 걸게 한다.
			if (result.isFailure() && result != Sinks.EmitResult.FAIL_CANCELLED
					&& result != Sinks.EmitResult.FAIL_TERMINATED) {
				overflow.tryEmitEmpty();
			}
		}, buffer::tryEmitError, buffer::tryEmitComplete);
		return buffer.asFlux().takeUntilOther(ended);
	}

	static String textPayload(WebSocketMessage message) {
		return message.getType() == WebSocketMessage.Type.TEXT ? message.getPayloadAsText() : null;
	}

	private static Duration durationUntil(Instant instant) {
		Duration remaining = Duration.between(Instant.now(), instant);
		return remaining.isNegative() ? Duration.ZERO : remaining;
	}

	private static SessionInfo sessionInfoOf(Principal principal) {
		if (principal instanceof JwtAuthenticationToken jwtAuthentication) {
			var jwt = jwtAuthentication.getToken();
			return new SessionInfo(jwt.getSubject(), JwtDisplayNames.of(jwt), jwt.getExpiresAt());
		}
		return new SessionInfo(principal.getName(), principal.getName(), null);
	}

	private static String newTraceId() {
		return UUID.randomUUID().toString();
	}

	/**
	* 턴 식별자가 있으면 그 값을 traceId로 쓴다(이슈 #160) — 한 턴이 내는 프레임과 로그를 이어 볼 수 있게. 화면은 거절된
	* "AI에게 묻기"(chat.ask)가 어느 것인지 이 값으로 찾아 다시 물을 수 있게 하므로(이슈 #558) 거절 오류에도 그대로 싣는다.
	*/
	private static String traceIdOf(UUID turnId, String fallback) {
		return turnId == null ? fallback : turnId.toString();
	}

	/**
	* 커넥션 하나의 송신 쪽 상태(이슈 #161). 프레임이 들어오는 길은 둘이다 — 인바운드 응답·방별 통보가
	* 한 장씩 오는 frames와, 구독이 걸릴 때마다 방 스트림 하나가 통째로 붙는 rooms다. 방 스트림은 각자
	* 버퍼를 달고 오므로 합칠 때 동시성 제한을 두지 않는다.
	*
	* 두 sink에 넣는 쪽은 인바운드 처리·강제 해지·버퍼 넘침으로 스레드가 여럿이라 잠근다 — Sinks는
	* 동시에 넣으면 FAIL_NON_SERIALIZED로 조용히 버린다.
	*/
	private static final class Connection {

		private final UUID id;

		private final UUID userId;

		private final PresenceParticipant actor;

		private final Sinks.Many<WsFrame> frames = Sinks.many().unicast().onBackpressureBuffer();

		private final Sinks.Many<Flux<WsFrame>> rooms = Sinks.many().unicast().onBackpressureBuffer();

		private final AtomicBoolean closed = new AtomicBoolean();

		Connection(UUID id, UUID userId, PresenceParticipant actor) {
			this.id = id;
			this.userId = userId;
			this.actor = actor;
		}

		UUID id() {
			return id;
		}

		UUID userId() {
			return userId;
		}

		PresenceParticipant actor() {
			return actor;
		}

		synchronized void send(WsFrame frame) {
			frames.tryEmitNext(frame);
		}

		synchronized void attach(Flux<WsFrame> roomFrames) {
			rooms.tryEmitNext(roomFrames);
		}

		Flux<WsFrame> outbound() {
			return Flux.merge(frames.asFlux(), rooms.asFlux().flatMap(Function.identity(), Integer.MAX_VALUE));
		}

		void markClosed() {
			closed.set(true);
		}

		boolean isClosed() {
			return closed.get();
		}
	}

	/** type만 먼저 읽기 위한 최소 봉투 — 서버 전용 타입 선별(handleInbound 주석)에만 쓴다. */
	@JsonIgnoreProperties(ignoreUnknown = true)
	private record InboundEnvelope(String type) {
	}

	private record SessionInfo(String subject, String displayName, Instant tokenExpiresAt) {
	}

	private static final class UserProvisioningFailure extends RuntimeException {

		UserProvisioningFailure(Throwable cause) {
			super(cause);
		}
	}

}
