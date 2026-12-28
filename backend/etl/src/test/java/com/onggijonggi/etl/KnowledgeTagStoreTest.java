package com.onggijonggi.etl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.document.TagPrompt;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Class Name : KnowledgeTagStoreTest.java
 * Description : 서류철 카테고리(#536)와 보안 등급(#545)의 대상 조회와 저장을 실제 최신 스키마(PostgreSQL)에서 확인한다 — 현재 버전만, 설정이 같으면 다시 하지
 *               않고 바뀌면 다시 함, 실패 간격, 재태깅 실패가 카테고리를 지우지 않음, 태깅하는 사이의 삭제와 버전 교체,
 *               등급이 없으면 빨리 다시 함, AI 판정이 최종 등급을 올린 것만 기록함.
 */
@Testcontainers(disabledWithoutDocker = true)
class KnowledgeTagStoreTest {

	private static final String NOW = "tag-v2:m:now";
	private static final String CHANGED = "tag-v2:m:changed";
	private static final Duration MINUTE = Duration.ofMinutes(1);
	private static final Duration HOUR = Duration.ofHours(1);

	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("knowledge_tags").withUsername("test").withPassword("test");
	static JdbcTemplate jdbc;
	static KnowledgeTagStore store;
	static KnowledgeFixtures fixtures;
	static TransactionTemplate transactions;

	@BeforeAll
	static void setUp() {
		Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
				.locations("classpath:db/migration").load().migrate();
		jdbc = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
		var manager = new DataSourceTransactionManager(jdbc.getDataSource());
		transactions = new TransactionTemplate(manager);
		store = new KnowledgeTagStore(jdbc, manager, new KnowledgeAuditWriter(jdbc, manager));
		fixtures = new KnowledgeFixtures(jdbc);
	}

	/** 대상은 전체 문서에서 고르므로 테스트마다 비운다. */
	@BeforeEach
	void clear() {
		jdbc.execute("truncate knw_doc_tag, knw_doc_run, knw_doc_ver, knw_doc cascade");
	}

	@Test
	void onlyTheCurrentVersionOfAnActiveDocumentIsATarget() {
		var doc = fixtures.document();
		UUID first = fixtures.version(doc, "규정1.txt", "a".repeat(64));
		assertThat(store.next(NOW)).as("첫 처리가 끝나기 전").isEmpty();
		current(doc, first);

		assertThat(store.next(NOW)).hasValueSatisfying(job -> {
			// 원본 경로가 이 대응을 따른다.
			assertThat(job.thread()).isEqualTo(doc.id());
			assertThat(job.document()).isEqualTo(first);
			assertThat(job.tenant()).isEqualTo(doc.tenant());
			assertThat(job.fileName()).isEqualTo("규정1.txt");
			assertThat(job.digest()).isEqualTo("a".repeat(64));
			assertThat(job.sourceAttempt()).isNull();
		});

		done(first, "기타", NOW);
		UUID second = fixtures.version(doc, "규정2.txt", "b".repeat(64));
		assertThat(store.next(NOW)).as("새 버전을 처리하는 동안").isEmpty();
		current(doc, second);
		assertThat(target()).isEqualTo(second);
		fixtures.delete(doc);
		assertThat(store.next(NOW)).as("삭제된 문서").isEmpty();
	}

	@Test
	void aSuccessfulTagIsATargetAgainOnlyWhenTheSettingsChange() {
		UUID tagged = ready();
		done(tagged, "기타", NOW);
		UUID unclassified = ready();
		done(unclassified, TagPrompt.UNCLASSIFIED, NOW);

		assertThat(store.next(NOW)).isEmpty();

		assertThat(target(CHANGED)).isEqualTo(tagged);
		done(tagged, "법무·규정", CHANGED);
		assertThat(target(CHANGED)).isEqualTo(unclassified);
		done(unclassified, "기타", CHANGED);
		assertThat(store.next(CHANGED)).isEmpty();
		assertThat(row(tagged)).containsEntry("ctg", "법무·규정").containsEntry("tag_cnf", CHANGED);
	}

	@Test
	void aFailureWaitsLongerEachTimeUnlessTheSettingsChange() {
		UUID version = ready();
		store.saveFailed(version, "TAGGING_UNAVAILABLE", NOW, MINUTE, HOUR);

		assertThat(row(version)).containsEntry("ctg", null).containsEntry("att_cnt", 1).containsEntry("err", "TAGGING_UNAVAILABLE");
		assertThat(store.next(NOW)).as("간격이 지나기 전").isEmpty();
		assertThat(target(CHANGED)).as("설정이 바뀌면 기다리지 않는다").isEqualTo(version);
		store.saveFailed(version, "TAGGING_UNAVAILABLE", CHANGED, MINUTE, HOUR);
		assertThat(store.next(CHANGED)).as("바뀐 설정으로도 실패하면 다시 기다린다").isEmpty();
		assertThat(waitSeconds(version)).isBetween(100L, 120L);
		for (int i = 0; i < 8; i++) store.saveFailed(version, "TAGGING_UNAVAILABLE", CHANGED, MINUTE, HOUR);
		assertThat(waitSeconds(version)).as("상한").isBetween(3500L, 3600L);

		assertThat(store.releaseFailures()).isEqualTo(1);
		assertThat(target(CHANGED)).isEqualTo(version);
		done(version, "기타", CHANGED);
		assertThat(row(version)).containsEntry("ctg", "기타").containsEntry("att_cnt", 0).containsEntry("err", null);
		assertThat(store.releaseFailures()).isZero();
	}

	/** 이전 지문을 남겨야 간격이 지난 뒤 다시 대상이 된다. 지금 지문으로 덮으면 옛 카테고리로 굳는다. */
	@Test
	void aFailedRetagKeepsTheCategoryAndIsTriedAgainLater() {
		UUID version = ready();
		done(version, "기타", NOW);

		store.saveFailed(version, "TAGGING_UNAVAILABLE", CHANGED, MINUTE, HOUR);

		assertThat(row(version)).containsEntry("ctg", "기타").containsEntry("tag_cnf", NOW).containsEntry("err", "TAGGING_UNAVAILABLE");
		assertThat(store.next(CHANGED)).as("간격이 지나기 전").isEmpty();
		jdbc.update("update knw_doc_tag set next_at = now()");
		assertThat(target(CHANGED)).isEqualTo(version);
	}

	/** 등급이 없어 검색에 쓰이지 않는 것이 먼저다. 계속 실패하는 문서가 새 문서를 막지는 않는다. */
	@Test
	void documentsWithoutAGradeComeBeforeRetags() {
		UUID failed = ready();
		store.saveFailed(failed, "SOURCE_MISSING", CHANGED, Duration.ZERO, Duration.ZERO);
		UUID outdated = ready();
		done(outdated, "기타", NOW);
		UUID untagged = ready();

		assertThat(target(CHANGED)).isEqualTo(untagged);
		done(untagged, "기타", CHANGED);
		assertThat(target(CHANGED)).isEqualTo(failed);
		done(failed, "기타", CHANGED);
		assertThat(target(CHANGED)).isEqualTo(outdated);
	}

	@Test
	void aDocumentDeletedOrReplacedWhileItIsBeingTaggedBreaksNothing() {
		var replaced = fixtures.document();
		UUID first = fixtures.version(replaced, "규정1.txt", "a".repeat(64));
		current(replaced, first);
		assertThat(target()).isEqualTo(first);
		UUID second = fixtures.version(replaced, "규정2.txt", "b".repeat(64));
		current(replaced, second);
		done(first, "기타", NOW);
		assertThat(target()).as("늦게 온 이전 버전의 결과가 새 버전을 대신하지 않는다").isEqualTo(second);
		done(second, "법무·규정", NOW);

		var deleted = fixtures.document();
		UUID version = fixtures.version(deleted, "규정.txt", "a".repeat(64));
		current(deleted, version);
		assertThat(target()).isEqualTo(version);
		fixtures.delete(deleted);
		store.saveFailed(version, "SOURCE_MISSING", NOW, Duration.ZERO, Duration.ZERO);
		assertThat(store.next(NOW)).as("원본이 지워진 문서를 계속 읽으려 하지 않는다").isEmpty();
		done(version, "기타", NOW);
		assertThat(store.next(CHANGED)).get().extracting(RunStore.Job::thread).isEqualTo(replaced.id());
	}

	// ------------------------------------------------------------------ 등급(#545)

	/** 등급 칸이 생기기 전에 카테고리만 붙은 버전. 설정 지문이 그대로여도 다시 한다. */
	@Test
	void aVersionTaggedBeforeGradesExistedIsTaggedAgain() {
		UUID version = ready();
		jdbc.update("insert into knw_doc_tag(ver_id, ctg, tag_cnf) values (?, '기타', ?)", version, NOW);

		assertThat(target()).isEqualTo(version);
		judge(version, Grade.INTERNAL);

		assertThat(store.next(NOW)).isEmpty();
		assertThat(row(version)).containsEntry("grd", "INTERNAL").containsEntry("grd_rsn", "이유").containsEntry("err", null);
	}

	/** 방 문서는 7일 뒤에 다시 하지만 서류철은 그동안 검색이 막힌다. */
	@Test
	void aMissingGradeIsAskedAgainAtTheSameIntervalsAsAFailure() {
		UUID version = ready();
		store.saveDone(job(version), new TagPrompt.Tags("기타", List.of(), ""), NOW, MINUTE, HOUR);

		assertThat(row(version)).containsEntry("ctg", "기타").containsEntry("grd", null).containsEntry("err", TagStore.GRADE_MISSING);
		assertThat(store.next(NOW)).as("간격이 지나기 전").isEmpty();
		assertThat(waitSeconds(version)).isBetween(50L, 60L);
		store.saveDone(job(version), new TagPrompt.Tags("기타", List.of(), ""), NOW, MINUTE, HOUR);
		assertThat(waitSeconds(version)).isBetween(110L, 120L);
		store.saveFailed(version, "TAGGING_UNAVAILABLE", CHANGED, MINUTE, HOUR);
		assertThat(waitSeconds(version)).as("실패와 이어서 센다").isBetween(230L, 240L);
		assertThat(store.next(CHANGED)).as("바뀐 설정으로도 실패했으면 기다린다").isEmpty();
		jdbc.update("update knw_doc_tag set next_at = now()");
		assertThat(target(CHANGED)).isEqualTo(version);

		judge(version, Grade.SECRET);
		store.saveDone(job(version), new TagPrompt.Tags("기타", List.of(), ""), NOW, MINUTE, HOUR);
		assertThat(row(version)).as("이전 판정을 지킨다").containsEntry("grd", "SECRET").containsEntry("grd_rsn", "이유")
				.containsEntry("err", null).containsEntry("att_cnt", 0);
	}

	@Test
	void aJudgmentThatRaisesTheFinalGradeIsRecordedAsASystemChange() {
		UUID version = ready();
		var doc = pick(version, Grade.NORMAL);

		judge(version, Grade.SECRET);

		assertThat(audits(doc.id())).singleElement().satisfies(entry -> assertThat(entry).containsEntry("trg_kind", "GRADE")
				.containsEntry("evt_kind", "RAISED").containsEntry("act_kind", "SYSTEM").containsEntry("src_kind", "ETL")
				.containsEntry("wrk_node_id", doc.node()).containsEntry("rsn", null)
				.containsEntry("bfr", "{\"grade\":\"NORMAL\",\"of\":\"KNOWLEDGE_DOCUMENT\",\"picked\":\"NORMAL\",\"version\":1}")
				.containsEntry("aft", "{\"grade\":\"SECRET\",\"of\":\"KNOWLEDGE_DOCUMENT\",\"picked\":\"NORMAL\",\"version\":1}"));
		judge(version, Grade.SECRET);
		judge(version, Grade.INTERNAL);
		assertThat(audits(doc.id())).as("그대로이거나 내려간 판정").hasSize(1);
	}

	@Test
	void aJudgmentThatDoesNotRaiseTheFinalGradeIsNotRecorded() {
		UUID same = ready();
		pick(same, Grade.INTERNAL);
		judge(same, Grade.INTERNAL);
		UUID notPicked = ready();
		judge(notPicked, Grade.SECRET);
		UUID replaced = ready();
		var doc = pick(replaced, Grade.NORMAL);
		current(doc, fixtures.version(doc, "규정2.txt", "b".repeat(64)));
		judge(replaced, Grade.SECRET);
		UUID deleted = ready();
		fixtures.delete(pick(deleted, Grade.NORMAL));
		judge(deleted, Grade.SECRET);

		assertThat(jdbc.queryForObject("select count(*) from knw_adt where trg_id in (select id from knw_doc)", Integer.class)).isZero();
		assertThat(row(replaced)).as("늦게 온 판정도 그 버전에는 남는다").containsEntry("grd", "SECRET");
	}

	/** 낮추기는 확인한 버전에만 통한다. */
	@Test
	void aLoweredGradeHoldsForItsVersionAndIsRaisedByTheNextOne() {
		UUID first = ready();
		var doc = pick(first, Grade.NORMAL);
		judge(first, Grade.SECRET);
		jdbc.update("update knw_doc set chc_grd = 'SECRET', chc_ver_id = ? where id = ?", first, doc.id());
		judge(first, Grade.SECRET);
		assertThat(audits(doc.id())).as("같은 버전을 다시 판정해도 낮춘 값이다").hasSize(1);

		UUID second = fixtures.version(doc, "규정2.txt", "b".repeat(64));
		current(doc, second);
		judge(second, Grade.SECRET);

		assertThat(audits(doc.id())).hasSize(2);
	}

	/** 등급 변경과 이동도 문서 행을 잠근다. 그 결과를 보고 최종 등급이 올랐는지 정한다. */
	@Test
	void aJudgmentWaitsForAChangeInProgressAndSeesItsResult() throws Exception {
		UUID version = ready();
		var doc = pick(version, Grade.NORMAL);
		var saving = new CompletableFuture<Void>();
		transactions.executeWithoutResult(tx -> {
			jdbc.update("update knw_doc set hmn_grd = 'SECRET' where id = ?", doc.id());
			CompletableFuture.runAsync(() -> judge(version, Grade.SECRET)).whenComplete((done, error) -> {
				if (error == null) saving.complete(null);
				else saving.completeExceptionally(error);
			});
			awaitLockWait();
			assertThat(saving).isNotDone();
		});
		saving.get(10, TimeUnit.SECONDS);

		assertThat(row(version)).containsEntry("grd", "SECRET");
		assertThat(audits(doc.id())).as("이미 기밀로 올려 둔 문서").isEmpty();
	}

	/** 기록 없는 등급 변경이 남지 않는다. */
	@Test
	void aJudgmentWhoseRecordCannotBeWrittenIsNotSaved() {
		UUID version = ready();
		pick(version, Grade.NORMAL);
		jdbc.execute("alter table knw_adt add constraint test_record_failure check (evt_kind <> 'RAISED') not valid");
		try {
			assertThatThrownBy(() -> judge(version, Grade.SECRET)).isInstanceOf(DataIntegrityViolationException.class);
		} finally {
			jdbc.execute("alter table knw_adt drop constraint test_record_failure");
		}
		assertThat(target()).isEqualTo(version);
	}

	private static void awaitLockWait() {
		for (int i = 0; i < 100; i++) {
			if (jdbc.queryForObject("select count(*) from pg_locks where not granted",
					Integer.class) > 0) return;
			try {
				Thread.sleep(50);
			} catch (InterruptedException interrupted) {
				throw new IllegalStateException(interrupted);
			}
		}
		throw new AssertionError("판정 저장이 문서 잠금을 기다리지 않는다");
	}

	/** 등급까지 받은 태그를 저장한다. */
	private static void done(UUID version, String category, String fingerprint) {
		store.saveDone(job(version), new TagPrompt.Tags(category, List.of(), "", Grade.NORMAL, null), fingerprint, MINUTE, HOUR);
	}

	private static void judge(UUID version, Grade grade) {
		store.saveDone(job(version), new TagPrompt.Tags("기타", List.of(), "", grade, "이유"), NOW, MINUTE, HOUR);
	}

	private static RunStore.Job job(UUID version) {
		return jdbc.queryForObject("select d.tnn_id, d.id from knw_doc d join knw_doc_ver v on v.doc_id = d.id where v.id = ?",
				(rs, row) -> new RunStore.Job(null, version, rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), 0, 0, "a.txt", "d", null,
						KnowledgeRunStore.KIND), version);
	}

	/** 관리자가 등급을 고른 것을 흉내 낸다. */
	private static KnowledgeFixtures.Doc pick(UUID version, Grade grade) {
		jdbc.update("update knw_doc set hmn_grd = ?, hmn_grd_user_id = user_id where id = (select doc_id from knw_doc_ver where id = ?)",
				grade.name(), version);
		return jdbc.queryForObject("select d.id, d.tnn_id, d.wrk_node_id, d.user_id from knw_doc d join knw_doc_ver v on v.doc_id = d.id where v.id = ?",
				(rs, row) -> new KnowledgeFixtures.Doc(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), null, rs.getObject(3, UUID.class),
						rs.getObject(4, UUID.class)), version);
	}

	private static List<Map<String, Object>> audits(UUID document) {
		return jdbc.queryForList("select trg_kind, evt_kind, act_kind, src_kind, wrk_node_id, rsn, bfr_json::text as bfr, aft_json::text as aft"
				+ " from knw_adt where trg_id = ? order by seq", document);
	}

	private static UUID target() {
		return target(NOW);
	}

	private static UUID target(String fingerprint) {
		return store.next(fingerprint).orElseThrow().document();
	}

	private static UUID ready() {
		var doc = fixtures.document();
		UUID version = fixtures.version(doc, "규정.txt", "a".repeat(64));
		current(doc, version);
		return version;
	}

	private static void current(KnowledgeFixtures.Doc doc, UUID version) {
		jdbc.update("update knw_doc_run set status = 'DONE' where ver_id = ?", version);
		jdbc.update("update knw_doc_ver set status = 'READY' where id = ?", version);
		jdbc.update("update knw_doc set cur_ver_id = ? where id = ?", version, doc.id());
	}

	private static Map<String, Object> row(UUID version) {
		return jdbc.queryForMap("select * from knw_doc_tag where ver_id = ?", version);
	}

	private static long waitSeconds(UUID version) {
		return jdbc.queryForObject("select extract(epoch from next_at - now()) from knw_doc_tag where ver_id = ?", Double.class, version).longValue();
	}
}
