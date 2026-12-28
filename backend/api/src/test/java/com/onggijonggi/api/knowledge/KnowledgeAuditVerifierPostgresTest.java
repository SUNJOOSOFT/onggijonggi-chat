package com.onggijonggi.api.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.onggijonggi.api.knowledge.KnowledgeAuditVerifier.Break;
import com.onggijonggi.api.knowledge.KnowledgeAuditVerifier.Fault;
import com.onggijonggi.api.knowledge.KnowledgeAuditVerifier.Report;
import com.onggijonggi.common.knowledge.KnowledgeActor;
import com.onggijonggi.common.knowledge.KnowledgeAuditEntry;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import com.onggijonggi.common.knowledge.KnowledgeChange;
import com.onggijonggi.common.knowledge.KnowledgeRequest;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;

/**
 * Class Name : KnowledgeAuditVerifierPostgresTest.java
 * Description : 지식 변경 기록 검사(#543)를 최신 스키마(PostgreSQL 16)에서 확인한다 — DB 권한자가 트리거를 끄고 손댄 기록과 사슬 끝을
 *               찾는지, 검사하는 사이에 기록이 끼어들어도 헷갈리지 않는지. 칸이 해시에서 빠지지 않았는지는 KnowledgeAuditEntryTest가
 *               본다. 기록은 지울 수 없어 테스트마다 새 회사를 만든다.
 */
@Testcontainers(disabledWithoutDocker = true)
class KnowledgeAuditVerifierPostgresTest {

	@Container
	static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("knowledge_verify").withUsername("test").withPassword("test");

	private static DriverManagerDataSource dataSource;
	private static JdbcTemplate jdbc;
	private static TransactionTemplate transactions;
	private static KnowledgeAuditWriter audits;
	private static KnowledgeAuditVerifier verifier;

	private final Logger logger = (Logger) LoggerFactory.getLogger(KnowledgeAuditVerifier.class);
	private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
	private UUID tenant;

	@BeforeAll
	static void migrate() {
		dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
		Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
		var manager = new DataSourceTransactionManager(dataSource);
		jdbc = new JdbcTemplate(dataSource);
		transactions = new TransactionTemplate(manager);
		audits = new KnowledgeAuditWriter(jdbc, manager);
		verifier = new KnowledgeAuditVerifier(jdbc, new JsonMapper());
	}

	@BeforeEach
	void setUp() {
		tenant = newTenant();
		logs.start();
		logger.addAppender(logs);
	}

	@AfterEach
	void tearDown() {
		logger.detachAppender(logs);
	}

	// ------------------------------------------------------------------ 정상

	/** 페이지(2건)가 딱 떨어질 때와 남을 때, 기록이 없을 때 모두 정상이다. */
	@ParameterizedTest
	@ValueSource(ints = {0, 1, 4, 5})
	void anUntouchedChainIsClean(int count) {
		write(count);
		assertBreaks(count);
		assertThat(logs.list).isEmpty();
	}

	// ------------------------------------------------------------------ 기록을 손댄 경우

	/** 1마이크로초나 JSON의 빈칸만 바뀌어도, 시각이 계산할 수 없는 값이어도 고친 것이다. */
	@ParameterizedTest
	@ValueSource(strings = {"rsn = '바꾼 이유'", "created_at = created_at + interval '1 microsecond'", "created_at = 'infinity'",
			"aft_json = '{\"grade\": \"COMMON\"}'"})
	void aChangedRecordIsFound(String change) {
		write(3);
		tamper("update knw_adt set " + change + " where tnn_id = ? and seq = 2", tenant);
		assertBreaks(3, new Break(2, Fault.RECORD_CHANGED));
	}

	@Test
	void aRecordRewrittenWithItsHashBreaksTheNextLink() {
		write(3);
		forge(2);
		assertBreaks(3, new Break(3, Fault.LINK_BROKEN));
	}

	/** 마지막 기록은 다음 기록이 없어 사슬 끝 표로만 드러난다. */
	@Test
	void theLastRecordRewrittenWithItsHashDisagreesWithTheTail() {
		write(3);
		forge(3);
		assertBreaks(3, new Break(3, Fault.TAIL_MISMATCH));
	}

