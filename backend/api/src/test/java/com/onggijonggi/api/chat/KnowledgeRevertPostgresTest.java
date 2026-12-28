package com.onggijonggi.api.chat;

import static com.onggijonggi.common.document.Grade.INTERNAL;
import static com.onggijonggi.common.document.Grade.NORMAL;
import static com.onggijonggi.common.document.Grade.SECRET;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.authz.DirectManageAuthorizer;
import com.onggijonggi.api.authz.RbacPolicyRefresh;
import com.onggijonggi.api.chat.KnowledgeAuditView.Change;
import com.onggijonggi.api.chat.KnowledgeAuditView.Revert;
import com.onggijonggi.api.chat.KnowledgeAuditView.Signal;
import com.onggijonggi.api.knowledge.KnowledgeAuditVerifier;
import com.onggijonggi.common.authz.Tenant;
import com.onggijonggi.common.authz.TenantRepository;
import com.onggijonggi.common.authz.TenantStatus;
import com.onggijonggi.common.authz.WorkspaceNode;
import com.onggijonggi.common.authz.WorkspaceNodeKind;
import com.onggijonggi.common.authz.WorkspaceNodeRepository;
import com.onggijonggi.common.authz.WorkspaceNodeStatus;
import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.document.KnowledgeGrade;
import com.onggijonggi.common.knowledge.KnowledgeActor;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import com.onggijonggi.common.knowledge.KnowledgeChange;
import com.onggijonggi.common.knowledge.KnowledgeRequest;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Class Name : KnowledgeRevertPostgresTest.java
 * Description : [이 변경 되돌리기](#546)를 최신 스키마(PostgreSQL 16)에서 확인한다. 변경은 각 기능의 서비스로 하고, 되돌린 결과는 감사
 *               화면이 읽는 목록으로 본다. 태깅은 켜진 배포로 두고(부르지 않는다) ETL이 하는 처리와 판정은 SQL로 흉내 낸다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
@Testcontainers(disabledWithoutDocker = true)
class KnowledgeRevertPostgresTest {

	private static final String CHANGED = "KNOWLEDGE_REVERT_CHANGED";
	private static final String UNAVAILABLE = "KNOWLEDGE_REVERT_UNAVAILABLE";

	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("knowledge_revert").withUsername("test").withPassword("test");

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

	@Autowired KnowledgeRevertService reverts;
	@Autowired KnowledgeAuditService audit;
	@Autowired KnowledgeAuditVerifier verifier;
	@Autowired KnowledgeAuditWriter writer;
	@Autowired AgentInstructionStore instructions;
	@Autowired KnowledgeDocumentService documents;
	@Autowired KnowledgeSkillService skills;
	@Autowired PlatformTransactionManager manager;
	@Autowired JdbcTemplate jdbc;
	@Autowired TenantRepository tenants;
	@Autowired WorkspaceNodeRepository nodes;
	@MockitoBean ThreadSourceStorage storage;
	@MockitoBean DirectManageAuthorizer manage;
	@MockitoBean RbacPolicyRefresh refresh;

	private String tenantKey;
	private UUID tenant;
	private UUID common;
	private UUID sales;
	private UUID dev;
	private CurrentActor admin;

	@BeforeEach void setUp() {
		tenantKey = "t-" + UUID.randomUUID();
		tenant = tenants.saveAndFlush(new Tenant(tenantKey, "회사", TenantStatus.ACTIVE)).getId();
		WorkspaceNode root = nodes.saveAndFlush(WorkspaceNode.root(tenant, "회사"));
		common = nodes.saveAndFlush(WorkspaceNode.common(tenant, root.getId(), root.getPath(), "공통")).getId();
		sales = child(root, "sales");
		dev = child(root, "dev");
		UUID id = UUID.randomUUID();
		jdbc.update("insert into app_user(id, keycloak_subj) values (?, ?)", id, "rvt-" + id);
		admin = new CurrentActor(id, "rvt-" + id, "관리자");
	}

	// ------------------------------------------------------------------ 지침

	@Test void anInstructionGoesBackToItsPreviousTextAsANewVersion() {
		instruction("처음", 0);
		instruction("둘째", 1);
		assertThat(states()).containsExactly(Revert.AVAILABLE, Revert.FIRST);

		revert(2, "잘못 고침");

		assertThat(instructionText()).isEqualTo("처음");
		Change made = last();
		assertThat(made).extracting(Change::seq, Change::action, Change::reason).containsExactly(3L, "RESTORED", "잘못 고침");
		assertThat(made.after().get("revertedSeq").asLong()).isEqualTo(2);
		assertThat(made.after().get("version").asInt()).isEqualTo(3);
		assertThat(states()).containsExactly(Revert.AVAILABLE, Revert.CHANGED, Revert.FIRST);
		code(UNAVAILABLE, () -> revert(1, "처음 저장한 것"));

		revert(3, "되돌리기를 되돌림");
		assertThat(instructionText()).isEqualTo("둘째");
		assertThat(verifier.verify(tenant).breakCount()).as("되돌려도 사슬은 이어진다").isZero();
	}

	@Test void aRoleGoesBackEvenAfterTheTextChanged() {
		KnowledgeActor person = KnowledgeActor.user(admin.userId());
		instructions.changeRoleBlocking(tenant, Agent.FIN, "자금 검토", person, UUID.randomUUID());
		instructions.changeRoleBlocking(tenant, Agent.FIN, "회계 검토", person, UUID.randomUUID());
		instruction("글", 0);

		revert(2, "이유");

		assertThat(jdbc.queryForObject("select role from agn_ins where tnn_id = ? and agn_key = 'fin'", String.class, tenant)).isEqualTo("자금 검토");
		assertThat(last().action()).isEqualTo("ROLE_CHANGED");
		code(CHANGED, () -> revert(2, "이유"));
	}

	// ------------------------------------------------------------------ 서류철

	/** 끝날 때까지 지금 버전을 쓰고, 끝나면 앞 버전이 현재다. 새 버전은 생기지 않는다. */
	@Test void aReplacedDocumentIsProcessedAgainFromItsPreviousFile() {
		UUID document = document(sales, NORMAL);
		UUID first = current(document);
		replace(document);
		UUID second = current(document);

		revert(2, "옛 규정이 맞음");

		assertThat(current(document)).isEqualTo(second);
		assertThat(view(document).latest().id()).as("처리하는 버전을 화면에 보인다").isEqualTo(first);
		assertThat(view(document).updatedAt()).as("되돌린 때가 마지막으로 바뀐 때다").isAfter(view(document).current().createdAt());
		assertThat(states()).containsExactly(Revert.PROCESSING, Revert.PROCESSING, Revert.CREATED);
		for (long seq : List.of(2L, 3L)) code("KNOWLEDGE_PROCESSING", () -> revert(seq, "처리 중"));
		finish(document);
		assertThat(current(document)).isEqualTo(first);
		assertThat(last()).extracting(Change::action, change -> change.after().get("version").asInt(), change -> change.after().get("revertedSeq").asInt())
				.containsExactly("RESTORED", 1, 2);
		assertThat(states()).containsExactly(Revert.AVAILABLE, Revert.CHANGED, Revert.CREATED);

		revert(3, "다시 새 규정");
		finish(document);
		assertThat(current(document)).isEqualTo(second);
		replace(document);
		assertThat(view(document).current().seq()).as("다음에 올리는 파일은 새 번호다").isEqualTo(3);
	}

	/** 처리에 실패하면 지금 버전이 그대로 쓰이고, 서류철 화면에서 그 버전을 다시 시도할 수 있다. */
	@Test void aFailedRevertKeepsTheDocumentInUseAndCanBeRetried() {
		UUID document = document(sales, NORMAL);
		UUID first = current(document);
		replace(document);
		UUID second = current(document);
		revert(2, "이유");
		fail(document);

		assertThat(current(document)).isEqualTo(second);
		assertThat(view(document).latest()).extracting(KnowledgeDocumentView.Version::id, version -> version.status().toString())
				.containsExactly(first, "FAILED");
		assertThat(states()).containsExactly(Revert.UNUSED, Revert.PREVIOUS_FAILED, Revert.CREATED);
		documents.reprocess(tenantKey, document, first);
		finish(document);
		assertThat(current(document)).isEqualTo(first);
	}

	@Test void aReplacementThatFailedWasNeverUsed() {
		UUID document = document(sales, NORMAL);
		documents.replace(tenantKey, document, admin, UUID.randomUUID(), "b.txt", unique());
		assertThat(states().get(0)).isEqualTo(Revert.PROCESSING);
		fail(document);
		assertThat(states().get(0)).isEqualTo(Revert.UNUSED);
		code(UNAVAILABLE, () -> revert(2, "이유"));
	}

	/** 처음 올린 파일이 실패해 새 파일을 올린 것이다. 앞 버전을 다시 처리할 길이 없다. */
	@Test void aFileThatNeverWorkedIsNotAVersionToGoBackTo() {
		UUID document = documents.register(tenantKey, admin, UUID.randomUUID(), sales, "제목", Set.of("sol"), NORMAL, "a.txt", unique()).id();
		fail(document);
		replace(document);

		assertThat(states()).containsExactly(Revert.PREVIOUS_UNUSED, Revert.CREATED);
		code(UNAVAILABLE, () -> revert(2, "이유"));
	}

	@Test void aMoveAndTheAgentsOfADocumentGoBack() {
		UUID document = document(sales, NORMAL);
		documents.move(tenantKey, document, admin, UUID.randomUUID(), dev);
		documents.changeAgents(tenantKey, document, admin, UUID.randomUUID(), Set.of("fin", "law"));

		revert(2, "이유");
		revert(3, "이유");

		assertThat(view(document)).extracting(KnowledgeDocumentView::nodeId, KnowledgeDocumentView::agents).containsExactly(sales, List.of("sol"));
		assertThat(actions()).containsExactly("AGENTS_CHANGED", "NODE_MOVED", "AGENTS_CHANGED", "NODE_MOVED", "REGISTERED");
	}

	/** 앞 값이 그때는 맞았어도 지금의 규칙에 어긋나면 그 기능이 거절하고, 아무것도 남지 않는다. */
	@Test void aRevertThatBreaksARuleOfTodayIsRefused() {
		UUID moved = document(common, NORMAL);
		documents.move(tenantKey, moved, admin, UUID.randomUUID(), sales);
		judge(moved, SECRET);
		code("KNOWLEDGE_SECRET_IN_COMMON", () -> revert(2, "기밀이 된 문서"));

		UUID left = document(dev, NORMAL);
		documents.move(tenantKey, left, admin, UUID.randomUUID(), sales);
		close(dev);
		assertThat(catchThrowable(() -> revert(4, "꺼진 조직"))).isInstanceOf(ResponseStatusException.class);

		byte[] same = unique();
		UUID replaced = register(sales, NORMAL, same);
		replace(replaced);
		finish(documents.register(tenantKey, admin, UUID.randomUUID(), sales, "제목", Set.of("sol"), NORMAL, "a.txt", same).id());
		code("KNOWLEDGE_DUPLICATE_FILE", () -> revert(6, "그사이 같은 파일을 올림"));
		assertThat(actions()).hasSize(7);
	}

	/** 지금 버전은 기밀이 아니어도 돌아갈 버전이 기밀이면, 되돌린 뒤 회사 전체의 검색에서 빠진다. */
	@Test void aCommonDocumentCannotGoBackToASecretVersion() {
		UUID document = document(common, NORMAL);
		judge(document, SECRET);
		replace(document);

		code("KNOWLEDGE_SECRET_IN_COMMON", () -> revert(2, "이유"));

		assertThat(view(document).latest().seq()).as("다시 처리하지 않는다").isEqualTo(2);
	}

	@Test void aDeletedDocumentCannotGoBack() {
		UUID document = document(sales, NORMAL);
		documents.changeAgents(tenantKey, document, admin, UUID.randomUUID(), Set.of("fin"));
		documents.delete(tenantKey, document, admin, UUID.randomUUID());

		assertThat(states()).containsOnly(Revert.DELETED);
		for (long seq = 1; seq <= 3; seq++) {
			long record = seq;
			assertThat(catchThrowable(() -> revert(record, "이유"))).isInstanceOf(ResponseStatusException.class);
		}
		assertThat(actions()).hasSize(3);
	}

	// ------------------------------------------------------------------ 등급

	@Test void aLoweredGradeGoesBackUpAndALoweringIsFlagged() {
		UUID document = document(sales, SECRET);
		pick(document, NORMAL, "공개 자료");
		assertThat(last().action()).isEqualTo("LOWERED");

		revert(last().seq(), "기밀이 맞음");
		assertThat(view(document).grading().picked()).isEqualTo(SECRET);
		assertThat(last().action()).isEqualTo("RAISED");
		assertThat(last().signals()).doesNotContain(Signal.GRADE_LOWERED);

		revert(last().seq(), "다시 낮춤");
		assertThat(view(document).grading().picked()).isEqualTo(NORMAL);
		assertThat(last().action()).isEqualTo("LOWERED");
		assertThat(last().signals()).contains(Signal.GRADE_LOWERED);
	}

	/** 사람이 고른 등급보다 AI가 높게 본 것을 받아들인 기록이다. 앞의 고른 등급을 그대로 다시 고르면 등급이 낮아진다. */
	@Test void acceptingTheJudgedGradeGoesBackWithoutLoweringIt() {
		UUID document = document(sales, NORMAL);
		judge(document, SECRET);
		pick(document, SECRET, null);

		revert(last().seq(), "이유");

		assertThat(view(document).grading()).extracting(KnowledgeDocumentView.Grading::grade, KnowledgeDocumentView.Grading::picked)
				.containsExactly("SECRET", NORMAL);
		assertThat(last().signals()).doesNotContain(Signal.GRADE_LOWERED);
	}

	/** 앞 판정이 다른 버전에 대한 것이면 앞 등급으로 돌아간 것이 아니다. */
	@Test void aGradeOfAnotherVersionOrWithANewJudgmentHasChanged() {
		UUID replaced = document(sales, SECRET);
		pick(replaced, NORMAL, "공개 자료");
		long lowered = last().seq();
		replace(replaced);
		code(CHANGED, () -> revert(lowered, "이유"));

		UUID judged = document(sales, INTERNAL);
		pick(judged, NORMAL, "공개 자료");
		judge(judged, SECRET);
		code(CHANGED, () -> revert(last().seq(), "이유"));
	}

	/** 판정 전에 올린 것을 되돌리는 사이 나온 AI 판정은 아무도 보지 않았다. 그 판정을 확인하고 낮춘 것으로 남기면 안 된다. */
	@Test void aJudgmentNobodySawIsNotOverridden() {
		for (UUID node : List.of(common, sales)) {
			UUID document = document(node, NORMAL);
			pick(document, SECRET, null);
			judge(document, SECRET);
			assertThat(last().revert()).isEqualTo(Revert.CHANGED);
			code(CHANGED, () -> revert(last().seq(), "이유"));
			assertThat(view(document).grading().grade()).isEqualTo("SECRET");
		}
		UUID document = document(sales, NORMAL);
		pick(document, INTERNAL, null);
		judge(document, INTERNAL);
		code(CHANGED, () -> revert(last().seq(), "이유"));
		// 판정이 고른 것보다 낮아도 앞의 '판정 전'으로는 갈 수 없다.
		UUID lower = document(sales, INTERNAL);
		pick(lower, SECRET, null);
		judge(lower, NORMAL);
		code(CHANGED, () -> revert(last().seq(), "이유"));

		UUID skill = skill(common);
		KnowledgeDocumentView.Grading seen = skill(skill, common).grading();
		skills.changeGrade(tenantKey, skill, admin,
				new KnowledgeGradeChange(UUID.randomUUID(), SECRET, "1", seen.grade(), seen.picked(), seen.judged(), null));
		jdbc.update("insert into knw_skl_tag(skl_id, ver, tag_cnf, grd, grd_rsn) values (?, 1, 'v', 'SECRET', 'AI의 이유')", skill);
		code(CHANGED, () -> revert(last().seq(), "이유"));
		assertThat(skill(skill, common).grading().grade()).isEqualTo("SECRET");
	}

	/** 올린 뒤 같은 버전을 다시 판정해 높아졌으면, 그 판정도 기록에 드러나지 않는다. */
	@Test void aHigherSecondJudgmentIsNotOverridden() {
		UUID document = document(sales, NORMAL);
		judge(document, NORMAL);
		pick(document, SECRET, null);
		assertThat(last().revert()).isEqualTo(Revert.AVAILABLE);
		jdbc.update("update knw_doc_tag set grd = 'SECRET' where ver_id = ?", current(document));

		assertThat(last().revert()).isEqualTo(Revert.CHANGED);
		code(CHANGED, () -> revert(last().seq(), "이유"));
	}

	/** 확인하고 낮췄던 것이라도, 고른 등급까지 올린 기록에는 그 판정이 남지 않아 가릴 수 없다. */
	@Test void aRaiseThatHidesTheJudgmentCannotGoBackToTheLowering() {
		UUID document = document(sales, NORMAL);
		judge(document, SECRET);
		pick(document, NORMAL, "공개 자료");
		long lowered = last().seq();
		revert(lowered, "기밀이 맞음");
		revert(last().seq(), "판정이 기록에 드러나 있다");
		assertThat(view(document).grading().grade()).isEqualTo("NORMAL");

		pick(document, SECRET, null);
		code(CHANGED, () -> revert(last().seq(), "이유"));
	}

	/** 처음 처리하는 동안 바꾼 등급에는 버전이 없다. 뒤에 올린 버전의 등급을 바꾸게 될 수 있다. */
	@Test void aGradeRecordedWithoutAVersionCannotGoBack() {
		UUID document = documents.register(tenantKey, admin, UUID.randomUUID(), sales, "제목", Set.of("sol"), NORMAL, "a.txt", unique()).id();
		KnowledgeDocumentView.Grading seen = view(document).grading();
		documents.changeGrade(tenantKey, document, admin,
				new KnowledgeGradeChange(UUID.randomUUID(), SECRET, null, seen.grade(), seen.picked(), seen.judged(), null));
		assertThat(last().revert()).isEqualTo(Revert.VERSION_UNKNOWN);
		finish(document);
		replace(document);

		assertThat(changes().get(1).revert()).isEqualTo(Revert.VERSION_UNKNOWN);
		code(UNAVAILABLE, () -> revert(2, "이유"));
		assertThat(view(document).grading().picked()).isEqualTo(SECRET);
	}

	/** AI 판정으로 올라간 것도 되돌릴 수 있다. 사람이 낮춘 것과 같으므로 이유가 남고 먼저 볼 것에 든다. */
	@Test void aGradeRaisedByTheJudgmentGoesBackAsALowering() {
		UUID document = document(sales, NORMAL);
		judge(document, SECRET);
		long raised = record(null, KnowledgeTargetKind.GRADE, document, "RAISED", KnowledgeGrade.recorded(KnowledgeGrade.DOCUMENT, NORMAL, NORMAL, 1),
				KnowledgeGrade.recorded(KnowledgeGrade.DOCUMENT, SECRET, NORMAL, 1));

		revert(raised, "양식일 뿐임");

		assertThat(view(document).grading().grade()).isEqualTo("NORMAL");
		assertThat(last()).extracting(Change::action, Change::reason).containsExactly("LOWERED", "양식일 뿐임");
		assertThat(last().signals()).contains(Signal.GRADE_LOWERED);
	}

	// ------------------------------------------------------------------ 스킬

	@Test void everyChangeOfASkillGoesBack() {
		UUID skill = skill(sales);
		skills.save(tenantKey, skill, admin, UUID.randomUUID(), 1, "새 이름", "설명", "고친 글");
		skills.changeAgents(tenantKey, skill, admin, UUID.randomUUID(), Set.of("fin"));
		skills.move(tenantKey, skill, admin, UUID.randomUUID(), dev, null);
		skills.setEnabled(tenantKey, skill, admin, UUID.randomUUID(), false);
		assertThat(states()).containsExactly(Revert.AVAILABLE, Revert.AVAILABLE, Revert.AVAILABLE, Revert.AVAILABLE, Revert.CREATED);

		for (long seq = 2; seq <= 5; seq++) revert(seq, "이유");

		assertThat(skill(skill, sales)).extracting(KnowledgeSkillsView.Skill::version, KnowledgeSkillsView.Skill::label, KnowledgeSkillsView.Skill::body,
				KnowledgeSkillsView.Skill::agents, KnowledgeSkillsView.Skill::status).containsExactly(3, "이름", "본문", List.of("common"), "ACTIVE");
		assertThat(actions()).startsWith("ENABLED", "NODE_MOVED", "AGENTS_CHANGED", "RESTORED");
		assertThat(changes()).extracting(Change::reason).startsWith("이유", "이유", "이유", "이유");
		revert(9, "다시 끔");
		assertThat(skill(skill, sales).status()).isEqualTo("DISABLED");
		assertThat(verifier.verify(tenant).breakCount()).isZero();
	}

	@Test void theGradeOfASkillGoesBack() {
		UUID skill = skill(sales);
		KnowledgeDocumentView.Grading seen = skill(skill, sales).grading();
		skills.changeGrade(tenantKey, skill, admin,
				new KnowledgeGradeChange(UUID.randomUUID(), INTERNAL, "1", seen.grade(), seen.picked(), seen.judged(), null));

		revert(last().seq(), "이유");

		assertThat(skill(skill, sales).grading().picked()).isEqualTo(NORMAL);
		assertThat(last()).extracting(Change::gradeOf, Change::action).containsExactly(KnowledgeTargetKind.SKILL, "LOWERED");
	}

	@Test void aSkillCannotGoBackToAClosedNodeOrAfterItIsDeleted() {
		UUID skill = skill(dev);
		skills.move(tenantKey, skill, admin, UUID.randomUUID(), sales, null);
		close(dev);
		code("SKILL_NODE_NOT_ATTACHABLE", () -> revert(2, "이유"));

		skills.delete(tenantKey, skill, admin, UUID.randomUUID());
		assertThat(states()).containsOnly(Revert.DELETED);
		status(HttpStatus.NOT_FOUND, () -> revert(2, "이유"));
	}

	// ------------------------------------------------------------------ 모든 종류

	@Test void whatChangedAgainAfterwardsIsRefused() {
		UUID document = document(sales, NORMAL);
		documents.changeAgents(tenantKey, document, admin, UUID.randomUUID(), Set.of("fin"));
		documents.changeAgents(tenantKey, document, admin, UUID.randomUUID(), Set.of("law"));
		UUID skill = skill(sales);
		skills.save(tenantKey, skill, admin, UUID.randomUUID(), 1, "이름", "설명", "둘째 글");
		skills.save(tenantKey, skill, admin, UUID.randomUUID(), 2, "이름", "설명", "셋째 글");
		instruction("처음", 0);
		instruction("둘째", 1);
		instruction("셋째", 2);

		assertThat(changes()).filteredOn(change -> List.of(2L, 5L, 8L).contains(change.seq())).extracting(Change::revert)
				.containsOnly(Revert.CHANGED);
		for (long seq : List.of(2L, 5L, 8L)) code(CHANGED, () -> revert(seq, "이유"));
		assertThat(actions()).hasSize(9);
	}

	/** 두 관리자가 함께 누르거나 한 번 더 눌러도 되돌리기는 하나다. */
	@Test void pressingTogetherRevertsOnlyOnce() throws Exception {
		instruction("처음", 0);
		instruction("둘째", 1);
		assertThat(together(4, () -> revert(2, "이유"))).containsExactlyInAnyOrder("ok", CHANGED, CHANGED, CHANGED);
		assertThat(actions()).containsExactly("RESTORED", "SAVED", "SAVED");

		UUID document = document(sales, NORMAL);
		documents.changeAgents(tenantKey, document, admin, UUID.randomUUID(), Set.of("fin"));
		UUID request = UUID.randomUUID();
		assertThat(together(4, () -> reverts.revert(tenantKey, admin, 5, request, "이유"))).containsOnly("ok");
		assertThat(actions()).hasSize(6);
	}

	/** 응답을 잃어 다시 보낸 요청은, 그사이 또 바뀌었어도 앞에서 한 일로 답하고 다시 하지 않는다. */
	@Test void resendingAfterAnotherChangeDoesNothingMore() {
		UUID document = document(sales, SECRET);
		pick(document, NORMAL, "공개 자료");
		long lowered = last().seq();
		UUID request = UUID.randomUUID();
		reverts.revert(tenantKey, admin, lowered, request, "이유");
		pick(document, INTERNAL, "사내 자료");

		reverts.revert(tenantKey, admin, lowered, request, "이유");

		assertThat(view(document).grading().picked()).isEqualTo(INTERNAL);
		assertThat(actions()).hasSize(4);
	}

	@Test void aRevertNeedsAReasonAndARecordOfThisCompany() {
		instruction("처음", 0);
		instruction("둘째", 1);
		String other = "t-" + UUID.randomUUID();
		tenants.saveAndFlush(new Tenant(other, "다른 회사", TenantStatus.ACTIVE));

		status(HttpStatus.BAD_REQUEST, () -> revert(2, " "));
		status(HttpStatus.BAD_REQUEST, () -> revert(2, null));
		status(HttpStatus.NOT_FOUND, () -> reverts.revert(other, admin, 2, UUID.randomUUID(), "이유"));
		status(HttpStatus.NOT_FOUND, () -> revert(3, "이유"));
		assertThat(actions()).hasSize(2);
	}

	/** 방의 것과 되돌리는 길이 없는 것은 이유를 싣고, 불러도 거절한다. */
	@Test void whatCannotGoBackSaysWhy() {
		Map<String, Object> room = Map.of("of", "THREAD_DOCUMENT", "grade", "NORMAL", "picked", "NORMAL");
		record(admin, KnowledgeTargetKind.GRADE, UUID.randomUUID(), "LOWERED", room, room);
		record(admin, KnowledgeTargetKind.FOLDER, document(sales, NORMAL), "모르는 동작", null, null);
		record(admin, KnowledgeTargetKind.MEMORY, UUID.randomUUID(), "REVIEWED", null, Map.of("reviewedSeq", 2));
		UUID skill = skill(sales);
		record(admin, KnowledgeTargetKind.SKILL, skill, "APPROVED", Map.of("status", "DRAFT"), Map.of("status", "ACTIVE", "version", 1));

		assertThat(states()).containsExactly(Revert.DRAFT, Revert.CREATED, Revert.NONE, Revert.UNSUPPORTED, Revert.CREATED, Revert.ROOM);
		for (long seq = 1; seq <= 6; seq++) {
			long record = seq;
			code(UNAVAILABLE, () -> revert(record, "이유"));
		}
	}

	// ------------------------------------------------------------------ 도우미

	private void revert(long seq, String reason) {
		reverts.revert(tenantKey, admin, seq, UUID.randomUUID(), reason);
	}

	/** 최근 것부터. */
	private List<Change> changes() {
		return audit.changes(tenantKey, admin, new KnowledgeAuditService.Filter(false, null, null, null, null, null, true, null)).block().items();
	}

	private Change last() {
		return changes().get(0);
	}

	private List<Revert> states() {
		return changes().stream().map(Change::revert).toList();
	}

	private List<String> actions() {
		return changes().stream().map(Change::action).toList();
	}

	private void instruction(String text, int version) {
		instructions.saveBlocking(tenant, Agent.FIN, text, KnowledgeActor.user(admin.userId()), UUID.randomUUID(), version);
	}

	private String instructionText() {
		return jdbc.queryForObject("select v.content from agn_ins i join agn_ins_ver v on v.agn_ins_id = i.id where i.tnn_id = ? and i.agn_key = 'fin'"
				+ " order by v.ver desc limit 1", String.class, tenant);
	}

	private UUID document(UUID node, Grade grade) {
		return register(node, grade, unique());
	}

	/** 처리까지 끝난 서류철. */
	private UUID register(UUID node, Grade grade, byte[] file) {
		UUID document = documents.register(tenantKey, admin, UUID.randomUUID(), node, "제목", Set.of("sol"), grade, "a.txt", file).id();
		finish(document);
		return document;
	}

	private void replace(UUID document) {
		documents.replace(tenantKey, document, admin, UUID.randomUUID(), "b.txt", unique());
		finish(document);
	}

	/** ETL이 회차를 마친 상태(KnowledgeRunStore). */
	private void finish(UUID document) {
		UUID version = jdbc.queryForObject("select id from knw_doc_ver where doc_id = ? and status = 'PROCESSING'", UUID.class, document);
		jdbc.update("update knw_doc_ver set status = 'READY' where id = ?", version);
		jdbc.update("update knw_doc set cur_ver_id = ? where id = ?", version, document);
		jdbc.update("update knw_doc_run set status = 'DONE', emb_mdl = 'm', emb_dim = 3 where doc_id = ? and status = 'PENDING'", document);
	}

	/** ETL이 현재가 아닌 버전의 회차에 실패한 상태. */
	private void fail(UUID document) {
		jdbc.update("update knw_doc_ver set status = 'FAILED' where doc_id = ? and status = 'PROCESSING'", document);
		jdbc.update("update knw_doc_run set status = 'FAILED', err = 'EMPTY_TEXT' where doc_id = ? and status = 'PENDING'", document);
	}

	private void judge(UUID document, Grade grade) {
		jdbc.update("insert into knw_doc_tag(ver_id, ctg, tag_cnf, grd, grd_rsn) values (?, '기타', 'v', ?, 'AI의 이유')", current(document), grade.name());
	}

	private void pick(UUID document, Grade grade, String reason) {
		KnowledgeDocumentView.Grading seen = view(document).grading();
		documents.changeGrade(tenantKey, document, admin, new KnowledgeGradeChange(UUID.randomUUID(), grade, current(document).toString(), seen.grade(),
				seen.picked(), seen.judged(), reason));
	}

	private UUID current(UUID document) {
		return jdbc.queryForObject("select cur_ver_id from knw_doc where id = ?", UUID.class, document);
	}

	private KnowledgeDocumentView view(UUID document) {
		UUID node = jdbc.queryForObject("select wrk_node_id from knw_doc where id = ?", UUID.class, document);
		return documents.list(tenantKey, node).stream().filter(view -> view.id().equals(document)).findFirst().orElseThrow();
	}

	private UUID skill(UUID node) {
		return skills.create(tenantKey, admin, UUID.randomUUID(), node, "weekly", Set.of("common"), NORMAL, "이름", "설명", "본문").id();
	}

	private KnowledgeSkillsView.Skill skill(UUID skill, UUID node) {
		return skills.list(tenantKey, node).skills().stream().filter(view -> view.id().equals(skill)).findFirst().orElseThrow();
	}

	private long record(CurrentActor actor, KnowledgeTargetKind kind, UUID target, String action, Map<String, Object> before,
			Map<String, Object> after) {
		KnowledgeActor by = actor == null ? KnowledgeActor.system(KnowledgeActor.Source.ETL) : KnowledgeActor.user(actor.userId());
		return new TransactionTemplate(manager).execute(tx -> writer.record(
				new KnowledgeRequest(tenant, UUID.randomUUID(), by, kind, target, action, null, null),
				new KnowledgeChange(target, sales, before, after, null, null))).seq();
	}

	/** 함께 시작한 요청들의 결과. 성공이면 ok, 거절이면 그 code다. */
	private static List<String> together(int count, Runnable work) throws Exception {
		CyclicBarrier start = new CyclicBarrier(count);
		ExecutorService workers = Executors.newFixedThreadPool(count);
		try {
			List<Future<String>> results = new ArrayList<>();
			for (int index = 0; index < count; index++) results.add(workers.submit(() -> {
				start.await();
				Throwable refused = catchThrowable(work::run);
				return refused == null ? "ok" : codeOf(refused);
			}));
			List<String> codes = new ArrayList<>();
			for (Future<String> result : results) codes.add(result.get());
			return codes;
		} finally {
			workers.shutdownNow();
		}
	}

	private void close(UUID node) {
		jdbc.update("update wrk_node set status = 'INACTIVE', inactive_at = now() where id = ?", node);
	}

	private static byte[] unique() {
		return UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8);
	}

	private UUID child(WorkspaceNode root, String key) {
		return nodes.saveAndFlush(WorkspaceNode.child(tenant, root.getId(), root.getPath(), key, WorkspaceNodeKind.ORG, key,
				WorkspaceNodeStatus.ACTIVE)).getId();
	}

	private static void status(HttpStatus expected, Runnable call) {
		assertThatThrownBy(call::run).isInstanceOfSatisfying(ResponseStatusException.class,
				error -> assertThat(error.getStatusCode()).isEqualTo(expected));
	}

	private static void code(String expected, Runnable call) {
		assertThat(codeOf(catchThrowable(call::run))).isEqualTo(expected);
	}

	private static String codeOf(Throwable refused) {
		if (refused instanceof KnowledgeRevertException error) return error.getCode();
		if (refused instanceof ThreadDocumentException error) return error.getCode();
		if (refused instanceof KnowledgeSkillException error) return error.getCode();
		return String.valueOf(refused);
	}
}
