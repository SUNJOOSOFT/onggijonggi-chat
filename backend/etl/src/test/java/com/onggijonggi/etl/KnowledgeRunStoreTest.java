package com.onggijonggi.etl;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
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

/**
 * Class Name : KnowledgeRunStoreTest.java
 * Description : 서류철 처리 큐(#536)를 실제 최신 스키마(PostgreSQL)에서 확인한다 — 현재 버전이 바뀌는 때, 실패한 버전의 상태, 늦게 온 워커,
 *               처리 중 삭제, 청크를 지울 회차 고르기. Elasticsearch 없이 돈다.
 */
@Testcontainers(disabledWithoutDocker = true)
class KnowledgeRunStoreTest {

	private static final Duration LEASE = Duration.ofMinutes(10);
	private static final Duration GRACE = Duration.ofMinutes(2);
	private static final String DIGEST = "a".repeat(64);

	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("knowledge").withUsername("test").withPassword("test");
	static JdbcTemplate jdbc;
	static TransactionTemplate transactions;
	static KnowledgeRunStore runs;
	static KnowledgeFixtures fixtures;

	@BeforeAll
	static void setUp() {
		Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
				.locations("classpath:db/migration").load().migrate();
		var dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
		var manager = new DataSourceTransactionManager(dataSource);
		jdbc = new JdbcTemplate(dataSource);
		transactions = new TransactionTemplate(manager);
		runs = new KnowledgeRunStore(jdbc, manager);
		fixtures = new KnowledgeFixtures(jdbc);
	}

	/** 선점은 전체 회차를 보므로 테스트마다 비운다. */
	@BeforeEach
	void clear() {
		jdbc.execute("truncate knw_doc_run, knw_doc_ver, knw_doc cascade");
	}

	@Test
	void theCurrentVersionChangesOnlyWhenItsRunCompletes() {
		var doc = fixtures.document();
		UUID version = fixtures.version(doc, "규정.txt", DIGEST);

		RunStore.Job job = runs.claim(LEASE, 5);

		// 원본 경로·청크 ID·색인이 이 대응을 따른다.
		assertThat(job.thread()).isEqualTo(doc.id());
		assertThat(job.document()).isEqualTo(version);
		assertThat(job.tenant()).isEqualTo(doc.tenant());
		assertThat(job.fileName()).isEqualTo("규정.txt");
		assertThat(job.digest()).isEqualTo(DIGEST);
		assertThat(job.sourceAttempt()).isNull();
		assertThat(runs.claim(LEASE, 5)).as("선점한 회차는 다시 집히지 않는다").isNull();
		assertThat(runs.extend(job, LEASE)).isTrue();
		assertThat(fixtures.current(doc)).isNull();

		assertThat(complete(job)).isTrue();

		assertThat(fixtures.current(doc)).isEqualTo(version);
		assertThat(fixtures.status(version)).isEqualTo("READY");
		assertThat(jdbc.queryForMap("select status, emb_mdl, emb_dim, chnk_cnf, chunk_cnt from knw_doc_run where id = ?", job.run()))
				.containsEntry("status", "DONE").containsEntry("emb_mdl", "bge-m3").containsEntry("emb_dim", 1024)
				.containsEntry("chnk_cnf", "cnf").containsEntry("chunk_cnt", 3);
	}

	/** 시한이 지나 다른 워커가 다시 집은 뒤에 끝난 워커는 아무것도 확정하지 못한다. */
	@Test
	void aLateWorkerCannotFinishARunThatWasClaimedAgain() {
		var doc = fixtures.document();
		UUID version = fixtures.version(doc, "규정.txt", DIGEST);
		RunStore.Job late = runs.claim(LEASE, 5);
		expireLease(late);
		RunStore.Job again = runs.claim(LEASE, 5);
		assertThat(again.run()).isEqualTo(late.run());
		assertThat(again.attempts()).isEqualTo(2);

		assertThat(runs.extend(late, LEASE)).isFalse();
		assertThat(complete(late)).isFalse();
		runs.fail(late, "EMPTY_TEXT");
		runs.cancel(late);
		runs.retryLater(late, "X", Duration.ZERO);

		assertThat(fixtures.current(doc)).isNull();
		assertThat(fixtures.status(version)).isEqualTo("PROCESSING");
		assertThat(fixtures.runStatus(doc, 1)).isEqualTo("RUNNING");
		assertThat(complete(again)).isTrue();
	}

	@Test
	void aFailedNewVersionLeavesTheCurrentVersionInPlace() {
		var doc = fixtures.document();
		UUID first = ready(doc);
		UUID second = fixtures.version(doc, "새규정.txt", "b".repeat(64));

		runs.fail(runs.claim(LEASE, 5), "EMPTY_TEXT");

		assertThat(fixtures.status(second)).isEqualTo("FAILED");
		assertThat(fixtures.runStatus(doc, 2)).isEqualTo("FAILED");
		assertThat(fixtures.runError(doc, 2)).isEqualTo("EMPTY_TEXT");
		assertThat(fixtures.current(doc)).isEqualTo(first);
		assertThat(fixtures.status(first)).isEqualTo("READY");
		assertThat(runs.stale(100, Duration.ZERO)).as("실패한 회차만 지운다").extracting(RunStore.Stale::document).containsExactly(second);
	}

