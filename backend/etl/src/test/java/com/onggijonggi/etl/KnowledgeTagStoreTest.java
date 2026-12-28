package com.onggijonggi.etl;

import static org.assertj.core.api.Assertions.assertThat;

import com.onggijonggi.common.document.TagPrompt;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Class Name : KnowledgeTagStoreTest.java
 * Description : 서류철 카테고리(#536)의 대상 조회와 저장을 실제 최신 스키마(PostgreSQL)에서 확인한다 — 현재 버전만, 설정이 같으면 다시 하지
 *               않고 바뀌면 다시 함, 실패 간격, 재태깅 실패가 카테고리를 지우지 않음, 태깅하는 사이의 삭제와 버전 교체.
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

	@BeforeAll
	static void setUp() {
		Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
				.locations("classpath:db/migration").load().migrate();
		jdbc = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
		store = new KnowledgeTagStore(jdbc);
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

		store.saveDone(first, "기타", NOW);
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
		store.saveDone(tagged, "기타", NOW);
		UUID unclassified = ready();
		store.saveDone(unclassified, TagPrompt.UNCLASSIFIED, NOW);

		assertThat(store.next(NOW)).isEmpty();

		assertThat(target(CHANGED)).isEqualTo(tagged);
		store.saveDone(tagged, "법무·규정", CHANGED);
		assertThat(target(CHANGED)).isEqualTo(unclassified);
		store.saveDone(unclassified, "기타", CHANGED);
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
		store.saveDone(version, "기타", CHANGED);
		assertThat(row(version)).containsEntry("ctg", "기타").containsEntry("att_cnt", 0).containsEntry("err", null);
		assertThat(store.releaseFailures()).isZero();
	}

	/** 이전 지문을 남겨야 간격이 지난 뒤 다시 대상이 된다. 지금 지문으로 덮으면 옛 카테고리로 굳는다. */
	@Test
	void aFailedRetagKeepsTheCategoryAndIsTriedAgainLater() {
		UUID version = ready();
		store.saveDone(version, "기타", NOW);

		store.saveFailed(version, "TAGGING_UNAVAILABLE", CHANGED, MINUTE, HOUR);

		assertThat(row(version)).containsEntry("ctg", "기타").containsEntry("tag_cnf", NOW).containsEntry("err", "TAGGING_UNAVAILABLE");
		assertThat(store.next(CHANGED)).as("간격이 지나기 전").isEmpty();
		jdbc.update("update knw_doc_tag set next_at = now()");
		assertThat(target(CHANGED)).isEqualTo(version);
	}

	/** 태그 없음 → 이전 카테고리가 있는 재태깅 → 실패 재시도. 계속 실패하는 문서가 새 문서를 막지 않는다. */
	@Test
	void newDocumentsComeBeforeRetagsAndRetries() {
		UUID failed = ready();
		store.saveFailed(failed, "SOURCE_MISSING", CHANGED, Duration.ZERO, Duration.ZERO);
		UUID outdated = ready();
		store.saveDone(outdated, "기타", NOW);
		UUID untagged = ready();

		assertThat(target(CHANGED)).isEqualTo(untagged);
		store.saveDone(untagged, "기타", CHANGED);
		assertThat(target(CHANGED)).isEqualTo(outdated);
		store.saveDone(outdated, "기타", CHANGED);
		assertThat(target(CHANGED)).isEqualTo(failed);
	}

	@Test
	void aDocumentDeletedOrReplacedWhileItIsBeingTaggedBreaksNothing() {
		var replaced = fixtures.document();
		UUID first = fixtures.version(replaced, "규정1.txt", "a".repeat(64));
		current(replaced, first);
		assertThat(target()).isEqualTo(first);
		UUID second = fixtures.version(replaced, "규정2.txt", "b".repeat(64));
		current(replaced, second);
		store.saveDone(first, "기타", NOW);
		assertThat(target()).as("늦게 온 이전 버전의 결과가 새 버전을 대신하지 않는다").isEqualTo(second);
		store.saveDone(second, "법무·규정", NOW);

		var deleted = fixtures.document();
		UUID version = fixtures.version(deleted, "규정.txt", "a".repeat(64));
		current(deleted, version);
		assertThat(target()).isEqualTo(version);
		fixtures.delete(deleted);
		store.saveFailed(version, "SOURCE_MISSING", NOW, Duration.ZERO, Duration.ZERO);
		assertThat(store.next(NOW)).as("원본이 지워진 문서를 계속 읽으려 하지 않는다").isEmpty();
		store.saveDone(version, "기타", NOW);
		assertThat(store.next(CHANGED)).get().extracting(RunStore.Job::thread).isEqualTo(replaced.id());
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
