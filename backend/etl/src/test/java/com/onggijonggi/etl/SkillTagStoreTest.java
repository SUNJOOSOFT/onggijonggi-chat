package com.onggijonggi.etl;

import static org.assertj.core.api.Assertions.assertThat;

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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Class Name : SkillTagStoreTest.java
 * Description : 조직 스킬 등급(#540)의 판정 대상과 저장을 실제 최신 스키마(PostgreSQL)에서 확인한다 — 초안과 지운 스킬은 빼고 현재 버전만,
 *               실패 간격, 최종 등급이 올라간 것만 기록함, 낮추기는 그 버전에만 통함.
 */
@Testcontainers(disabledWithoutDocker = true)
class SkillTagStoreTest {

	private static final String NOW = "tag-v2:m:now";
	private static final String CHANGED = "tag-v2:m:changed";
	private static final Duration MINUTE = Duration.ofMinutes(1);
	private static final Duration HOUR = Duration.ofHours(1);

	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("skill_tags").withUsername("test").withPassword("test");
	static JdbcTemplate jdbc;
	static SkillTagStore store;
	static TransactionTemplate transactions;
	/** 회사와 COMMON 노드, 사용자를 빌려 쓴다. */
	static KnowledgeFixtures.Doc place;

	@BeforeAll
	static void setUp() {
		Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
				.locations("classpath:db/migration").load().migrate();
		jdbc = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
		var manager = new DataSourceTransactionManager(jdbc.getDataSource());
		transactions = new TransactionTemplate(manager);
		store = new SkillTagStore(jdbc, manager, new KnowledgeAuditWriter(jdbc, manager));
		place = new KnowledgeFixtures(jdbc).document();
	}

	/** 대상은 전체 스킬에서 고르므로 테스트마다 비운다. */
	@BeforeEach
	void clear() {
		jdbc.execute("truncate knw_skl_tag, knw_skl_ver, knw_skl cascade");
	}

	@Test
	void draftsAndDeletedSkillsAreNotJudgedButDisabledOnesAre() {
		UUID draft = skill("DRAFT");
		UUID deleted = skill("ACTIVE");
		jdbc.update("update knw_skl set status = 'DELETED', deleted_at = now() where id = ?", deleted);
		assertThat(store.next(NOW)).isEmpty();
		UUID disabled = skill("DISABLED");

		assertThat(store.next(NOW)).hasValueSatisfying(target -> {
			assertThat(target.skill()).isEqualTo(disabled);
			assertThat(target.tenant()).isEqualTo(place.tenant());
			assertThat(target.text()).isEqualTo("이름1\n설명1\n\n본문1");
		});
		judge(disabled, 1, Grade.NORMAL);
		assertThat(store.next(NOW)).isEmpty();

		jdbc.update("update knw_skl set status = 'ACTIVE' where id = ?", draft);
		assertThat(target(NOW)).as("승인하면 대상이 된다").isEqualTo(draft);
	}

	@Test
	void onlyTheCurrentVersionIsJudgedAndAgainWhenTheSettingsChange() {
		UUID skill = skill("ACTIVE");
		judge(skill, 1, Grade.NORMAL);
		version(skill, 2);
		assertThat(store.next(NOW)).hasValueSatisfying(target -> assertThat(target.version()).isEqualTo(2));
		judge(skill, 1, Grade.NORMAL);
		assertThat(store.next(NOW)).as("늦게 온 이전 버전의 판정").isPresent();
		judge(skill, 2, Grade.INTERNAL);
		assertThat(store.next(NOW)).isEmpty();
		assertThat(target(CHANGED)).isEqualTo(skill);
	}

	@Test
	void aFailureOrAMissingGradeWaitsLongerEachTime() {
		UUID skill = skill("ACTIVE");
		store.saveFailed(target(skill, 1), "TAGGING_UNAVAILABLE", NOW, MINUTE, HOUR);
		assertThat(store.next(NOW)).as("간격이 지나기 전").isEmpty();
		assertThat(waitSeconds(skill)).isBetween(50L, 60L);
		store.saveDone(target(skill, 1), new TagPrompt.Tags("기타", List.of(), ""), NOW, MINUTE, HOUR);
		assertThat(row(skill, 1)).containsEntry("grd", null).containsEntry("err", TagStore.GRADE_MISSING).containsEntry("att_cnt", 2);
		assertThat(waitSeconds(skill)).isBetween(110L, 120L);

		assertThat(store.releaseFailures()).isEqualTo(1);
		assertThat(target(NOW)).isEqualTo(skill);
		judge(skill, 1, Grade.SECRET);
		assertThat(row(skill, 1)).containsEntry("grd", "SECRET").containsEntry("grd_rsn", "이유").containsEntry("err", null).containsEntry("att_cnt", 0);
		store.saveFailed(target(skill, 1), "TAGGING_UNAVAILABLE", CHANGED, MINUTE, HOUR);
		assertThat(row(skill, 1)).as("이전 판정을 지킨다").containsEntry("grd", "SECRET").containsEntry("tag_cnf", NOW);
	}

	@Test
	void onlyAJudgmentThatRaisesTheFinalGradeIsRecorded() {
		UUID skill = skill("ACTIVE");
		judge(skill, 1, Grade.SECRET);
		assertThat(audits(skill)).as("아직 고르지 않았다").isEmpty();
		pick(skill, "NORMAL");
		version(skill, 2);
		judge(skill, 2, Grade.INTERNAL);

		assertThat(audits(skill)).singleElement().satisfies(entry -> assertThat(entry).containsEntry("trg_kind", "GRADE")
				.containsEntry("evt_kind", "RAISED").containsEntry("src_kind", "ETL").containsEntry("wrk_node_id", place.node())
				.containsEntry("bfr", "{\"grade\":\"NORMAL\",\"of\":\"KNOWLEDGE_SKILL\",\"picked\":\"NORMAL\",\"version\":2}")
				.containsEntry("aft", "{\"grade\":\"INTERNAL\",\"of\":\"KNOWLEDGE_SKILL\",\"picked\":\"NORMAL\",\"version\":2}"));
		judge(skill, 2, Grade.INTERNAL);
		assertThat(audits(skill)).hasSize(1);
	}

	@Test
	void aLoweredGradeHoldsForItsVersionOnly() {
		UUID skill = skill("ACTIVE");
		pick(skill, "NORMAL");
		judge(skill, 1, Grade.SECRET);
		jdbc.update("update knw_skl set chc_grd = 'SECRET', chc_ver = 1 where id = ?", skill);
		judge(skill, 1, Grade.SECRET);
		assertThat(audits(skill)).as("같은 버전은 낮춘 값이다").hasSize(1);
		version(skill, 2);
		judge(skill, 2, Grade.SECRET);
		assertThat(audits(skill)).hasSize(2);
	}

	/** COMMON으로 옮기기와 등급 변경도 스킬 행을 잠근다. 그 결과를 보고 최종 등급이 올랐는지 정한다. */
	@Test
	void aJudgmentWaitsForAChangeInProgressAndSeesItsResult() throws Exception {
		UUID skill = skill("ACTIVE");
		pick(skill, "NORMAL");
		var saving = new CompletableFuture<Void>();
		transactions.executeWithoutResult(tx -> {
			pick(skill, "SECRET");
			CompletableFuture.runAsync(() -> judge(skill, 1, Grade.SECRET)).whenComplete((done, error) -> {
				if (error == null) saving.complete(null);
				else saving.completeExceptionally(error);
			});
			awaitLockWait();
			assertThat(saving).isNotDone();
		});
		saving.get(10, TimeUnit.SECONDS);
		assertThat(row(skill, 1)).containsEntry("grd", "SECRET");
		assertThat(audits(skill)).as("이미 기밀로 올려 둔 스킬").isEmpty();
	}

	private static void awaitLockWait() {
		for (int i = 0; i < 100; i++) {
			if (jdbc.queryForObject("select count(*) from pg_locks where not granted", Integer.class) > 0) return;
			try {
				Thread.sleep(50);
			} catch (InterruptedException interrupted) {
				throw new IllegalStateException(interrupted);
			}
		}
		throw new AssertionError("판정 저장이 스킬 잠금을 기다리지 않는다");
	}

	private static UUID skill(String status) {
		UUID skill = UUID.randomUUID();
		transactions.executeWithoutResult(tx -> {
			jdbc.update("insert into knw_skl(id, tnn_id, wrk_node_id, name, agn, status, cur_ver) values (?, ?, ?, ?, '{common}', ?, 1)", skill,
					place.tenant(), place.node(), "skill-" + skill, status);
			text(skill, 1);
		});
		return skill;
	}

	private static void version(UUID skill, int version) {
		text(skill, version);
		jdbc.update("update knw_skl set cur_ver = ? where id = ?", version, skill);
	}

	private static void text(UUID skill, int version) {
		jdbc.update("insert into knw_skl_ver(skl_id, ver, lbl, dsc, content, user_id) values (?, ?, ?, ?, ?, ?)", skill, version, "이름" + version,
				"설명" + version, "본문" + version, place.user());
	}

	private static void pick(UUID skill, String grade) {
		jdbc.update("update knw_skl set hmn_grd = ?, hmn_grd_user_id = ? where id = ?", grade, place.user(), skill);
	}

	private static void judge(UUID skill, int version, Grade grade) {
		store.saveDone(target(skill, version), new TagPrompt.Tags("기타", List.of(), "", grade, "이유"), NOW, MINUTE, HOUR);
	}

	private static SkillTagStore.Target target(UUID skill, int version) {
		return new SkillTagStore.Target(place.tenant(), skill, version, "이름", "설명", "본문");
	}

	private static UUID target(String fingerprint) {
		return store.next(fingerprint).orElseThrow().skill();
	}

	private static Map<String, Object> row(UUID skill, int version) {
		return jdbc.queryForMap("select * from knw_skl_tag where skl_id = ? and ver = ?", skill, version);
	}

	private static long waitSeconds(UUID skill) {
		return jdbc.queryForObject("select extract(epoch from next_at - now()) from knw_skl_tag where skl_id = ?", Double.class, skill).longValue();
	}

	private static List<Map<String, Object>> audits(UUID skill) {
		return jdbc.queryForList("select trg_kind, evt_kind, src_kind, wrk_node_id, bfr_json::text as bfr, aft_json::text as aft from knw_adt"
				+ " where trg_id = ? order by seq", skill);
	}
}
