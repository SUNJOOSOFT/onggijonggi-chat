package com.onggijonggi.api.chat;

import static com.onggijonggi.common.document.Grade.INTERNAL;
import static com.onggijonggi.common.document.Grade.NORMAL;
import static com.onggijonggi.common.document.Grade.SECRET;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.authz.DirectManageAuthorizer;
import com.onggijonggi.api.authz.RbacPolicyRefresh;
import com.onggijonggi.common.authz.Tenant;
import com.onggijonggi.common.authz.TenantRepository;
import com.onggijonggi.common.authz.TenantStatus;
import com.onggijonggi.common.authz.WorkspaceNode;
import com.onggijonggi.common.authz.WorkspaceNodeKind;
import com.onggijonggi.common.authz.WorkspaceNodeRepository;
import com.onggijonggi.common.authz.WorkspaceNodeStatus;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.domain.ThrMbr;
import com.onggijonggi.common.chat.domain.ThrMbrRole;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import com.onggijonggi.common.chat.persistence.ThrRepository;
import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.document.KnowledgeGrade.Block;
import com.onggijonggi.common.knowledge.KnowledgeActor;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import com.onggijonggi.common.knowledge.KnowledgeRequest;
import com.onggijonggi.common.knowledge.KnowledgeRequestConflictException;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.util.unit.DataSize;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : KnowledgeGradePostgresTest.java
 * Description : 서류철 등급(#545)의 등록·변경·COMMON 거절·확인할 것·기록과, 관리 화면이 보이는 막힌 이유가 전문가의 검색 범위와 늘 같은지를
 *               최신 스키마에서 확인한다. 태깅은 켜진 배포로 두고(부르지 않는다) 판정은 SQL로 흉내 낸다. 끈 배포는 서비스를 따로 만들어 본다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
@Testcontainers(disabledWithoutDocker = true)
class KnowledgeGradePostgresTest {

	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("knowledge_grades").withUsername("test").withPassword("test");

	@DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
		registry.add("spring.flyway.enabled", () -> "true");
		registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
		registry.add("app.document.grade.tagging-url", () -> "http://unused");
		registry.add("app.document.grade.tagging-model", () -> "m");
	}

	@Autowired KnowledgeDocumentService service;
	@Autowired KnowledgeScopeService scopes;
	@Autowired DocumentGrades grades;
	@Autowired ThreadOutputService outputs;
	@Autowired KnowledgeAuditWriter audits;
	@Autowired KnowledgeSources sources;
	@Autowired PlatformTransactionManager manager;
	@Autowired ObjectMapper json;
	@Autowired JdbcTemplate jdbc;
	@Autowired TenantRepository tenants;
	@Autowired WorkspaceNodeRepository nodes;
	@Autowired ThrRepository threads;
	@Autowired ThrMbrRepository members;
	@MockitoBean ThreadSourceStorage storage;
	@MockitoBean DirectManageAuthorizer manage;
	@MockitoBean RbacPolicyRefresh refresh;

	private String tenantKey;
	private UUID tenant;
	private UUID common;
	private UUID sales;
	private CurrentActor admin;
	private UUID room;

	@BeforeEach void setUp() {
		tenantKey = "t-" + UUID.randomUUID();
		tenant = tenants.saveAndFlush(new Tenant(tenantKey, "회사", TenantStatus.ACTIVE)).getId();
		WorkspaceNode root = nodes.saveAndFlush(WorkspaceNode.root(tenant, "회사"));
		common = nodes.saveAndFlush(WorkspaceNode.common(tenant, root.getId(), root.getPath(), "공통")).getId();
		sales = nodes.saveAndFlush(WorkspaceNode.child(tenant, root.getId(), root.getPath(), "sales", WorkspaceNodeKind.ORG, "영업",
				WorkspaceNodeStatus.ACTIVE)).getId();
		admin = actor();
		Thr thread = Thr.collab(admin.userId(), "방");
		thread.placeIn(tenant, sales);
		room = threads.saveAndFlush(thread).getId();
		members.saveAndFlush(new ThrMbr(room, admin.userId(), ThrMbrRole.OWNER, admin.userId()));
	}

	// ------------------------------------------------------------------ 검색에 쓰이는가

	/** 등급이 정해지기 전에는 검색에 쓰이지 않고, 정해지면 AI 판정과 고른 등급 중 높은 쪽이다. */
	@Test void aDocumentIsUsedOnlyAfterItsCurrentVersionIsJudged() {
		UUID document = register(sales, NORMAL);
		assertThat(grading(document).blocked()).isEqualTo(Block.JUDGING);
		finish(document);
		assertThat(grading(document)).isEqualTo(new KnowledgeDocumentView.Grading("PENDING", NORMAL, "PENDING", null, null, null, Block.JUDGING));
		assertThat(scope()).isEmpty();

		judge(document, INTERNAL);
		assertThat(grading(document)).isEqualTo(new KnowledgeDocumentView.Grading("INTERNAL", NORMAL, "INTERNAL", "AI의 이유", null, null, null));
		assertThat(scope()).containsExactly(Map.entry(document, INTERNAL));
		// 관리 화면이 기억과 견줄 서류철(#542)도 같은 규칙을 따른다.
		assertThat(scopes.scope(tenant, sales, List.of("common", "sol"))).isEqualTo(scopes.scope(room, admin, Agent.SOL));

		// 새 버전이 끝나면 그 버전의 판정이 나올 때까지 다시 빠진다.
		replace(document);
		assertThat(scope()).as("새 버전을 처리하는 동안에는 앞 버전").containsKey(document);
		finish(document);
		assertThat(grading(document).blocked()).isEqualTo(Block.JUDGING);
		assertThat(scope()).isEmpty();
	}

	@Test void withoutTaggingThePickedGradeIsUsedAtOnce() {
		UUID document = register(sales, INTERNAL);
		finish(document);

		assertThat(off().list(tenantKey, sales).get(0).grading())
				.isEqualTo(new KnowledgeDocumentView.Grading("INTERNAL", INTERNAL, null, null, null, null, null));
		assertThat(scope(offScopes())).containsExactly(Map.entry(document, INTERNAL));
		off().changeGrade(tenantKey, document, admin, new KnowledgeGradeChange(UUID.randomUUID(), SECRET, current(document).toString(),
				"INTERNAL", INTERNAL, null, null));
		assertThat(scope(offScopes())).containsExactly(Map.entry(document, SECRET));
	}

	/** 등급 칸이 생기기 전에 등록한 서류철. 태깅이 켜졌든 꺼졌든 관리자가 고를 때까지 빠진다. */
	@Test void anOldDocumentWaitsForAnAdministratorToPick() {
		UUID document = old(sales);
		assertThat(grading(document).blocked()).isEqualTo(Block.NOT_PICKED);
		assertThat(service.nodes(tenantKey).attention()).containsExactly(attention(document, sales, KnowledgeNodesView.Kind.NOT_PICKED));
		judge(document, INTERNAL);
		assertThat(grading(document)).isEqualTo(
				new KnowledgeDocumentView.Grading("PENDING", null, "INTERNAL", "AI의 이유", null, null, Block.NOT_PICKED));
		assertThat(scope()).isEmpty();
		assertThat(scope(offScopes())).isEmpty();

		status(HttpStatus.BAD_REQUEST, () -> pick(document, NORMAL, null));
		pick(document, INTERNAL, null);

		assertThat(scope()).containsExactly(Map.entry(document, INTERNAL));
		assertThat(service.nodes(tenantKey).attention()).isEmpty();
		assertThat(actions(document)).containsExactly("PICKED");
	}

	/** 관리 화면이 막히지 않았다고 보이는 서류철과 전문가가 찾는 서류철은 늘 같다. */
	@Test void theAdministrationScreenAndTheSearchScopeAlwaysAgree() {
		for (UUID node : List.of(sales, common)) {
			for (Grade picked : new Grade[] {null, NORMAL, INTERNAL, SECRET}) {
				for (Grade judged : new Grade[] {null, NORMAL, SECRET}) {
					UUID document = old(node);
					if (picked != null) jdbc.update("update knw_doc set hmn_grd = ?, hmn_grd_user_id = ? where id = ?", picked.name(),
							admin.userId(), document);
					if (judged != null) judge(document, judged);
				}
			}
		}
		for (boolean tagging : List.of(true, false)) {
			KnowledgeDocumentService screen = tagging ? service : off();
			Map<UUID, Grade> shown = new java.util.HashMap<>();
			for (UUID node : List.of(sales, common)) screen.list(tenantKey, node).stream().filter(view -> view.grading().blocked() == null)
					.forEach(view -> shown.put(view.id(), Grade.valueOf(view.grading().grade())));
			assertThat(scope(tagging ? scopes : offScopes())).as("태깅 " + tagging).isEqualTo(shown);
			// 조직 노드: 고른 셋 × 판정(켜면 둘, 끄면 셋). COMMON: 그중 최종 등급이 기밀이 아닌 것.
			assertThat(shown).as("태깅 " + tagging).hasSize(tagging ? 6 + 2 : 9 + 4);
		}
	}

	// ------------------------------------------------------------------ COMMON

	@Test void aSecretDocumentCannotBePutInCommon() {
		code("KNOWLEDGE_SECRET_IN_COMMON", () -> register(common, SECRET));
		UUID picked = register(sales, SECRET);
		UUID judged = register(sales, NORMAL);
		finish(judged);
		judge(judged, SECRET);
		UUID unpicked = old(sales);
		judge(unpicked, SECRET);
		for (UUID document : List.of(picked, judged, unpicked)) code("KNOWLEDGE_SECRET_IN_COMMON", () -> move(document));

		UUID waiting = register(sales, INTERNAL);
		finish(waiting);
		move(waiting);
		judge(waiting, SECRET);
		assertThat(grading(waiting).blocked()).as("옮긴 뒤 기밀로 판정되면 빠진다").isEqualTo(Block.SECRET_IN_COMMON);
		assertThat(scope()).doesNotContainKey(waiting);
		assertThat(service.nodes(tenantKey).attention()).contains(attention(waiting, common, KnowledgeNodesView.Kind.SECRET_IN_COMMON));
	}

	@Test void aCommonDocumentCanBeRaisedToSecretAndIsThenLeftOut() {
		UUID document = register(common, NORMAL);
		finish(document);
		judge(document, NORMAL);
		assertThat(scope()).containsKey(document);

		pick(document, SECRET, null);

		assertThat(scope()).isEmpty();
		assertThat(grading(document).blocked()).isEqualTo(Block.SECRET_IN_COMMON);
		service.move(tenantKey, document, admin, UUID.randomUUID(), sales);
		assertThat(scope()).containsExactly(Map.entry(document, SECRET));
	}

	/** 판정을 저장하는 중에 옮기면 그 결과를 보고 거절한다. 잠그면서 읽은 옛 값으로 옮기면 안 된다. */
	@Test void aMoveWaitsForAJudgmentBeingSavedAndSeesIt() throws Exception {
		UUID document = register(sales, NORMAL);
		finish(document);
		ExecutorService worker = Executors.newSingleThreadExecutor();
		try (Connection held = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
				var statement = held.createStatement()) {
			held.setAutoCommit(false);
			statement.execute("select 1 from knw_doc where id = '" + document + "' for update");
			statement.execute("insert into knw_doc_tag(ver_id, ctg, tag_cnf, grd) values ('" + current(document) + "', '기타', 'v', 'SECRET')");
			var moved = worker.submit(() -> move(document));
			awaitLockWait();
			held.commit();
			assertThatThrownBy(() -> moved.get(20, TimeUnit.SECONDS)).cause().isInstanceOfSatisfying(ThreadDocumentException.class,
					error -> assertThat(error.getCode()).isEqualTo("KNOWLEDGE_SECRET_IN_COMMON"));
		} finally {
			worker.shutdownNow();
		}
		assertThat(service.list(tenantKey, sales)).hasSize(1);
	}

	// ------------------------------------------------------------------ 등급 바꾸기

	/** 낮추기는 확인한 버전에만 통한다. 고른 등급은 새 버전에도 남는다. */
	@Test void loweringNeedsAReasonAndHoldsOnlyForTheVersionThatWasChecked() {
		UUID document = register(sales, INTERNAL);
		finish(document);
		judge(document, SECRET);
		assertThat(service.nodes(tenantKey).attention()).containsExactly(attention(document, sales, KnowledgeNodesView.Kind.RAISED));

		for (String reason : new String[] {null, "", "  ", "\u00a0"}) status(HttpStatus.BAD_REQUEST, () -> pick(document, NORMAL, reason));
		pick(document, NORMAL, " 공개된 자료 ");
		assertThat(grading(document).grade()).isEqualTo("NORMAL");
		assertThat(scope()).containsExactly(Map.entry(document, NORMAL));
		assertThat(service.nodes(tenantKey).attention()).isEmpty();

		replace(document);
		finish(document);
		assertThat(grading(document).picked()).isEqualTo(NORMAL);
		judge(document, SECRET);
		assertThat(grading(document).grade()).as("새 버전의 판정은 확인한 적이 없다").isEqualTo("SECRET");
		assertThat(service.nodes(tenantKey).attention()).containsExactly(attention(document, sales, KnowledgeNodesView.Kind.RAISED));
	}

	@Test void acceptingTheJudgmentClearsTheListAndIsRecorded() {
		UUID document = register(sales, NORMAL);
		finish(document);
		judge(document, INTERNAL);

		pick(document, INTERNAL, null);

		assertThat(service.nodes(tenantKey).attention()).isEmpty();
		assertThat(grading(document).picked()).isEqualTo(INTERNAL);
		assertThat(actions(document)).containsExactly("ACCEPTED", "REGISTERED");
		code("DOCUMENT_STATE_CONFLICT", () -> pick(document, INTERNAL, null));
	}

	/** 판정 전에 고른 등급을 낮추는 것도 낮추기다. 판정을 건너뛰지는 못한다. */
	@Test void changingThePickBeforeTheJudgmentDoesNotSkipIt() {
		UUID document = register(sales, INTERNAL);
		finish(document);
		status(HttpStatus.BAD_REQUEST, () -> pick(document, NORMAL, null));
		pick(document, NORMAL, "잘못 골랐다");
		assertThat(grading(document).blocked()).isEqualTo(Block.JUDGING);
		judge(document, SECRET);
		assertThat(grading(document).grade()).isEqualTo("SECRET");
	}

	@Test void aChangeMadeOnAnOutdatedScreenIsRefused() {
		UUID document = register(sales, NORMAL);
		finish(document);
		UUID version = current(document);
		judge(document, INTERNAL);
		for (var stale : List.of(
				change(UUID.randomUUID(), SECRET, null, "INTERNAL", NORMAL, "INTERNAL", null),
				change(UUID.randomUUID(), SECRET, version, "PENDING", NORMAL, "INTERNAL", null),
				change(UUID.randomUUID(), SECRET, version, "INTERNAL", INTERNAL, "INTERNAL", null),
				change(UUID.randomUUID(), SECRET, version, "INTERNAL", NORMAL, "PENDING", null)))
			code("DOCUMENT_STATE_CONFLICT", () -> service.changeGrade(tenantKey, document, admin, stale));
		status(HttpStatus.BAD_REQUEST, () -> service.changeGrade(tenantKey, document, admin,
				change(UUID.randomUUID(), SECRET, version, "TOP", NORMAL, "INTERNAL", null)));
		status(HttpStatus.NOT_FOUND, () -> service.changeGrade(tenantKey, UUID.randomUUID(), admin,
				change(UUID.randomUUID(), SECRET, version, "INTERNAL", NORMAL, "INTERNAL", null)));
		assertThat(grading(document).picked()).isEqualTo(NORMAL);
		assertThat(actions(document)).containsExactly("REGISTERED");
	}

	/** 응답을 잃어버린 요청을 다시 보내면 그사이 등급이 또 바뀌었어도 앞 결과로 답하고 되돌리지 않는다. */
	@Test void aResentChangeIsAppliedOnce() {
		UUID document = register(sales, INTERNAL);
		finish(document);
		judge(document, INTERNAL);
		var lower = change(UUID.randomUUID(), NORMAL, current(document), "INTERNAL", INTERNAL, "INTERNAL", "공개된 자료");
		service.changeGrade(tenantKey, document, admin, lower);
		assertThat(service.changeGrade(tenantKey, document, admin, lower).grading().grade()).isEqualTo("NORMAL");
		pick(document, SECRET, null);

		assertThat(service.changeGrade(tenantKey, document, admin, lower).grading().grade()).isEqualTo("SECRET");
		assertThat(actions(document)).containsExactly("RAISED", "LOWERED", "REGISTERED");
		assertThatThrownBy(() -> service.changeGrade(tenantKey, document, admin,
				change(lower.requestId(), NORMAL, UUID.fromString(lower.version()), "INTERNAL", INTERNAL, "INTERNAL", "다른 이유")))
				.isInstanceOf(KnowledgeRequestConflictException.class);
	}

	/** 기록에는 그때의 버전이 남지만 요청 지문에는 들어가지 않는다. 버전을 남기기 전에 만든 지문도 그대로 통한다. */
	@Test void theRecordKeepsTheVersionButTheRequestStaysTheSame() {
		UUID document = register(sales, INTERNAL);
		finish(document);
		judge(document, INTERNAL);
		var lower = change(UUID.randomUUID(), NORMAL, current(document), "INTERNAL", INTERNAL, "INTERNAL", "공개된 자료");
		service.changeGrade(tenantKey, document, admin, lower);

		KnowledgeDocumentView.Event event = service.history(tenantKey, document).get(0);
		assertThat(List.of(event.before(), event.after())).extracting(value -> value.get("version").asInt()).containsExactly(1, 1);
		Map<String, Object> values = Map.of("of", "KNOWLEDGE_DOCUMENT", "grade", "NORMAL", "picked", "INTERNAL", "version",
				lower.version().toString(), "expected", "INTERNAL", "expectedJudged", "INTERNAL");
		UUID tenant = jdbc.queryForObject("select tnn_id from knw_doc where id = ?", UUID.class, document);
		assertThat(audits.replayed(new KnowledgeRequest(tenant, lower.requestId(), KnowledgeActor.user(admin.userId()), KnowledgeTargetKind.GRADE,
				document, "LOWERED", "공개된 자료", values))).isPresent();

		service.replace(tenantKey, document, admin, UUID.randomUUID(), "새.txt", unique());
		finish(document);
		service.changeGrade(tenantKey, document, admin, lower);
		assertThat(actions(document)).as("새 버전이 올라온 뒤의 재전송").filteredOn("LOWERED"::equals).hasSize(1);
	}

	@Test void theHistoryShowsWhoChangedTheGradeAndWhy() {
		UUID document = register(sales, INTERNAL);
		finish(document);
		judge(document, SECRET);
		pick(document, NORMAL, "공개된 자료");

		KnowledgeDocumentView.Event event = service.history(tenantKey, document).get(0);
		assertThat(event).extracting(KnowledgeDocumentView.Event::action, KnowledgeDocumentView.Event::actorUserId,
				KnowledgeDocumentView.Event::source, KnowledgeDocumentView.Event::reason).containsExactly("LOWERED", admin.userId(), null, "공개된 자료");
		assertThat(List.of(event.before(), event.after())).extracting(value -> value.get("grade").asString(), value -> value.get("picked").asString())
				.containsExactly(tuple("SECRET", "INTERNAL"), tuple("NORMAL", "NORMAL"));
		assertThat(jdbc.queryForObject("select wrk_node_id from knw_adt where trg_kind = 'GRADE' and trg_id = ?", UUID.class, document)).isEqualTo(sales);
	}

	// ------------------------------------------------------------------ 판정 실패

	@Test void aFailedJudgmentShowsWhyAndWhenItIsTriedAgain() {
		UUID document = register(sales, NORMAL);
		finish(document);
		jdbc.update("insert into knw_doc_tag(ver_id, tag_cnf, att_cnt, err, next_at) values (?, 'v', 1, 'TAGGING_FAILED', now() + interval '1 hour')",
				current(document));

		assertThat(grading(document)).satisfies(grading -> {
			assertThat(grading.error()).isEqualTo("TAGGING_FAILED");
			assertThat(grading.nextAt()).isAfter(java.time.Instant.now());
			assertThat(grading.blocked()).isEqualTo(Block.JUDGING);
		});
		assertThat(off().list(tenantKey, sales).get(0).grading().error()).as("태깅을 껐으면 다시 하지 않는다").isNull();
	}

	// ------------------------------------------------------------------ 답변과 만든 문서

	/** 등급이 생기기 전의 답변에 null로 남은 서류철은 지금 등급으로 풀고, 지운 것은 지울 때의 등급이다. */
	@Test void unknownKnowledgeInOldAnswersIsResolved() {
		UUID live = register(sales, INTERNAL);
		finish(live);
		UUID deleted = register(sales, NORMAL);
		finish(deleted);
		judge(deleted, INTERNAL);
		service.delete(tenantKey, deleted, admin, UUID.randomUUID());
		UUID unsettled = register(sales, NORMAL);
		service.delete(tenantKey, unsettled, admin, UUID.randomUUID());

		assertThat(resolved(live).waiting()).as("아직 판정 전").isTrue();
		outputs.register(room, UUID.randomUUID(), admin.userId(), "보고.md", "MD", 5, "documents/t/a.md", unknown(live));
		assertThat(outputs.list(room, admin)).extracting(ThreadOutputView::grade).containsExactly("PENDING");

		judge(live, NORMAL);
		assertThat(resolved(live).effective()).isEqualTo(INTERNAL);
		assertThat(outputs.list(room, admin)).extracting(ThreadOutputView::grade).containsExactly("INTERNAL");
		assertThat(resolved(deleted).effective()).isEqualTo(INTERNAL);
		assertThat(resolved(unsettled).effective()).as("다시 정할 길이 없다").isEqualTo(SECRET);
	}

	// ------------------------------------------------------------------ 도우미

	private SeenGrade unknown(UUID document) {
		return SeenGrade.knowledge(Collections.singletonMap(document, null));
	}

	private SeenGrade resolved(UUID document) {
		return grades.resolve(unknown(document));
	}

	private static GradeProperties taggingOff() {
		return new GradeProperties("", "", null, null);
	}

	private KnowledgeDocumentService off() {
		return new KnowledgeDocumentService(jdbc, manager, audits, sources, json, taggingOff(), DataSize.ofMegabytes(10));
	}

	private KnowledgeScopeService offScopes() {
		return new KnowledgeScopeService(jdbc, manager, outputs, taggingOff());
	}

	private Map<UUID, Grade> scope() {
		return scope(scopes);
	}

	private Map<UUID, Grade> scope(KnowledgeScopeService reader) {
		return reader.scope(room, admin, Agent.SOL).targets().stream()
				.collect(java.util.stream.Collectors.toMap(KnowledgeScope.Target::document, KnowledgeScope.Target::grade));
	}

	private KnowledgeDocumentView.Grading grading(UUID document) {
		UUID node = jdbc.queryForObject("select wrk_node_id from knw_doc where id = ?", UUID.class, document);
		return service.list(tenantKey, node).stream().filter(view -> view.id().equals(document)).findFirst().orElseThrow().grading();
	}

	private KnowledgeNodesView.Attention attention(UUID document, UUID node, KnowledgeNodesView.Kind kind) {
		return new KnowledgeNodesView.Attention(document, node, "제목", kind);
	}

	private List<String> actions(UUID document) {
		return service.history(tenantKey, document).stream().map(KnowledgeDocumentView.Event::action).toList();
	}

	/** 지금 화면이 보이는 값 그대로 등급을 고른다. */
	private void pick(UUID document, Grade grade, String reason) {
		KnowledgeDocumentView.Grading seen = grading(document);
		service.changeGrade(tenantKey, document, admin,
				change(UUID.randomUUID(), grade, current(document), seen.grade(), seen.picked(), seen.judged(), reason));
	}

	private static KnowledgeGradeChange change(UUID request, Grade grade, UUID version, String expected, Grade picked,
			String judged, String reason) {
		return new KnowledgeGradeChange(request, grade, version == null ? null : version.toString(), expected, picked, judged, reason);
	}

	private KnowledgeDocumentView move(UUID document) {
		return service.move(tenantKey, document, admin, UUID.randomUUID(), common);
	}

	private UUID register(UUID node, Grade grade) {
		return service.register(tenantKey, admin, UUID.randomUUID(), node, "제목", Set.of("sol"), grade, "a.txt", unique()).id();
	}

	/** 등급이 생기기 전에 등록해 처리까지 끝난 서류철. 등록 기록은 남기지 않는다. */
	private UUID old(UUID node) {
		UUID document = UUID.randomUUID();
		UUID version = UUID.randomUUID();
		jdbc.update("insert into knw_doc(id, tnn_id, wrk_node_id, title, agn, user_id) values (?, ?, ?, '제목', '{sol}', ?)", document, tenant,
				node, admin.userId());
		jdbc.update("insert into knw_doc_ver(id, doc_id, ver_seq, file_name, file_size, content_hash, user_id) values (?, ?, 1, 'a.txt', 1, ?, ?)",
				version, document, ThreadDocumentService.digest(unique()), admin.userId());
		jdbc.update("insert into knw_doc_run(id, doc_id, ver_id, run_seq) values (?, ?, ?, 1)", UUID.randomUUID(), document, version);
		finish(document);
		return document;
	}

	private void replace(UUID document) {
		service.replace(tenantKey, document, admin, UUID.randomUUID(), "b.txt", unique());
	}

	private void finish(UUID document) {
		UUID version = jdbc.queryForObject("select id from knw_doc_ver where doc_id = ? and status = 'PROCESSING'", UUID.class, document);
		jdbc.update("update knw_doc_ver set status = 'READY' where id = ?", version);
		jdbc.update("update knw_doc set cur_ver_id = ? where id = ?", version, document);
		jdbc.update("update knw_doc_run set status = 'DONE', emb_mdl = 'm', emb_dim = 3 where doc_id = ? and status = 'PENDING'", document);
	}

	/** ETL이 현재 버전의 판정을 저장한 상태. */
	private void judge(UUID document, Grade grade) {
		jdbc.update("insert into knw_doc_tag(ver_id, ctg, tag_cnf, grd, grd_rsn) values (?, '기타', 'v', ?, 'AI의 이유')", current(document), grade.name());
	}

	private UUID current(UUID document) {
		return jdbc.queryForObject("select cur_ver_id from knw_doc where id = ?", UUID.class, document);
	}

	private void awaitLockWait() throws InterruptedException {
		for (int attempt = 0; attempt < 200; attempt++) {
			if (jdbc.queryForObject("select count(*) from pg_locks where not granted", Integer.class) > 0) return;
			Thread.sleep(50);
		}
		throw new AssertionError("잠금을 기다리지 않는다");
	}

	private CurrentActor actor() {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into app_user(id, keycloak_subj) values (?, ?)", id, "grd-" + id);
		return new CurrentActor(id, "grd-" + id, "관리자");
	}

	private static byte[] unique() {
		return UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8);
	}

	private static void status(HttpStatus expected, Runnable call) {
		assertThatThrownBy(call::run).isInstanceOfSatisfying(ResponseStatusException.class,
				error -> assertThat(error.getStatusCode()).isEqualTo(expected));
	}

	private static void code(String expected, Runnable call) {
		assertThatThrownBy(call::run).isInstanceOfSatisfying(ThreadDocumentException.class,
				error -> assertThat(error.getCode()).isEqualTo(expected));
	}
}
