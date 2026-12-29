package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.authz.CutoverMarkerGuard;
import com.onggijonggi.api.authz.RbacBootstrapService;
import com.onggijonggi.api.authz.WorkspaceAuthorizer;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgStatus;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.domain.ThrMbr;
import com.onggijonggi.common.chat.domain.ThrMbrRole;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import com.onggijonggi.common.chat.persistence.ThrRepository;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Class Name : InterruptedAnswerCloserPostgresTest.java
 * Description : 실제 최신 Flyway·PostgreSQL(msg의 CHECK와 trigger)에서, 서버가 꺼져 PENDING으로 남은 답변만 닫고 다른 것은
 *               그대로 두는지 확인한다(이슈 #573). 답변은 실제 저장 경로로 만든다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
@Testcontainers(disabledWithoutDocker = true)
@ExtendWith(OutputCaptureExtension.class)
class InterruptedAnswerCloserPostgresTest {
	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("interrupted_answer").withUsername("test").withPassword("test");

	@DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
		r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		r.add("spring.datasource.username", POSTGRES::getUsername);
		r.add("spring.datasource.password", POSTGRES::getPassword);
		r.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
		r.add("spring.flyway.enabled", () -> "true");
		r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
		r.add("app.rbac.workspace-setup-path", () -> Path.of("../../infra/config/workspace-setup.default.yml").toAbsolutePath().normalize().toString());
	}

	@Autowired InterruptedAnswerCloser closerOfThisServer;
	@Autowired ApplicationContext context;
	@Autowired MsgPersistenceService service;
	@Autowired DirectChatTurnService directTurns;
	@Autowired JdbcTemplate jdbc;
	@Autowired ThrRepository threads;
	@Autowired ThrMbrRepository members;
	@Autowired MsgRepository messages;
	@Autowired RbacBootstrapService bootstrap;
	@Autowired PlatformTransactionManager manager;
	@MockitoBean ThreadSourceStorage storage;
	@MockitoBean WorkspaceAuthorizer authorizer;
	UUID room;
	UUID member;
	UUID user;
	/** 다음 서버가 뜬 시각. 테스트에서 만드는 답변보다 뒤로 두어 모두 "뜨기 전"의 답변이 되게 한다. */
	Instant nextStart;

	@BeforeEach void setup() {
		when(authorizer.canViewBlocking(anyString(), any())).thenReturn(true);
		bootstrap.runCurrentConfiguration();
		jdbc.update("delete from thr");
		UUID tenant = jdbc.queryForObject("select id from tnn where tnn_key='ogjg'", UUID.class);
		UUID node = jdbc.queryForObject("select id from wrk_node where node_key='common'", UUID.class);
		user = UUID.randomUUID();
		jdbc.update("insert into app_user(id,keycloak_subj) values (?,?)", user, "closer-" + user);
		Thr value = Thr.collab(user, "협업방");
		value.placeIn(tenant, node);
		threads.saveAndFlush(value);
		room = value.getId();
		member = members.saveAndFlush(new ThrMbr(room, user, ThrMbrRole.OWNER, user)).getId();
		nextStart = Instant.now().plusSeconds(60).truncatedTo(ChronoUnit.MICROS);
	}

	@Test void closesLeftoverAnswersInBothRoomsAndChangesNothingElse(CapturedOutput output) {
		UUID direct = directAnswer().agentMessageId();
		UUID collab = agent(human("협업방 질문"));
		// 만들던 답변에 이미 적힌 것이 있어도 그대로 두는지 본다.
		jdbc.update("update msg set content = '쓰던 답', pyl_json = '{\"model\":\"m\"}', src_json = '[{\"kind\":\"WEB\"}]' where id = ?", collab);
		service.completeBlocking(agent(human("답을 받은 질문")), "답", "[]", "{}", null);
		service.cancelBlocking(agent(human("멈춘 질문")), "멈추기 전까지의 답", null, null);
		service.failBlocking(agent(human("거절된 질문")), MsgStatus.DENIED, null);
		service.failBlocking(agent(human("실패한 질문")), MsgStatus.FAILED, null);
		messages.saveAndFlush(Msg.system(room, nextSeq(), "들어왔습니다"));
		Map<UUID, String> before = rows("to_jsonb(m)");
		Map<UUID, String> keptBefore = rows("to_jsonb(m) - 'status' - 'completed_at'");

		Instant from = Instant.now();
		closer(nextStart).start();
		Instant to = Instant.now();

		for (UUID closed : List.of(direct, collab)) {
			Msg answer = messages.findById(closed).orElseThrow();
			assertThat(answer.getStatus()).isEqualTo(MsgStatus.FAILED);
			assertThat(answer.getCompletedAt()).isBetween(from.minusMillis(1), to.plusMillis(1));
		}
		assertThat(rows("to_jsonb(m) - 'status' - 'completed_at'")).isEqualTo(keptBefore);
		Map<UUID, String> after = rows("to_jsonb(m)");
		List.of(direct, collab).forEach(closed -> {
			before.remove(closed);
			after.remove(closed);
		});
		assertThat(after).isEqualTo(before).hasSize(11);
		assertThat(output).contains("실패로 닫았다 count=2").doesNotContain("쓰던 답").doesNotContain("협업방 질문");
	}

	@Test void leavesAnswersStartedAfterTheServerStarted() {
		UUID leftover = agent(human("뜨기 전 질문"));
		UUID atStart = agent(human("뜬 순간의 질문"));
		UUID afterStart = agent(human("뜬 뒤 질문"));
		UUID directAfterStart = directAnswer().agentMessageId();
		createdAt(leftover, nextStart.minus(1, ChronoUnit.MICROS));
		createdAt(atStart, nextStart);
		createdAt(afterStart, nextStart.plus(1, ChronoUnit.MICROS));
		createdAt(directAfterStart, nextStart.plusSeconds(1));

		closer(nextStart).start();

		assertThat(status(leftover)).isEqualTo("FAILED");
		assertThat(List.of(status(atStart), status(afterStart), status(directAfterStart))).containsOnly("PENDING");
	}

	/** 실제로 뜬 서버의 빈. start()가 다시 불려도 이 서버가 만드는 답변은 닫지 않는다. */
	@Test void theRunningServerNeverClosesItsOwnAnswers() {
		int closing = closerOfThisServer.getPhase();
		assertThat(context.getBean(CutoverMarkerGuard.class).getPhase()).isLessThan(closing);
		assertThat(context.getBean("webServerStartStop", SmartLifecycle.class).getPhase()).isGreaterThan(closing);
		assertThat(closerOfThisServer.isRunning()).isTrue();
		UUID own = agent(human("이 서버가 답하는 질문"));
		UUID leftover = agent(human("앞 서버가 답하던 질문"));
		createdAt(leftover, Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime()).minusMillis(1));

		closerOfThisServer.start();

		assertThat(status(own)).isEqualTo("PENDING");
		assertThat(status(leftover)).isEqualTo("FAILED");
		service.completeBlocking(own, "답", null, null, null);
		assertThat(status(own)).isEqualTo("COMPLETE");
	}

	/** 남은 답변은 "답하는 중"으로 세어져 앞 질문이 다음 질문의 문맥에 남는다. 닫으면 빠진다. */
	@Test void theClosedRequestLeavesTheNextContext() {
		Msg asked = human("서버가 꺼질 때의 질문");
		agent(asked);
		DirectChatTurnService.StoredTurn direct = directAnswer();
		assertThat(service.unansweredRequestIdsBlocking(room, List.of(asked.getId()))).isEmpty();
		assertThat(service.unansweredRequestIdsBlocking(direct.threadId(), List.of(direct.humanMessageId()))).isEmpty();

		closer(nextStart).start();

		assertThat(service.unansweredRequestIdsBlocking(room, List.of(asked.getId()))).containsExactly(asked.getId());
		assertThat(service.unansweredRequestIdsBlocking(direct.threadId(), List.of(direct.humanMessageId())))
				.containsExactly(direct.humanMessageId());
	}

	/** 닫힌 1:1 질문을 화면이 같은 id로 다시 보내면 질문은 그대로 두고 새로 답한다. 실패가 되풀이해 돌아오면 다시 물을 길이 없다. */
	@Test void aClosedDirectQuestionIsAnsweredWhenSentAgain() {
		UUID thread = UUID.randomUUID();
		DirectChatTurnService.StoredTurn first = directTurns.prepareOrCreateWithPendingAgentBlocking(thread, user, "1:1 질문",
				List.of(), "제목", "same-key");
		closer(nextStart).start();

		DirectChatTurnService.StoredTurn again = directTurns.prepareExistingWithPendingAgentBlocking(thread, user, "1:1 질문",
				List.of(), "same-key");

		assertThat(again.replay()).isFalse();
		assertThat(again.agentStatus()).isEqualTo(MsgStatus.PENDING);
		assertThat(again.humanMessageId()).isEqualTo(first.humanMessageId());
		assertThat(again.agentMessageId()).isNotEqualTo(first.agentMessageId());
		assertThat(status(first.agentMessageId())).isEqualTo("FAILED");
		assertThat(jdbc.queryForObject("select count(*) from msg where thr_id = ? and ath_kind = 'HUMAN'", Integer.class, thread)).isEqualTo(1);
	}

	/** 지금은 CHECK(msg_pending_only_for_agent)가 사람 메시지의 PENDING을 막는다. 그 제약 없이도 사람 메시지는 건드리지 않는다. */
	@Test void neverTouchesAHumanMessage() {
		new TransactionTemplate(manager).executeWithoutResult(tx -> {
			tx.setRollbackOnly();
			jdbc.execute("alter table msg drop constraint msg_pending_only_for_agent");
			UUID human = UUID.randomUUID();
			jdbc.update("insert into msg(id, thr_id, seq, ath_kind, thr_mbr_id, status, content, created_at)"
					+ " values (?, ?, 1000, 'HUMAN', ?, 'PENDING', '사람 메시지', ?)", human, room, member,
					Timestamp.from(nextStart.minusSeconds(60)));

			closer(nextStart).start();

			assertThat(status(human)).isEqualTo("PENDING");
		});
	}

	/** 꺼지던 서버가 마지막으로 보낸 저장이 뒤늦게 끝나면 그 답을 남긴다. */
	@Test void keepsAnAnswerThatIsSavedWhileClosing() throws Exception {
		UUID saving = agent(human("저장되고 있던 질문"));
		UUID leftover = agent(human("남은 질문"));
		try (Connection oldServer = connect()) {
			save(oldServer, saving);
			CompletableFuture<Void> closing = CompletableFuture.runAsync(() -> closer(nextStart).start());
			awaitLockWait();
			oldServer.commit();
			closing.get(10, TimeUnit.SECONDS);
		}
		assertThat(status(saving)).isEqualTo("COMPLETE");
		assertThat(status(leftover)).isEqualTo("FAILED");
	}

	/** 끊긴 서버의 트랜잭션이 행을 잠근 채 남아 있어도 서버는 뜨고, 잠기지 않은 답변은 닫힌다. */
	@Test void givesUpWaitingForALockedAnswer() throws Exception {
		UUID locked = agent(human("잠긴 질문"));
		UUID free = agent(human("잠기지 않은 질문"));
		InterruptedAnswerCloser closer = new InterruptedAnswerCloser(jdbc, nextStart, 1);
		try (Connection oldServer = connect()) {
			save(oldServer, locked);
			assertTimeoutPreemptively(Duration.ofSeconds(10), closer::start);
			oldServer.rollback();
		}
		assertThat(closer.isRunning()).isTrue();
		assertThat(status(locked)).isEqualTo("PENDING");
		assertThat(status(free)).isEqualTo("FAILED");
	}

	private InterruptedAnswerCloser closer(Instant serverStartedAt) {
		return new InterruptedAnswerCloser(jdbc, serverStartedAt, 30);
	}

	private static Connection connect() throws SQLException {
		Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
		connection.setAutoCommit(false);
		return connection;
	}

	/** 답을 저장하고 아직 커밋하지 않는다. */
	private static void save(Connection connection, UUID answer) throws SQLException {
		try (var statement = connection.prepareStatement(
				"update msg set status = 'COMPLETE', content = '답', completed_at = now() where id = ?")) {
			statement.setObject(1, answer);
			assertThat(statement.executeUpdate()).isEqualTo(1);
		}
	}

	private void awaitLockWait() throws InterruptedException {
		for (int i = 0; i < 100; i++) {
			if (jdbc.queryForObject("select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock'",
					Integer.class) > 0) {
				return;
			}
			Thread.sleep(50);
		}
		throw new AssertionError("닫기가 잠금을 기다리지 않는다");
	}

	private Map<UUID, String> rows(String columns) {
		return jdbc.query("select m.id, (" + columns + ")::text from msg m",
				(rs, row) -> Map.entry(rs.getObject(1, UUID.class), rs.getString(2)))
				.stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
	}

	private String status(UUID msgId) {
		return jdbc.queryForObject("select status from msg where id = ?", String.class, msgId);
	}

	private void createdAt(UUID msgId, Instant at) {
		jdbc.update("update msg set created_at = ? where id = ?", Timestamp.from(at), msgId);
	}

	private DirectChatTurnService.StoredTurn directAnswer() {
		return directTurns.prepareOrCreateWithPendingAgentBlocking(UUID.randomUUID(), user, "1:1 질문", List.of(), "제목",
				"key-" + UUID.randomUUID());
	}

	private Msg human(String content) {
		return messages.saveAndFlush(Msg.human(UUID.randomUUID(), room, nextSeq(), member, content));
	}

	private UUID agent(Msg request) {
		return service.createPendingAgentMessageBlocking(UUID.randomUUID(), nextSeq(), room, request.getId()).getId();
	}

	private long nextSeq() {
		Thr thread = threads.findById(room).orElseThrow();
		long first = thread.reserveSeqBlock(1);
		threads.saveAndFlush(thread);
		return first;
	}
}