	/** 현재 버전을 다시 처리하는 동안과 실패한 뒤에도 현재 버전과 그 청크(1회차)는 그대로다. */
	@Test
	void failingToReprocessTheCurrentVersionKeepsItReadyWithItsOldChunks() {
		var doc = fixtures.document();
		UUID version = ready(doc);
		fixtures.reprocess(doc, version);

		RunStore.Job job = runs.claim(LEASE, 5);
		assertThat(fixtures.current(doc)).isEqualTo(version);
		assertThat(runs.stale(100, Duration.ZERO)).isEmpty();
		runs.fail(job, "SOURCE_MISSING");

		assertThat(fixtures.current(doc)).isEqualTo(version);
		assertThat(fixtures.status(version)).isEqualTo("READY");
		assertThat(fixtures.runError(doc, 2)).isEqualTo("SOURCE_MISSING");
		assertThat(runs.stale(100, Duration.ZERO)).extracting(RunStore.Stale::runSeq).containsExactly(2);
	}

	/** 버전 교체를 되돌리면(#546) 앞 버전을 다시 처리한다. 끝나야 그 버전이 현재가 되고, 실패하면 지금 버전이 그대로다. */
	@Test
	void processingAnEarlierVersionAgainMakesItCurrentOnlyWhenItCompletes() {
		var doc = fixtures.document();
		UUID first = ready(doc);
		UUID second = ready(doc);

		fixtures.reprocess(doc, first);
		RunStore.Job failing = runs.claim(LEASE, 5);
		assertThat(fixtures.current(doc)).isEqualTo(second);
		runs.fail(failing, "SOURCE_MISSING");
		assertThat(fixtures.current(doc)).isEqualTo(second);
		assertThat(fixtures.status(second)).isEqualTo("READY");
		assertThat(fixtures.status(first)).isEqualTo("FAILED");

		fixtures.reprocess(doc, first);
		assertThat(complete(runs.claim(LEASE, 5))).isTrue();
		assertThat(fixtures.current(doc)).isEqualTo(first);
		assertThat(fixtures.status(first)).isEqualTo("READY");
	}

	@Test
	void reprocessingTheCurrentVersionReplacesItsOwnOldRun() {
		var doc = fixtures.document();
		UUID version = ready(doc);
		fixtures.reprocess(doc, version);

		assertThat(complete(runs.claim(LEASE, 5))).isTrue();

		assertThat(fixtures.current(doc)).isEqualTo(version);
		assertThat(fixtures.status(version)).isEqualTo("READY");
		assertThat(runs.stale(100, Duration.ZERO)).singleElement()
				.satisfies(stale -> assertThat(stale.runSeq()).isEqualTo(1));
	}

	/** 처리할 때마다 워커를 죽이는 파일도 시도 상한에서 끝난다. 결과는 보통 실패와 같다. */
	@Test
	void aRunThatKeepsKillingItsWorkerFailsAtTheAttemptLimit() {
		var doc = fixtures.document();
		UUID version = fixtures.version(doc, "독.txt", DIGEST);
		expireLease(runs.claim(LEASE, 1));
		assertThat(runs.claim(LEASE, 1)).isNull();
		assertThat(fixtures.status(version)).isEqualTo("FAILED");
		assertThat(fixtures.runError(doc, 1)).isEqualTo("RETRY_EXHAUSTED");

		var live = fixtures.document();
		UUID current = ready(live);
		fixtures.reprocess(live, current);
		expireLease(runs.claim(LEASE, 1));
		assertThat(runs.claim(LEASE, 1)).isNull();
		assertThat(fixtures.runStatus(live, 2)).isEqualTo("FAILED");
		assertThat(fixtures.status(current)).as("현재 버전은 READY로 돌아간다").isEqualTo("READY");
	}

	@Test
	void aRunWaitsForItsRetryAndAReleasedRunDoesNotSpendAnAttempt() {
		var doc = fixtures.document();
		fixtures.version(doc, "규정.txt", DIGEST);
		runs.retryLater(runs.claim(LEASE, 5), "INDEX_COUNT", Duration.ofMinutes(1));
		assertThat(runs.claim(LEASE, 5)).as("재시도 시각 전").isNull();
		jdbc.update("update knw_doc_run set next_at = now()");

		RunStore.Job job = runs.claim(LEASE, 5);
		assertThat(job.attempts()).isEqualTo(2);
		runs.release(job);
		assertThat(runs.claim(LEASE, 5).attempts()).isEqualTo(2);
	}

