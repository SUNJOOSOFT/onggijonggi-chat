package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.onggijonggi.common.knowledge.KnowledgeActor;
import com.onggijonggi.common.knowledge.KnowledgeAuditEntry;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import com.onggijonggi.common.knowledge.KnowledgeChange;
import com.onggijonggi.common.knowledge.KnowledgeRequest;
import com.onggijonggi.common.knowledge.KnowledgeRequestConflictException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : AgentInstructionPostgresTest.java
 * Description : 회사 지침(#534)의 저장·이력·재전송·들여오기·회사 분리를 최신 스키마(PostgreSQL 16)에서 확인한다. 변경 기록은 지울 수
 *               없어 테스트마다 새 회사를 만든다. 겹치는 요청은 먼저 온 쪽의 트랜잭션을 열어 둔 채 뒤쪽이 잠금을 기다리는 것을
 *               확인하고 커밋해 만든다.
 */
@Testcontainers(disabledWithoutDocker = true)
class AgentInstructionPostgresTest {

	@Container
	static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("agent_instruction").withUsername("test").withPassword("test");

	private static JdbcTemplate jdbc;
	private static DataSourceTransactionManager manager;
	/** 열어 둔 트랜잭션 밖의 연결. pg_stat_activity는 한 트랜잭션 안에서 처음 본 값으로 고정된다. */
	private static JdbcTemplate probe;

	private final ExecutorService threads = Executors.newSingleThreadExecutor();
	private final AgentDefinitions definitions = new AgentDefinitions();
	private AgentInstructionStore store;
	private UUID tenant;
	private KnowledgeActor person;

	@BeforeAll
	static void migrate() {
		DriverManagerDataSource dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "test", "test");
		Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
		jdbc = new JdbcTemplate(dataSource);
		manager = new DataSourceTransactionManager(dataSource);
		probe = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "test", "test"));
	}

	@BeforeEach
	void setUp() {
		store = new AgentInstructionStore(jdbc, manager, definitions, new KnowledgeAuditWriter(jdbc, manager));
		tenant = newTenant();
		person = KnowledgeActor.user(newUser());
	}

	@AfterEach
	void tearDown() {
		threads.shutdownNow();
	}

	/** 답변을 끝낼 때 추적을 함께 저장한다. 모델 이름에 PostgreSQL이 받지 않는 글자가 있어도 저장이 실패해 답이 진행 중으로 남지 않는다. */
	@Test
	void anAnswersTraceIsAlwaysStorable() {
		String trace = new AnswerTrace(Agent.FIN, "m\u0000", null, Map.of("common", 1)).toPylJson(new ObjectMapper());

		assertThat(jdbc.queryForObject("select cast(? as jsonb) ->> 'agent'", String.class, trace)).isEqualTo("fin");
	}

	// ------------------------------------------------------------------ 저장과 이력

	@Test
	void everySaveKeepsAVersionWithTheBaseVersionOfThatExpert() {
		save(null, "공통 1");
		save(null, "공통 2");
		save(Agent.FIN, "재무 1");
		save(Agent.FIN, "재무 2");

		String fin = definitions.get(Agent.FIN).version();
		assertThat(versions(tenant)).containsExactly("common|1|공통 1|null", "common|2|공통 2|null", "fin|1|재무 1|" + fin,
				"fin|2|재무 2|" + fin);
		assertThat(jdbc.queryForList("select distinct act_user_id from agn_ins_ver v join agn_ins i on i.id = v.agn_ins_id where i.tnn_id = ?",
				UUID.class, tenant)).containsExactly(person.userId());
	}

	@Test
	void theAuditPointsAtTheSameSlotForEveryVersionAndKeepsOnlyHashes() {
		save(Agent.FIN, "품의는 기안이라고 부른다");
		save(Agent.FIN, "");

		UUID slot = jdbc.queryForObject("select id from agn_ins where tnn_id = ? and agn_key = 'fin'", UUID.class, tenant);
		String written = AgentDefinitions.sha256("품의는 기안이라고 부른다");
		String base = definitions.get(Agent.FIN).version();
		List<KnowledgeAuditEntry> entries = audits(tenant);
		assertThat(entries).extracting(KnowledgeAuditEntry::targetKind, KnowledgeAuditEntry::targetId, KnowledgeAuditEntry::action)
				.containsOnly(tuple("INSTRUCTION", slot, "SAVED"));
		assertThat(entries).extracting(KnowledgeAuditEntry::beforeContentHash).containsExactly(null, written);
		assertThat(entries).extracting(KnowledgeAuditEntry::afterContentHash).containsExactly(written, AgentDefinitions.sha256(""));
		assertThat(entries).extracting(KnowledgeAuditEntry::beforeJson)
				.containsExactly(null, "{\"agent\":\"fin\",\"baseVersion\":\"" + base + "\",\"version\":1}");
		assertThat(entries).extracting(KnowledgeAuditEntry::afterJson).containsExactly(
				"{\"agent\":\"fin\",\"baseVersion\":\"" + base + "\",\"version\":1}",
				"{\"agent\":\"fin\",\"baseVersion\":\"" + base + "\",\"version\":2}");
	}

	/** 어느 길로 오든 DB에 닿기 전에 거절한다. */
	@Test
	void aNulCharacterIsRefusedBeforeReachingTheDatabase() {
		assertThatThrownBy(() -> save(Agent.FIN, "재무\0지침")).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("NUL");
		assertThat(jdbc.queryForObject("select count(*) from agn_ins i join agn_ins_ver v on v.agn_ins_id = i.id where i.tnn_id = ?", Integer.class, tenant)).isZero();
	}

	@Test
	void theLimitCountsCodePointsAfterTidying() {
		save(null, "  🙂" + "가".repeat(1998) + "\r\n  \n");
		save(null, "가\r\n나");
		assertThat(contents(tenant)).containsExactly("🙂" + "가".repeat(1998), "가\n나");

		save(Agent.SOL, "🙂".repeat(2000));
		assertThatIllegalArgumentException().isThrownBy(() -> save(Agent.SOL, "🙂".repeat(2001)))
				.withMessage("지침은 칸마다 2000자까지다: sol 2001자");
		assertThat(versions(tenant)).filteredOn(row -> row.startsWith("sol")).hasSize(1);
	}

	// ------------------------------------------------------------------ 겹치는 저장과 재전송

	/** 칸이 이미 있을 때를 본다. 첫 저장끼리는 칸을 만드는 유일 제약에서도 줄을 서서 잠금이 빠져도 드러나지 않는다. */
	@Test
	void aSaveThatStartedFromTheSameVersionWaitsAndIsRefused() throws Exception {
		save(Agent.FIN, "처음");
		Future<Void> late = whileHolding(() -> save(Agent.FIN, "먼저"), () -> save(Agent.FIN, "나중"));

		assertThatThrownBy(() -> late.get(10, TimeUnit.SECONDS)).cause().isInstanceOfSatisfying(AgentInstructionException.class,
				refused -> assertThat(refused.getCode()).isEqualTo("INSTRUCTION_VERSION_CONFLICT"));
		assertThat(contents(tenant)).containsExactly("처음", "먼저");
		assertThat(audits(tenant)).hasSize(2);
	}

	@Test
	void theSameRequestIsSavedOnceEvenWhenItIsTheFirstSave() throws Exception {
		UUID key = UUID.randomUUID();
		Runnable request = () -> store.saveBlocking(tenant, Agent.FIN, "재무", person, key, 0);
		whileHolding(request, request).get(10, TimeUnit.SECONDS);
		request.run();

		assertThat(contents(tenant)).containsExactly("재무");
		assertThat(audits(tenant)).hasSize(1);
	}

	@Test
	void theSameKeyWithAnotherTextOrSlotIsAConflictAndSavesNothing() {
		UUID key = UUID.randomUUID();
		store.saveBlocking(tenant, Agent.FIN, "재무", person, key, 0);

		assertThatThrownBy(() -> store.saveBlocking(tenant, Agent.FIN, "다른 글", person, key, 1))
				.isInstanceOf(KnowledgeRequestConflictException.class);
		assertThatThrownBy(() -> store.saveBlocking(tenant, Agent.LAW, "재무", person, key, 0))
				.isInstanceOf(KnowledgeRequestConflictException.class);
		assertThat(contents(tenant)).containsExactly("재무");
	}

	// ------------------------------------------------------------------ 읽기

	@Test
	void anAnswerReadsTheCommonSlotAndOnlyTheCalledExpert() {
		UUID thread = newThread(tenant);
		save(null, "공통 옛글");
		save(null, "공통");
		save(Agent.FIN, "재무");
		save(Agent.SOL, "솔루션");

		AgentInstructions.Text common = new AgentInstructions.Text(2, "공통");
		assertThat(store.currentBlocking(thread, Agent.FIN)).isEqualTo(new AgentInstructions(common, new AgentInstructions.Text(1, "재무")));
		assertThat(store.currentBlocking(thread, Agent.LAW)).isEqualTo(new AgentInstructions(common, null));
		assertThat(store.currentBlocking(thread, null)).isEqualTo(new AgentInstructions(common, null));

		save(null, "");
		assertThat(store.currentBlocking(thread, null)).isEqualTo(new AgentInstructions(null, null));
	}

	@Test
	void anotherTenantsInstructionsNeverMixIn() {
		UUID other = newTenant();
		UUID thread = newThread(tenant);
		UUID otherThread = newThread(other);
		store.saveBlocking(other, null, "다른 회사 공통", person, UUID.randomUUID(), 0);
		store.saveBlocking(other, Agent.FIN, "다른 회사 재무", person, UUID.randomUUID(), 0);
		assertThat(store.currentBlocking(thread, Agent.FIN)).isEqualTo(new AgentInstructions(null, null));

		save(null, "우리 공통");
		assertThat(store.currentBlocking(thread, Agent.FIN))
				.isEqualTo(new AgentInstructions(new AgentInstructions.Text(1, "우리 공통"), null));
		assertThat(store.currentBlocking(otherThread, Agent.FIN)).isEqualTo(new AgentInstructions(
				new AgentInstructions.Text(1, "다른 회사 공통"), new AgentInstructions.Text(1, "다른 회사 재무")));
	}

	// ------------------------------------------------------------------ 들여오기

	@Test
	void theFileIsImportedOnceAsASystemChange() {
		// 다른 회사의 이력은 상관없다.
		store.saveBlocking(newTenant(), null, "다른 회사", person, UUID.randomUUID(), 0);

		assertThat(store.importBlocking(tenant, Map.of("common", "공통", "fin", "재무"))).isTrue();
		assertThat(store.importBlocking(tenant, Map.of("common", "바꾼 공통", "law", "법무"))).isFalse();

		assertThat(versions(tenant)).containsExactly("common|1|공통|null", "fin|1|재무|" + definitions.get(Agent.FIN).version());
		assertThat(audits(tenant)).hasSize(2).allSatisfy(entry -> {
			assertThat(entry.actorKind()).isEqualTo("SYSTEM");
			assertThat(entry.source()).isEqualTo("IMPORT");
			assertThat(entry.beforeJson()).isNull();
		});
	}

	@Test
	void clearingEverySlotDoesNotBringTheFileBack() {
		Map<String, String> file = Map.of("common", "공통", "sol", "솔루션", "fin", "재무", "law", "법무");
		store.importBlocking(tenant, file);
		save(null, "");
		for (Agent agent : Agent.values()) save(agent, "");

		assertThat(store.importBlocking(tenant, file)).isFalse();
		assertThat(store.currentBlocking(newThread(tenant), Agent.FIN)).isEqualTo(new AgentInstructions(null, null));
	}

	@Test
	void twoImportsAtTheSameTimeLeaveOneVersionPerSlot() throws Exception {
		Map<String, String> file = Map.of("common", "공통", "law", "법무");
		Future<Boolean> second = whileHolding(() -> assertThat(store.importBlocking(tenant, file)).isTrue(),
				() -> store.importBlocking(tenant, file));

		assertThat(second.get(10, TimeUnit.SECONDS)).isFalse();
		assertThat(contents(tenant)).containsExactly("공통", "법무");
	}

	/** 사람이 마지막 칸을 저장하고 커밋하기 직전에 서버가 다시 떴다. 앞 칸들만 들어오면 안 된다. */
	@Test
	void anImportWaitsForAPersonsUncommittedSaveAndGivesUp() throws Exception {
		Future<Boolean> imported = whileHolding(() -> save(Agent.LAW, "사람이 쓴 법무"),
				() -> store.importBlocking(tenant, Map.of("common", "공통", "law", "파일의 법무")));

		assertThat(imported.get(10, TimeUnit.SECONDS)).isFalse();
		assertThat(contents(tenant)).containsExactly("사람이 쓴 법무");
	}

	@Test
	void aFailedImportLeavesNothingAndCanBeRetried() {
		Map<String, String> file = Map.of("common", "공통", "sol", "솔루션", "fin", "재무", "law", "법무");
		KnowledgeAuditWriter failing = new KnowledgeAuditWriter(jdbc, manager) {
			private int count;

			@Override
			public KnowledgeAuditEntry record(KnowledgeRequest request, KnowledgeChange change) {
				if (++count == 2) throw new IllegalStateException("기록 실패");
				return super.record(request, change);
			}
		};
		AgentInstructionStore broken = new AgentInstructionStore(jdbc, manager, definitions, failing);

		assertThatThrownBy(() -> broken.importBlocking(tenant, file)).hasMessage("기록 실패");
		assertThat(versions(tenant)).isEmpty();
		assertThat(audits(tenant)).isEmpty();

		assertThat(store.importBlocking(tenant, file)).isTrue();
		assertThat(contents(tenant)).containsExactlyInAnyOrder("공통", "솔루션", "재무", "법무");
	}

	// ------------------------------------------------------------------ 도우미

	/** 지금 버전을 보고 저장한다. */
	private void save(Agent agent, String content) {
		Integer current = jdbc.queryForObject("select coalesce(max(v.ver), 0) from agn_ins i join agn_ins_ver v on v.agn_ins_id = i.id"
				+ " where i.tnn_id = ? and i.agn_key = ?", Integer.class, tenant, AgentInstructionStore.keyOf(agent));
		store.saveBlocking(tenant, agent, content, person, UUID.randomUUID(), current);
	}

	/** first를 커밋하지 않은 채 second를 시작하고, second가 잠금을 기다리는 것을 확인한 뒤 커밋한다. */
	private <T> Future<T> whileHolding(Runnable first, Supplier<T> second) {
		return new TransactionTemplate(manager).execute(tx -> {
			first.run();
			Future<T> waiting = threads.submit(second::get);
			awaitLockWait();
			return waiting;
		});
	}

	private Future<Void> whileHolding(Runnable first, Runnable second) {
		return whileHolding(first, () -> {
			second.run();
			return null;
		});
	}

	private static void awaitLockWait() {
		for (int attempt = 0; attempt < 200; attempt++) {
			if (probe.queryForObject("select count(*) from pg_stat_activity where wait_event_type = 'Lock' and datname = current_database()",
					Integer.class) > 0) return;
			try {
				Thread.sleep(50);
			} catch (InterruptedException interrupted) {
				throw new IllegalStateException(interrupted);
			}
		}
		throw new AssertionError("잠금을 기다리는 트랜잭션이 없다");
	}

	private static List<String> versions(UUID tenant) {
		return jdbc.query("""
				select i.agn_key, v.ver, v.content, v.base_ver from agn_ins i join agn_ins_ver v on v.agn_ins_id = i.id
				 where i.tnn_id = ? order by i.agn_key, v.ver
				""", (rs, rowNum) -> rs.getString(1) + "|" + rs.getInt(2) + "|" + rs.getString(3) + "|" + rs.getString(4), tenant);
	}

	private static List<String> contents(UUID tenant) {
		return versions(tenant).stream().map(row -> row.split("\\|")[2]).toList();
	}

	private static List<KnowledgeAuditEntry> audits(UUID tenant) {
		return jdbc.query("select * from knw_adt where tnn_id = ? order by seq", KnowledgeAuditEntry.MAPPER, tenant);
	}

	private static UUID newTenant() {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into tnn (id, tnn_key, name) values (?, ?, '회사')", id, "t-" + id);
		return id;
	}

	private static UUID newUser() {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into app_user (id, keycloak_subj) values (?, ?)", id, "kc-" + id);
		return id;
	}

	private static UUID newThread(UUID tenant) {
		UUID node = UUID.randomUUID();
		jdbc.update("insert into wrk_node (id, tnn_id, node_key, kind, name, path) values (?, ?, 'root', 'ROOT', 'Root', array[?]::uuid[])",
				node, tenant, node);
		UUID thread = UUID.randomUUID();
		jdbc.update("insert into thr (id, kind, created_user_id, title, tnn_id, wrk_node_id) values (?, 'COLLAB', ?, '방', ?, ?)",
				thread, newUser(), tenant, node);
		return thread;
	}
}