	@Test
	void deletedRecordsAreFoundWhereverTheyWere() {
		write(6);
		tamper("delete from knw_adt where tnn_id = ? and seq = 1", tenant);
		assertBreaks(6, new Break(1, Fault.RECORD_MISSING));
		// 이어서 둘이 지워져도 한 곳이다.
		tamper("delete from knw_adt where tnn_id = ? and seq in (3, 4)", tenant);
		assertBreaks(6, new Break(1, Fault.RECORD_MISSING), new Break(3, Fault.RECORD_MISSING));
	}

	/** 마지막 기록이 지워지면 남은 사슬은 멀쩡하다. 사슬 끝 표가 없으면 찾지 못한다. */
	@Test
	void aDeletedLastRecordIsFoundEvenAfterNewRecordsFollow() {
		write(3);
		tamper("delete from knw_adt where tnn_id = ? and seq = 3", tenant);
		assertBreaks(2, new Break(3, Fault.RECORD_MISSING));
		write(1);
		assertBreaks(4, new Break(3, Fault.RECORD_MISSING));
	}

	@Test
	void aWhollyDeletedChainIsFoundByItsTail() {
		write(3);
		tamper("delete from knw_adt where tnn_id = ?", tenant);
		assertBreaks(0, new Break(1, Fault.RECORD_MISSING));
	}

	// ------------------------------------------------------------------ 사슬 끝을 손댄 경우

	@ParameterizedTest
	@ValueSource(strings = {"delete from knw_adt_tail where tnn_id = ?", "update knw_adt_tail set last_seq = 2 where tnn_id = ?",
			"update knw_adt_tail set last_hash = 'x' where tnn_id = ?"})
	void aDamagedTailIsFound(String damage) {
		write(3);
		jdbc.update(damage, tenant);
		assertBreaks(3, new Break(3, Fault.TAIL_MISMATCH));
	}

	// ------------------------------------------------------------------ 어긋난 뒤

	/** 한 번 어긋난 사슬은 고칠 수 없다. 첫 어긋남에서 멈추면 그 뒤의 훼손을 영영 찾지 못한다. */
	@Test
	void furtherDamageBehindAnOldBreakIsStillFound() {
		write(5);
		tamper("update knw_adt set evt_kind = 'X' where tnn_id = ? and seq = 2", tenant);
		assertBreaks(5, new Break(2, Fault.RECORD_CHANGED));
		tamper("update knw_adt set evt_kind = 'X' where tnn_id = ? and seq = 4", tenant);
		assertBreaks(5, new Break(2, Fault.RECORD_CHANGED), new Break(4, Fault.RECORD_CHANGED));
	}

	@Test
	void aBreakIsLoggedWithoutRecordContentAndNothingIsRepaired() {
		write(3);
		tamper("update knw_adt set rsn = '남에게 보이면 안 되는 이유' where tnn_id = ? and seq = 2", tenant);
		List<Map<String, Object>> before = stored();

		verifier.verify(tenant);

		assertThat(logs.list).singleElement().satisfies(event -> {
			assertThat(event.getLevel()).isEqualTo(Level.ERROR);
			assertThat(event.getFormattedMessage()).contains(tenant.toString(), "seq=2", "RECORD_CHANGED").doesNotContain("이유");
		});
		assertThat(stored()).isEqualTo(before);
	}

	@Test
	void onlyTheFirstHundredBreaksAreListedButAllAreCounted() {
		write(101);
		tamper("update knw_adt set evt_kind = 'X' where tnn_id = ?", tenant);

		Report report = verifier.verify(tenant);

		assertThat(report.breakCount()).isEqualTo(101);
		assertThat(report.breaks()).hasSize(100).last().isEqualTo(new Break(100, Fault.RECORD_CHANGED));
		assertThat(jdbc.queryForObject("select err_cnt || '/' || jsonb_array_length(err_json) from knw_adt_vrf where tnn_id = ?", String.class,
				tenant)).isEqualTo("101/100");
	}