	/** 삭제가 원본을 먼저 지우면 처리는 '원본 없음'으로 끝난다. 실패로 남기지 않는다. */
	@Test
	void aDocumentDeletedWhileProcessingEndsAsCancelledNotFailed() {
		var doc = fixtures.document();
		UUID version = fixtures.version(doc, "규정.txt", DIGEST);
		RunStore.Job job = runs.claim(LEASE, 5);
		delete(doc);

		assertThat(runs.extend(job, LEASE)).isFalse();
		runs.fail(job, "SOURCE_MISSING");

		assertThat(fixtures.runStatus(doc, 1)).isEqualTo("CANCELLED");
		assertThat(fixtures.status(version)).isEqualTo("CANCELLED");
		assertThat(fixtures.current(doc)).isNull();

		var waiting = fixtures.document();
		fixtures.version(waiting, "대기.txt", DIGEST);
		delete(waiting);
		assertThat(runs.claim(LEASE, 5)).isNull();
		assertThat(fixtures.runStatus(waiting, 1)).as("집기 전에 삭제된 문서").isEqualTo("CANCELLED");
	}

	/** 삭제가 커밋되기 직전에 처리가 끝나면, 완료는 문서 잠금을 기다렸다가 삭제를 본다. */
	@Test
	void completionWaitsForAConcurrentDeletionAndThenGivesUp() throws Exception {
		var doc = fixtures.document();
		UUID version = fixtures.version(doc, "규정.txt", DIGEST);
		RunStore.Job job = runs.claim(LEASE, 5);

		CompletableFuture<Boolean> done = transactions.execute(tx -> {
			fixtures.delete(doc);
			CompletableFuture<Boolean> completing = CompletableFuture.supplyAsync(() -> complete(job));
			awaitBlockedStatement();
			return completing;
		});

		assertThat(done.get(10, TimeUnit.SECONDS)).isFalse();
		assertThat(fixtures.current(doc)).isNull();
		assertThat(fixtures.status(version)).isEqualTo("CANCELLED");
		assertThat(fixtures.runStatus(doc, 1)).isEqualTo("CANCELLED");
	}

	/** 바뀌기 직전에 이전 버전을 고른 검색이 색인에 묻기 전에 청크를 지우지 않는다. */
	@Test
	void theReplacedVersionIsPurgedOnlyAfterTheGracePeriod() {
		var doc = fixtures.document();
		UUID first = ready(doc);
		fixtures.version(doc, "새규정.txt", "b".repeat(64));
		RunStore.Job job = runs.claim(LEASE, 5);
		assertThat(runs.stale(100, Duration.ZERO)).as("새 버전이 처리되는 동안").isEmpty();
		assertThat(complete(job)).isTrue();

		assertThat(runs.stale(100, GRACE)).as("막 바뀌었다").isEmpty();
		jdbc.update("update knw_doc_run set updated_at = now() - interval '3 minutes' where id = ?", job.run());
		List<RunStore.Stale> due = runs.stale(100, GRACE);

		assertThat(due).extracting(RunStore.Stale::document).containsExactly(first);
		runs.purged(due.get(0));
		assertThat(fixtures.runStatus(doc, 1)).isEqualTo("PURGED");
		assertThat(runs.stale(100, GRACE)).isEmpty();
	}

	@Test
	void everyRunOfADeletedDocumentIsPurgedWithoutWaiting() {
		var doc = fixtures.document();
		UUID first = ready(doc);
		fixtures.version(doc, "새규정.txt", "b".repeat(64));
		RunStore.Job job = runs.claim(LEASE, 5);
		UUID second = job.document();
		assertThat(complete(job)).isTrue();
		delete(doc);

		assertThat(runs.stale(100, GRACE)).extracting(RunStore.Stale::document).containsExactlyInAnyOrder(first, second);
	}

	private static UUID ready(KnowledgeFixtures.Doc doc) {
		UUID version = fixtures.version(doc, "규정.txt", DIGEST);
		assertThat(complete(runs.claim(LEASE, 5))).isTrue();
		return version;
	}

	private static boolean complete(RunStore.Job job) {
		return runs.complete(job, 3, "bge-m3", 1024, "cnf");
	}

	private static void delete(KnowledgeFixtures.Doc doc) {
		transactions.executeWithoutResult(tx -> fixtures.delete(doc));
	}

	private static void expireLease(RunStore.Job job) {
		jdbc.update("update knw_doc_run set next_at = now() - interval '1 second' where id = ?", job.run());
	}

	private static void awaitBlockedStatement() {
		Instant deadline = Instant.now().plusSeconds(10);
		while (jdbc.queryForObject("select count(*) from pg_locks where not granted", Integer.class) == 0) {
			if (Instant.now().isAfter(deadline)) throw new AssertionError("완료가 문서 잠금을 기다리지 않았다");
			try {
				Thread.sleep(20);
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
				throw new AssertionError(interrupted);
			}
		}
	}
}
