package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.authz.DirectManageAuthorizer;
import com.onggijonggi.api.authz.RbacPolicyRefresh;
import com.onggijonggi.api.authz.RbacStateConflictException;
import com.onggijonggi.api.authz.WorkspaceManagementService;
import com.onggijonggi.common.authz.Tenant;
import com.onggijonggi.common.authz.TenantRepository;
import com.onggijonggi.common.authz.TenantStatus;
import com.onggijonggi.common.authz.WorkspaceNode;
import com.onggijonggi.common.authz.WorkspaceNodeKind;
import com.onggijonggi.common.authz.WorkspaceNodeRepository;
import com.onggijonggi.common.authz.WorkspaceNodeStatus;
import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.knowledge.KnowledgeRequestConflictException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Class Name : KnowledgeSkillPostgresTest.java
 * Description : 조직 스킬(이슈 #540)을 최신 스키마(PostgreSQL 16)에서 확인한다 — 저장·되돌리기·이동·켜고 끄기·삭제와 변경 기록, 방에서 쓸 수
 *               있는 범위와 순서, 동시 요청과 재전송, 노드 비활성화와의 겹침. 기록은 지울 수 없어 테스트마다 새 회사를 만든다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
@Testcontainers(disabledWithoutDocker = true)
class KnowledgeSkillPostgresTest {

	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("knowledge_skills").withUsername("test").withPassword("test");

	@DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
		registry.add("spring.flyway.enabled", () -> "true");
		registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
	}

	@Autowired KnowledgeSkillService service;
	@Autowired KnowledgeDocumentService documents;
	@Autowired OrganizationSkills rooms;
	@Autowired WorkspaceManagementService workspaces;
	@Autowired TenantRepository tenants;
	@Autowired WorkspaceNodeRepository nodes;
	@Autowired JdbcTemplate jdbc;
	@MockitoBean DirectManageAuthorizer manage;
	@MockitoBean RbacPolicyRefresh refresh;

	private final ExecutorService threads = Executors.newFixedThreadPool(4);
	private String tenantKey;
	private UUID tenant;
	private WorkspaceNode root;
	private UUID common;
	private UUID sales;
	private UUID domestic;
	private UUID dev;
	private CurrentActor admin;

	@BeforeEach void setUp() {
		tenantKey = "t-" + UUID.randomUUID();
		root = tenant(tenantKey);
		tenant = root.getTenantId();
		common = nodes.saveAndFlush(WorkspaceNode.common(tenant, root.getId(), root.getPath(), "공통")).getId();
		sales = child(root.getId(), "sales");
		domestic = child(sales, "domestic");
		dev = child(root.getId(), "dev");
		admin = actor();
	}

	@AfterEach void tearDown() {
		threads.shutdownNow();
	}

	// ------------------------------------------------------------------ 만들기와 글

	@Test void aSkillIsStoredWithItsFirstVersionAndRecord() {
		var saved = service.create(tenantKey, admin, UUID.randomUUID(), sales, " purchase-check ", Set.of("law", "common"), Grade.INTERNAL, " 품의 확인 ",
				"품의를 물으면 쓴다", "\uFEFF1. 금액을 본다.\r\n\t- 삼백만 원\n");

		assertThat(saved).extracting(KnowledgeSkillsView.Skill::nodeId, KnowledgeSkillsView.Skill::name, KnowledgeSkillsView.Skill::agents,
				KnowledgeSkillsView.Skill::status, KnowledgeSkillsView.Skill::shadowed, KnowledgeSkillsView.Skill::version,
				KnowledgeSkillsView.Skill::label, KnowledgeSkillsView.Skill::description, KnowledgeSkillsView.Skill::body)
				.containsExactly(sales, "purchase-check", List.of("common", "law"), "ACTIVE", false, 1, "품의 확인", "품의를 물으면 쓴다",
						"1. 금액을 본다.\n\t- 삼백만 원");
		assertThat(service.list(tenantKey, sales)).isEqualTo(new KnowledgeSkillsView(64, 60, 1024, 6000, List.of(saved)));
		assertThat(audits(saved.id())).singleElement().satisfies(row -> {
			assertThat(row.get("evt_kind")).isEqualTo("CREATED");
			assertThat(row.get("wrk_node_id")).isEqualTo(sales);
			assertThat(row.get("act_user_id")).isEqualTo(admin.userId());
			assertThat(row.get("bfr")).isNull();
			assertThat(row.get("aft")).isEqualTo("{\"agents\":[\"common\",\"law\"],\"description\":\"품의를 물으면 쓴다\",\"grade\":\"INTERNAL\",\"label\":\"품의 확인\","
					+ "\"name\":\"purchase-check\",\"nodeId\":\"" + sales + "\",\"status\":\"ACTIVE\",\"version\":1}");
			assertThat(row.get("aft_content_hash")).isEqualTo(AgentDefinitions.sha256(saved.body()));
		});
	}

	@Test void aBlankNameIsMadeByTheServer() {
		assertThat(create(sales, null).name()).matches("skill-[0-9a-f]{8}");
		assertThat(create(sales, "  ").name()).matches("skill-[0-9a-f]{8}");
	}

	@Test void theNameIsUniqueInTheCompanyUntilTheSkillIsDeleted() {
		var first = create(sales, "budget");
		service.setEnabled(tenantKey, first.id(), admin, UUID.randomUUID(), false);
		code("SKILL_NAME_TAKEN", () -> create(dev, "budget"));
		code("SKILL_NAME_RESERVED", () -> create(sales, "meeting-minutes"));

		String otherKey = "t-" + UUID.randomUUID();
		WorkspaceNode other = tenant(otherKey);
		UUID otherNode = nodes.saveAndFlush(WorkspaceNode.common(other.getTenantId(), other.getId(), other.getPath(), "공통")).getId();
		assertThat(create(otherKey, UUID.randomUUID(), otherNode, "budget").name()).as("다른 회사").isEqualTo("budget");

		service.delete(tenantKey, first.id(), admin, UUID.randomUUID());
		assertThat(create(dev, "budget").id()).isNotEqualTo(first.id());
	}

	/** 다른 노드에서 만들면 잠금이 겹치지 않는다. 먼저 커밋한 쪽만 남는다. */
	@Test void twoSkillsOfTheSameNameAtOnceLeaveOne() throws Exception {
		try (Connection held = holdRecords()) {
			var results = List.of(threads.submit(() -> create(sales, "budget")), threads.submit(() -> create(dev, "budget")));
			awaitLockWaits(2);
			held.commit();
			assertThat(outcomes(results)).containsExactlyInAnyOrder("ok", "SKILL_NAME_TAKEN");
		}
		assertThat(audits()).hasSize(1);
	}

	@Test void textThatCannotBeStoredIsRefusedWithItsReason() {
		for (String name : List.of("Budget", "예산", "a--b", "-a", "a_b", "a".repeat(65))) code("SKILL_NAME_INVALID", () -> create(sales, name));
		for (String label : List.of(" ", "\u200B", "두\n줄", "널\0", "줄\u2028구분", "\u202E뒤집기", "가".repeat(61)))
			code("SKILL_LABEL_INVALID", () -> write(label, "설명", "본문"));
		for (String description : List.of("", "두\n줄", "탭\t문자", "가".repeat(1025)))
			code("SKILL_DESCRIPTION_INVALID", () -> write("이름", description, "본문"));
		for (String body : List.of(" \n", "널\0", "벨\u0007", "가".repeat(6001))) code("SKILL_BODY_INVALID", () -> write("이름", "설명", body));
		status(HttpStatus.BAD_REQUEST, () -> service.create(tenantKey, admin, UUID.randomUUID(), sales, null, Set.of(), Grade.NORMAL, "이름", "설명", "본문"));
		status(HttpStatus.BAD_REQUEST, () -> service.create(tenantKey, admin, UUID.randomUUID(), sales, null, Set.of("hr"), Grade.NORMAL, "이름", "설명", "본문"));
		assertThat(audits()).isEmpty();

		assertThat(write("🙂".repeat(60), "🙂".repeat(1024), "🙂".repeat(6000)).version()).isEqualTo(1);
	}

	@Test void savingAndRestoringStackVersionsAndRefuseAnOldOne() {
		UUID skill = create(sales, "budget").id();
		assertThat(save(skill, 1, "둘째").version()).isEqualTo(2);
		code("SKILL_VERSION_CONFLICT", () -> save(skill, 1, "늦은 저장"));
		code("SKILL_VERSION_CONFLICT", () -> service.restore(tenantKey, skill, admin, UUID.randomUUID(), 1, 1));
		status(HttpStatus.NOT_FOUND, () -> service.restore(tenantKey, skill, admin, UUID.randomUUID(), 2, 9));

		assertThat(service.restore(tenantKey, skill, admin, UUID.randomUUID(), 2, 1).version()).isEqualTo(3);

		assertThat(service.versions(tenantKey, skill)).extracting(KnowledgeSkillsView.Version::version, KnowledgeSkillsView.Version::label,
				KnowledgeSkillsView.Version::description, KnowledgeSkillsView.Version::body, KnowledgeSkillsView.Version::restoredFrom,
				KnowledgeSkillsView.Version::userId).containsExactly(tuple(3, "이름", "설명", "본문", 1, admin.userId()),
						tuple(2, "이름 둘째", "설명 둘째", "둘째", null, admin.userId()), tuple(1, "이름", "설명", "본문", null, admin.userId()));
		assertThat(service.list(tenantKey, sales).skills()).singleElement().satisfies(view -> {
			assertThat(view.version()).isEqualTo(3);
			assertThat(view.body()).isEqualTo("본문");
		});
		assertThat(audits(skill)).extracting(row -> row.get("evt_kind"), row -> row.get("bfr"), row -> row.get("aft"),
				row -> row.get("bfr_content_hash"), row -> row.get("aft_content_hash")).endsWith(
						tuple("SAVED", "{\"description\":\"설명\",\"label\":\"이름\",\"version\":1}",
								"{\"description\":\"설명 둘째\",\"label\":\"이름 둘째\",\"version\":2}", AgentDefinitions.sha256("본문"),
								AgentDefinitions.sha256("둘째")),
						tuple("RESTORED", "{\"description\":\"설명 둘째\",\"label\":\"이름 둘째\",\"version\":2}",
								"{\"description\":\"설명\",\"label\":\"이름\",\"restoredFrom\":1,\"version\":3}", AgentDefinitions.sha256("둘째"),
								AgentDefinitions.sha256("본문")));
	}

	@Test void twoSavesFromTheSameVersionLeaveOne() throws Exception {
		UUID skill = create(sales, "budget").id();
		try (Connection held = connect()) {
			execute(held, "select 1 from knw_skl where id = '" + skill + "' for update");
			var results = List.of(threads.submit(() -> save(skill, 1, "하나")), threads.submit(() -> save(skill, 1, "둘")));
			awaitLockWaits(2);
			held.commit();
			assertThat(outcomes(results)).containsExactlyInAnyOrder("ok", "SKILL_VERSION_CONFLICT");
		}
		assertThat(service.versions(tenantKey, skill)).hasSize(2);
	}

	// ------------------------------------------------------------------ 재전송

	/** 응답만 잃은 요청을 다시 보내는 사이 상태가 바뀌었어도 앞 결과로 답하고, 나중 변경을 되돌리지 않는다. */
	@Test void aResentRequestAnswersWithItsFirstResult() {
		UUID creating = UUID.randomUUID();
		var made = create(tenantKey, creating, sales, null);
		UUID saving = UUID.randomUUID();
		assertThat(service.save(tenantKey, made.id(), admin, saving, 1, "이름", "설명", "둘째").version()).isEqualTo(2);
		save(made.id(), 2, "셋째");
		UUID disabling = UUID.randomUUID();
		service.setEnabled(tenantKey, made.id(), admin, disabling, false);
		service.setEnabled(tenantKey, made.id(), admin, UUID.randomUUID(), true);
		UUID deleting = UUID.randomUUID();

		assertThat(service.save(tenantKey, made.id(), admin, saving, 1, "이름", "설명", "둘째")).satisfies(saved -> {
			assertThat(saved.version()).isEqualTo(2);
			assertThat(saved.skill()).as("지금의 모습").extracting(KnowledgeSkillsView.Skill::version, KnowledgeSkillsView.Skill::body).containsExactly(3, "셋째");
		});
		assertThat(service.setEnabled(tenantKey, made.id(), admin, disabling, false).status()).isEqualTo("ACTIVE");
		service.delete(tenantKey, made.id(), admin, deleting);
		service.delete(tenantKey, made.id(), admin, deleting);
		var again = create(tenantKey, creating, sales, null);
		assertThat(again.id()).isEqualTo(made.id());
		assertThat(again.name()).as("서버가 만든 이름도 그대로다").isEqualTo(made.name());

		assertThat(audits()).hasSize(6);
		assertThatThrownBy(() -> create(tenantKey, creating, sales, "other")).isInstanceOf(KnowledgeRequestConflictException.class);
	}

	@Test void theSameCreationSentTwiceAtOnceGivesBothTheSameSkill() throws Exception {
		UUID request = UUID.randomUUID();
		try (Connection held = connect()) {
			execute(held, "select 1 from wrk_node where id = '" + sales + "' for update");
			Callable<KnowledgeSkillsView.Skill> sending = () -> create(tenantKey, request, sales, "budget");
			var results = List.of(threads.submit(sending), threads.submit(sending));
			awaitLockWaits(2);
			held.commit();
			assertThat(results.get(0).get(20, TimeUnit.SECONDS)).isEqualTo(results.get(1).get(20, TimeUnit.SECONDS));
		}
		assertThat(audits()).hasSize(1);
	}

	// ------------------------------------------------------------------ 표시·이동·상태·삭제

	@Test void marksNodeAndStateChangeWithBothValuesRecorded() {
		UUID skill = create(sales, "budget").id();
		assertThat(service.changeAgents(tenantKey, skill, admin, UUID.randomUUID(), Set.of("fin", "law")).agents()).containsExactly("fin", "law");
		assertThat(service.move(tenantKey, skill, admin, UUID.randomUUID(), common, null).nodeId()).isEqualTo(common);
		assertThat(service.setEnabled(tenantKey, skill, admin, UUID.randomUUID(), false).status()).isEqualTo("DISABLED");
		assertThat(service.setEnabled(tenantKey, skill, admin, UUID.randomUUID(), true).status()).isEqualTo("ACTIVE");
		code("SKILL_STATE_CONFLICT", () -> service.changeAgents(tenantKey, skill, admin, UUID.randomUUID(), Set.of("law", "fin")));
		code("SKILL_ALREADY_THERE", () -> service.move(tenantKey, skill, admin, UUID.randomUUID(), common, null));
		code("SKILL_STATE_CONFLICT", () -> service.setEnabled(tenantKey, skill, admin, UUID.randomUUID(), true));
		assertThat(service.list(tenantKey, sales).skills()).isEmpty();
		assertThat(service.list(tenantKey, common).skills()).hasSize(1);

		service.delete(tenantKey, skill, admin, UUID.randomUUID());
		assertThat(service.list(tenantKey, common).skills()).isEmpty();
		status(HttpStatus.NOT_FOUND, () -> save(skill, 1, "글"));
		status(HttpStatus.NOT_FOUND, () -> service.setEnabled(tenantKey, skill, admin, UUID.randomUUID(), true));
		assertThat(service.versions(tenantKey, skill)).as("글은 남는다").singleElement()
				.satisfies(version -> assertThat(version.body()).isEqualTo("본문"));

		assertThat(service.history(tenantKey, skill)).extracting(KnowledgeDocumentView.Event::action)
				.containsExactly("DELETED", "ENABLED", "DISABLED", "NODE_MOVED", "AGENTS_CHANGED", "CREATED");
		assertThat(audits(skill)).extracting(row -> row.get("wrk_node_id"), row -> row.get("bfr"), row -> row.get("aft")).containsSubsequence(
				tuple(sales, "{\"agents\":[\"common\"]}", "{\"agents\":[\"fin\",\"law\"]}"),
				tuple(common, "{\"nodeId\":\"" + sales + "\"}", "{\"nodeId\":\"" + common + "\"}"),
				tuple(common, "{\"status\":\"ACTIVE\"}", "{\"status\":\"DISABLED\"}"),
				tuple(common, "{\"status\":\"DISABLED\"}", "{\"status\":\"ACTIVE\"}"),
				tuple(common, "{\"agents\":[\"fin\",\"law\"],\"description\":\"설명\",\"label\":\"이름\",\"name\":\"budget\",\"nodeId\":\"" + common
						+ "\",\"status\":\"ACTIVE\",\"version\":1}", null));
	}

	/** 초안(다음 단계)은 승인을 거쳐야 쓰인다. 켜기로 건너뛸 수 없다. */
	@Test void aDraftIsNotUsedAndCannotBeEnabledHere() {
		UUID skill = create(sales, "budget").id();
		jdbc.update("update knw_skl set status = 'DRAFT' where id = ?", skill);

		code("SKILL_STATE_CONFLICT", () -> service.setEnabled(tenantKey, skill, admin, UUID.randomUUID(), true));
		assertThat(rooms.usableBlocking(room(sales))).isEmpty();
	}

	@Test void aSkillIsNeverReachableThroughAnotherCompany() {
		UUID skill = create(sales, "budget").id();
		String otherKey = "t-" + UUID.randomUUID();
		tenant(otherKey);

		status(HttpStatus.NOT_FOUND, () -> service.list(otherKey, sales));
		status(HttpStatus.NOT_FOUND, () -> service.versions(otherKey, skill));
		status(HttpStatus.NOT_FOUND, () -> service.history(otherKey, skill));
		status(HttpStatus.NOT_FOUND, () -> service.save(otherKey, skill, admin, UUID.randomUUID(), 1, "이름", "설명", "글"));
		status(HttpStatus.NOT_FOUND, () -> service.delete(otherKey, skill, admin, UUID.randomUUID()));
		status(HttpStatus.NOT_FOUND, () -> create(otherKey, UUID.randomUUID(), sales, null));
	}

	@Test void theNodeTreeCountsEverySkillTheListShows() {
		create(sales, "one");
		service.setEnabled(tenantKey, create(sales, "two").id(), admin, UUID.randomUUID(), false);
		service.delete(tenantKey, create(sales, "three").id(), admin, UUID.randomUUID());
		create(domestic, "four");

		assertThat(documents.nodes(tenantKey).nodes()).extracting(KnowledgeNodesView.Node::name, KnowledgeNodesView.Node::skillCount,
				KnowledgeNodesView.Node::documentCount).containsExactlyInAnyOrder(tuple("공통", 0, 0), tuple("sales", 2, 0), tuple("domestic", 1, 0),
						tuple("dev", 0, 0));
	}

	@Test void aChangeWhoseRecordCannotBeWrittenIsUndone() {
		jdbc.execute("alter table knw_adt add constraint test_record_failure check (evt_kind <> 'CREATED') not valid");
		try {
			assertThatThrownBy(() -> create(sales, "budget")).isInstanceOf(DataIntegrityViolationException.class);
		} finally { jdbc.execute("alter table knw_adt drop constraint test_record_failure"); }
		assertThat(service.list(tenantKey, sales).skills()).isEmpty();
	}

	// ------------------------------------------------------------------ 방에서 쓰기

	/** 방 노드와 상위, COMMON의 것만 가까운 순서로 나온다. 하위·다른 가지·다른 회사의 것은 나오지 않는다. */
	@Test void aRoomSeesTheSkillsOfItsPathAndCommonNearestFirst() {
		UUID leaf = child(domestic, "leaf");
		create(common, "a-common");
		create(sales, "b-upper");
		create(domestic, "z-own");
		create(domestic, "c-own");
		create(leaf, "lower");
		create(dev, "branch");
		String otherKey = "t-" + UUID.randomUUID();
		WorkspaceNode other = tenant(otherKey);
		create(otherKey, UUID.randomUUID(), nodes.saveAndFlush(WorkspaceNode.common(other.getTenantId(), other.getId(), other.getPath(), "공통"))
				.getId(), "elsewhere");

		assertThat(names(room(domestic))).containsExactly("c-own", "z-own", "b-upper", "a-common");
		assertThat(names(room(dev))).containsExactly("branch", "a-common");
		assertThat(names(room(common))).as("COMMON에 놓인 방에도 한 번만").containsExactly("a-common");
		assertThat(rooms.usableBlocking(UUID.randomUUID())).isEmpty();
	}

	@Test void onlySkillsInUseAreOfferedWithTheirMarksAndCurrentVersion() {
		UUID disabled = create(sales, "off").id();
		service.setEnabled(tenantKey, disabled, admin, UUID.randomUUID(), false);
		service.delete(tenantKey, create(sales, "gone").id(), admin, UUID.randomUUID());
		UUID used = create(sales, "budget").id();
		service.changeAgents(tenantKey, used, admin, UUID.randomUUID(), Set.of("fin"));
		save(used, 1, "둘째");

		assertThat(rooms.usableBlocking(room(sales))).singleElement().satisfies(skill -> {
			assertThat(skill).extracting(SkillDefinition::name, SkillDefinition::label, SkillDefinition::description, SkillDefinition::common,
					SkillDefinition::experts, SkillDefinition::version)
					.containsExactly("budget", "이름 둘째", "설명 둘째", false, Set.of(Agent.FIN), used + ":2");
			assertThat(skill.body().get()).isEqualTo("둘째");
		});
	}

	/** 이미 시작한 턴은 목록에서 본 버전을 끝까지 쓴다. 그 뒤에 시작한 턴에는 나오지 않는다. */
	@Test void aTurnKeepsTheVersionItStartedWith() {
		UUID skill = create(sales, "budget").id();
		UUID room = room(sales);
		SkillDefinition seen = rooms.usableBlocking(room).get(0);
		save(skill, 1, "고친 글");
		service.setEnabled(tenantKey, skill, admin, UUID.randomUUID(), false);

		assertThat(seen.body().get()).isEqualTo("본문");
		assertThat(rooms.usableBlocking(room)).isEmpty();

		service.delete(tenantKey, skill, admin, UUID.randomUUID());
		assertThat(seen.body().get()).isEqualTo("본문");
	}

	// ------------------------------------------------------------------ 노드 비활성화

	@Test void skillsAttachOnlyToActiveNodesBelowRoot() {
		UUID closed = child(root.getId(), "closed");
		deactivate(closed);
		UUID skill = create(sales, "budget").id();
		for (UUID node : List.of(root.getId(), closed)) {
			code("SKILL_NODE_NOT_ATTACHABLE", () -> create(node, null));
			code("SKILL_NODE_NOT_ATTACHABLE", () -> service.move(tenantKey, skill, admin, UUID.randomUUID(), node, null));
			assertThatThrownBy(() -> jdbc.update("update knw_skl set wrk_node_id = ? where id = ?", node, skill))
					.hasMessageContaining("requires an active non-root workspace node");
			// 사용하지 않는 스킬도 꺼진 노드로는 옮기지 못한다.
			assertThatThrownBy(() -> jdbc.update("update knw_skl set wrk_node_id = ?, status = 'DISABLED' where id = ?", node, skill))
					.hasMessageContaining("requires an active non-root workspace node");
		}
	}

	/** 사용하지 않는 스킬만 남은 노드는 끌 수 있고, 꺼진 노드에서는 다시 켤 수 없다. */
	@ParameterizedTest
	@ValueSource(strings = {"사용 안 함", "삭제", "이동"})
	void onlyASkillInUseKeepsItsNodeActive(String cleared) {
		UUID skill = create(domestic, "budget").id();
		assertThatThrownBy(() -> workspaces.deactivateSubtree(manager(), sales)).isInstanceOfSatisfying(RbacStateConflictException.class,
				error -> assertThat(error.getCode()).isEqualTo("WORKSPACE_HAS_SKILL"));
		assertThatThrownBy(() -> deactivate(domestic)).hasMessageContaining("a workspace with active skills cannot be deactivated");

		switch (cleared) {
			case "삭제" -> service.delete(tenantKey, skill, admin, UUID.randomUUID());
			case "이동" -> service.move(tenantKey, skill, admin, UUID.randomUUID(), dev, null);
			default -> service.setEnabled(tenantKey, skill, admin, UUID.randomUUID(), false);
		}
		workspaces.deactivateSubtree(manager(), sales);
		assertThat(nodeStatus(domestic)).isEqualTo("INACTIVE");

		if (cleared.equals("사용 안 함")) {
			code("SKILL_NODE_NOT_ATTACHABLE", () -> service.setEnabled(tenantKey, skill, admin, UUID.randomUUID(), true));
			assertThatThrownBy(() -> jdbc.update("update knw_skl set status = 'ACTIVE' where id = ?", skill))
					.hasMessageContaining("requires an active non-root workspace node");
			assertThat(service.move(tenantKey, skill, admin, UUID.randomUUID(), dev, null).nodeId()).as("켜진 노드로 옮기면 다시 쓸 수 있다").isEqualTo(dev);
			assertThat(service.setEnabled(tenantKey, skill, admin, UUID.randomUUID(), true).status()).isEqualTo("ACTIVE");
		}
	}

	@Test void deactivationWaitsForASkillBeingEnabledAndIsThenRefused() throws Exception {
		UUID skill = create(sales, "budget").id();
		service.setEnabled(tenantKey, skill, admin, UUID.randomUUID(), false);
		try (Connection held = holdRecords()) {
			var enabling = threads.submit(() -> service.setEnabled(tenantKey, skill, admin, UUID.randomUUID(), true));
			awaitLockWaits(1);
			var deactivation = threads.submit(() -> workspaces.deactivateSubtree(manager(), sales));
			awaitLockWaits(2);
			held.commit();

			enabling.get(20, TimeUnit.SECONDS);
			assertThatThrownBy(() -> deactivation.get(20, TimeUnit.SECONDS)).cause().isInstanceOfSatisfying(RbacStateConflictException.class,
					error -> assertThat(error.getCode()).isEqualTo("WORKSPACE_HAS_SKILL"));
		}
		assertThat(nodeStatus(sales)).isEqualTo("ACTIVE");
	}

	@Test void enablingWaitsForADeactivationInProgressAndIsThenRefused() throws Exception {
		UUID skill = create(dev, "budget").id();
		service.setEnabled(tenantKey, skill, admin, UUID.randomUUID(), false);
		try (Connection held = connect()) {
			execute(held, "select 1 from tnn where id = '" + tenant + "' for update");
			execute(held, "update wrk_node set status = 'INACTIVE', inactive_at = now() where id = '" + dev + "'");
			var enabling = threads.submit(() -> service.setEnabled(tenantKey, skill, admin, UUID.randomUUID(), true));
			awaitLockWaits(1);
			held.commit();
			assertThat(outcomes(List.of(enabling))).containsExactly("SKILL_NODE_NOT_ATTACHABLE");
		}
	}

	/** 미리 검사를 거치지 않는 SQL끼리 겹쳐도 트리거가 막는다. */
	@Test void theDatabaseItselfRefusesToDeactivateANodeThatIsGettingASkill() throws Exception {
		UUID skill = create(sales, "budget").id();
		try (Connection held = connect()) {
			execute(held, "update knw_skl set wrk_node_id = '" + dev + "' where id = '" + skill + "'");
			var deactivation = threads.submit(() -> deactivate(dev));
			awaitLockWaits(1);
			held.commit();
			assertThatThrownBy(() -> deactivation.get(20, TimeUnit.SECONDS)).cause()
					.hasMessageContaining("a workspace with active skills cannot be deactivated");
		}
	}

	// ------------------------------------------------------------------ 도우미

	/** 기록의 사슬 끝을 잡아 두면 변경이 표를 바꾼 뒤 커밋 직전에 멈춘다. */
	private Connection holdRecords() throws SQLException {
		jdbc.update("insert into knw_adt_tail(tnn_id, last_seq) values (?, 0) on conflict do nothing", tenant);
		Connection held = connect();
		execute(held, "select 1 from knw_adt_tail where tnn_id = '" + tenant + "' for update");
		return held;
	}

	private static <T> List<String> outcomes(List<Future<T>> results) throws Exception {
		List<String> outcomes = new ArrayList<>();
		for (var result : results) {
			try {
				result.get(20, TimeUnit.SECONDS);
				outcomes.add("ok");
			} catch (ExecutionException error) {
				assertThat(error.getCause()).isInstanceOf(KnowledgeSkillException.class);
				outcomes.add(((KnowledgeSkillException) error.getCause()).getCode());
			}
		}
		return outcomes;
	}

	private void awaitLockWaits(int count) throws InterruptedException {
		for (int attempt = 0; attempt < 200; attempt++) {
			if (jdbc.queryForObject("select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock'",
					Integer.class) >= count) return;
			Thread.sleep(50);
		}
		throw new AssertionError("잠금을 기다리는 요청이 " + count + "건이 되지 않았다");
	}

	private static Connection connect() throws SQLException {
		Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
		connection.setAutoCommit(false);
		return connection;
	}

	private static void execute(Connection connection, String sql) throws SQLException {
		try (var statement = connection.createStatement()) { statement.execute(sql); }
	}

	private KnowledgeSkillsView.Skill create(UUID node, String name) {
		return create(tenantKey, UUID.randomUUID(), node, name);
	}

	private KnowledgeSkillsView.Skill create(String key, UUID request, UUID node, String name) {
		return service.create(key, admin, request, node, name, Set.of("common"), Grade.NORMAL, "이름", "설명", "본문");
	}

	private KnowledgeSkillsView.Skill write(String label, String description, String body) {
		return service.create(tenantKey, admin, UUID.randomUUID(), sales, null, Set.of("common"), Grade.NORMAL, label, description, body);
	}

	private KnowledgeSkillsView.Saved save(UUID skill, int expected, String body) {
		return service.save(tenantKey, skill, admin, UUID.randomUUID(), expected, "이름 " + body, "설명 " + body, body);
	}

	private List<String> names(UUID room) {
		return rooms.usableBlocking(room).stream().map(SkillDefinition::name).toList();
	}

	private UUID room(UUID node) {
		UUID room = UUID.randomUUID();
		jdbc.update("insert into thr (id, kind, created_user_id, title, tnn_id, wrk_node_id) values (?, 'COLLAB', ?, '방', ?, ?)", room,
				admin.userId(), tenant, node);
		return room;
	}

	private int deactivate(UUID node) {
		return jdbc.update("update wrk_node set status = 'INACTIVE', inactive_at = now() where id = ?", node);
	}

	private String nodeStatus(UUID node) {
		return jdbc.queryForObject("select status from wrk_node where id = ?", String.class, node);
	}

	private List<Map<String, Object>> audits(UUID skill) {
		return jdbc.queryForList("""
				select evt_kind, wrk_node_id, act_user_id, bfr_json::text as bfr, aft_json::text as aft, bfr_content_hash, aft_content_hash
				from knw_adt where tnn_id = ? and trg_kind = 'SKILL' and trg_id = ? order by seq""", tenant, skill);
	}

	private List<Map<String, Object>> audits() {
		return jdbc.queryForList("select seq from knw_adt where tnn_id = ?", tenant);
	}

	private WorkspaceNode tenant(String key) {
		Tenant saved = tenants.saveAndFlush(new Tenant(key, "회사", TenantStatus.ACTIVE));
		return nodes.saveAndFlush(WorkspaceNode.root(saved.getId(), "회사"));
	}

	private UUID child(UUID parent, String key) {
		return nodes.saveAndFlush(WorkspaceNode.child(tenant, parent, nodes.findById(parent).orElseThrow().getPath(), key, WorkspaceNodeKind.ORG,
				key, WorkspaceNodeStatus.ACTIVE)).getId();
	}

	private WorkspaceManagementService.Actor manager() {
		return new WorkspaceManagementService.Actor(admin.userId(), admin.subject(), List.of("USER"), "req-" + UUID.randomUUID());
	}

	private CurrentActor actor() {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into app_user(id, keycloak_subj) values (?, ?)", id, "skl-" + id);
		return new CurrentActor(id, "skl-" + id, "관리자");
	}

	private static void status(HttpStatus expected, Runnable call) {
		assertThatThrownBy(call::run).isInstanceOfSatisfying(ResponseStatusException.class,
				error -> assertThat(error.getStatusCode()).isEqualTo(expected));
	}

	private static void code(String expected, Runnable call) {
		assertThatThrownBy(call::run).isInstanceOfSatisfying(KnowledgeSkillException.class,
				error -> assertThat(error.getCode()).isEqualTo(expected));
	}
}