	// ------------------------------------------------------------------ 검사하는 사이에 끼어드는 일

	/** 조회가 끝날 때마다 새 기록이 들어온다. 기준점 뒤의 기록은 다음 검사가 본다. */
	@Test
	void recordsWrittenDuringTheCheckAreLeftForTheNextOne() {
		write(5);

		Report report = verifierInterruptedBy(() -> write(1)).verify(tenant, 2);

		assertThat(report.breaks()).isEmpty();
		assertThat(report.lastSeq()).isEqualTo(5);
		assertBreaks(9);   // 기준점 1번, 페이지 3번 뒤에 하나씩 들어왔다.
	}

	/** 기록 중인 트랜잭션이 사슬 끝을 쥐고 있어도 기다리지 않고, 아직 커밋하지 않은 기록을 어긋남으로 보지 않는다. */
	@Test
	void anUncommittedRecordNeitherBlocksNorBreaksTheCheck() {
		write(2);
		Report during = transactions.execute(tx -> {
			write(1);
			// 같은 스레드에서 부르면 이 트랜잭션에 참여해 커밋하지 않은 기록이 보인다.
			return CompletableFuture.supplyAsync(() -> verifier.verify(tenant)).orTimeout(10, TimeUnit.SECONDS).join();
		});
		assertThat(during.breaks()).isEmpty();
		assertThat(during.lastSeq()).isEqualTo(2);
		assertBreaks(3);
	}

	@Test
	void recordsDeletedDuringTheCheckAreReportedInsteadOfHangingIt() {
		write(4);
		// 조회 하나가 끝날 때마다 마지막 기록이 하나씩 지워진다. 첫 페이지(1, 2번) 뒤에는 읽을 것이 없다.
		KnowledgeAuditVerifier interrupted = verifierInterruptedBy(() -> tamper(
				"delete from knw_adt a where tnn_id = ? and seq = (select max(seq) from knw_adt where tnn_id = a.tnn_id)", tenant));

		Report report = assertTimeoutPreemptively(Duration.ofSeconds(20), () -> interrupted.verify(tenant, 2));

		assertThat(report.breaks()).containsExactly(new Break(3, Fault.RECORD_MISSING));
	}

	// ------------------------------------------------------------------ 주기 검사

	/** 다른 테스트의 회사도 함께 검사되므로 이 테스트의 회사만 본다. */
	@Test
	void theScheduledCheckCoversEveryTenantIncludingThoseWithoutATail() {
		write(2);
		UUID tailless = tenant;
		jdbc.update("delete from knw_adt_tail where tnn_id = ?", tailless);
		UUID clean = tenant = newTenant();
		write(2);
		UUID emptied = tenant = newTenant();
		write(2);
		tamper("delete from knw_adt where tnn_id = ?", emptied);

		verifier.verifyAll();

		assertThat(errorCount(tailless)).isEqualTo(1);
		assertThat(errorCount(clean)).isZero();
		assertThat(errorCount(emptied)).isEqualTo(1);
	}

	@Test
	void aTenantThatCannotBeCheckedDoesNotStopTheOthers() {
		write(1);
		tenant = newTenant();
		write(1);
		jdbc.update("delete from knw_adt_vrf");
		List<UUID> asked = new ArrayList<>();

		new KnowledgeAuditVerifier(jdbc, new JsonMapper()) {
			@Override
			public Report verify(UUID tenantId) {
				asked.add(tenantId);
				if (asked.size() == 1) throw new IllegalStateException("이 회사만 읽지 못한다");
				return super.verify(tenantId);
			}
		}.verifyAll();

		assertThat(asked).hasSizeGreaterThan(1);
		assertThat(jdbc.queryForList("select tnn_id from knw_adt_vrf", UUID.class))
				.containsExactlyInAnyOrderElementsOf(asked.subList(1, asked.size()));
		assertThat(logs.list).anySatisfy(event -> {
			assertThat(event.getLevel()).isEqualTo(Level.ERROR);
			assertThat(event.getFormattedMessage()).contains("검사하지 못했다", asked.get(0).toString());
		});
	}

	// ------------------------------------------------------------------ 도우미

