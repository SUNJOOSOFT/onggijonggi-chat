package com.onggijonggi.etl;

import static org.assertj.core.api.Assertions.assertThat;

import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.document.TagPrompt;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Class Name : TagStoreTest.java
 * Description : 처리 회차별 태그(#362)의 대상 조회와 저장을 실제 최신 스키마(PostgreSQL)에서 확인한다 — 현재 회차만, READY만, 태그 없음 →
 *               설정이 바뀐 태그 → 실패 재시도 순서, 미분류·같은 설정은 다시 하지 않음, 재태깅 실패가 기존 태그를 지우지 않음, 정리된
 *               회차에는 태그를 남기지 않음. 보안 등급(#544)의 저장·다시 판정·빠뜨린 등급의 재시도도 본다.
 */
@Testcontainers(disabledWithoutDocker = true)
class TagStoreTest {

	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("tags").withUsername("test").withPassword("test");
	static JdbcTemplate jdbc;
	static TagStore store;
	static final String CURRENT = "tag-v1:m:now";
	static final Duration WEEK = Duration.ofDays(7);

	@BeforeAll
	static void setUp() {
		Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
				.locations("classpath:db/migration").load().migrate();
		var dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
		jdbc = new JdbcTemplate(dataSource);
		store = new TagStore(jdbc, new DataSourceTransactionManager(dataSource));
	}

	@BeforeEach
	void clear() {
		jdbc.execute("truncate thr_doc_tag, thr_doc_run, thr_doc cascade");
	}

	@Test
	void targetsAreTheCurrentRunsOfReadyDocumentsThatNeedTagsInPriorityOrder() throws SQLException {
		UUID untagged = readyDocument();
		UUID upToDate = readyDocument();
		tag(upToDate, 1, "DONE", CURRENT, "now() - interval '1 hour'");
		UUID unclassified = readyDocument();
		jdbc.update("insert into thr_doc_tag(id, doc_id, tnn_id, thr_id, run_seq, status, ctg, tag_cnf, grd) values (?, ?, ?, ?, 1, 'DONE', ?, ?, 'NORMAL')",
				UUID.randomUUID(), unclassified, UUID.randomUUID(), UUID.randomUUID(), TagPrompt.UNCLASSIFIED, CURRENT);
		UUID outdated = readyDocument();
		tag(outdated, 1, "DONE", "tag-v1:m:old", "now() - interval '1 hour'");
		UUID retryDue = readyDocument();
		tag(retryDue, 1, "FAILED", CURRENT, "now() - interval '1 second'");
		UUID retryLater = readyDocument();
		tag(retryLater, 1, "FAILED", CURRENT, "now() + interval '1 hour'");
		UUID failedDoc = readyDocument();
		jdbc.update("update thr_doc set status = 'FAILED' where id = ?", failedDoc);
		UUID rebuilt = readyDocument();
		tag(rebuilt, 1, "DONE", CURRENT, "now() - interval '1 hour'");
		jdbc.update("insert into thr_doc_run(id, doc_id, tnn_id, thr_id, run_seq, status) values (?, ?, ?, ?, 2, 'DONE')",
				UUID.randomUUID(), rebuilt, UUID.randomUUID(), UUID.randomUUID());

		var targets = store.targets(CURRENT, 20);

		assertThat(targets).extracting(TagStore.Target::document).containsExactlyInAnyOrder(untagged, outdated, retryDue, rebuilt);
		assertThat(targets.get(targets.size() - 2).document()).as("설정이 바뀐 태그는 태그 없음 뒤").isEqualTo(outdated);
		assertThat(targets.get(targets.size() - 1).document()).as("실패 재시도가 마지막").isEqualTo(retryDue);
		assertThat(targets).filteredOn(target -> target.document().equals(rebuilt)).singleElement()
				.satisfies(target -> assertThat(target.runSeq()).as("현재(가장 큰 DONE) 회차").isEqualTo(2));
		assertThat(store.targets(CURRENT, 1)).hasSize(1);
	}

	@Test
	void tagsAreSavedOnlyWhileTheRunIsStillCurrentAndAFailedRetagKeepsTheOldTags() throws SQLException {
		UUID document = readyDocument();
		TagStore.Target target = store.targets(CURRENT, 10).get(0);

		assertThat(store.saveDone(target, new TagPrompt.Tags("기타", List.of("연차", "이월"), "요약"), CURRENT, WEEK)).isTrue();
		Map<String, Object> row = jdbc.queryForMap("select status, ctg, array_to_string(kyw, ',') as kyw, smm, tag_cnf from thr_doc_tag where doc_id = ?", document);
		assertThat(row).containsEntry("status", "DONE").containsEntry("ctg", "기타").containsEntry("kyw", "연차,이월").containsEntry("smm", "요약");

		store.saveFailed(target, "TAGGING_UNAVAILABLE", "tag-v1:m:newer", Duration.ofHours(1), Duration.ofHours(1));
		assertThat(jdbc.queryForMap("select status, ctg, tag_cnf, err from thr_doc_tag where doc_id = ?", document))
				.as("이전 태그는 남기고 간격만 둔다").containsEntry("status", "DONE").containsEntry("ctg", "기타").containsEntry("tag_cnf", CURRENT)
				.containsEntry("err", "TAGGING_UNAVAILABLE");
		assertThat(store.targets("tag-v1:m:newer", 10)).as("간격이 지나기 전에는 다시 잡지 않는다").isEmpty();

		jdbc.update("update thr_doc set status = 'DELETED', pnn = false, deleted_at = now() where id = ?", document);
		assertThat(store.saveDone(target, TagPrompt.Tags.unclassified(), CURRENT, WEEK)).as("지워진 문서에는 남기지 않는다").isFalse();
		store.delete(document, 1);
		assertThat(jdbc.queryForObject("select count(*) from thr_doc_tag", Integer.class)).isZero();
	}

	@Test
	void aFirstFailureIsRecordedForALaterRetry() throws SQLException {
		UUID document = readyDocument();
		TagStore.Target target = store.targets(CURRENT, 10).get(0);

		store.saveFailed(target, "SOURCE_MISSING", CURRENT, Duration.ofDays(7), Duration.ofDays(7));

		assertThat(jdbc.queryForMap("select status, ctg, tag_cnf, att_cnt from thr_doc_tag where doc_id = ?", document))
				.containsEntry("status", "FAILED").containsEntry("ctg", null).containsEntry("tag_cnf", CURRENT).containsEntry("att_cnt", 1);
		assertThat(store.targets(CURRENT, 10)).isEmpty();
		assertThat(store.targets("tag-v1:m:changed", 10)).as("설정이 바뀌면 영구 실패의 긴 간격을 기다리지 않는다").hasSize(1);
		jdbc.update("update thr_doc_tag set next_at = now() - interval '1 second'");
		assertThat(store.targets(CURRENT, 10)).hasSize(1);
	}

	/** ETL 기동 때 지난 실패의 간격·횟수를 풀어 바로 다시 대상이 되게 한다 — 태그가 있는 회차의 재태깅 실패도(설정·주소를 고쳐 재기동한 경우). */
	@Test
	void failuresAreReleasedOnStartupIncludingAFailedRetag() throws SQLException {
		UUID failed = readyDocument();
		UUID retagged = readyDocument();
		for (TagStore.Target target : store.targets(CURRENT, 10)) {
			if (target.document().equals(retagged)) store.saveDone(target, new TagPrompt.Tags("기타", List.of(), "요약"), "tag-v1:m:old", WEEK);
			store.saveFailed(target, "TAGGING_REJECTED", CURRENT, Duration.ofDays(7), Duration.ofDays(7));
		}
		assertThat(store.targets(CURRENT, 10)).isEmpty();

		assertThat(store.releaseFailures()).isEqualTo(2);

		assertThat(store.targets(CURRENT, 10)).extracting(TagStore.Target::document).containsExactlyInAnyOrder(failed, retagged);
		assertThat(jdbc.queryForObject("select sum(att_cnt) from thr_doc_tag", Integer.class)).isZero();
		assertThat(jdbc.queryForMap("select status, ctg from thr_doc_tag where doc_id = ?", retagged)).as("태그는 그대로").containsEntry("status", "DONE")
				.containsEntry("ctg", "기타");
		assertThat(store.releaseFailures()).as("이미 풀린 행은 다시 세지 않는다").isZero();
	}

	/** 태그 색인을 다시 채울 대상은 READY 문서의 DONE 회차에 붙은 DONE 태그뿐이고, id 순으로 나눠 읽는다. */
	@Test
	void storedTagsAreTheSearchableOnesInPages() throws SQLException {
		UUID first = readyDocument();
		UUID second = readyDocument();
		UUID failed = readyDocument();
		UUID deleted = readyDocument();
		for (TagStore.Target target : store.targets(CURRENT, 10)) {
			if (target.document().equals(failed)) store.saveFailed(target, "TAGGING_REJECTED", CURRENT, Duration.ofDays(7), Duration.ofDays(7));
			else store.saveDone(target, new TagPrompt.Tags("기타", List.of("연차", "이월"), "요약"), CURRENT, WEEK);
		}
		jdbc.update("update thr_doc set status = 'DELETED', pnn = false, deleted_at = now() where id = ?", deleted);
		// id 첫 바이트가 0x00·0xff인 경우를 둔다 — PostgreSQL uuid 순서(바이트, 부호 없음)의 양 끝을 모두 읽는지 본다.
		jdbc.update("update thr_doc_tag set id = '00000000-0000-4000-8000-000000000001' where doc_id = ?", first);
		jdbc.update("update thr_doc_tag set id = 'ffffffff-0000-4000-8000-000000000001' where doc_id = ?", second);

		var page = store.stored(TagStore.FIRST, 1);
		var rest = store.stored(page.get(0).id(), 10);

		assertThat(page).hasSize(1);
		assertThat(List.of(page.get(0), rest.get(0))).extracting(TagStore.Stored::document).containsExactly(first, second);
		assertThat(rest).hasSize(1).singleElement().satisfies(tag -> {
			assertThat(tag.tags()).isEqualTo(new TagPrompt.Tags("기타", List.of("연차", "이월"), "요약"));
			assertThat(tag.fingerprint()).isEqualTo(CURRENT);
			assertThat(tag.runSeq()).isEqualTo(1);
		});
	}

	/** 일시 장애가 잇따르면 간격을 두 배씩 늘려 상한까지 간다. 성공하면 횟수·사유가 지워진다. */
	@Test
	void repeatedFailuresBackOffUpToTheLimitAndASuccessClearsThem() throws SQLException {
		readyDocument();
		TagStore.Target target = store.targets(CURRENT, 10).get(0);

		for (long expected : new long[] {60, 120, 240, 240}) {
			store.saveFailed(target, "TAGGING_UNAVAILABLE", CURRENT, Duration.ofMinutes(1), Duration.ofMinutes(4));
			assertThat(jdbc.queryForObject("select round(extract(epoch from next_at - now())) from thr_doc_tag", Long.class)).isBetween(expected - 2, expected);
		}
		assertThat(jdbc.queryForObject("select att_cnt from thr_doc_tag", Integer.class)).isEqualTo(4);

		assertThat(store.saveDone(target, graded(Grade.NORMAL, null), CURRENT, WEEK)).isTrue();
		assertThat(jdbc.queryForMap("select status, att_cnt, err from thr_doc_tag")).containsEntry("status", "DONE").containsEntry("att_cnt", 0)
				.containsEntry("err", null);
	}

	/** 등급이 없던 버전의 태그도 설정 지문이 달라져 다시 판정된다. 판정은 등급·이유로 남고 공통 기록(knw_adt)은 쌓이지 않는다. */
	@Test
	void anOldTagIsJudgedAgainAndTheJudgementLeavesNoCommonRecord() throws SQLException {
		UUID document = readyDocument();
		tag(document, 1, "DONE", new TagPrompt.Settings(List.of("기타"), 10, 200).fingerprint("m").replace("tag-v" + TagPrompt.VERSION, "tag-v1"),
				"now() - interval '1 hour'");
		String now = new TagPrompt.Settings(List.of("기타"), 10, 200).fingerprint("m");
		TagStore.Target target = store.targets(now, 10).get(0);

		for (Grade grade : List.of(Grade.INTERNAL, Grade.SECRET)) store.saveDone(target, graded(grade, grade + " 이유"), now, WEEK);

		assertThat(jdbc.queryForMap("select grd, grd_rsn, err from thr_doc_tag where doc_id = ?", document)).containsEntry("grd", "SECRET")
				.containsEntry("grd_rsn", "SECRET 이유").containsEntry("err", null);
		assertThat(store.targets(now, 10)).isEmpty();
		assertThat(jdbc.queryForObject("select count(*) from knw_adt", Integer.class)).isZero();
	}

	/** 모델이 등급을 빠뜨려도 태그는 살리고, 쉬지 않고 다시 부르지 않게 간격을 둔 뒤 다시 한다. */
	@Test
	void aMissingGradeKeepsTheTagsAndIsRetriedOnlyAfterTheDelay() throws SQLException {
		UUID document = readyDocument();
		TagStore.Target target = store.targets(CURRENT, 10).get(0);

		// 처음 저장(insert)과 다시 저장(on conflict) 둘 다 바로 다시 잡히면 안 된다.
		for (int attempt = 0; attempt < 2; attempt++) {
			store.saveDone(target, new TagPrompt.Tags("기타", List.of("연차"), "요약"), CURRENT, WEEK);
			assertThat(store.targets(CURRENT, 10)).as("저장 %d번째", attempt + 1).isEmpty();
			assertThat(jdbc.queryForMap("select status, smm, grd, err from thr_doc_tag where doc_id = ?", document)).containsEntry("status", "DONE")
					.containsEntry("smm", "요약").containsEntry("grd", null).containsEntry("err", "GRADE_MISSING");
			jdbc.update("update thr_doc_tag set next_at = now() - interval '1 second'");
			assertThat(store.targets(CURRENT, 10)).hasSize(1);
		}

		store.saveDone(target, graded(Grade.NORMAL, null), CURRENT, WEEK);
		assertThat(jdbc.queryForMap("select grd, grd_rsn, err from thr_doc_tag where doc_id = ?", document)).containsEntry("grd", "NORMAL")
				.containsEntry("grd_rsn", null).containsEntry("err", null);
		assertThat(store.targets(CURRENT, 10)).isEmpty();
	}

	@Test
	void aRetagWithoutAGradeKeepsTheJudgementOfTheSameRunAndANewReasonNeverMixesWithTheOldOne() throws SQLException {
		UUID document = readyDocument();
		TagStore.Target target = store.targets(CURRENT, 10).get(0);
		store.saveDone(target, graded(Grade.SECRET, "급여가 있다"), "tag-v1:m:old", WEEK);

		store.saveDone(target, new TagPrompt.Tags("기타", List.of(), "새 요약"), CURRENT, WEEK);
		assertThat(jdbc.queryForMap("select smm, grd, grd_rsn, err from thr_doc_tag where doc_id = ?", document)).containsEntry("smm", "새 요약")
				.containsEntry("grd", "SECRET").containsEntry("grd_rsn", "급여가 있다").containsEntry("err", null);
		assertThat(store.targets(CURRENT, 10)).isEmpty();

		store.saveDone(target, graded(Grade.INTERNAL, null), CURRENT, WEEK);
		assertThat(jdbc.queryForMap("select grd, grd_rsn from thr_doc_tag where doc_id = ?", document)).containsEntry("grd", "INTERNAL")
				.containsEntry("grd_rsn", null);
	}

	/** 판정 전에 낮춘 것은 첫 판정까지만이다. 남아 있으면 다시 만들기로 새 회차를 기다리는 동안 낮춘 등급이 되살아난다. */
	@Test
	void theFirstJudgementEndsALoweringMadeBeforeIt() throws SQLException {
		UUID document = readyDocument();
		TagStore.Target target = store.targets(CURRENT, 10).get(0);
		asReplica("update thr_doc set hmn_grd = 'NORMAL', hmn_grd_user_id = gen_random_uuid(), chc_grd = 'PENDING'");

		store.saveDone(target, new TagPrompt.Tags("기타", List.of(), "요약"), CURRENT, WEEK);
		assertThat(jdbc.queryForObject("select chc_grd from thr_doc where id = ?", String.class, document)).as("아직 판정이 없다").isEqualTo("PENDING");
		store.saveDone(target, graded(Grade.SECRET, "이유"), CURRENT, WEEK);
		assertThat(jdbc.queryForMap("select hmn_grd, chc_grd from thr_doc where id = ?", document)).containsEntry("hmn_grd", "NORMAL")
				.containsEntry("chc_grd", null);
	}

	private static TagPrompt.Tags graded(Grade grade, String reason) {
		return new TagPrompt.Tags("기타", List.of("연차"), "요약", grade, reason);
	}

	private static void tag(UUID document, int runSeq, String status, String fingerprint, String nextAt) {
		boolean done = "DONE".equals(status);
		jdbc.update("insert into thr_doc_tag(id, doc_id, tnn_id, thr_id, run_seq, status, ctg, tag_cnf, grd, next_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, "
				+ nextAt + ")", UUID.randomUUID(), document, UUID.randomUUID(), UUID.randomUUID(), runSeq, status, done ? "기타" : null,
				fingerprint, done ? "NORMAL" : null);
	}

	private static void asReplica(String sql) throws SQLException {
		try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
				var statement = connection.createStatement()) {
			statement.execute("set session_replication_role = replica");
			statement.execute(sql);
		}
	}

	/** READY 문서와 그 1회차(DONE). 방·사용자 FK는 이 저장소와 무관해 픽스처 연결에서만 건너뛴다. */
	private static UUID readyDocument() throws SQLException {
		UUID id = UUID.randomUUID();
		try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
				var statement = connection.createStatement()) {
			statement.execute("set session_replication_role = replica");
			try (var doc = connection.prepareStatement("insert into thr_doc(id, tnn_id, thr_id, user_id, file_name, file_size, src_key, status)"
					+ " values (?, ?, ?, ?, 'a.txt', 1, ?, 'READY')")) {
				doc.setObject(1, id); doc.setObject(2, UUID.randomUUID()); doc.setObject(3, UUID.randomUUID()); doc.setObject(4, UUID.randomUUID());
				doc.setString(5, "a".repeat(64));
				doc.executeUpdate();
			}
		}
		jdbc.update("insert into thr_doc_run(id, doc_id, tnn_id, thr_id, run_seq, status, chunk_cnt) values (?, ?, ?, ?, 1, 'DONE', 3)",
				UUID.randomUUID(), id, UUID.randomUUID(), UUID.randomUUID());
		return id;
	}
}
