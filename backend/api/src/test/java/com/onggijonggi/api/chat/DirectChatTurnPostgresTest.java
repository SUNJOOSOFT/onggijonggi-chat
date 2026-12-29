package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.auth.UserIdentityService;
import com.onggijonggi.api.authz.RbacBootstrapService;
import com.onggijonggi.common.chat.domain.AthKind;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgFile;
import com.onggijonggi.common.chat.domain.MsgStatus;
import com.onggijonggi.common.chat.persistence.MsgFileRepository;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * Class Name : DirectChatTurnPostgresTest.java
 * Description : 1:1 질문을 다시 물을 때의 약속(이슈 #572) — 키 하나에 질문은 한 줄, 답하지 못하고 끝난 것이 아닌 답변은 많아야 하나 — 을
 *               실제 최신 Flyway·PostgreSQL에서 요청이 겹칠 때도 지키는지 검증한다. 행 잠금을 기다리는 순서와 끝난 답변을 바꾸지 못하게
 *               막는 trigger는 H2에 없다. 겹치는 순서는 우연에 맡기지 않고, 잠금을 잡아 둔 채 둘 다 기다리게 한 뒤 놓아 만든다. 보내자마자
 *               연결이 끊긴 질문에도 답이 저장되는지(이슈 #573)를 같은 방법으로 실제 연결에서 본다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
@Testcontainers(disabledWithoutDocker = true)
class DirectChatTurnPostgresTest {
	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("direct_turn").withUsername("test").withPassword("test");

	@DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
		r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		r.add("spring.datasource.username", POSTGRES::getUsername);
		r.add("spring.datasource.password", POSTGRES::getPassword);
		r.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
		r.add("spring.flyway.enabled", () -> "true");
		r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
		r.add("app.rbac.workspace-setup-path", () -> Path.of("../../infra/config/workspace-setup.default.yml").toAbsolutePath().normalize().toString());
	}

	private static final String QUESTION = "요약해줘";

	@LocalServerPort int port;
	@Autowired DirectChatTurnService turns;
	@Autowired MsgPersistenceService persistence;
	@Autowired MsgRepository messages;
	@Autowired MsgFileRepository files;
	@Autowired UserIdentityService users;
	@Autowired RbacBootstrapService bootstrap;
	@Autowired JdbcTemplate jdbc;
	@Autowired DataSource dataSource;
	@Autowired RoomSessionRegistry registry;
	@MockitoBean LlmChatStreamService llm;
	UUID room;
	UUID user;
	String subject;
	String key;

	@BeforeEach void setup() {
		bootstrap.runCurrentConfiguration();
		subject = "direct-" + UUID.randomUUID();
		user = users.resolveOrProvision(subject).block();
		room = UUID.randomUUID();
		key = UUID.randomUUID().toString();
	}

	/** 두 탭이 실패한 답변의 "다시 시도"를 함께 눌렀다. 뒤의 것은 앞의 것이 만든 답변을 이어 본다. */
	@Test void asksOnceWhenTwoRetriesOfAFailedAnswerArriveTogether() throws Exception {
		DirectChatTurnService.StoredTurn first = ask();
		persistence.failBlocking(first.agentMessageId(), MsgStatus.FAILED, null);

		List<DirectChatTurnService.StoredTurn> retried = bothWaitingFor("select id from thr where id = ? for update", room,
				this::askAgain, this::askAgain);

		assertOneAsksAndTheOtherFollows(first, retried);
		assertThat(statuses()).containsExactly(MsgStatus.COMPLETE, MsgStatus.FAILED, MsgStatus.PENDING);
	}

	/** 두 연결이 같은 고아를 함께 복구한다. 뒤의 것이 앞의 것이 새로 만든 답변을 닫지 않는다. */
	@Test void recoversOnceWhenTwoRequestsFindTheSameOrphan() throws Exception {
		DirectChatTurnService.StoredTurn orphaned = ask();
		Callable<DirectChatTurnService.StoredTurn> recovery = () -> turns.recoverOrphanedTurnBlocking(room, user, QUESTION,
				key, orphaned.agentMessageId());

		List<DirectChatTurnService.StoredTurn> recovered = bothWaitingFor("select id from thr where id = ? for update", room,
				recovery, recovery);

		assertOneAsksAndTheOtherFollows(orphaned, recovered);
		assertThat(statuses()).containsExactly(MsgStatus.COMPLETE, MsgStatus.FAILED, MsgStatus.PENDING);
		// 고아로 잘못 본 답이 늦게 끝나도 답변이 둘이 되지 않는다.
		assertThatThrownBy(() -> persistence.completeBlocking(orphaned.agentMessageId(), "늦은 답", null, null, null))
				.isInstanceOf(DataAccessException.class);
		assertThat(statuses()).containsExactly(MsgStatus.COMPLETE, MsgStatus.FAILED, MsgStatus.PENDING);
	}

	/** 끊긴 연결로 보낸 첫 질문과 다시 보낸 것이 함께 방을 만든다. 진 쪽은 호출부처럼 한 번 더 해 앞의 저장을 이어 쓴다. */
	@Test void savesOneQuestionWhenTwoFirstMessagesArriveTogether() throws Exception {
		Callable<DirectChatTurnService.StoredTurn> firstMessage = () -> {
			try {
				return ask();
			} catch (DataIntegrityViolationException collided) {
				return askAgain();
			}
		};

		// 방을 넣는 것만 막는다 — 둘 다 방도 키도 없다고 본 뒤에 부딪힌다.
		List<DirectChatTurnService.StoredTurn> saved = bothWaitingFor("lock table thr in share mode", null, firstMessage,
				firstMessage);

		assertThat(saved).extracting(DirectChatTurnService.StoredTurn::replay).containsExactlyInAnyOrder(false, true);
		assertThat(saved).extracting(DirectChatTurnService.StoredTurn::agentMessageId).containsOnly(saved.get(0).agentMessageId());
		assertThat(statuses()).containsExactly(MsgStatus.COMPLETE, MsgStatus.PENDING);
	}

	/** 이미 있는 방에 새 질문이 겹쳐 두 번 왔다. 방에서 줄을 서므로 부딪히지 않고, 뒤의 것이 앞의 저장을 이어 쓴다. */
	@Test void savesOneQuestionWhenTheSameMessageArrivesTwiceInARoom() throws Exception {
		ask();
		key = UUID.randomUUID().toString();

		List<DirectChatTurnService.StoredTurn> saved = bothWaitingFor("select id from thr where id = ? for update", room,
				this::askAgain, this::askAgain);

		assertThat(saved).extracting(DirectChatTurnService.StoredTurn::replay).containsExactlyInAnyOrder(false, true);
		assertThat(saved).extracting(DirectChatTurnService.StoredTurn::agentMessageId).containsOnly(saved.get(0).agentMessageId());
		assertThat(statuses()).containsExactly(MsgStatus.COMPLETE, MsgStatus.PENDING, MsgStatus.COMPLETE, MsgStatus.PENDING);
	}

	/** 한 사람이 같은 키를 두 방에 함께 썼다. 방이 달라 줄을 서지 않으므로 키에서 부딪히고, 진 쪽은 호출부처럼 한 번 더 하면 거절된다. */
	@Test void savesAKeyInOneRoomWhenTwoRoomsUseItTogether() throws Exception {
		UUID other = UUID.randomUUID();
		ask();
		turns.prepareOrCreateWithPendingAgentBlocking(other, user, QUESTION, List.of(), QUESTION, UUID.randomUUID().toString());
		key = UUID.randomUUID().toString();

		// 키를 넣는 것만 막는다 — 둘 다 키가 없다고 본 뒤에 부딪힌다.
		List<DirectChatTurnService.StoredTurn> saved = bothWaitingFor("lock table msg_idm_key in share mode", null,
				() -> askOrBeRefused(room), () -> askOrBeRefused(other));

		assertThat(saved).containsOnlyOnce((DirectChatTurnService.StoredTurn) null);
		assertThat(messages.findByThrIdOrderBySeqAsc(room).size() + messages.findByThrIdOrderBySeqAsc(other).size())
				.isEqualTo(6);
	}

	/** 고아로 보고 복구하려는 순간 답이 끝났다. 끝난 답을 그대로 두고 그것을 돌려준다. */
	@Test void keepsTheAnswerThatFinishesJustBeforeTheRecovery() throws Exception {
		DirectChatTurnService.StoredTurn first = ask();

		List<DirectChatTurnService.StoredTurn> recovered = waitingFor(
				"update msg set status = 'COMPLETE', content = '끝난 답', completed_at = now() where id = ?", first.agentMessageId(),
				List.of(() -> turns.recoverOrphanedTurnBlocking(room, user, QUESTION, key, first.agentMessageId())));

		assertThat(recovered).singleElement().satisfies(turn -> {
			assertThat(turn.replay()).isTrue();
			assertThat(turn.agentStatus()).isEqualTo(MsgStatus.COMPLETE);
			assertThat(turn.agentMessageId()).isEqualTo(first.agentMessageId());
		});
		assertThat(messages.findByThrIdOrderBySeqAsc(room)).extracting(Msg::getContent).containsExactly(QUESTION, "끝난 답");
	}

	/**
	* 실제 연결로, 답하지 못한 질문을 모델을 바꿔 다시 묻는다. 옛 화면은 다시 보낼 때 첨부를 싣지 않지만 파일은 질문에 붙어 있다.
	*/
	@Test void answersTheSameQuestionWithItsFileAndTheNewModel() {
		when(llm.streamChat(any())).thenReturn(Flux.error(new IllegalStateException("모델 오류")), Flux.just("새 답"));
		UUID file = files.save(new MsgFile(UUID.randomUUID(), user, "규정.txt", "연차는 사흘 전에 신청한다.")).getId();

		List<String> received = exchange(question("gemma-small", "\"" + file + "\""), "\"status\":\"failed\"",
				question("gemma-large", ""), "\"status\":\"done\"");

		ArgumentCaptor<ChatStreamRequest> asked = ArgumentCaptor.forClass(ChatStreamRequest.class);
		verify(llm, times(2)).streamChat(asked.capture());
		assertThat(asked.getAllValues()).extracting(ChatStreamRequest::modelId).containsExactly("gemma-small", "gemma-large");
		assertThat(asked.getAllValues().get(1).messages()).anyMatch(message -> message.content().contains("연차는 사흘 전에 신청한다."));
		List<Msg> history = messages.findByThrIdOrderBySeqAsc(room);
		assertThat(history).extracting(Msg::getAthKind).containsExactly(AthKind.HUMAN, AthKind.AGENT, AthKind.AGENT);
		assertThat(history.get(2).getRplMsgId()).isEqualTo(history.get(0).getId());
		assertThat(received.get(received.size() - 1)).contains("새 답", "\"msgId\":\"" + history.get(2).getId() + "\"",
				"\"askedMsgId\":\"" + history.get(0).getId() + "\"");
	}

	/** 이미 있는 방에서 질문을 보내자마자 연결이 끊겼다. 저장하는 사이 끊겨도 답이 저장된다(이슈 #573). */
	@Test void answersAQuestionWhoseConnectionDropsRightAfterSending() throws Exception {
		when(llm.streamChat(any())).thenReturn(Flux.just("답"));
		persistence.completeBlocking(ask().agentMessageId(), "앞의 답", null, null, null);
		key = UUID.randomUUID().toString();

		dropWhileSaving(room, "select id from thr where id = ? for update", room, () -> { });

		awaitStatuses(MsgStatus.COMPLETE, MsgStatus.COMPLETE, MsgStatus.COMPLETE, MsgStatus.COMPLETE);
		assertThat(messages.findByThrIdOrderBySeqAsc(room).get(3).getContent()).isEqualTo("답");
	}

	/** 첫 질문이 방을 만드는 새 대화도 같다(이슈 #573). 아직 구독하지 않은 연결이라, 끊긴 것은 함께 구독한 다른 방으로 안다. */
	@Test void answersTheFirstQuestionWhoseConnectionDropsRightAfterSending() throws Exception {
		when(llm.streamChat(any())).thenReturn(Flux.just("답"));
		UUID other = UUID.randomUUID();
		turns.prepareOrCreateWithPendingAgentBlocking(other, user, QUESTION, List.of(), QUESTION, UUID.randomUUID().toString());

		// 방을 넣는 것만 막는다.
		dropWhileSaving(other, "lock table thr in share mode", null, () -> { });

		awaitStatuses(MsgStatus.COMPLETE, MsgStatus.COMPLETE);
		assertThat(registry.hasRoom(room)).isFalse();
	}

	/** 저장하는 사이 끊긴 화면이 다시 연결해 같은 질문을 또 보냈다. 살아 있는 답변을 고아로 보지 않고 그 답을 이어 받는다(이슈 #573). */
	@Test void answersOnceWhenTheQuestionIsSentAgainWhileTheDroppedOneIsStillBeingSaved() throws Exception {
		when(llm.streamChat(any())).thenReturn(Flux.just("답"));
		persistence.completeBlocking(ask().agentMessageId(), "앞의 답", null, null, null);
		key = UUID.randomUUID().toString();
		List<String> received = new CopyOnWriteArrayList<>();
		List<Disposable> resent = new ArrayList<>();

		try {
			dropWhileSaving(room, "select id from thr where id = ? for update", room, () -> {
				resent.add(connect(session -> session.receive().map(WebSocketMessage::getPayloadAsText)
						.doOnNext(received::add).then(), Flux.just(question("gemma-small", ""))).subscribe());
				awaitLockWaiters(2);
			});

			await(() -> received.stream().anyMatch(frame -> frame.contains("\"status\":\"done\"")), "다시 연결한 화면이 받은 답");
		} finally {
			resent.forEach(Disposable::dispose);
		}
		awaitStatuses(MsgStatus.COMPLETE, MsgStatus.COMPLETE, MsgStatus.COMPLETE, MsgStatus.COMPLETE);
		assertThat(received).noneMatch(frame -> frame.contains("\"type\":\"error\""));
		verify(llm, times(1)).streamChat(any());
	}

	private DirectChatTurnService.StoredTurn ask() {
		return turns.prepareOrCreateWithPendingAgentBlocking(room, user, QUESTION, List.of(), QUESTION, key);
	}

	private DirectChatTurnService.StoredTurn askAgain() {
		return turns.prepareExistingWithPendingAgentBlocking(room, user, QUESTION, List.of(), key);
	}

	/** 저장한 결과. 키가 부딪혀 진 쪽은 다시 해도 거절되는지 보고 null을 돌려준다. */
	private DirectChatTurnService.StoredTurn askOrBeRefused(UUID threadId) {
		try {
			return turns.prepareExistingWithPendingAgentBlocking(threadId, user, QUESTION, List.of(), key);
		} catch (DataIntegrityViolationException collided) {
			assertThatThrownBy(() -> turns.prepareExistingWithPendingAgentBlocking(threadId, user, QUESTION, List.of(), key))
					.isInstanceOf(IdempotencyKeyConflictException.class);
			return null;
		}
	}

	private List<MsgStatus> statuses() {
		return messages.findByThrIdOrderBySeqAsc(room).stream().map(Msg::getStatus).toList();
	}

	/** 하나만 새 답변을 만들고, 다른 하나는 그 답변을 이어 본다. 질문은 처음 것 하나다. */
	private static void assertOneAsksAndTheOtherFollows(DirectChatTurnService.StoredTurn first,
			List<DirectChatTurnService.StoredTurn> turns) {
		assertThat(turns).extracting(DirectChatTurnService.StoredTurn::replay).containsExactlyInAnyOrder(false, true);
		assertThat(turns).extracting(DirectChatTurnService.StoredTurn::humanMessageId).containsOnly(first.humanMessageId());
		assertThat(turns.get(0).agentMessageId()).isEqualTo(turns.get(1).agentMessageId())
				.isNotEqualTo(first.agentMessageId());
	}

	private List<DirectChatTurnService.StoredTurn> bothWaitingFor(String holding, UUID id,
			Callable<DirectChatTurnService.StoredTurn> first, Callable<DirectChatTurnService.StoredTurn> second)
			throws Exception {
		return waitingFor(holding, id, List.of(first, second));
	}

	/** holding을 실행한 채 커밋하지 않고 calls를 시작해, 모두 그 잠금을 기다리게 된 뒤에 커밋한다. */
	private List<DirectChatTurnService.StoredTurn> waitingFor(String holding, UUID id,
			List<Callable<DirectChatTurnService.StoredTurn>> calls) throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(calls.size());
		List<Future<DirectChatTurnService.StoredTurn>> running = new ArrayList<>();
		try {
			try (Connection holder = dataSource.getConnection()) {
				holder.setAutoCommit(false);
				try {
					execute(holder, holding, id);
					calls.forEach(call -> running.add(pool.submit(call)));
					awaitLockWaiters(calls.size());
				} finally {
					holder.commit();
					holder.setAutoCommit(true);
				}
			}
			List<DirectChatTurnService.StoredTurn> results = new ArrayList<>();
			for (Future<DirectChatTurnService.StoredTurn> call : running) {
				results.add(call.get(10, TimeUnit.SECONDS));
			}
			return results;
		} finally {
			pool.shutdownNow();
		}
	}

	private static void execute(Connection connection, String sql, UUID id) throws SQLException {
		try (PreparedStatement statement = connection.prepareStatement(sql)) {
			if (id != null) {
				statement.setObject(1, id);
			}
			statement.execute();
		}
	}

	private void awaitLockWaiters(int count) throws InterruptedException {
		await(() -> jdbc.queryForObject("select count(*) from pg_stat_activity where datname = current_database() "
				+ "and wait_event_type = 'Lock'", Integer.class) >= count, "잠금을 기다리는 요청 " + count + "개");
	}

	private static void await(BooleanSupplier condition, String what) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (!condition.getAsBoolean()) {
			assertThat(System.nanoTime()).as("%s: 기다려도 되지 않았다", what).isLessThan(deadline);
			Thread.sleep(20);
		}
	}

	/** 답변의 저장까지 끝나 이력이 이렇게 되기를 기다린다. */
	private void awaitStatuses(MsgStatus... expected) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (!statuses().equals(List.of(expected)) && System.nanoTime() < deadline) {
			Thread.sleep(20);
		}
		assertThat(statuses()).containsExactly(expected);
	}

	/** 기다리는 사이 할 일. 잠금을 기다리며 예외를 던질 수 있다. */
	private interface Meanwhile {
		void run() throws Exception;
	}

	/**
	* 한 연결로 listening을 구독하고 room에 질문을 보낸 뒤, 저장이 holding의 잠금을 기다리는 동안 연결을 끊는다. 서버가 끊긴 것을 알고 나면
	* meanwhile을 하고 잠금을 놓는다. 네트워크가 끊긴 것처럼 소켓을 바로 끊는다(abort) — 정상으로 닫으면(close 프레임)
	* 서버가 하던 저장을 마저 기다려 취소되지 않는다.
	*/
	private void dropWhileSaving(UUID listening, String holding, UUID id, Meanwhile meanwhile) throws Exception {
		try (Connection holder = dataSource.getConnection()) {
			holder.setAutoCommit(false);
			try {
				execute(holder, holding, id);
				WebSocket client = HttpClient.newHttpClient().newWebSocketBuilder().header("Origin", "http://localhost:3000")
						.subprotocols("access_token", TestJwtSupport.signedJwt(subject, List.of("USER")))
						.buildAsync(URI.create("ws://localhost:" + port + "/api/ws"), new WebSocket.Listener() { }).join();
				Thread.sleep(50);
				client.sendText(WsTestExchange.subscribeFrame(listening), true).join();
				client.sendText(question("gemma-small", ""), true).join();
				awaitLockWaiters(1);
				assertThat(registry.hasRoom(listening)).isTrue();
				client.abort();
				await(() -> !registry.hasRoom(listening), "서버가 끊긴 연결을 치우기");
				meanwhile.run();
			} finally {
				holder.commit();
				holder.setAutoCommit(true);
			}
		}
	}

	private String question(String model, String attachmentIds) {
		return "{\"type\":\"chat.message\",\"threadId\":\"" + room + "\",\"content\":\"" + QUESTION + "\",\"clientMsgId\":\""
				+ key + "\",\"turnId\":\"" + UUID.randomUUID() + "\",\"model\":\"" + model + "\",\"attachmentIds\":["
				+ attachmentIds + "]}";
	}

	/** 한 연결로 first를 보내고 firstSeen이 보이면 second를 보낸다. secondSeen이 보일 때까지 받은 프레임을 돌려준다. */
	private List<String> exchange(String first, String firstSeen, String second, String secondSeen) {
		List<String> received = new CopyOnWriteArrayList<>();
		Sinks.Many<String> outbound = Sinks.many().unicast().onBackpressureBuffer();
		connect(session -> session.receive().map(WebSocketMessage::getPayloadAsText)
				.doOnNext(received::add)
				.doOnNext(frame -> {
					if (frame.contains(firstSeen)) {
						outbound.tryEmitNext(second);
					}
				})
				.takeUntil(frame -> frame.contains(secondSeen))
				.then(), outbound.asFlux().startWith(first)).block(Duration.ofSeconds(15));
		return received;
	}

	/** 연결해 frames를 보낸다. receiving이 끝나면 연결을 닫는다. */
	private Mono<Void> connect(Function<WebSocketSession, Mono<Void>> receiving, Flux<String> frames) {
		String token = TestJwtSupport.signedJwt(subject, List.of("USER"));
		HttpHeaders headers = new HttpHeaders();
		headers.setOrigin("http://localhost:3000");
		return new ReactorNettyWebSocketClient().execute(URI.create("ws://localhost:" + port + "/api/ws"), headers,
				new WebSocketHandler() {
					@Override
					public List<String> getSubProtocols() {
						return List.of("access_token", token);
					}

					@Override
					public Mono<Void> handle(WebSocketSession session) {
						// 첫 프레임을 조금 늦춘다(WsTestExchange와 같은 이유).
						Mono<Void> send = Mono.delay(Duration.ofMillis(50))
								.then(session.send(frames.map(session::textMessage)));
						return Mono.firstWithSignal(receiving.apply(session), send.then(Mono.never()));
					}
				});
	}
}