	/** 페이지를 2건으로 줄여 검사하고, 돌려준 결과와 저장된 결과가 모두 기대와 같은지 본다. */
	private void assertBreaks(long lastSeq, Break... expected) {
		Instant started = Instant.now();
		Report report = verifier.verify(tenant, 2);

		assertThat(report.breaks()).containsExactly(expected);
		assertThat(report.breakCount()).isEqualTo(expected.length);
		assertThat(report.lastSeq()).isEqualTo(lastSeq);
		Map<String, Object> row = jdbc.queryForMap("select last_seq, err_cnt, err_json::text as err_json from knw_adt_vrf where tnn_id = ?", tenant);
		assertThat(row).containsEntry("last_seq", lastSeq).containsEntry("err_cnt", (long) expected.length);
		assertThat(row.get("err_json")).isEqualTo("[" + String.join(", ", List.of(expected).stream()
				.map(item -> "{\"seq\": " + item.seq() + ", \"kind\": \"" + item.kind() + "\"}").toList()) + "]");
		assertThat(jdbc.queryForObject("select chc_at from knw_adt_vrf where tnn_id = ?", OffsetDateTime.class, tenant).toInstant())
				.isBetween(started.minusMillis(1), Instant.now());
	}

	private long errorCount(UUID tenantId) {
		return jdbc.queryForObject("select err_cnt from knw_adt_vrf where tnn_id = ?", Long.class, tenantId);
	}

	/** 조회 하나가 끝날 때마다 다른 연결에서 일이 벌어지는 검사. */
	private static KnowledgeAuditVerifier verifierInterruptedBy(Runnable event) {
		return new KnowledgeAuditVerifier(new JdbcTemplate(dataSource) {
			@Override
			public <T> T query(PreparedStatementCreator creator, PreparedStatementSetter setter, ResultSetExtractor<T> extractor) {
				T result = super.query(creator, setter, extractor);
				event.run();
				return result;
			}
		}, new JsonMapper());
	}

	/** DB 권한자가 트리거를 끄고 손댄 뒤 되돌려 놓은 것을 흉내 낸다. */
	private static void tamper(String sql, Object... values) {
		transactions.executeWithoutResult(tx -> {
			jdbc.execute("alter table knw_adt disable trigger trg_knw_adt_append_only");
			assertThat(jdbc.update(sql, values)).isPositive();
			jdbc.execute("alter table knw_adt enable always trigger trg_knw_adt_append_only");
		});
	}

	/** 내용을 고치고, 고친 내용에 맞는 해시까지 다시 계산해 넣는다. */
	private void forge(long seq) {
		tamper("update knw_adt set rsn = '바꾼 이유' where tnn_id = ? and seq = ?", tenant, seq);
		KnowledgeAuditEntry changed = jdbc.queryForObject("select * from knw_adt where tnn_id = ? and seq = ?", KnowledgeAuditEntry.MAPPER,
				tenant, seq);
		tamper("update knw_adt set hash = ? where tnn_id = ? and seq = ?", changed.expectedHash(), tenant, seq);
	}

	private void write(int count) {
		for (int index = 0; index < count; index++) {
			UUID target = UUID.randomUUID();
			transactions.executeWithoutResult(tx -> audits.record(
					new KnowledgeRequest(tenant, UUID.randomUUID(), KnowledgeActor.system(KnowledgeActor.Source.SCHEDULE),
							KnowledgeTargetKind.GRADE, target, "RAISED", "처음 이유", Map.of()),
					new KnowledgeChange(target, null, Map.of("grade", "TEAM"), Map.of("grade", "COMMON"), null, null)));
		}
	}

	/** 기록과 사슬 끝 전체를 글자로. */
	private List<Map<String, Object>> stored() {
		return jdbc.queryForList("""
				select a::text as line from knw_adt a where tnn_id = ? union all select t::text from knw_adt_tail t where tnn_id = ? order by line
				""", tenant, tenant);
	}

	private static UUID newTenant() {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into tnn(id, tnn_key, name) values (?, ?, '회사')", id, "t-" + id);
		return id;
	}
}
