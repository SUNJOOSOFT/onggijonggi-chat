package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.common.authz.WorkspaceNode;
import com.onggijonggi.common.knowledge.KnowledgeAuditEntry;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import com.onggijonggi.common.user.AppUserRepository;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import reactor.core.publisher.Mono;

/**
 * Class Name : AgentAdminPostgresTest.java
 * Description : 전문가 지침 관리(#535)의 저장 충돌·재전송·되돌리기·역할 설명·기본판 알림·회사 분리를 최신 스키마(PostgreSQL 16)에서
 *               확인한다. 겹치는 저장의 잠금은 AgentInstructionPostgresTest가 본다.
 */
@Testcontainers(disabledWithoutDocker = true)
class AgentAdminPostgresTest {

	@Container
	static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("agent_admin").withUsername("test").withPassword("test");

	private static JdbcTemplate jdbc;
	private static DataSourceTransactionManager manager;

	private final AgentDefinitions definitions = new AgentDefinitions();
	private final RankedDisplayNames names = mock(RankedDisplayNames.class);
	private final ThreadWorkspaceService workspaces = mock(ThreadWorkspaceService.class);
	private AgentInstructionStore store;
	private AgentAdminService service;
	private String tenant;
	private UUID tenantId;
	private CurrentActor admin;
	private CurrentActor other;

