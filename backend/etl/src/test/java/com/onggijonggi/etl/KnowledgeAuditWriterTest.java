package com.onggijonggi.etl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.onggijonggi.common.knowledge.KnowledgeActor;
import com.onggijonggi.common.knowledge.KnowledgeAuditEntry;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import com.onggijonggi.common.knowledge.KnowledgeChange;
import com.onggijonggi.common.knowledge.KnowledgeRequest;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import java.util.Map;
import java.util.UUID;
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
 * Class Name : KnowledgeAuditWriterTest.java
 * Description : ETL도 BFF와 같은 부품으로 지식 변경 기록(#543)을 남길 수 있는지 ETL의 JDBC 트랜잭션과 최신 스키마에서 확인한다.
 *               기록은 지울 수 없어 테스트마다 새 회사를 만든다.
 */
@Testcontainers(disabledWithoutDocker = true)
class KnowledgeAuditWriterTest {

	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("knowledge").withUsername("test").withPassword("test");
	static JdbcTemplate jdbc;
	static TransactionTemplate transactions;
	static KnowledgeAuditWriter audits;

	private UUID tenant;
	private UUID user;

	@BeforeAll
	static void migrate() {
		Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
				.locations("classpath:db/migration").load().migrate();
		var dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
		var manager = new DataSourceTransactionManager(dataSource);
		jdbc = new JdbcTemplate(dataSource);
		transactions = new TransactionTemplate(manager);
		audits = new KnowledgeAuditWriter(jdbc, manager);
	}

	@BeforeEach
	void setUp() {
		tenant = UUID.randomUUID();
		user = UUID.randomUUID();
		jdbc.update("insert into tnn(id, tnn_key, name) values (?, ?, '회사')", tenant, "t-" + tenant);
		jdbc.update("insert into app_user(id, keycloak_subj) values (?, ?)", user, "kc-" + user);
	}

	/** 사람, ETL, 예약 작업의 변경이 한 사슬로 이어지고 행위자 칸으로 갈린다. */
	@Test
	void systemChangesShareTheChainAndAreToldApartBySource() {
		KnowledgeAuditEntry person = record(KnowledgeActor.user(user));
		KnowledgeAuditEntry etl = record(KnowledgeActor.system(KnowledgeActor.Source.ETL));
		KnowledgeAuditEntry schedule = record(KnowledgeActor.system(KnowledgeActor.Source.SCHEDULE));

		assertThat(jdbc.queryForList("select seq, act_kind, act_user_id, src_kind, prv_hash from knw_adt where tnn_id = ? order by seq", tenant))
				.extracting(row -> row.get("seq"), row -> row.get("act_kind"), row -> row.get("act_user_id"), row -> row.get("src_kind"),
						row -> row.get("prv_hash"))
				.containsExactly(
						tuple(1L, "USER", user, null, null),
						tuple(2L, "SYSTEM", null, "ETL", person.hash()),
						tuple(3L, "SYSTEM", null, "SCHEDULE", etl.hash()));
		assertThat(jdbc.queryForObject("select last_hash from knw_adt_tail where tnn_id = ?", String.class, tenant)).isEqualTo(schedule.hash());
	}

	/** DB는 사람과 시스템을 섞지 못하게만 한다. 출처 값은 자바에서 더하므로(#534) 모르는 값도 받는다. */
	@Test
	void theDatabaseKeepsPeopleAndTheSystemApart() {
		KnowledgeAuditEntry first = record(KnowledgeActor.system(KnowledgeActor.Source.ETL));

		for (Object[] mixed : new Object[][] {{"SYSTEM", null, null}, {"SYSTEM", user, "ETL"}, {"USER", null, null}, {"USER", user, "ETL"}})
			assertThatThrownBy(() -> insert(first, mixed[0], mixed[1], mixed[2]))
					.isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("knw_adt_actor_value");
		assertThat(insert(first, "SYSTEM", null, "IMPORT")).isEqualTo(1);
	}

	private KnowledgeAuditEntry record(KnowledgeActor actor) {
		UUID target = UUID.randomUUID();
		return transactions.execute(tx -> audits.record(
				new KnowledgeRequest(tenant, UUID.randomUUID(), actor, KnowledgeTargetKind.GRADE, target, "RAISED", null, Map.of("grade", "COMMON")),
				new KnowledgeChange(target, null, Map.of("grade", "TEAM"), Map.of("grade", "COMMON"), null, null)));
	}

	private static int insert(KnowledgeAuditEntry first, Object kind, Object actor, Object source) {
		return jdbc.update("insert into knw_adt(tnn_id, seq, trg_kind, trg_id, evt_kind, act_kind, act_user_id, src_kind, req_key, req_fgpt,"
				+ " created_at, prv_hash, hash) values (?, 2, 'GRADE', ?, 'RAISED', ?, ?, ?, ?, 'f', now(), ?, 'h')",
				first.tenantId(), first.targetId(), kind, actor, source, UUID.randomUUID(), first.hash());
	}
}
