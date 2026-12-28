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
import com.onggijonggi.common.document.KnowledgeGrade;
import com.onggijonggi.common.document.KnowledgeGrade.Block;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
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
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : KnowledgeSkillReviewPostgresTest.java
 * Description : 조직 스킬의 보안 등급과, 협업방에서 만든 초안의 승인·반려(#540)를 최신 스키마(PostgreSQL 16)에서 확인한다. 태깅은 켜진 배포로
 *               두고(부르지 않는다) 판정은 SQL로 흉내 낸다. 끈 배포는 서비스를 따로 만들어 본다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
@Testcontainers(disabledWithoutDocker = true)
class KnowledgeSkillReviewPostgresTest {

	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("skill_review").withUsername("test").withPassword("test");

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

	@Autowired KnowledgeSkillService service;
	@Autowired OrganizationSkills rooms;
	@Autowired DocumentGrades grades;
	@Autowired ThreadOutputService outputs;
	@Autowired KnowledgeAuditWriter audits;
	@Autowired SkillDefinitions builtIns;
	@Autowired PlatformTransactionManager manager;
	@Autowired ObjectMapper json;
	@Autowired JdbcTemplate jdbc;
	@Autowired TenantRepository tenants;
	@Autowired WorkspaceNodeRepository nodes;
	@Autowired ThrRepository threads;
	@Autowired ThrMbrRepository members;
	@MockitoBean DirectManageAuthorizer manage;
	@MockitoBean RbacPolicyRefresh refresh;

	private final ExecutorService workers = Executors.newFixedThreadPool(6);
	private String tenantKey;
	private UUID tenant;
	private UUID common;
	private UUID sales;
	private UUID dev;
	private CurrentActor admin;
	private CurrentActor member;
	private UUID room;

	@BeforeEach void setUp() {
		tenantKey = "t-" + UUID.randomUUID();
		tenant = tenants.saveAndFlush(new Tenant(tenantKey, "회사", TenantStatus.ACTIVE)).getId();
		WorkspaceNode root = nodes.saveAndFlush(WorkspaceNode.root(tenant, "회사"));
		common = nodes.saveAndFlush(WorkspaceNode.common(tenant, root.getId(), root.getPath(), "공통")).getId();
		sales = child(root, "sales");
		dev = child(root, "dev");
		admin = actor();
		member = actor();
		room = room(sales, member);
	}

	@AfterEach void tearDown() {
		workers.shutdownNow();
	}

	// ------------------------------------------------------------------ 등급과 쓰이는 조건

	/** COMMON은 회사 전체가 보므로 판정이 끝나야 쓰이고, 다른 노드에서는 판정 전에도 쓰인다. */
	@Test void aSkillIsUsableBeforeItsJudgmentExceptInCommon() {
		UUID own = create(sales, "own", NORMAL).id();
		UUID shared = create(common, "shared", NORMAL).id();
		assertThat(usable()).containsExactly("own");
		assertThat(grading(own).blocked()).isNull();
		assertThat(grading(shared)).isEqualTo(new KnowledgeDocumentView.Grading("PENDING", NORMAL, "PENDING", null, null, null, Block.JUDGING));

		judge(shared, INTERNAL);
		assertThat(usable()).containsExactly("own", "shared");
		assertThat(grading(shared).grade()).isEqualTo("INTERNAL");

		save(shared);
		save(own);
		assertThat(usable()).as("고친 글을 판정하기 전").containsExactly("own");
	}

	@Test void aCommonSkillJudgedSecretDropsOutAndIsListedForReview() {
		UUID shared = create(common, "shared", NORMAL).id();
		UUID own = create(sales, "own", NORMAL).id();
		judge(shared, SECRET);
		judge(own, SECRET);

		assertThat(usable()).containsExactly("own");
		assertThat(grading(shared).blocked()).isEqualTo(Block.SECRET_IN_COMMON);
		assertThat(service.review(tenantKey).attention()).containsExactly(
				new KnowledgeSkillsView.Attention(shared, common, "이름", KnowledgeNodesView.Kind.SECRET_IN_COMMON),
				new KnowledgeSkillsView.Attention(own, sales, "이름", KnowledgeNodesView.Kind.RAISED));

		service.move(tenantKey, shared, admin, UUID.randomUUID(), sales, null);
		assertThat(usable()).containsExactly("own", "shared");
	}

	@Test void aSecretSkillCannotBePutInCommon() {
		code("SKILL_SECRET_IN_COMMON", () -> create(common, "shared", SECRET));
		UUID picked = create(sales, "picked", SECRET).id();
		code("SKILL_SECRET_IN_COMMON", () -> service.move(tenantKey, picked, admin, UUID.randomUUID(), common, null));
		UUID judged = create(sales, "judged", NORMAL).id();
		judge(judged, SECRET);
		code("SKILL_SECRET_IN_COMMON", () -> service.move(tenantKey, judged, admin, UUID.randomUUID(), common, null));
		UUID draft = draft(room(common, member)).id();
		code("SKILL_SECRET_IN_COMMON", () -> approve(draft, SECRET));
		assertThat(usable()).containsExactly("judged", "picked");
	}

	@Test void withoutTaggingThePickedGradeIsUsedAtOnce() {
		UUID shared = create(common, "shared", INTERNAL).id();
		OrganizationSkills off = new OrganizationSkills(jdbc, taggingOff());

		assertThat(off.usableBlocking(room)).singleElement().satisfies(skill -> assertThat(skill.seen()).isEqualTo(
				SeenGrade.skill(shared, 1, new KnowledgeGrade(null, INTERNAL, null, false, true))));
		assertThat(off().list(tenantKey, common).skills().get(0).grading())
				.isEqualTo(new KnowledgeDocumentView.Grading("INTERNAL", INTERNAL, null, null, null, null, null));
	}

	/** 저장한 답은 옛 판정이 아니라 새 버전이 지금 쓰이는지를 말한다. 그사이 옮겨졌으면 옮긴 노드의 규칙이고, 태깅을 껐으면 기다릴 판정이 없다. */
	@Test void savingAnswersWithWhetherTheNewVersionIsUsedNow() {
		UUID skill = create(sales, "own", NORMAL).id();
		judge(skill, NORMAL);
		assertThat(service.save(tenantKey, skill, admin, UUID.randomUUID(), 1, "이름", "설명", "둘째").skill().grading().blocked()).isNull();
		service.move(tenantKey, skill, admin, UUID.randomUUID(), common, null);
		judge(skill, NORMAL);
		assertThat(service.save(tenantKey, skill, admin, UUID.randomUUID(), 2, "이름", "설명", "셋째").skill()).satisfies(saved -> {
			assertThat(saved.nodeId()).isEqualTo(common);
			assertThat(saved.grading().blocked()).isEqualTo(Block.JUDGING);
		});
		judge(skill, NORMAL);
		assertThat(off().save(tenantKey, skill, admin, UUID.randomUUID(), 3, "이름", "설명", "넷째").skill().grading().blocked()).isNull();
	}

	/** 초안을 만들고 돌려줄 값을 읽다 실패하면 초안도 남지 않는다. 남으면 만들지 못했다고 답하고, 다시 부탁할 때 하나가 더 생긴다. */
	@Test void aDraftIsNotLeftBehindWhenItsAnswerCannotBeRead() {
		JdbcTemplate failing = new JdbcTemplate(jdbc.getDataSource()) {
			@Override public <T> T queryForObject(String sql, Class<T> type, Object... args) {
				if (sql.startsWith("select tnn_key")) throw new org.springframework.dao.QueryTimeoutException("늦었다");
				return super.queryForObject(sql, type, args);
			}
		};
		KnowledgeSkillService broken = new KnowledgeSkillService(failing, manager, audits, builtIns, json, taggingOff(), outputs, 6000);

		assertThatThrownBy(() -> broken.draft(command(room, UUID.randomUUID(), "이름", null, () -> false)))
				.isInstanceOf(org.springframework.dao.QueryTimeoutException.class);
		assertThat(jdbc.queryForObject("select count(*) from knw_skl where src_thr_id = ?", Integer.class, room)).isZero();
	}

	/** 등급이 생기기 전에 만든 스킬. COMMON의 것만 고를 때까지 빠진다. */
	@Test void anOldSkillWithoutAGradeKeepsWorkingOutsideCommon() {
		UUID own = create(sales, "own", NORMAL).id();
		UUID shared = create(common, "shared", NORMAL).id();
		jdbc.update("update knw_skl set hmn_grd = null, hmn_grd_user_id = null where tnn_id = ?", tenant);
		judge(shared, NORMAL);

		assertThat(usable()).containsExactly("own");
		assertThat(grading(shared).blocked()).isEqualTo(Block.NOT_PICKED);
		assertThat(service.review(tenantKey).attention()).extracting(KnowledgeSkillsView.Attention::skillId, KnowledgeSkillsView.Attention::kind)
				.containsExactly(tuple(own, KnowledgeNodesView.Kind.NOT_PICKED), tuple(shared, KnowledgeNodesView.Kind.NOT_PICKED));

		pick(shared, NORMAL, null);
		assertThat(usable()).containsExactly("own", "shared");
		assertThat(actions(shared)).containsExactly("PICKED", "CREATED");
	}

	@Test void loweringNeedsAReasonIsRecordedAndHoldsForThatVersionOnly() {
		UUID skill = create(sales, "own", NORMAL).id();
		judge(skill, SECRET);
		status(HttpStatus.BAD_REQUEST, () -> pick(skill, INTERNAL, " "));
		pick(skill, INTERNAL, "공개된 절차");
		assertThat(grading(skill).grade()).isEqualTo("INTERNAL");
		KnowledgeDocumentView.Event event = service.history(tenantKey, skill).get(0);
		assertThat(event).extracting(KnowledgeDocumentView.Event::action, KnowledgeDocumentView.Event::actorUserId, KnowledgeDocumentView.Event::reason)
				.containsExactly("LOWERED", admin.userId(), "공개된 절차");
		assertThat(event.after().get("of").asString()).isEqualTo("KNOWLEDGE_SKILL");

		save(skill);
		judge(skill, SECRET);
		assertThat(grading(skill).grade()).as("새 버전").isEqualTo("SECRET");
		pick(skill, INTERNAL, "공개된 절차");
		service.restore(tenantKey, skill, admin, UUID.randomUUID(), 2, 1);
		judge(skill, SECRET);
		assertThat(grading(skill).grade()).as("되돌려 만든 버전").isEqualTo("SECRET");
	}

	@Test void aGradeChosenOnAnOutdatedScreenIsRefused() {
		UUID skill = create(sales, "own", NORMAL).id();
		var stale = change(1, SECRET, "PENDING", NORMAL, "PENDING", null);
		judge(skill, INTERNAL);
		code("SKILL_STATE_CONFLICT", () -> service.changeGrade(tenantKey, skill, admin, stale));
		save(skill);
		code("SKILL_STATE_CONFLICT", () -> service.changeGrade(tenantKey, skill, admin, stale));
		assertThat(grading(skill).picked()).isEqualTo(NORMAL);
	}

	// ------------------------------------------------------------------ 답변이 물려받는 등급

	@Test void anAnswerThatLoadedAnUnjudgedSkillLearnsItsGradeLater() {
		UUID skill = create(sales, "own", NORMAL).id();
		SeenGrade seen = rooms.usableBlocking(room).get(0).seen();
		assertThat(grades.resolve(seen).effective()).as("판정 전").isEqualTo(SECRET);
		outputs.register(room, UUID.randomUUID(), member.userId(), "보고.md", "MD", 5, "documents/t/a.md", seen);
		assertThat(outputs.list(room, member)).extracting(ThreadOutputView::grade).containsExactly("PENDING");

		judge(skill, INTERNAL);
		assertThat(grades.resolve(seen).effective()).isEqualTo(INTERNAL);
		assertThat(outputs.list(room, member)).extracting(ThreadOutputView::grade).containsExactly("INTERNAL");

		save(skill);
		judge(skill, NORMAL);
		assertThat(grades.resolve(seen).effective()).as("읽은 버전의 판정").isEqualTo(INTERNAL);
		service.delete(tenantKey, skill, admin, UUID.randomUUID());
		assertThat(grades.resolve(seen).effective()).as("지운 뒤에도 읽은 버전의 판정").isEqualTo(INTERNAL);
	}

	/** 고친 글이 일반으로 판정됐다고, 고치기 전의 글을 읽은 답변과 파일까지 일반이 되면 안 된다. */
	@Test void anAnswerStaysPendingWhenItsVersionWasReplacedBeforeBeingJudged() {
		UUID skill = create(sales, "own", NORMAL).id();
		SeenGrade seen = seen(skill);
		outputs.register(room, UUID.randomUUID(), member.userId(), "보고.md", "MD", 5, "documents/t/a.md", seen);
		save(skill);
		judge(skill, NORMAL);

		assertThat(grades.resolve(seen)).isEqualTo(seen);
		assertThat(seen.effective()).isEqualTo(SECRET);
		assertThat(outputs.list(room, member)).extracting(ThreadOutputView::grade).containsExactly("PENDING");
		assertThat(seen(skill).effective()).as("고친 글을 읽은 답변").isEqualTo(NORMAL);

		service.delete(tenantKey, skill, admin, UUID.randomUUID());
		assertThat(outputs.list(room, member)).extracting(ThreadOutputView::grade).as("다시 정할 길이 없다").containsExactly("SECRET");
	}

	/** 읽을 때 고른 등급으로 정한다. 읽은 뒤에 올리거나 낮춰도 앞 답변은 그대로다. */
	@Test void thePickAtReadingTimeDecidesAndLaterPicksDoNot() {
		UUID raised = create(sales, "raised", NORMAL).id();
		UUID lowered = create(sales, "lowered", INTERNAL).id();
		SeenGrade before = seen(raised);
		SeenGrade other = seen(lowered);
		pick(raised, SECRET, null);
		pick(lowered, NORMAL, "공개된 절차");
		assertThat(grades.resolve(before).waiting()).isTrue();

		judge(raised, NORMAL);
		judge(lowered, NORMAL);
		assertThat(grades.resolve(before).effective()).isEqualTo(NORMAL);
		assertThat(grades.resolve(other).effective()).isEqualTo(INTERNAL);
	}

	/** 등급을 고르기 전에 읽었으면, 처음 고른 등급과 읽은 버전의 판정 가운데 높은 쪽이다. */
	@Test void anAnswerThatReadAnUnpickedSkillWaitsForThePick() {
		UUID skill = create(sales, "own", NORMAL).id();
		jdbc.update("update knw_skl set hmn_grd = null, hmn_grd_user_id = null where id = ?", skill);
		SeenGrade early = seen(skill);
		judge(skill, INTERNAL);
		SeenGrade seen = seen(skill);
		assertThat(List.of(early, seen)).allSatisfy(each -> assertThat(grades.resolve(each).effective()).as("고르기 전").isEqualTo(SECRET));

		save(skill);
		judge(skill, NORMAL);
		pick(skill, NORMAL, null);
		assertThat(List.of(early, seen)).allSatisfy(each -> assertThat(grades.resolve(each).effective()).isEqualTo(INTERNAL));
		pick(skill, SECRET, null);
		assertThat(grades.resolve(seen).effective()).isEqualTo(SECRET);
	}

	/** 태깅이 꺼진 배포에는 판정이 없다. 고른 등급은 지금 글에만 통한다. */
	@Test void withoutTaggingALaterPickCountsOnlyForTheVersionItWasMadeFor() {
		DocumentGrades off = new DocumentGrades(jdbc, taggingOff());
		UUID skill = create(sales, "own", NORMAL).id();
		jdbc.update("update knw_skl set hmn_grd = null, hmn_grd_user_id = null where id = ?", skill);
		SeenGrade seen = new OrganizationSkills(jdbc, taggingOff()).usableBlocking(room).get(0).seen();
		assertThat(off.resolve(seen).waiting()).isTrue();
		jdbc.update("update knw_skl set hmn_grd = 'INTERNAL', hmn_grd_user_id = ? where id = ?", admin.userId(), skill);
		assertThat(off.resolve(seen).effective()).isEqualTo(INTERNAL);
		save(skill);
		assertThat(off.resolve(seen).waiting()).isTrue();
	}

	// ------------------------------------------------------------------ 초안

	@Test void aDraftTakesItsNodeAndNameFromTheServerAndIsNotUsed() {
		UUID answer = UUID.randomUUID();
		SkillDraftView made = service.draft(command(room, answer, " 품의 확인 ", Agent.FIN, () -> false));

		assertThat(made.label()).isEqualTo("품의 확인");
		assertThat(jdbc.queryForMap("select wrk_node_id, status, agn::text, src_thr_id, ans_msg_id, drf_grd, hmn_grd from knw_skl where id = ?",
				made.id())).containsEntry("wrk_node_id", sales).containsEntry("status", "DRAFT").containsEntry("agn", "{fin}")
				.containsEntry("src_thr_id", room).containsEntry("ans_msg_id", answer).containsEntry("drf_grd", "INTERNAL").containsEntry("hmn_grd", null);
		assertThat(usable()).isEmpty();
		assertThat(service.list(tenantKey, sales).skills()).isEmpty();
		assertThat(service.review(tenantKey).drafts()).singleElement().satisfies(draft -> assertThat(draft).extracting(KnowledgeSkillsView.Draft::id,
				KnowledgeSkillsView.Draft::nodeName, KnowledgeSkillsView.Draft::nodeActive, KnowledgeSkillsView.Draft::label)
				.containsExactly(made.id(), "sales", true, "품의 확인"));
		assertThat(service.history(tenantKey, made.id())).singleElement().satisfies(event -> {
			assertThat(event.action()).isEqualTo("DRAFTED");
			assertThat(event.actorUserId()).isEqualTo(member.userId());
		});
		assertThat(made.tenantKey()).isEqualTo(tenantKey);
		assertThat(service.draftsByAnswer(List.of(answer, UUID.randomUUID()))).containsOnly(java.util.Map.entry(answer, made));
	}

	@Test void theSameAnswerNeverMakesTwoDrafts() throws Exception {
		UUID answer = UUID.randomUUID();
		var command = command(room, answer, "품의 확인", null, () -> false);
		try (Connection held = holdNode(sales)) {
			Callable<SkillDraftView> sending = () -> service.draft(command);
			var results = List.of(workers.submit(sending), workers.submit(sending));
			awaitLockWaits(2);
			held.commit();
			assertThat(results.get(0).get(20, TimeUnit.SECONDS)).isEqualTo(results.get(1).get(20, TimeUnit.SECONDS));
		}
		assertThatThrownBy(() -> service.draft(command(room, answer, "다른 이름", null, () -> false))).isInstanceOf(RuntimeException.class);
		assertThat(service.review(tenantKey).drafts()).hasSize(1);
	}

	@Test void draftsAreRefusedAfterTheAnswerEndsInAClosedNodeAndWithoutTheRoom() {
		code("SKILL_DRAFT_ENDED", () -> service.draft(command(room, UUID.randomUUID(), "이름", null, () -> true)));
		code("SKILL_LABEL_INVALID", () -> service.draft(command(room, UUID.randomUUID(), "두\n줄", null, () -> false)));
		CurrentActor outsider = actor();
		status(HttpStatus.NOT_FOUND, () -> service.draft(new KnowledgeSkillService.DraftCommand(room, outsider, UUID.randomUUID(), null, NORMAL,
				"이름", "설명", "본문", () -> false)));
		close(sales);
		assertThatThrownBy(() -> draft(room)).isInstanceOf(ResponseStatusException.class);
		assertThat(service.review(tenantKey).drafts()).isEmpty();
	}

	/** 겹쳐 온 요청도 노드에서 줄을 서므로 상한을 넘지 않는다. 반려하면 자리가 난다. */
	@Test void aRoomHoldsAtMostTwentyWaitingDrafts() throws Exception {
		UUID first = draft(room).id();
		for (int i = 1; i < KnowledgeSkillService.MAX_DRAFTS_PER_ROOM - 1; i++) draft(room);
		try (Connection held = holdNode(sales)) {
			var results = List.of(workers.submit(() -> draft(room)), workers.submit(() -> draft(room)), workers.submit(() -> draft(room)));
			awaitLockWaits(3);
			held.commit();
			assertThat(outcomes(results)).containsExactlyInAnyOrder("ok", "SKILL_DRAFT_LIMIT", "SKILL_DRAFT_LIMIT");
		}
		assertThat(draft(room(sales, member))).as("다른 방").isNotNull();
		service.reject(tenantKey, first, admin, UUID.randomUUID(), "중복");
		assertThat(draft(room)).isNotNull();
	}

	@Test void approvalSavesTheEditedTextAndGradeAndPutsTheSkillInUse() {
		UUID draft = draft(room).id();
		UUID request = UUID.randomUUID();
		var approved = service.approve(tenantKey, draft, admin, request, sales, 1, INTERNAL, "고친 이름", "설명", "고친 본문");

		assertThat(approved).extracting(KnowledgeSkillsView.Skill::status, KnowledgeSkillsView.Skill::version, KnowledgeSkillsView.Skill::label,
				KnowledgeSkillsView.Skill::body, view -> view.grading().picked()).containsExactly("ACTIVE", 2, "고친 이름", "고친 본문", INTERNAL);
		assertThat(rooms.usableBlocking(room)).singleElement().satisfies(skill -> assertThat(skill.body().get()).isEqualTo("고친 본문"));
		assertThat(service.review(tenantKey).drafts()).isEmpty();
		KnowledgeDocumentView.Event event = service.history(tenantKey, draft).get(0);
		assertThat(event).extracting(KnowledgeDocumentView.Event::action, KnowledgeDocumentView.Event::actorUserId)
				.containsExactly("APPROVED", admin.userId());
		assertThat(event.after().get("grade").asString()).isEqualTo("INTERNAL");
		service.move(tenantKey, draft, admin, UUID.randomUUID(), dev, null);
		assertThat(service.approve(tenantKey, draft, admin, request, sales, 1, INTERNAL, "고친 이름", "설명", "고친 본문").version()).as("재전송").isEqualTo(2);
		code("SKILL_STATE_CONFLICT", () -> approve(draft, NORMAL));

		UUID untouched = draft(room).id();
		assertThat(approve(untouched, NORMAL).version()).as("글이 그대로면 버전을 늘리지 않는다").isEqualTo(1);
	}

	@Test void approvalIsRefusedWithItsReason() {
		UUID draft = draft(room).id();
		code("SKILL_VERSION_CONFLICT", () -> service.approve(tenantKey, draft, admin, UUID.randomUUID(), sales, 2, NORMAL, "이름", "설명", "본문"));
		jdbc.update("update knw_skl set name = 'meeting-minutes' where id = ?", draft);
		code("SKILL_NAME_RESERVED", () -> approve(draft, NORMAL));
		jdbc.update("update knw_skl set name = 'mine' where id = ?", draft);
		close(sales);
		code("SKILL_NODE_NOT_ATTACHABLE", () -> approve(draft, NORMAL));
		assertThat(service.review(tenantKey).drafts().get(0).nodeActive()).isFalse();
		assertThat(service.draft(tenantKey, draft, admin)).extracting(KnowledgeSkillsView.DraftDetail::nodeName, KnowledgeSkillsView.DraftDetail::nodeActive)
				.containsExactly("sales", false);
		service.move(tenantKey, draft, admin, UUID.randomUUID(), dev, null);
		assertThat(approve(draft, NORMAL).nodeId()).as("켜진 노드로 옮기면 승인할 수 있다").isEqualTo(dev);
	}

	/** 옮겨도 버전은 그대로다. 본 조직과 다르면 회사 전체에 켜지 않고 다시 보게 한다. */
	@Test void approvalIsRefusedWhenTheDraftIsNoLongerWhereTheAdministratorSawIt() {
		UUID draft = draft(room).id();
		service.move(tenantKey, draft, admin, UUID.randomUUID(), common, "DRAFT");

		code("SKILL_DRAFT_MOVED", () -> service.approve(tenantKey, draft, admin, UUID.randomUUID(), sales, 1, NORMAL, "이름", "설명", "본문"));
		assertThat(jdbc.queryForObject("select status from knw_skl where id = ?", String.class, draft)).isEqualTo("DRAFT");
		assertThat(service.approve(tenantKey, draft, admin, UUID.randomUUID(), common, 1, NORMAL, "이름", "설명", "본문").nodeId()).isEqualTo(common);
	}

	/** 초안 화면이 열려 있는 사이 승인된 스킬은 그 화면에서 옮기지 못한다. [스킬] 목록에서는 옮길 수 있다. */
	@Test void theDraftScreenMovesOnlyDrafts() {
		UUID approved = draft(room).id();
		approve(approved, NORMAL);
		code("SKILL_STATE_CONFLICT", () -> service.move(tenantKey, approved, admin, UUID.randomUUID(), dev, "DRAFT"));
		assertThat(jdbc.queryForObject("select wrk_node_id from knw_skl where id = ?", UUID.class, approved)).isEqualTo(sales);
		assertThat(service.move(tenantKey, approved, admin, UUID.randomUUID(), dev, null).nodeId()).isEqualTo(dev);

		UUID rejected = draft(room).id();
		service.reject(tenantKey, rejected, admin, UUID.randomUUID(), "중복");
		code("SKILL_STATE_CONFLICT", () -> service.move(tenantKey, rejected, admin, UUID.randomUUID(), dev, "DRAFT"));

		UUID draft = draft(room).id();
		UUID request = UUID.randomUUID();
		assertThat(service.move(tenantKey, draft, admin, request, dev, "DRAFT").nodeId()).isEqualTo(dev);
		assertThat(service.move(tenantKey, draft, admin, request, dev, "DRAFT").nodeId()).as("재전송").isEqualTo(dev);
		code("SKILL_ALREADY_THERE", () -> service.move(tenantKey, draft, admin, UUID.randomUUID(), dev, "DRAFT"));
	}

	@Test void rejectionNeedsAReasonAndIsFinal() {
		UUID draft = draft(room).id();
		status(HttpStatus.BAD_REQUEST, () -> service.reject(tenantKey, draft, admin, UUID.randomUUID(), " "));
		code("SKILL_STATE_CONFLICT", () -> service.delete(tenantKey, draft, admin, UUID.randomUUID()));
		code("SKILL_STATE_CONFLICT", () -> service.setEnabled(tenantKey, draft, admin, UUID.randomUUID(), true));
		code("SKILL_STATE_CONFLICT", () -> service.changeGrade(tenantKey, draft, admin, change(1, NORMAL, "PENDING", null, "PENDING", null)));
		UUID request = UUID.randomUUID();
		service.reject(tenantKey, draft, admin, request, "이미 있는 절차");
		service.reject(tenantKey, draft, admin, request, "이미 있는 절차");

		code("SKILL_STATE_CONFLICT", () -> approve(draft, NORMAL));
		code("SKILL_STATE_CONFLICT", () -> service.draft(tenantKey, draft, admin));
		assertThat(service.review(tenantKey).drafts()).isEmpty();
		assertThat(usable()).isEmpty();
		assertThat(service.history(tenantKey, draft)).extracting(KnowledgeDocumentView.Event::action, KnowledgeDocumentView.Event::reason)
				.containsExactly(tuple("REJECTED", "이미 있는 절차"), tuple("DRAFTED", null));
		UUID used = create(sales, "own", NORMAL).id();
		code("SKILL_STATE_CONFLICT", () -> service.reject(tenantKey, used, admin, UUID.randomUUID(), "쓰는 스킬"));
	}

	@Test void onlyOneOfASimultaneousApprovalAndRejectionWins() throws Exception {
		UUID draft = draft(room).id();
		try (Connection held = connect()) {
			execute(held, "select 1 from knw_skl where id = '" + draft + "' for update");
			var results = List.<Future<?>>of(workers.submit(() -> approve(draft, NORMAL)),
					workers.submit(() -> service.reject(tenantKey, draft, admin, UUID.randomUUID(), "중복")));
			awaitLockWaits(2);
			held.commit();
			assertThat(outcomes(results)).containsExactlyInAnyOrder("ok", "SKILL_STATE_CONFLICT");
		}
		assertThat(service.history(tenantKey, draft)).hasSize(2);
	}

	/** 방 이름은 그 방에 들어갈 수 있는 관리자만 본다. 방이 지워져도 초안은 남는다. */
	@Test void theOriginRoomIsNamedOnlyToThoseWhoMayEnterIt() {
		UUID draft = draft(room).id();
		assertThat(service.draft(tenantKey, draft, admin)).satisfies(detail -> {
			assertThat(detail.room()).isEqualTo(new KnowledgeSkillsView.Room(KnowledgeSkillsView.RoomState.HIDDEN, null));
			assertThat(detail.suggestedGrade()).isEqualTo(INTERNAL);
			assertThat(detail.userId()).isEqualTo(member.userId());
		});
		assertThat(service.draft(tenantKey, draft, member).room())
				.isEqualTo(new KnowledgeSkillsView.Room(KnowledgeSkillsView.RoomState.VISIBLE, "방"));

		jdbc.update("delete from thr_mbr where thr_id = ?", room);
		jdbc.update("delete from thr where id = ?", room);
		assertThat(service.draft(tenantKey, draft, member).room())
				.isEqualTo(new KnowledgeSkillsView.Room(KnowledgeSkillsView.RoomState.DELETED, null));
		assertThat(approve(draft, NORMAL).status()).isEqualTo("ACTIVE");
	}

	@Test void draftsOfAnotherCompanyAreOutOfReach() {
		UUID draft = draft(room).id();
		String other = "t-" + UUID.randomUUID();
		nodes.saveAndFlush(WorkspaceNode.root(tenants.saveAndFlush(new Tenant(other, "회사", TenantStatus.ACTIVE)).getId(), "회사"));

		assertThat(service.review(other)).isEqualTo(new KnowledgeSkillsView.Review(List.of(), List.of()));
		status(HttpStatus.NOT_FOUND, () -> service.draft(other, draft, admin));
		status(HttpStatus.NOT_FOUND, () -> service.approve(other, draft, admin, UUID.randomUUID(), sales, 1, NORMAL, "이름", "설명", "본문"));
		status(HttpStatus.NOT_FOUND, () -> service.reject(other, draft, admin, UUID.randomUUID(), "이유"));
		status(HttpStatus.NOT_FOUND, () -> service.changeGrade(other, draft, admin, change(1, NORMAL, "PENDING", null, "PENDING", null)));
	}

	// ------------------------------------------------------------------ 도우미

	private static GradeProperties taggingOff() {
		return new GradeProperties("", "", null, null);
	}

	private KnowledgeSkillService off() {
		return new KnowledgeSkillService(jdbc, manager, audits, builtIns, json, taggingOff(), outputs, 6000);
	}

	private List<String> usable() {
		return rooms.usableBlocking(room).stream().map(SkillDefinition::name).toList();
	}

	private KnowledgeSkillsView.Skill create(UUID node, String name, Grade grade) {
		return service.create(tenantKey, admin, UUID.randomUUID(), node, name, Set.of("common"), grade, "이름", "설명", "본문");
	}

	private void save(UUID skill) {
		int version = version(skill);
		service.save(tenantKey, skill, admin, UUID.randomUUID(), version, "이름", "설명", "본문 " + (version + 1));
	}

	private int version(UUID skill) {
		return jdbc.queryForObject("select cur_ver from knw_skl where id = ?", Integer.class, skill);
	}

	private KnowledgeDocumentView.Grading grading(UUID skill) {
		UUID node = jdbc.queryForObject("select wrk_node_id from knw_skl where id = ?", UUID.class, skill);
		return service.list(tenantKey, node).skills().stream().filter(view -> view.id().equals(skill)).findFirst().orElseThrow().grading();
	}

	/** ETL이 현재 버전에 남기는 판정. */
	private void judge(UUID skill, Grade grade) {
		jdbc.update("insert into knw_skl_tag(skl_id, ver, tag_cnf, grd, grd_rsn) values (?, ?, 'v', ?, 'AI의 이유')", skill, version(skill), grade.name());
	}

	/** 지금 화면이 보이는 값 그대로 등급을 고른다. */
	private void pick(UUID skill, Grade grade, String reason) {
		KnowledgeDocumentView.Grading seen = grading(skill);
		service.changeGrade(tenantKey, skill, admin, change(version(skill), grade, seen.grade(), seen.picked(), seen.judged(), reason));
	}

	private static KnowledgeGradeChange change(int version, Grade grade, String expected, Grade picked, String judged, String reason) {
		return new KnowledgeGradeChange(UUID.randomUUID(), grade, String.valueOf(version), expected, picked, judged, reason);
	}

	private List<String> actions(UUID skill) {
		return service.history(tenantKey, skill).stream().map(KnowledgeDocumentView.Event::action).toList();
	}

	private SkillDraftView draft(UUID thread) {
		return service.draft(command(thread, UUID.randomUUID(), "이름", null, () -> false));
	}

	private KnowledgeSkillService.DraftCommand command(UUID thread, UUID answer, String label, Agent called,
			java.util.function.BooleanSupplier ended) {
		return new KnowledgeSkillService.DraftCommand(thread, member, answer, called, INTERNAL, label, "설명", "본문", ended);
	}

	private KnowledgeSkillsView.Skill approve(UUID draft, Grade grade) {
		UUID node = jdbc.queryForObject("select wrk_node_id from knw_skl where id = ?", UUID.class, draft);
		return service.approve(tenantKey, draft, admin, UUID.randomUUID(), node, 1, grade, "이름", "설명", "본문");
	}

	/** 지금 그 스킬을 불러온 답변이 물려받는 것. */
	private SeenGrade seen(UUID skill) {
		return rooms.usableBlocking(room).stream().filter(each -> each.version().startsWith(skill.toString())).findFirst().orElseThrow().seen();
	}

	private UUID room(UUID node, CurrentActor owner) {
		Thr thread = Thr.collab(owner.userId(), "방");
		thread.placeIn(tenant, node);
		UUID id = threads.saveAndFlush(thread).getId();
		members.saveAndFlush(new ThrMbr(id, owner.userId(), ThrMbrRole.OWNER, owner.userId()));
		return id;
	}

	private UUID child(WorkspaceNode root, String key) {
		return nodes.saveAndFlush(WorkspaceNode.child(tenant, root.getId(), root.getPath(), key, WorkspaceNodeKind.ORG, key,
				WorkspaceNodeStatus.ACTIVE)).getId();
	}

	/** 방이 남은 노드는 트리거가 끄지 못하게 막는다. 서비스가 스스로 거절하는지 보려고 트리거를 비켜 간다. */
	private void close(UUID node) {
		try (Connection connection = connect()) {
			execute(connection, "alter table wrk_node disable trigger trg_wrk_node_thr");
			execute(connection, "update wrk_node set status = 'INACTIVE', inactive_at = now() where id = '" + node + "'");
			execute(connection, "alter table wrk_node enable always trigger trg_wrk_node_thr");
			connection.commit();
		} catch (Exception failed) {
			throw new IllegalStateException(failed);
		}
	}

	private CurrentActor actor() {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into app_user(id, keycloak_subj) values (?, ?)", id, "skr-" + id);
		return new CurrentActor(id, "skr-" + id, "사람");
	}

	private Connection holdNode(UUID node) throws Exception {
		Connection held = connect();
		execute(held, "select 1 from wrk_node where id = '" + node + "' for update");
		return held;
	}

	private static Connection connect() throws Exception {
		Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
		connection.setAutoCommit(false);
		return connection;
	}

	private static void execute(Connection connection, String sql) throws Exception {
		try (var statement = connection.createStatement()) { statement.execute(sql); }
	}

	private void awaitLockWaits(int count) throws InterruptedException {
		for (int attempt = 0; attempt < 200; attempt++) {
			if (jdbc.queryForObject("select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock'",
					Integer.class) >= count) return;
			Thread.sleep(50);
		}
		throw new AssertionError("잠금을 기다리는 요청이 " + count + "건이 되지 않았다");
	}

	private static List<String> outcomes(List<? extends Future<?>> results) throws Exception {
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

	private static void status(HttpStatus expected, Runnable call) {
		assertThatThrownBy(call::run).isInstanceOfSatisfying(ResponseStatusException.class,
				error -> assertThat(error.getStatusCode()).isEqualTo(expected));
	}

	private static void code(String expected, Runnable call) {
		assertThatThrownBy(call::run).isInstanceOfSatisfying(KnowledgeSkillException.class,
				error -> assertThat(error.getCode()).isEqualTo(expected));
	}
}