	@BeforeAll
	static void migrate() {
		DriverManagerDataSource dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "test", "test");
		Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
		jdbc = new JdbcTemplate(dataSource);
		manager = new DataSourceTransactionManager(dataSource);
	}

	@BeforeEach
	void setUp() {
		store = new AgentInstructionStore(jdbc, manager, definitions, new KnowledgeAuditWriter(jdbc, manager));
		service = new AgentAdminService(jdbc, store, definitions,
				new AdminNames(names, mock(AppUserRepository.class)), workspaces);
		tenant = newTenant("ACTIVE");
		tenantId = idOf(tenant);
		admin = newUser();
		other = newUser();
		when(names.displayName(any())).thenReturn(Mono.just(Optional.empty()));
		when(names.displayName(admin.subject())).thenReturn(Mono.just(Optional.of("황정민 대리")));
	}

	// ------------------------------------------------------------------ 조회

	@Test
	void everySlotIsShownBeforeAnythingIsSaved() {
		AgentAdminView view = service.overview(tenant).block();

		assertThat(view.maxLength()).isEqualTo(2000);
		assertThat(view.roleMaxLength()).isEqualTo(40);
		assertThat(view.slots()).extracting(AgentAdminView.Slot::key, AgentAdminView.Slot::version, AgentAdminView.Slot::content,
				AgentAdminView.Slot::role, AgentAdminView.Slot::defaultRole).containsExactly(tuple("common", 0, "", null, null),
						tuple("sol", 0, "", null, "종합·일반 업무"), tuple("fin", 0, "", null, "재무 분석"),
						tuple("law", 0, "", null, "법률·노무 검토"));
	}

	@Test
	void whoSavedIsShownAndAMissingNameOrAnImportDoesNotBreakTheScreen() {
		store.importBlocking(tenantId, Map.of("common", "파일의 공통"));
		save("fin", admin, 0, "재무");
		save("law", other, 0, "법무");
		when(names.displayName(other.subject())).thenReturn(Mono.error(new IllegalStateException("Keycloak 장애")));

		assertThat(service.overview(tenant).block().slots())
				.extracting(AgentAdminView.Slot::key, AgentAdminView.Slot::savedBy, AgentAdminView.Slot::imported, slot -> slot.savedAt() != null)
				.containsExactly(tuple("common", null, true, true), tuple("sol", null, false, false),
						tuple("fin", "황정민 대리", false, true), tuple("law", null, false, true));
	}

	@Test
	void theBaseChangedNoticeAppearsOnlyForWrittenExpertSlotsAndTheSameTextClearsIt() {
		save("common", admin, 0, "공통");
		save("fin", admin, 0, "재무");
		save("law", admin, 0, "법무");
		save("law", admin, 1, "");
		assertThat(baseChanged()).isEmpty();

		jdbc.update("update agn_ins_ver set base_ver = 'old' where base_ver is not null and agn_ins_id in (select id from agn_ins where tnn_id = ?)",
				tenantId);
		assertThat(baseChanged()).containsExactly("fin");

		save("fin", admin, 1, "재무");
		assertThat(baseChanged()).isEmpty();
	}

	@Test
	void onlyActiveTenantsAndKnownSlotsCanBeOpened() {
		String closed = newTenant("INACTIVE");

		assertThat(service.tenants().block()).extracting(AgentAdminView.Tenant::key).contains(tenant).doesNotContain(closed);
		assertStatus(HttpStatus.NOT_FOUND, () -> service.overview(closed).block());
		assertStatus(HttpStatus.NOT_FOUND, () -> service.versions(tenant, "hr").block());
		assertStatus(HttpStatus.NOT_FOUND, () -> save("hr", admin, 0, "글"));
	}

	// ------------------------------------------------------------------ 저장

	@Test
	void aSaveFromAnOldVersionIsRefusedAndLeavesNothing() {
		save("fin", admin, 0, "먼저");

		assertCode("INSTRUCTION_VERSION_CONFLICT", () -> save("fin", other, 0, "나중"));
		assertCode("INSTRUCTION_VERSION_CONFLICT", () -> save("fin", other, 2, "나중"));
		assertThat(history("fin")).containsExactly("1|먼저|null");
		assertThat(audits()).hasSize(1);
	}

	/** 응답만 잃은 저장을 다시 보내는 사이 다른 관리자가 저장했다. 충돌이 아니라 앞에서 만든 버전으로 답한다. */
	@Test
	void aResentSaveAnswersWithItsOwnVersionEvenAfterSomeoneElseSaved() {
		UUID request = UUID.randomUUID();
		assertThat(service.save(tenant, "fin", admin, request, 0, "재무").block().version()).isEqualTo(1);
		save("fin", other, 1, "다른 사람");

		assertThat(service.save(tenant, "fin", admin, request, 0, "재무").block().version()).isEqualTo(1);
		assertThat(history("fin")).containsExactly("2|다른 사람|null", "1|재무|null");
	}

	@Test
	void textThatCannotBeStoredIsRefusedWithItsReason() {
		assertCode("INSTRUCTION_TOO_LONG", () -> save("fin", admin, 0, "가".repeat(2001)));
		assertCode("INSTRUCTION_INVALID_CHARACTER", () -> save("fin", admin, 0, "가\0나"));
		assertThat(history("fin")).isEmpty();

		assertThat(save("fin", admin, 0, "🙂".repeat(2000))).isEqualTo(1);
	}

	// ------------------------------------------------------------------ 되돌리기

	@Test
	void restoringAddsAVersionAndRecordsWhereItCameFrom() {
		save("fin", admin, 0, "처음");
		save("fin", admin, 1, "둘째");
		jdbc.update("update agn_ins_ver set base_ver = 'old' where agn_ins_id in (select id from agn_ins where tnn_id = ?)", tenantId);

		assertThat(service.restore(tenant, "fin", other, UUID.randomUUID(), 2, 1).block().version()).isEqualTo(3);

		assertThat(history("fin")).containsExactly("3|처음|1", "2|둘째|null", "1|처음|null");
		String base = definitions.get(Agent.FIN).version();
		assertThat(jdbc.queryForObject("select base_ver from agn_ins_ver v join agn_ins i on i.id = v.agn_ins_id where i.tnn_id = ? and ver = 3",
				String.class, tenantId)).isEqualTo(base);
		KnowledgeAuditEntry entry = audits().get(2);
		assertThat(entry.action()).isEqualTo("RESTORED");
		assertThat(entry.actorUserId()).isEqualTo(other.userId());
		assertThat(entry.afterJson()).isEqualTo("{\"agent\":\"fin\",\"baseVersion\":\"" + base + "\",\"restoredFrom\":1,\"version\":3}");
		assertThat(entry.beforeContentHash()).isEqualTo(AgentDefinitions.sha256("둘째"));
		assertThat(entry.afterContentHash()).isEqualTo(AgentDefinitions.sha256("처음"));
	}

	@Test
	void aRestoreFollowsTheSameConflictAndResendRulesAsASave() {
		save("fin", admin, 0, "처음");
		save("fin", admin, 1, "둘째");
		assertCode("INSTRUCTION_VERSION_CONFLICT", () -> service.restore(tenant, "fin", admin, UUID.randomUUID(), 1, 1).block());
		assertStatus(HttpStatus.NOT_FOUND, () -> service.restore(tenant, "fin", admin, UUID.randomUUID(), 2, 9).block());

		UUID request = UUID.randomUUID();
		service.restore(tenant, "fin", admin, request, 2, 1).block();
		save("fin", other, 3, "그 뒤");
		assertThat(service.restore(tenant, "fin", admin, request, 2, 1).block().version()).isEqualTo(3);
		assertThat(history("fin")).hasSize(4);
	}

	// ------------------------------------------------------------------ 역할 설명

	@Test
	void aRoleIsKeptAsOneLineAndTheAuditKeepsBothTexts() {
		role("fin", "  자금·결산 검토 ");
		role("fin", "세무 상담");
		role("fin", " ");

		assertThat(slot("fin").role()).isNull();
		assertThat(audits()).extracting(KnowledgeAuditEntry::action, KnowledgeAuditEntry::beforeJson, KnowledgeAuditEntry::afterJson)
				.containsExactly(
						tuple("ROLE_CHANGED", "{\"agent\":\"fin\",\"role\":null}", "{\"agent\":\"fin\",\"role\":\"자금·결산 검토\"}"),
						tuple("ROLE_CHANGED", "{\"agent\":\"fin\",\"role\":\"자금·결산 검토\"}", "{\"agent\":\"fin\",\"role\":\"세무 상담\"}"),
						tuple("ROLE_CHANGED", "{\"agent\":\"fin\",\"role\":\"세무 상담\"}", "{\"agent\":\"fin\",\"role\":null}"));
	}

	/** 폭 없는 공백만 있으면 화면에는 빈 설명으로 보이므로 비운 것이다. */
	@ParameterizedTest
	@ValueSource(strings = {"", "\u200B", "\u00A0\u202E \uFEFF"})
	void aRoleWithNothingToSeeIsTheDefaultOne(String role) {
		role("fin", "자금 검토");
		role("fin", role);
		assertThat(slot("fin").role()).isNull();
	}

	/** 화면은 앞뒤 공백을 떼고 센다(JS trim). 복사한 글에 붙어 오는 줄바꿈 없는 공백과 BOM 때문에 상한에 걸리면 안 된다. */
	@Test
	void invisibleSpacesAroundTheTextDoNotCountTowardsTheLimit() {
		String around = "\u00A0\uFEFF\u3000 \n%s\t\u202F\u00A0";
		save("fin", admin, 0, around.formatted("가".repeat(AgentInstructionStore.MAX_LENGTH)));
		role("fin", around.formatted("나".repeat(40)));

		assertThat(slot("fin")).extracting(AgentAdminView.Slot::content, AgentAdminView.Slot::role)
				.containsExactly("가".repeat(AgentInstructionStore.MAX_LENGTH), "나".repeat(40));
	}

	@Test
	void aResentRoleDoesNotUndoALaterOne() {
		UUID request = UUID.randomUUID();
		service.changeRole(tenant, "fin", admin, request, "먼저").block();
		role("fin", "나중");
		service.changeRole(tenant, "fin", admin, request, "먼저").block();

		assertThat(slot("fin").role()).isEqualTo("나중");
		assertThat(audits()).hasSize(2);
	}

	@ParameterizedTest
	@ValueSource(strings = {"두\n줄", "탭\t문자", "널\0문자", "줄\u2028구분", "\u202E재무 분석", "자금\u2066 검토",
			"01234567890123456789012345678901234567890"})
	void aRoleThatIsNotOneShortLineIsRefused(String role) {
		assertCode("AGENT_ROLE_INVALID", () -> role("fin", role));
		assertThat(audits()).isEmpty();
	}

	@Test
	void theCommonSlotHasNoRole() {
		assertStatus(HttpStatus.BAD_REQUEST, () -> role("common", "설명"));
	}

	/** 역할 설명만 바꾼 칸에는 지침 버전이 없다. 처음 저장이 0에서 시작하고 설치 파일도 들어와야 한다. */
	@Test
	void aRoleAloneLeavesTheInstructionUnsaved() {
		role("fin", "🙂".repeat(40));
		assertThat(slot("fin").version()).isZero();

		assertThat(store.importBlocking(tenantId, Map.of("fin", "파일의 재무"))).isTrue();
		assertThat(slot("fin")).extracting(AgentAdminView.Slot::version, AgentAdminView.Slot::content, AgentAdminView.Slot::role)
				.containsExactly(1, "파일의 재무", "🙂".repeat(40));
	}

	// ------------------------------------------------------------------ 회사 분리

	@Test
	void peopleSeeOnlyTheRolesTheirOwnCompanyChanged() {
		String otherTenant = newTenant("ACTIVE");
		role("fin", "우리 재무");
		save("law", admin, 0, "법무 지침 본문");
		service.changeRole(otherTenant, "law", admin, UUID.randomUUID(), "다른 회사 법무").block();
		placeIn(tenantId);

		assertThat(service.rolesFor(admin.userId()).block()).isEqualTo(Map.of("fin", "우리 재무"));
		assertThat(service.overview(otherTenant).block().slots()).allSatisfy(slot -> assertThat(slot.content()).isEmpty());
		assertThat(service.versions(otherTenant, "law").block()).isEmpty();
	}

	@Test
	void someoneWithoutACompanySeesTheDefaults() {
		when(workspaces.directPlacementBlocking(admin.userId())).thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN));

		assertThat(service.rolesFor(admin.userId()).block()).isEmpty();
	}

	// ------------------------------------------------------------------ 도우미

	private int save(String key, CurrentActor actor, int expected, String content) {
		return service.save(tenant, key, actor, UUID.randomUUID(), expected, content).block().version();
	}

	private void role(String key, String role) {
		service.changeRole(tenant, key, admin, UUID.randomUUID(), role).block();
	}

	private AgentAdminView.Slot slot(String key) {
		return service.overview(tenant).block().slots().stream().filter(slot -> slot.key().equals(key)).findFirst().orElseThrow();
	}

	private List<String> baseChanged() {
		return service.overview(tenant).block().slots().stream().filter(AgentAdminView.Slot::baseChanged).map(AgentAdminView.Slot::key).toList();
	}

	private List<String> history(String key) {
		return service.versions(tenant, key).block().stream()
				.map(version -> version.version() + "|" + version.content() + "|" + version.restoredFrom()).toList();
	}

	private List<KnowledgeAuditEntry> audits() {
		return jdbc.query("select * from knw_adt where tnn_id = ? order by seq", KnowledgeAuditEntry.MAPPER, tenantId);
	}

	private void placeIn(UUID id) {
		WorkspaceNode node = mock(WorkspaceNode.class);
		when(node.getTenantId()).thenReturn(id);
		when(workspaces.directPlacementBlocking(admin.userId())).thenReturn(node);
	}

	private static void assertCode(String code, Runnable work) {
		assertThatThrownBy(work::run).isInstanceOfSatisfying(AgentInstructionException.class,
				refused -> assertThat(refused.getCode()).isEqualTo(code));
	}

	private static void assertStatus(HttpStatus status, Runnable work) {
		assertThatThrownBy(work::run).isInstanceOfSatisfying(ResponseStatusException.class,
				refused -> assertThat(refused.getStatusCode()).isEqualTo(status));
	}

	private static String newTenant(String status) {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into tnn (id, tnn_key, name, status, inactive_at) values (?, ?, '회사', ?, ?)", id, "t-" + id, status,
				status.equals("ACTIVE") ? null : Timestamp.from(Instant.now()));
		return "t-" + id;
	}

	private static UUID idOf(String key) {
		return jdbc.queryForObject("select id from tnn where tnn_key = ?", UUID.class, key);
	}

	private static CurrentActor newUser() {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into app_user (id, keycloak_subj) values (?, ?)", id, "kc-" + id);
		return new CurrentActor(id, "kc-" + id, "이름");
	}
}
