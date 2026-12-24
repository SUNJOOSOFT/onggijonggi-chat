package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.onggijonggi.common.knowledge.KnowledgeActor;
import com.onggijonggi.common.knowledge.KnowledgeAuditEntry;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import com.onggijonggi.common.knowledge.KnowledgeChange;
import com.onggijonggi.common.knowledge.KnowledgeChangeReplayedException;
import com.onggijonggi.common.knowledge.KnowledgeRequest;
import com.onggijonggi.common.knowledge.KnowledgeRequestConflictException;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import com.onggijonggi.common.user.AppUser;
import com.onggijonggi.common.user.AppUserRepository;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Class Name : KnowledgeAuditWriterPostgresTest.java
 * Description : 지식 변경 기록(#543)을 BFF와 같은 JPA 트랜잭션·최신 스키마(PostgreSQL 16)에서 확인한다 — 회사별 해시 사슬, 추가 전용,
 *               동시 기록, 재전송과 요청 키 충돌, 잠금 순서. 기록은 지울 수 없어 테스트마다 새 회사를 만든다.
 *               Fake 설정 클래스가 이 패키지에 package-private이라 같은 패키지에 둔다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
@Testcontainers(disabledWithoutDocker = true)
class KnowledgeAuditWriterPostgresTest {

	@Container
	static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("knowledge_audit").withUsername("test").withPassword("test");

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
		registry.add("spring.flyway.enabled", () -> "true");
		registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
	}

	@Autowired KnowledgeAuditWriter audits;
	@Autowired AppUserRepository users;
	@Autowired JdbcTemplate jdbc;
	@Autowired PlatformTransactionManager manager;

	private final ExecutorService threads = Executors.newFixedThreadPool(8);
	/** submit이 밖에서 잡은 예외. 진 쪽이 어느 길로 졌는지 본다. */
	private final List<RuntimeException> lost = new CopyOnWriteArrayList<>();
	private TransactionTemplate transactions;
	private UUID tenant;
	private KnowledgeActor person;

	@BeforeEach
	void setUp() {
		transactions = new TransactionTemplate(manager);
		// 지식 기능의 표를 흉내 낸다. 뒤 이슈들의 표가 아직 없다.
		jdbc.execute("create table if not exists test_item(id uuid primary key, name varchar(64) unique, val integer not null default 0)");
		tenant = newTenant();
		person = KnowledgeActor.user(users.saveAndFlush(new AppUser("kc-" + UUID.randomUUID())).getId());
	}

	@AfterEach
	void tearDown() {
		threads.shutdownNow();
	}

	// ------------------------------------------------------------------ 사슬

	@Test
	void eachTenantKeepsItsOwnUnbrokenChain() {
		UUID other = newTenant();
		for (int round = 0; round < 3; round++) {
			write(tenant);
			write(other);
		}
		assertChain(tenant, 3);
		assertChain(other, 3);
	}

	/** 저장된 글자로 다시 계산한 해시가 그대로여야 한다. jsonb였다면 키 순서와 숫자 표기가 바뀌어 어긋난다. */
	@Test
	void rowsReadBackFromTheDatabaseHashToTheStoredValue() {
		Map<String, Object> awkward = new LinkedHashMap<>();
		awkward.put("zz", new BigDecimal("1.0"));
		awkward.put("a", new BigDecimal("1E+2"));
		awkward.put("노드", "부서 🧑‍💻 \"따옴표\"\n줄바꿈");
		awkward.put("experts", Set.of("sol", "fin", "law"));
		awkward.put("none", null);
		UUID target = UUID.randomUUID();
		record(request(UUID.randomUUID(), target, null, Map.of()), new KnowledgeChange(target, UUID.randomUUID(), awkward, null, null, null));
		record(request(UUID.randomUUID(), target, "", Map.of()), new KnowledgeChange(target, null, null, awkward, null, null));
		record(request(UUID.randomUUID(), target, "한글 이유 🙂", Map.of()), new KnowledgeChange(target, null, Map.of(), awkward, null, null));

		assertChain(tenant, 3);
		assertThat(entries(tenant)).extracting(KnowledgeAuditEntry::reason).containsExactly(null, "", "한글 이유 🙂");
		assertThat(jdbc.queryForObject("select aft_json ->> 'zz' from knw_adt where tnn_id = ? and seq = 2", String.class, tenant)).isEqualTo("1.0");
		assertThat(jdbc.queryForObject("select aft_json is null from knw_adt where tnn_id = ? and seq = 1", Boolean.class, tenant)).isTrue();
	}

	@Test
	void recordingBelongsToTheCallersTransaction() {
		KnowledgeRequest request = request(UUID.randomUUID(), null, null, Map.of());
		assertThatThrownBy(() -> audits.record(request, change())).isInstanceOf(IllegalTransactionStateException.class);

		transactions.executeWithoutResult(tx -> {
			audits.record(request, change());
			tx.setRollbackOnly();
		});
		assertThat(entries(tenant)).isEmpty();
		assertThat(jdbc.queryForList("select * from knw_adt_tail where tnn_id = ?", tenant)).isEmpty();

		assertThatIllegalArgumentException().isThrownBy(() -> write(UUID.randomUUID())).withMessageContaining("없는 회사");
	}

	// ------------------------------------------------------------------ 추가 전용

	@Test
	void rowsCannotBeChangedDeletedOrTruncatedEvenInReplicaMode() throws SQLException {
		write(tenant);
		// 연결 설정이 풀에 남지 않게 따로 연 연결에서 바꾼다.
		try (Connection connection = connect(); var statement = connection.createStatement()) {
			for (String mode : List.of("origin", "replica")) {
				statement.execute("set session_replication_role = " + mode);
				for (String sql : List.of("update knw_adt set rsn = 'x'", "delete from knw_adt", "truncate knw_adt"))
					assertThatThrownBy(() -> statement.execute(sql)).as(mode + ": " + sql).hasMessageContaining("append-only");
			}
		}
		assertChain(tenant, 1);
	}

	// ------------------------------------------------------------------ 동시 기록과 잠금 순서

	@Test
	void concurrentWritersNeverForkTheChain() throws Exception {
		CyclicBarrier start = new CyclicBarrier(8);
		List<Future<?>> writers = new ArrayList<>();
		for (int writer = 0; writer < 8; writer++) {
			writers.add(threads.submit(() -> {
				start.await(10, TimeUnit.SECONDS);
				for (int count = 0; count < 20; count++) write(tenant);
				return null;
			}));
		}
		for (Future<?> writer : writers) writer.get(60, TimeUnit.SECONDS);
		assertChain(tenant, 160);
	}

	/** 회사의 첫 기록 둘이 겹친다. 잠글 사슬 끝 행이 아직 없는 경우다. */
	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void theSecondFirstRecordWaitsForTheFirstOne(boolean commit) throws Exception {
		Future<KnowledgeAuditEntry> second = transactions.execute(tx -> {
			audits.record(request(UUID.randomUUID(), null, null, Map.of()), change());
			Future<KnowledgeAuditEntry> waiting = threads.submit(() -> write(tenant));
			awaitLockWait();
			assertThat(waiting.isDone()).isFalse();
			if (!commit) tx.setRollbackOnly();
			return waiting;
		});
		assertThat(second.get(10, TimeUnit.SECONDS).seq()).isEqualTo(commit ? 2 : 1);
		assertChain(tenant, commit ? 2 : 1);
	}

	/** 권한 관리는 tnn 행을 FOR UPDATE로 쥔다. 기록이 그 행을 기다리면, 회사 행을 쥔 쪽이 기록할 때 서로 기다리다 멈춘다. */
	@Test
	void recordingNeverWaitsForAnAuthorizationChangeHoldingTheTenantRow() {
		for (int round = 0; round < 2; round++) {
			transactions.executeWithoutResult(tx -> {
				jdbc.queryForList("select id from tnn where id = ? for update", tenant);
				await(threads.submit(() -> write(tenant)));
				audits.record(request(UUID.randomUUID(), null, null, Map.of()), change());
			});
		}
		assertChain(tenant, 4);
	}

	/** 밀린 JPA 변경이 커밋 때 나가면, 사슬 끝을 쥔 채 바꿀 행을 기다려 회사 전체의 기록이 멈춘다. */
	@Test
	void pendingJpaChangesTakeTheirRowLocksBeforeTheTail() throws Exception {
		UUID busy = users.saveAndFlush(new AppUser("kc-" + UUID.randomUUID())).getId();
		Future<KnowledgeAuditEntry> blocked;
		try (Connection holder = connect(); var hold = holder.prepareStatement("select id from app_user where id = ? for update")) {
			holder.setAutoCommit(false);
			hold.setObject(1, busy);
			hold.executeQuery();
			blocked = threads.submit(() -> transactions.execute(tx -> {
				users.findById(busy).orElseThrow().deactivate();
				return audits.record(request(UUID.randomUUID(), null, null, Map.of()), change());
			}));
			awaitLockWait();
			assertThat(await(threads.submit(() -> write(tenant))).seq()).isEqualTo(1);
			assertThat(blocked.isDone()).isFalse();
			holder.rollback();
		}
		assertThat(await(blocked).seq()).isEqualTo(2);
		assertChain(tenant, 2);
	}

	// ------------------------------------------------------------------ 재전송

	@Test
	void aRetransmittedRequestReturnsTheFirstRecordAndChangesNothing() {
		UUID item = newItem();
		KnowledgeRequest request = request(UUID.randomUUID(), item, "이유", Map.of("val", "+1"));
		KnowledgeAuditEntry first = submit(request, () -> increase(item));

		assertThat(submit(request, () -> increase(item))).isEqualTo(first);
		assertThat(value(item)).isEqualTo(1);

		// replayed를 부르지 않고 끝까지 가도 변경이 되돌려진다. 이때 전후 값은 처음과 다르지만(1→2) 충돌이 아니라 재전송이다.
		assertThatThrownBy(() -> transactions.executeWithoutResult(tx -> audits.record(request, increase(item))))
				.isInstanceOf(KnowledgeChangeReplayedException.class);
		assertThat(value(item)).isEqualTo(1);
		assertChain(tenant, 1);
	}

	/** 부르는 쪽이 트랜잭션 안에서 예외를 삼켜도 기록 없는 변경이 남으면 안 된다. */
	@Test
	void aSwallowedRefusalStillRollsTheChangeBack() {
		UUID item = newItem();
		KnowledgeRequest done = request(UUID.randomUUID(), item, null, Map.of());
		submit(done, () -> increase(item));
		KnowledgeRequest wrongTarget = request(UUID.randomUUID(), UUID.randomUUID(), null, Map.of());

		for (KnowledgeRequest refused : List.of(done, wrongTarget)) {
			assertThatThrownBy(() -> transactions.executeWithoutResult(tx -> {
				KnowledgeChange change = increase(item);
				assertThatThrownBy(() -> audits.record(refused, change)).isInstanceOf(RuntimeException.class);
			})).isInstanceOf(UnexpectedRollbackException.class);
		}
		assertThat(value(item)).isEqualTo(1);
		assertChain(tenant, 1);
	}

	/** 같은 요청 둘이 함께 replayed를 지나 각자 새 대상을 만든다. 새 대상의 id가 서로 다르지만 같은 요청이다. */
	@Test
	void ofTwoSimultaneousRetransmissionsOnlyOneSurvives() throws Exception {
		KnowledgeRequest request = request(UUID.randomUUID(), null, null, Map.of("name", "새 서류철"));
		String marker = "race-" + request.key();
		List<KnowledgeAuditEntry> results = race(request, () -> create(marker + "-" + Thread.currentThread().getId()));

		assertThat(results.get(0)).isEqualTo(results.get(1));
		assertThat(lost).singleElement().isInstanceOf(KnowledgeChangeReplayedException.class);
		assertThat(jdbc.queryForList("select id from test_item where name like ? || '%'", UUID.class, marker))
				.containsExactly(results.get(0).targetId());
		assertChain(tenant, 1);
	}

	/** 진 쪽이 record까지 가지 못하고 변경하는 표의 유일 제약에 먼저 걸린다. JPA는 DuplicateKeyException이 아니라 그 상위로 나온다. */
	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void aRetransmissionStoppedByAUniqueConstraintStillFindsTheFirstRecord(boolean jpa) throws Exception {
		String name = "unique-" + UUID.randomUUID();
		KnowledgeRequest request = request(UUID.randomUUID(), null, null, Map.of("name", name));
		List<KnowledgeAuditEntry> results = race(request, () -> jpa ? createWithJpa(name) : create(name));

		assertThat(results.get(0)).isEqualTo(results.get(1));
		assertThat(lost).singleElement().isInstanceOf(DataIntegrityViolationException.class);
		assertThat(jdbc.queryForList(jpa ? "select id from app_user where keycloak_subj = ?" : "select id from test_item where name = ?",
				UUID.class, name)).containsExactly(results.get(0).targetId());
		assertChain(tenant, 1);
	}

	@Test
	void aRetransmissionSucceedsWhenTheFirstAttemptRollsBack() throws Exception {
		String name = "rollback-" + UUID.randomUUID();
		KnowledgeRequest request = request(UUID.randomUUID(), null, null, Map.of("name", name));
		Future<KnowledgeAuditEntry> second = transactions.execute(tx -> {
			audits.record(request, create(name));
			Future<KnowledgeAuditEntry> waiting = threads.submit(() -> submit(request, () -> create(name)));
			awaitLockWait();
			tx.setRollbackOnly();
			return waiting;
		});
		KnowledgeAuditEntry survived = second.get(10, TimeUnit.SECONDS);
		assertThat(jdbc.queryForObject("select id from test_item where name = ?", UUID.class, name)).isEqualTo(survived.targetId());
		assertThat(lost).isEmpty();
		assertChain(tenant, 1);
	}

	// ------------------------------------------------------------------ 같은 키, 다른 내용

	@Test
	void theSameKeyWithDifferentContentIsAConflictAndChangesNothing() {
		UUID item = newItem();
		UUID key = UUID.randomUUID();
		Map<String, Object> values = Map.of("grade", "TEAM");
		submit(request(key, item, "이유", values), () -> increase(item));

		UUID otherPerson = users.saveAndFlush(new AppUser("kc-" + UUID.randomUUID())).getId();
		for (KnowledgeRequest different : List.of(
				request(key, item, "이유", Map.of("grade", "COMMON")),
				request(key, item, "다른 이유", values),
				new KnowledgeRequest(tenant, key, person, KnowledgeTargetKind.FOLDER, item, "DELETED", "이유", values),
				new KnowledgeRequest(tenant, key, KnowledgeActor.user(otherPerson), KnowledgeTargetKind.FOLDER, item, "CHANGED", "이유", values))) {
			assertThatThrownBy(() -> audits.replayed(different)).isInstanceOf(KnowledgeRequestConflictException.class);
			assertThatThrownBy(() -> transactions.executeWithoutResult(tx -> audits.record(different, increase(item))))
					.isInstanceOf(KnowledgeRequestConflictException.class);
		}
		assertThat(value(item)).isEqualTo(1);
		assertChain(tenant, 1);
	}

	/** 삭제처럼 새 값이 없는 요청은 대상만 다르다. 앞 결과를 돌려주면 지우지 않은 것을 지웠다고 답하게 된다. */
	@Test
	void theSameKeyForAnotherTargetIsAConflictEvenWithoutValues() {
		UUID first = newItem();
		UUID second = newItem();
		UUID key = UUID.randomUUID();
		submit(request(key, first, null, Map.of()), () -> increase(first));

		assertThatThrownBy(() -> submit(request(key, second, null, Map.of()), () -> increase(second)))
				.isInstanceOf(KnowledgeRequestConflictException.class);
		assertThat(value(second)).isZero();
	}

	@Test
	void theSameKeyInAnotherTenantIsAnotherRequest() {
		UUID key = UUID.randomUUID();
		record(request(key, null, null, Map.of()), change());
		UUID first = tenant;
		tenant = newTenant();
		record(request(key, null, "다른 회사의 요청", Map.of()), change());
		assertChain(first, 1);
		assertChain(tenant, 1);
	}

	// ------------------------------------------------------------------ 본문

	@Test
	void contentIsKeptOnlyAsAHash() {
		String content = "거래처 담당자는 홍길동이다";
		String hash = ThreadDocumentService.digest(content.getBytes(StandardCharsets.UTF_8));
		UUID target = UUID.randomUUID();
		record(request(UUID.randomUUID(), target, null, Map.of()), new KnowledgeChange(target, null, null, null, null, hash));

		assertThat(jdbc.queryForObject("select knw_adt::text from knw_adt where tnn_id = ?", String.class, tenant))
				.contains(hash).doesNotContain("홍길동");
		// 부품을 거치지 않아도 해시 칸에는 본문이 들어가지 않는다.
		for (String column : List.of("bfr_content_hash", "aft_content_hash")) {
			assertThatThrownBy(() -> jdbc.update("insert into knw_adt(tnn_id, seq, trg_kind, trg_id, evt_kind, act_kind, src_kind, " + column
					+ ", req_key, req_fgpt, created_at, prv_hash, hash) values (?, 2, 'MEMORY', ?, 'CHANGED', 'SYSTEM', 'ETL', ?, ?, 'f', now(), 'p', 'h')",
					tenant, target, content, UUID.randomUUID()))
					.isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("knw_adt_content_hash");
		}
	}

	// ------------------------------------------------------------------ 도우미

	/** KnowledgeAuditWriter 머리말이 정한 순서 그대로 부른다. */
	private KnowledgeAuditEntry submit(KnowledgeRequest request, Supplier<KnowledgeChange> change) {
		try {
			return transactions.execute(tx -> {
				var done = audits.replayed(request);
				if (done.isPresent()) return done.get();
				return audits.record(request, change.get());
			});
		} catch (KnowledgeChangeReplayedException | DataIntegrityViolationException collision) {
			lost.add(collision);
			return transactions.execute(tx -> audits.replayed(request).orElseThrow(() -> collision));
		}
	}

	/** 같은 요청 둘이 모두 replayed를 빈 값으로 지난 뒤에야 변경하게 한다. */
	private List<KnowledgeAuditEntry> race(KnowledgeRequest request, Supplier<KnowledgeChange> change) throws Exception {
		CyclicBarrier bothPassed = new CyclicBarrier(2);
		Supplier<KnowledgeChange> together = () -> {
			try {
				bothPassed.await(10, TimeUnit.SECONDS);
			} catch (Exception e) {
				throw new IllegalStateException(e);
			}
			return change.get();
		};
		Future<KnowledgeAuditEntry> first = threads.submit(() -> submit(request, together));
		Future<KnowledgeAuditEntry> second = threads.submit(() -> submit(request, together));
		return List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
	}

	private KnowledgeAuditEntry record(KnowledgeRequest request, KnowledgeChange change) {
		return transactions.execute(tx -> audits.record(request, change));
	}

	/** 시스템이 새 대상을 하나 만든 기록. 사용자 행을 잠그지 않는다. */
	private KnowledgeAuditEntry write(UUID tenantId) {
		return record(new KnowledgeRequest(tenantId, UUID.randomUUID(), KnowledgeActor.system(KnowledgeActor.Source.SCHEDULE),
				KnowledgeTargetKind.MEMORY, null, "EXPIRED", null, Map.of()), change());
	}

	private KnowledgeRequest request(UUID key, UUID target, String reason, Map<String, Object> values) {
		return new KnowledgeRequest(tenant, key, person, KnowledgeTargetKind.FOLDER, target, "CHANGED", reason, values);
	}

	private static KnowledgeChange change() {
		return new KnowledgeChange(UUID.randomUUID(), null, null, null, null, null);
	}

	private UUID newTenant() {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into tnn(id, tnn_key, name) values (?, ?, '회사')", id, "t-" + id);
		return id;
	}

	private UUID newItem() {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into test_item(id) values (?)", id);
		return id;
	}

	private KnowledgeChange increase(UUID item) {
		int before = value(item);
		jdbc.update("update test_item set val = val + 1 where id = ?", item);
		return new KnowledgeChange(item, null, Map.of("val", before), Map.of("val", before + 1), null, null);
	}

	private KnowledgeChange create(String name) {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into test_item(id, name) values (?, ?)", id, name);
		return new KnowledgeChange(id, null, null, Map.of("name", name), null, null);
	}

	private KnowledgeChange createWithJpa(String subject) {
		UUID id = users.save(new AppUser(subject)).getId();
		return new KnowledgeChange(id, null, null, Map.of("name", subject), null, null);
	}

	private int value(UUID item) {
		return jdbc.queryForObject("select val from test_item where id = ?", Integer.class, item);
	}

	private List<KnowledgeAuditEntry> entries(UUID tenantId) {
		return jdbc.query("select * from knw_adt where tnn_id = ? order by seq", KnowledgeAuditEntry.MAPPER, tenantId);
	}

	/** 순번이 1부터 빠짐없고, 직전 해시가 이어지고, 저장된 글자로 다시 계산해도 같고, 사슬 끝이 마지막 기록과 같다. */
	private void assertChain(UUID tenantId, int count) {
		List<KnowledgeAuditEntry> entries = entries(tenantId);
		assertThat(entries).hasSize(count);
		String previous = null;
		for (int index = 0; index < count; index++) {
			KnowledgeAuditEntry entry = entries.get(index);
			assertThat(entry.seq()).isEqualTo(index + 1);
			assertThat(entry.previousHash()).isEqualTo(previous);
			assertThat(entry.hash()).isEqualTo(entry.expectedHash());
			previous = entry.hash();
		}
		Map<String, Object> tail = jdbc.queryForMap("select last_seq, last_hash from knw_adt_tail where tnn_id = ?", tenantId);
		assertThat(tail).containsEntry("last_seq", (long) count).containsEntry("last_hash", previous);
	}

	private static Connection connect() throws SQLException {
		return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
	}

	private static <T> T await(Future<T> result) {
		try {
			return result.get(10, TimeUnit.SECONDS);
		} catch (Exception e) {
			throw new AssertionError("기다리지 않고 끝나야 한다", e);
		}
	}

	/** 다른 트랜잭션이 잠금을 기다리기 시작할 때까지 기다린다. */
	private static void awaitLockWait() {
		try (Connection probe = connect(); var query = probe.prepareStatement(
				"select count(*) from pg_stat_activity where wait_event_type = 'Lock' and datname = current_database()")) {
			for (int attempt = 0; attempt < 200; attempt++) {
				try (var rows = query.executeQuery()) {
					rows.next();
					if (rows.getInt(1) > 0) return;
				}
				Thread.sleep(50);
			}
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
		throw new AssertionError("잠금을 기다리는 트랜잭션이 없다");
	}
}
