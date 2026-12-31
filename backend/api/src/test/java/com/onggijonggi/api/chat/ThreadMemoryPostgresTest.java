package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.authz.DirectManageAuthorizer;
import com.onggijonggi.api.authz.RbacPolicyRefresh;
import com.onggijonggi.api.authz.RbacStateConflictException;
import com.onggijonggi.api.authz.WorkspaceAuthorizer;
import com.onggijonggi.api.authz.WorkspaceManagementService;
import com.onggijonggi.api.chat.ThreadMemoryService.Choice;
import com.onggijonggi.api.rag.MemorySearcher;
import com.onggijonggi.api.rag.RagUnavailableException;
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
import com.onggijonggi.common.knowledge.KnowledgeRequestConflictException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : ThreadMemoryPostgresTest.java
 * Description : 방에서 남긴 기억(#541)을 최신 스키마(PostgreSQL 16)에서 확인한다 — 권한에 따른 확정·후보, 비슷한 기억, 대체, 취소와 되살리기,
 *               만료, 답변에 쓰기, 변경 기록, 노드 비활성화, 겹친 요청. 벡터 검색은 찾은 id만 흉내 낸다. 기록은 지울 수 없어 테스트마다 새 회사를 만든다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
@Testcontainers(disabledWithoutDocker = true)
class ThreadMemoryPostgresTest {

	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("memories").withUsername("test").withPassword("test");

	@DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
		registry.add("spring.flyway.enabled", () -> "true");
		registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
	}

	private static final String LIMIT_300 = "품의 기준은 300만 원이다";
	private static final String LIMIT_500 = "품의 기준은 500만 원이다";

	@Autowired ThreadMemoryService service;
	@Autowired ThreadMessageQueryService history;
	@Autowired MsgPersistenceService messages;
	@Autowired WorkspaceManagementService workspaces;
	@Autowired TenantRepository tenants;
	@Autowired WorkspaceNodeRepository nodes;
	@Autowired ThrRepository rooms;
	@Autowired ThrMbrRepository members;
	@Autowired ThreadParticipantService participants;
	@Autowired DocumentGrades grades;
	@Autowired JdbcTemplate jdbc;
	@MockitoBean DirectManageAuthorizer manage;
	@MockitoBean WorkspaceAuthorizer view;
	@MockitoBean MemorySearcher searcher;
	@MockitoBean RbacPolicyRefresh refresh;

	private final ExecutorService threads = Executors.newFixedThreadPool(4);
	private UUID tenant;
	private WorkspaceNode root;
	private UUID common;
	private UUID finance;
	private UUID room;
	private CurrentActor manager;
	private CurrentActor member;

	@BeforeEach void setUp() {
		reset(manage, view, searcher);
		when(view.canViewBlocking(anyString(), any())).thenReturn(true);
		when(searcher.model()).thenReturn("model");
		tenant = tenants.saveAndFlush(new Tenant("t-" + UUID.randomUUID(), "회사", TenantStatus.ACTIVE)).getId();
		root = nodes.saveAndFlush(WorkspaceNode.root(tenant, "회사"));
		common = nodes.saveAndFlush(WorkspaceNode.common(tenant, root.getId(), root.getPath(), "공통")).getId();
		finance = node("재무팀");
		manager = actor();
		member = actor();
		when(manage.hasDirectManage(eq(manager.subject()), any())).thenReturn(true);
		room = room(finance);
	}

	@AfterEach void tearDown() {
		threads.shutdownNow();
	}

	// ------------------------------------------------------------------ 저장

	@Test void aManagerConfirmsAtOnceAndAMemberLeavesACandidateForThirtyDays() {
		MemoryView confirmed = save(manager, Agent.FIN, LIMIT_500).saved();
		MemoryView candidate = save(member, Agent.FIN, "출장비는 월말에 정산한다").saved();

		assertThat(confirmed).isEqualTo(new MemoryView(confirmed.id(), List.of("fin"), "재무팀", LIMIT_500, "CONFIRMED", false, true, false));
		assertThat(row(confirmed.id())).containsEntry("apv_user_id", manager.userId()).containsEntry("user_id", manager.userId())
				.containsEntry("call_agn", "fin").containsEntry("exp_at", null).containsEntry("idx_status", "NONE");
		assertThat(candidate.status()).isEqualTo("CANDIDATE");
		assertThat(candidate.cancellable()).isTrue();
		assertThat(row(candidate.id())).containsEntry("apv_user_id", null).containsEntry("apv_at", null);
		assertThat(time(candidate.id(), "exp_at")).isCloseTo(Instant.now().plus(30, ChronoUnit.DAYS), within(1, ChronoUnit.HOURS));
	}

	@Test void theMarkIsTheCalledAgentUnlessCommonWasAskedAndPlainAiIsAlwaysCommon() {
		assertThat(save(manager, Agent.LAW, "하나").saved().agents()).containsExactly("law");
		assertThat(service.save(command(manager, Agent.LAW, "둘", true, null, null, false)).saved().agents()).containsExactly("common");
		MemoryView plain = save(manager, null, "셋").saved();
		assertThat(plain.agents()).containsExactly("common");
		assertThat(row(plain.id())).containsEntry("call_agn", null);
	}

	@Test void theSentenceIsKeptOnOneLineAndBadSentencesAreRefused() {
		assertThat(save(manager, null, "  품의  기준은\n500만 원이다 ").saved().fact()).isEqualTo("품의 기준은 500만 원이다");
		assertThat(save(manager, null, "가".repeat(300)).saved().fact()).hasSize(300);
		for (String bad : new String[] { null, " ", "…!", "가".repeat(301), "가\u0000나", "가\u0007나" })
			assertThatThrownBy(() -> save(manager, null, bad)).isInstanceOf(ThreadMemoryService.Refused.class);
	}

	@Test void validityStartsOnTheDateTheUserSaidOrWhenItWasSaved() {
		UUID dated = service.save(command(manager, null, "하나", false, LocalDate.of(2026, 7, 1), null, false)).saved().id();
		UUID plain = save(manager, null, "둘").saved().id();

		assertThat(time(dated, "vld_from")).isEqualTo(Instant.parse("2026-06-30T15:00:00Z"));
		assertThat(time(plain, "vld_from")).isEqualTo(time(plain, "created_at"));
	}

	@Test void roomsOfTheCompanyWideWorkspaceAreRefusedWithGuidance() {
		for (UUID node : List.of(common, root.getId())) {
			room = room(node);
			assertThatThrownBy(() -> save(manager, Agent.FIN, LIMIT_500)).isInstanceOf(ThreadMemoryService.Refused.class);
		}
		room = room(common);
		assertThatThrownBy(() -> save(member, Agent.FIN, LIMIT_500)).hasMessageContaining("회사 관리자에게 전문가 지침이나 서류철");
		assertThat(memories()).isZero();
	}

	@Test void onlySomeoneWhoCanEnterTheRoomSaves() {
		status(HttpStatus.NOT_FOUND, () -> save(actor(), Agent.FIN, LIMIT_500));
		when(view.canViewBlocking(anyString(), any())).thenReturn(false);
		status(HttpStatus.NOT_FOUND, () -> save(manager, Agent.FIN, LIMIT_500));
		assertThat(memories()).isZero();
	}

	// ------------------------------------------------------------------ 등급(#545)

	/** 근거로 싣지 않은 것이라도 답변이 본 것이 기밀이면, 노드의 관리자가 저장해도 회사 관리자의 확인을 기다린다. */
	@Test void aMemoryFromSecretGroundsWaitsForApprovalEvenFromAManager() {
		UUID document = UUID.randomUUID();
		SeenGrade secret = SeenGrade.knowledge(Map.of(document, Grade.SECRET));
		MemoryView waiting = save(manager, LIMIT_500, null, secret).saved();
		MemoryView internal = save(manager, "출장비는 월말에 정산한다", null, SeenGrade.knowledge(Map.of(document, Grade.INTERNAL))).saved();

		assertThat(waiting).extracting(MemoryView::status, MemoryView::secret, MemoryView::cancellable).containsExactly("CANDIDATE", true, true);
		assertThat(row(waiting.id())).containsEntry("grd", "SECRET").containsEntry("apv_user_id", null);
		assertThat(SeenGrade.fromJson(new ObjectMapper(), row(waiting.id()).get("grd_json").toString()).knowledge()).isEqualTo(secret.knowledge());
		assertThat(internal).extracting(MemoryView::status, MemoryView::secret).containsExactly("CONFIRMED", false);
		assertThat(row(internal.id())).containsEntry("grd", "INTERNAL");
		assertThat(save(member, "권한이 없어 요청만 남긴다").saved()).extracting(MemoryView::status, MemoryView::secret).containsExactly("CANDIDATE", false);
	}

	/** 판정 전인 근거는 저장할 때의 등급으로 푼다. 그때도 모르면 기밀이고, 뒤에 판정돼도 기억의 등급은 바뀌지 않는다. */
	@Test void theGradeIsSettledOnceWhenSaved() {
		UUID known = save(manager, LIMIT_300, null, SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.INTERNAL))).saved().id();
		MemoryView settled = save(manager, "아는 기억을 보았다", null, SeenGrade.memories(unknown(known))).saved();
		MemoryView unsettled = save(manager, "모르는 문서를 보았다", null, SeenGrade.knowledge(unknown(UUID.randomUUID()))).saved();

		assertThat(row(settled.id())).containsEntry("grd", "INTERNAL");
		assertThat(settled.status()).isEqualTo("CONFIRMED");
		assertThat(unsettled).extracting(MemoryView::status, MemoryView::secret).containsExactly("CANDIDATE", true);
		assertThat(save(manager, "방 문서로 등록하지 않은 첨부만 보았다", null, SeenGrade.unjudged(List.of(UUID.randomUUID()))).saved()).as("등급이 없는 첨부는 세지 않는다")
				.extracting(MemoryView::status, MemoryView::secret).containsExactly("CONFIRMED", false);
		service.confirm(tenant, unsettled.id(), UUID.randomUUID(), manager, ThreadMemoryService.Approval.AS_IS);
		assertThat(row(unsettled.id())).containsEntry("status", "CONFIRMED").containsEntry("grd", "SECRET");
	}

	/** 옛 문장을 고쳐 쓴 것이라 이 답변이 다른 기밀을 보지 않았어도 기밀이다. 등급이 생기기 전에 저장한 것도 기밀로 다룬다. */
	@Test void replacingASecretOrUngradedMemoryWaitsForApproval() {
		for (boolean graded : List.of(true, false)) {
			UUID old = save(manager, LIMIT_300, null, graded ? SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.SECRET)) : SeenGrade.NONE).saved().id();
			if (graded) service.confirm(tenant, old, UUID.randomUUID(), manager, ThreadMemoryService.Approval.AS_IS);
			else ungraded(old);

			MemoryView next = replace(manager, LIMIT_500, old.toString()).saved();

			assertThat(next).extracting(MemoryView::status, MemoryView::secret).containsExactly("CANDIDATE", true);
			assertThat(SeenGrade.fromJson(new ObjectMapper(), row(next.id()).get("grd_json").toString()).memories()).isEqualTo(Map.of(old, Grade.SECRET));
			assertThat(row(old)).as("승인할 때까지 그대로다").containsEntry("status", "CONFIRMED");
			jdbc.update("update knw_mem set status = 'CANCELLED' where tnn_id = ?", tenant);
		}
	}

	/** 등급은 서버가 정한 값이라 같은 요청인지 가리는 데 쓰지 않는다. 다시 보낸 요청이 더 본 것으로 등급을 바꾸지도 않는다. */
	@Test void aResentSaveKeepsTheFirstGrade() {
		var first = command(manager, Agent.FIN, LIMIT_500, false, null, null, false);
		UUID saved = service.save(first).saved().id();

		var again = service.save(new ThreadMemoryService.Save(first.thread(), first.actor(), first.key(), first.originMsg(), first.answerMsg(), first.called(),
				List.of("fin"), LIMIT_500, null, null, false, id -> true, () -> false, SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.SECRET)), null));

		assertThat(again.saved()).extracting(MemoryView::id, MemoryView::status, MemoryView::secret).containsExactly(saved, "CONFIRMED", false);
		assertThat(row(saved)).containsEntry("grd", "NORMAL");
	}

	/** 저장과 승인의 기록에 등급이 남는다. */
	@Test void theAuditCarriesTheGrade() {
		UUID memory = save(manager, LIMIT_500, null, SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.SECRET))).saved().id();
		service.confirm(tenant, memory, UUID.randomUUID(), manager, ThreadMemoryService.Approval.AS_IS);
		assertThat(audits(memory)).hasSize(2).allSatisfy(audit -> assertThat((String) audit.get("aft")).contains("\"grade\":\"SECRET\""));
	}

	/** 답변에 넣은 기억은 등급도 함께 와서, 근거의 칩과 답변의 등급이 된다. 등급이 생기기 전의 것은 모르는 채로 온다. */
	@Test void recalledMemoriesCarryTheirGrade() {
		UUID secret = indexed(save(manager, LIMIT_300, null, SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.SECRET))).saved().id());
		service.confirm(tenant, secret, UUID.randomUUID(), manager, ThreadMemoryService.Approval.AS_IS);
		UUID old = savedAt(finance, Agent.FIN, "옛 기억");
		ungraded(old);
		when(searcher.configured()).thenReturn(true);
		when(searcher.relevant(any(), any(), any())).thenReturn(List.of(new MemorySearcher.Relevant(secret, 0.8), new MemorySearcher.Relevant(old, 0.7)));

		assertThat(recall(Agent.FIN).memories()).extracting(MemoryRecall.Memory::id, MemoryRecall.Memory::grade)
				.containsExactly(tuple(secret, Grade.SECRET), tuple(old, null));
		assertThat(grades.memories(List.of(secret, old))).isEqualTo(Map.of(secret, Grade.SECRET, old, Grade.SECRET));
	}

	// ------------------------------------------------------------------ 비슷한 기억

	@Test void aSimilarConfirmedMemoryIsReturnedInsteadOfSaving() {
		UUID old = indexed(save(manager, Agent.FIN, LIMIT_300).saved().id());
		when(searcher.similar(eq(tenant), eq(List.of(old)), eq(LIMIT_500))).thenReturn(List.of(old));

		var outcome = save(manager, Agent.FIN, LIMIT_500);

		assertThat(outcome.saved()).isNull();
		assertThat(outcome.similar()).containsExactly(new ThreadMemoryService.Similar(old, LIMIT_300, LocalDate.now(ZoneId.of("Asia/Seoul")), null, false, Grade.NORMAL, List.of("fin"), false));
		assertThat(memories()).isEqualTo(1);
		assertThat(service.save(command(manager, Agent.FIN, LIMIT_500, false, null, null, true)).saved()).as("따로 남기기").isNotNull();
	}

	/** 답변에 쓴 기억을 보고 모델이 대체할 것을 먼저 대도, 사용자에게 물은 적이 없으면 바꾸지 않고 돌려준다. 뜻이 비슷하지 않아 검색에 걸리지 않아도 같다. */
	@Test void aReplacementTheUserWasNeverAskedAboutIsReturnedFirst() {
		UUID old = indexed(save(manager, Agent.FIN, LIMIT_300).saved().id());
		List<UUID> asked = new ArrayList<>();
		for (String target : List.of(old.toString(), LIMIT_300)) {
			var command = new ThreadMemoryService.Save(room, manager, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), Agent.FIN, List.of("fin"),
					LIMIT_500, null, target, false, asked::contains, () -> false, SeenGrade.NONE, null);
			var outcome = service.save(command);
			assertThat(outcome.saved()).isNull();
			assertThat(outcome.similar()).extracting(ThreadMemoryService.Similar::id).containsExactly(old);
			assertThat(memories()).isEqualTo(1);
			assertThat(jdbc.queryForObject("select status from knw_mem where id = ?", String.class, old)).isEqualTo("CONFIRMED");
		}
		asked.add(old);
		assertThat(service.save(new ThreadMemoryService.Save(room, manager, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), Agent.FIN, List.of("fin"),
				LIMIT_500, null, LIMIT_300, false, asked::contains, () -> false, SeenGrade.NONE, null)).saved()).isNotNull();
		assertThat(jdbc.queryForObject("select status from knw_mem where id = ?", String.class, old)).isEqualTo("REPLACED");
	}

	/** 다른 노드·끝난 기억은 비교하지 않는다. 비교할 것이 없으면 색인을 부르지 않는다. 확정된 기억은 누가 쓰든 비교하고, 다른 전문가의 대기 중 후보는 비교하지 않는다. */
	@Test void liveMemoriesOfTheSameNodeAreComparedWhoeverUsesThem() {
		UUID cancelled = indexed(save(manager, Agent.FIN, LIMIT_300).saved().id());
		service.cancel(room, cancelled, UUID.randomUUID(), manager, "CONFIRMED");
		UUID here = room;
		room = room(node("다른 팀"));
		indexed(save(manager, Agent.FIN, LIMIT_300).saved().id());
		room = here;
		save(member, Agent.LAW, LIMIT_300);

		UUID saved = save(manager, Agent.FIN, LIMIT_300).saved().id();
		verify(searcher, never()).similar(any(), any(), any());

		assertThat(save(manager, Agent.SOL, LIMIT_300).similar()).extracting(ThreadMemoryService.Similar::id).containsExactly(saved);
	}

	/** 다른 전문가의 것은 걸리되 숨긴다고 표시한다. 공통과 부른 전문가의 것은 모델이 원래 읽는다. 같은 부탁이 이미 승인을 기다리면 다시 고르게 하지 않는다. */
	@Test void aSimilarMemoryOfAnotherExpertIsFoundAndHidden() {
		UUID law = indexed(sharedBy(save(manager, Agent.LAW, LIMIT_300).saved().id(), "sol", "law"));
		UUID common = indexed(save(manager, null, "품의 기준은 400만 원이다").saved().id());
		when(searcher.similar(any(), any(), eq(LIMIT_500))).thenReturn(List.of(law, common));

		var outcome = save(manager, Agent.FIN, LIMIT_500);
		assertThat(outcome.saved()).isNull();
		assertThat(outcome.similar()).extracting(ThreadMemoryService.Similar::id, ThreadMemoryService.Similar::hidden, ThreadMemoryService.Similar::agents)
				.containsExactly(tuple(law, true, List.of("sol", "law")), tuple(common, false, List.of("common")));
		assertThat(save(manager, null, LIMIT_500).similar()).as("@AI는 공통만 읽는다").extracting(ThreadMemoryService.Similar::hidden).containsExactly(true, false);

		UUID waiting = service.save(command(member, Agent.FIN, LIMIT_500, false, null, null, true)).saved().id();
		assertThat(save(manager, Agent.FIN, LIMIT_500).similar()).extracting(ThreadMemoryService.Similar::id).containsExactly(common, waiting);
	}

	/** 색인은 가까운 몇 개만 준다. 다른 전문가의 기억이 아무리 가까워도 부른 전문가의 것은 따로 찾는다. */
	@Test void memoriesOfOthersDoNotPushOutTheExpertsOwn() {
		UUID own = indexed(save(manager, Agent.FIN, LIMIT_300).saved().id());
		UUID others = savedAt(finance, Agent.LAW, "품의 기준은 400만 원이다");
		when(searcher.similar(any(), any(), eq(LIMIT_500))).thenAnswer(call -> {
			List<UUID> asked = List.copyOf(call.<Collection<UUID>>getArgument(1));
			return asked.contains(others) ? List.of(others) : asked;
		});
		assertThat(save(manager, Agent.FIN, LIMIT_500).similar()).extracting(ThreadMemoryService.Similar::id).containsExactly(own, others);
	}

	/** 화면에만 보인 것은 말로 바꾸지 못한다. 함께 걸린 공통 기억이 볼 수 있는 것 가운데 하나뿐이어도, 답변이 그 문장을 말한 적이 없으면 먼저 묻는다. */
	@Test void replacingByWordAfterACardNeverTakesAMemoryTheAnswerDidNotName() {
		UUID law = savedAt(finance, Agent.LAW, LIMIT_300);
		UUID shared = savedAt(finance, null, "품의 기준은 400만 원이다");
		when(searcher.similar(any(), any(), eq(LIMIT_500))).thenReturn(List.of(law, shared));

		var outcome = service.save(new ThreadMemoryService.Save(room, manager, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), Agent.FIN, List.of("fin"),
				LIMIT_500, null, "아까 그 기억", false, law::equals, () -> false, SeenGrade.NONE, null));

		assertThat(outcome.saved()).isNull();
		assertThat(outcome.similar()).extracting(ThreadMemoryService.Similar::id, ThreadMemoryService.Similar::hidden).containsExactly(tuple(shared, false));
		for (UUID memory : List.of(law, shared)) assertThat(row(memory)).containsEntry("status", "CONFIRMED");
	}

	/** 색인이 아직 따라오지 않아도 같은 문장은 DB에서 걸린다. 대기 중인 후보도 본다. */
	@Test void theSameSentenceIsCaughtBeforeItIsIndexed() {
		save(manager, Agent.FIN, LIMIT_500);
		assertThat(save(member, Agent.FIN, "품의  기준은 500만 원이다").similar()).singleElement()
				.satisfies(found -> assertThat(found.waiting()).isFalse());
		save(member, Agent.FIN, LIMIT_300);
		assertThat(save(manager, Agent.FIN, LIMIT_300).similar()).singleElement().satisfies(found -> assertThat(found.waiting()).isTrue());
	}

	/** 색인이 끊긴 동안 확정한 기억은 검색에 걸리지 않는다. 그런데도 확인했다고 하면 어긋나는 기억이 조용히 쌓인다. */
	@Test void aMemoryThatNeverReachedTheIndexMakesTheCheckIncomplete() {
		UUID indexed = indexed(save(manager, Agent.FIN, "출장비는 월말에 정산한다").saved().id());
		UUID missing = save(manager, Agent.FIN, LIMIT_300).saved().id();
		assertThat(save(manager, Agent.FIN, "하나").similarityChecked()).as("막 저장한 것은 곧 색인된다").isTrue();

		jdbc.update("update knw_mem set apv_at = now() - interval '3 minutes' where id in (?, ?)", missing, indexed);
		assertThat(save(manager, Agent.FIN, LIMIT_500)).satisfies(outcome -> {
			assertThat(outcome.saved()).isNotNull();
			assertThat(outcome.similarityChecked()).isFalse();
		});
		assertThat(save(manager, Agent.LAW, "회의비는 월초에 낸다").similarityChecked()).as("다른 전문가의 기억도 비교하므로 센다").isFalse();
		indexed(missing);
		assertThat(save(manager, Agent.FIN, "둘").similarityChecked()).isTrue();
		jdbc.update("update knw_mem set emb_mdl = 'old-model' where id = ?", missing);
		assertThat(save(manager, Agent.FIN, "셋").similarityChecked()).as("다른 모델로 들어간 것은 검색에 쓰이지 않는다").isFalse();
	}

	/** 비슷한 기억을 찾는 사이에 중지하면, 이미 나간 끝 프레임에 없으므로 저장하지 않는다. */
	@Test void aTurnStoppedDuringTheSearchSavesNothing() {
		indexed(save(manager, Agent.FIN, LIMIT_300).saved().id());
		AtomicBoolean ended = new AtomicBoolean();
		when(searcher.similar(any(), any(), any())).thenAnswer(call -> {
			ended.set(true);
			return List.of();
		});

		assertThatThrownBy(() -> service.save(command(manager, Agent.FIN, LIMIT_500, false, null, null, false, ended::get)))
				.isInstanceOf(ThreadMemoryService.Refused.class).hasMessageContaining("이미 끝났습니다");
		assertThat(memories()).isEqualTo(1);
	}

	@Test void aFailedSearchStillSavesAndSaysSo() {
		indexed(save(manager, Agent.FIN, LIMIT_300).saved().id());
		when(searcher.similar(any(), any(), any())).thenThrow(new RagUnavailableException("끊김"));

		var outcome = save(manager, Agent.FIN, LIMIT_500);

		assertThat(outcome.saved()).isNotNull();
		assertThat(outcome.similarityChecked()).isFalse();
	}

	// ------------------------------------------------------------------ 대체

	@Test void replacingEndsTheOldMemoryWhenTheNewOneStarts() {
		UUID old = save(manager, Agent.FIN, LIMIT_300).saved().id();
		LocalDate later = LocalDate.now().plusMonths(2);

		UUID next = service.save(command(manager, Agent.FIN, LIMIT_500, false, later, old.toString(), false)).saved().id();

		assertThat(row(old)).containsEntry("status", "REPLACED");
		assertThat(time(old, "vld_unt")).isEqualTo(time(next, "vld_from"));
		assertThat(row(next)).containsEntry("status", "CONFIRMED").containsEntry("prv_id", old);
		assertThat(audits(old)).extracting(audit -> audit.get("evt_kind")).containsExactly("CREATED", "REPLACED");
	}

	@Test void theOldMemoryNeverEndsBeforeItStarted() {
		UUID old = save(manager, Agent.FIN, LIMIT_300).saved().id();
		service.save(command(manager, Agent.FIN, LIMIT_500, false, LocalDate.of(2020, 1, 1), old.toString(), false));
		assertThat(time(old, "vld_unt")).isEqualTo(time(old, "vld_from"));
	}

	@Test void theOldMemoryIsFoundByItsSentenceOrAsTheOnlySimilarOne() {
		UUID bySentence = save(manager, Agent.FIN, LIMIT_300).saved().id();
		assertThat(replace(manager, "예산은 분기마다 낸다", "품의 기준은  300만 원이다").saved()).isNotNull();
		assertThat(row(bySentence)).containsEntry("status", "REPLACED");

		UUID similar = indexed(save(manager, Agent.FIN, LIMIT_300).saved().id());
		when(searcher.similar(any(), any(), eq(LIMIT_500))).thenReturn(List.of(similar));
		assertThat(replace(manager, LIMIT_500, "300만 원 기준").saved()).isNotNull();
		assertThat(row(similar)).containsEntry("status", "REPLACED");
	}

	@Test void anUnclearReplacementAsksAgainAndAMissingOneIsRefused() {
		UUID one = indexed(save(manager, Agent.FIN, LIMIT_300).saved().id());
		UUID two = indexed(save(manager, Agent.FIN, "품의 기준은 400만 원이다").saved().id());
		when(searcher.similar(any(), any(), eq(LIMIT_500))).thenReturn(List.of(one, two));

		assertThat(replace(manager, LIMIT_500, "옛 기준").similar()).extracting(ThreadMemoryService.Similar::id).containsExactly(one, two);
		assertThatThrownBy(() -> replace(manager, "출장비는 월말에 정산한다", "없는 문장")).isInstanceOf(ThreadMemoryService.Refused.class);
		assertThat(memories()).isEqualTo(2);
	}

	/** 사용자가 답하는 사이에 다른 사람이 그 기억을 바꿨으면, 새로 들어온 기억을 대신 끝내지 않고 다시 묻는다. */
	@Test void aNamedMemoryThatEndedMeanwhileIsNotSwappedForAnotherOne() {
		save(manager, Agent.FIN, LIMIT_300);
		UUID newer = indexed(replace(manager, "품의 기준은 400만 원이다", LIMIT_300).saved().id());
		when(searcher.similar(any(), any(), eq(LIMIT_500))).thenReturn(List.of(newer));

		var outcome = replace(manager, LIMIT_500, LIMIT_300);

		assertThat(outcome.saved()).isNull();
		assertThat(outcome.similar()).extracting(ThreadMemoryService.Similar::id).containsExactly(newer);
		assertThat(row(newer)).containsEntry("status", "CONFIRMED");
	}

	/** 다른 노드, 부른 전문가가 볼 수 없는 표시, 확정이 아닌 기억은 id를 알아도 대체하지 못한다. */
	@Test void onlyAVisibleConfirmedMemoryOfThisNodeCanBeReplaced() {
		UUID law = save(manager, Agent.LAW, "하나").saved().id();
		UUID waiting = save(member, Agent.FIN, "둘").saved().id();
		UUID here = room;
		room = room(node("다른 팀"));
		UUID elsewhere = save(manager, Agent.FIN, "셋").saved().id();
		room = here;

		for (UUID target : List.of(law, waiting, elsewhere, UUID.randomUUID()))
			assertThatThrownBy(() -> replace(manager, LIMIT_500, target.toString())).isInstanceOf(ThreadMemoryService.Refused.class);
		UUID shared = save(manager, null, "넷").saved().id();
		assertThat(replace(manager, LIMIT_500, shared.toString()).saved()).as("공통은 모든 전문가가 본다").isNotNull();
	}

	@Test void replacingACommonMemoryWithAnExpertStaysCommon() {
		UUID old = save(manager, null, LIMIT_300).saved().id();
		assertThat(replace(manager, LIMIT_500, old.toString()).saved().agents()).containsExactly("common");
	}

	@Test void replacingAMemoryOfTwoExpertsKeepsTheOther() {
		UUID old = sharedBy(save(manager, Agent.FIN, LIMIT_300).saved().id(), "fin", "law");
		UUID next = replace(manager, LIMIT_500, old.toString()).saved().id();

		assertThat(agents(next)).containsExactly("fin", "law");
		indexed(next);
		assertThat(candidates(Agent.LAW)).as("LAW도 새 글을 쓴다").containsExactly(next);
	}

	@Test void aCandidateReplacesOnlyWhenItIsConfirmed() {
		UUID old = save(manager, Agent.FIN, LIMIT_300).saved().id();
		UUID candidate = replace(member, LIMIT_500, old.toString()).saved().id();
		assertThat(row(old)).containsEntry("status", "CONFIRMED").containsEntry("vld_unt", null);

		UUID request = UUID.randomUUID();
		service.confirm(tenant, candidate, request, manager, ThreadMemoryService.Approval.AS_IS);
		service.confirm(tenant, candidate, request, manager, ThreadMemoryService.Approval.AS_IS);

		assertThat(row(old)).containsEntry("status", "REPLACED");
		assertThat(row(candidate)).containsEntry("status", "CONFIRMED").containsEntry("apv_user_id", manager.userId()).containsEntry("exp_at", null);
		assertThat(audits(candidate)).extracting(audit -> audit.get("evt_kind")).containsExactly("CREATED", "CONFIRMED");
	}

	@Test void aCandidateIsNotConfirmedOnceItExpiredOrItsTargetEndedOrTheNodeClosed() {
		UUID expired = save(member, Agent.FIN, "하나").saved().id();
		jdbc.update("update knw_mem set exp_at = now() where id = ?", expired);
		conflict(() -> service.confirm(tenant, expired, UUID.randomUUID(), manager, ThreadMemoryService.Approval.AS_IS));

		UUID old = save(manager, Agent.FIN, LIMIT_300).saved().id();
		UUID replacing = replace(member, LIMIT_500, old.toString()).saved().id();
		service.cancel(room, old, UUID.randomUUID(), manager, "CONFIRMED");
		refused("MEMORY_REPLACEMENT_GONE", () -> service.confirm(tenant, replacing, UUID.randomUUID(), manager, ThreadMemoryService.Approval.AS_IS));

		UUID orphan = save(member, Agent.FIN, "둘").saved().id();
		jdbc.update("delete from thr where id = ?", room);
		jdbc.update("update wrk_node set status = 'INACTIVE', inactive_at = now() where id = ?", finance);
		refused("MEMORY_NODE_NOT_ATTACHABLE", () -> service.confirm(tenant, orphan, UUID.randomUUID(), manager, ThreadMemoryService.Approval.AS_IS));
		status(HttpStatus.NOT_FOUND, () -> service.confirm(tenant, UUID.randomUUID(), UUID.randomUUID(), manager, ThreadMemoryService.Approval.AS_IS));
	}

	// ------------------------------------------------------------------ 취소와 만료

	@Test void theSaverOrAManagerCancelsAndNobodyElse() {
		UUID mine = save(member, Agent.FIN, "하나").saved().id();
		UUID managers = save(manager, Agent.FIN, "둘").saved().id();
		CurrentActor other = join(actor());

		for (UUID id : List.of(mine, managers))
			status(HttpStatus.FORBIDDEN, () -> service.cancel(room, id, UUID.randomUUID(), other, "CONFIRMED"));
		status(HttpStatus.FORBIDDEN, () -> service.cancel(room, managers, UUID.randomUUID(), member, "CONFIRMED"));
		status(HttpStatus.NOT_FOUND, () -> service.cancel(room, mine, UUID.randomUUID(), actor(), "CANDIDATE"));

		UUID request = UUID.randomUUID();
		service.cancel(room, mine, request, member, "CANDIDATE");
		service.cancel(room, mine, request, member, "CANDIDATE");
		service.cancel(room, managers, UUID.randomUUID(), manager, "CONFIRMED");

		assertThat(row(mine)).containsEntry("status", "CANCELLED");
		assertThat(audits(mine)).extracting(audit -> audit.get("evt_kind")).containsExactly("CREATED", "CANCELLED");
		conflict(() -> service.cancel(room, mine, UUID.randomUUID(), member, "CANDIDATE"));
	}

	// ------------------------------------------------------------------ 전문가 바꾸기

	@Test void onlyManagersChangeTheExpertsOfAConfirmedMemory() {
		UUID memory = save(manager, Agent.FIN, LIMIT_500).saved().id();
		status(HttpStatus.FORBIDDEN, () -> change(member, memory, "fin", "law"));
		status(HttpStatus.NOT_FOUND, () -> change(actor(), memory, "fin", "law"));

		change(manager, memory, "fin", "law");
		assertThat(agents(memory)).containsExactly("law");

		// 이 방에서 쓰이는 기억이면 어느 방에서 저장했든 바꾼다.
		UUID here = room;
		room = room(finance);
		change(manager, memory, "law", "common");
		room = room(node("다른 팀"));
		status(HttpStatus.NOT_FOUND, () -> change(manager, memory, "common", "fin"));
		room = here;
		assertThat(agents(memory)).containsExactly("common");
	}

	@Test void theSaverChangesTheExpertsOnlyWhileWaiting() {
		UUID memory = save(member, Agent.FIN, LIMIT_500).saved().id();
		change(member, memory, "fin", "sol");
		assertThat(agents(memory)).containsExactly("sol");
		assertThat(row(memory)).as("바꿔도 승인을 기다린다").containsEntry("status", "CANDIDATE");

		service.confirm(tenant, memory, UUID.randomUUID(), manager, ThreadMemoryService.Approval.AS_IS);
		status(HttpStatus.FORBIDDEN, () -> change(member, memory, "sol", "fin"));
		// 다른 조직으로 옮겨져 이 방에서 쓰이지 않는 기억은 저장한 사람이라도 바꾸지 못한다.
		service.move(tenant, memory, UUID.randomUUID(), manager, finance, node("다른 팀"));
		status(HttpStatus.NOT_FOUND, () -> change(member, memory, "sol", "fin"));
		assertThat(agents(memory)).containsExactly("sol");
	}

	@Test void aManagerChangesTheExpertsOfAnotherPersonsRequestInItsRoom() {
		UUID memory = save(member, Agent.FIN, LIMIT_500).saved().id();
		change(manager, memory, "fin", "law");
		assertThat(agents(memory)).containsExactly("law");
		assertThat(row(memory)).containsEntry("status", "CANDIDATE").containsEntry("user_id", member.userId());
	}

	/** 관리 권한이 없는 참여자와 다른 방에는 있는지도 알리지 않는다. */
	@Test void anotherPersonsRequestIsNotRevealed() {
		UUID memory = save(member, Agent.FIN, LIMIT_500).saved().id();
		CurrentActor other = join(actor());
		status(HttpStatus.NOT_FOUND, () -> change(other, memory, "fin", "law"));
		room = room(finance);
		for (CurrentActor actor : List.of(member, manager)) status(HttpStatus.NOT_FOUND, () -> change(actor, memory, "fin", "law"));
		assertThat(agents(memory)).containsExactly("fin");
	}

	@Test void aMemoryOfAnotherRoomIsNotFound() {
		UUID memory = save(manager, Agent.FIN, LIMIT_500).saved().id();
		UUID other = room(finance);
		status(HttpStatus.NOT_FOUND, () -> service.cancel(other, memory, UUID.randomUUID(), manager, "CONFIRMED"));
		assertThat(row(memory)).containsEntry("status", "CONFIRMED");
	}

	@Test void cancellingAReplacementRestoresTheMemoryItReplaced() {
		UUID old = save(manager, Agent.FIN, LIMIT_300).saved().id();
		UUID next = replace(manager, LIMIT_500, old.toString()).saved().id();

		service.cancel(room, next, UUID.randomUUID(), manager, "CONFIRMED");

		assertThat(row(next)).containsEntry("status", "CANCELLED");
		assertThat(row(old)).containsEntry("status", "CONFIRMED").containsEntry("vld_unt", null);
		assertThat(audits(old)).extracting(audit -> audit.get("evt_kind")).containsExactly("CREATED", "REPLACED", "RESTORED");
	}

	@Test void overdueCandidatesExpireOnceEvenWhenServersRunTogether() throws Exception {
		UUID due = save(member, Agent.FIN, "하나").saved().id();
		UUID fresh = save(member, Agent.FIN, "둘").saved().id();
		jdbc.update("update knw_mem set exp_at = now() - interval '1 minute' where id = ?", due);

		try (Connection held = connect()) {
			execute(held, "select 1 from knw_mem where id = '" + due + "' for update");
			var first = threads.submit(() -> service.expire());
			var second = threads.submit(() -> service.expire());
			awaitLockWaits(2);
			held.commit();
			first.get(20, TimeUnit.SECONDS);
			second.get(20, TimeUnit.SECONDS);
		}

		assertThat(row(due)).containsEntry("status", "EXPIRED");
		assertThat(row(fresh)).containsEntry("status", "CANDIDATE");
		assertThat(audits(due)).last().satisfies(audit -> assertThat(audit).containsEntry("evt_kind", "EXPIRED").containsEntry("act_kind", "SYSTEM")
				.containsEntry("src_kind", "SCHEDULE"));
		assertThat(audits(due)).hasSize(2);
	}

	// ------------------------------------------------------------------ 기록과 조회

	@Test void theRecordKeepsAHashAndNeverTheSentence() {
		UUID old = save(manager, Agent.FIN, LIMIT_300).saved().id();
		UUID next = replace(manager, LIMIT_500, LIMIT_300).saved().id();
		service.cancel(room, next, UUID.randomUUID(), manager, "CONFIRMED");

		assertThat(audits(next).get(0)).containsEntry("aft_content_hash",
				ThreadDocumentService.digest((row(next).get("salt") + ":" + LIMIT_500).getBytes(StandardCharsets.UTF_8)));
		assertThat((String) audits(next).get(0).get("aft")).contains("\"status\":\"CONFIRMED\"", "\"agents\":[\"fin\"]", finance.toString(), old.toString(),
				"\"validFrom\"");
		assertThat(jdbc.queryForList("select row_to_json(a)::text from knw_adt a where tnn_id = ?", String.class, tenant)).isNotEmpty()
				.noneMatch(line -> line.contains("만 원"));
	}

	@Test void aMemoryOutlivesItsRoom() {
		UUID memory = save(manager, Agent.FIN, LIMIT_500).saved().id();
		jdbc.update("delete from thr where id = ?", room);
		assertThat(row(memory)).containsEntry("status", "CONFIRMED").containsEntry("thr_id", room);
	}

	/** 저장을 부탁한 사람이 방을 나가도 기억은 그대로이고, 남은 사람의 답변에 계속 쓰인다. */
	@Test void aMemoryOutlivesTheOneWhoAskedForIt() {
		CurrentActor asker = join(actor());
		when(manage.hasDirectManage(eq(asker.subject()), any())).thenReturn(true);
		UUID memory = indexed(save(asker, Agent.FIN, LIMIT_500).saved().id());
		when(searcher.configured()).thenReturn(true);
		when(searcher.relevant(any(), any(), any())).thenReturn(List.of(new MemorySearcher.Relevant(memory, 0.8)));

		participants.remove(room, asker.userId(), asker.subject(), asker.subject()).block();

		assertThat(row(memory)).containsEntry("status", "CONFIRMED").containsEntry("user_id", asker.userId());
		assertThat(recall(Agent.FIN).memories()).extracting(MemoryRecall.Memory::id).containsExactly(memory);
		status(HttpStatus.NOT_FOUND, () -> save(asker, Agent.FIN, LIMIT_300));
	}

	@Test void theHistoryShowsTheCurrentStateAndWhoCanCancel() {
		UUID answer = UUID.randomUUID();
		var first = service.save(command(member, answer, "하나")).saved();
		var second = service.save(command(member, answer, "둘")).saved();
		service.cancel(room, first.id(), UUID.randomUUID(), member, "CANDIDATE");

		assertThat(service.byAnswer(List.of(answer, UUID.randomUUID()), member.subject())).containsOnlyKeys(answer).extractingByKey(answer)
				.isEqualTo(List.of(new MemoryView(first.id(), List.of("fin"), "재무팀", "하나", "CANCELLED", false, false, false), second));
		assertThat(service.byAnswer(List.of(answer), manager.subject()).get(answer).get(1).cancellable()).isTrue();
		assertThat(service.byAnswer(List.of(answer), "someone").get(answer).get(1).cancellable()).isFalse();
		assertThat(service.byAnswer(List.of(answer), null).get(answer).get(1).cancellable()).isFalse();
	}

	/** 이력 응답이 답변마다 저장한 기억을 싣는다. 사람 메시지와 기억이 없는 답변은 비어 있다. */
	@Test void eachAnswerInTheHistoryCarriesItsMemories() {
		UUID answer = message(1, "AGENT", null);
		UUID plain = message(2, "AGENT", null);
		UUID question = message(3, "HUMAN", jdbc.queryForObject("select id from thr_mbr where thr_id = ? and user_id = ?", UUID.class, room, member.userId()));
		var saved = service.save(command(member, answer, "하나")).saved();

		var items = history.listMessagesForParticipant(room, null, true, member.subject()).collectList().block();

		assertThat(items).extracting(MsgItem::id, MsgItem::memories).containsExactly(tuple(answer, List.of(saved)), tuple(plain, List.of()),
				tuple(question, List.of()));
	}

	/** 대체할지 물어 둔 방인지 보기만 해서는 물은 것이 지워지지 않는다. 도구가 읽어 가면 끝난다. */
	@Test void lookingAtAnAskedQuestionKeepsIt() {
		assertThat(service.asked(room)).isFalse();
		service.ask(room, Map.of());
		assertThat(service.asked(room)).as("대체할 수 있는 기억이 없던 물음").isFalse();
		UUID memory = UUID.randomUUID();
		service.ask(room, Map.of(memory, LIMIT_300));

		assertThat(service.asked(room)).isTrue();
		assertThat(service.asked(room)).isTrue();
		assertThat(service.asked(UUID.randomUUID())).isFalse();
		assertThat(service.takeAsked(room)).containsOnlyKeys(memory);
		assertThat(service.asked(room)).isFalse();
	}

	// ------------------------------------------------------------------ 여러 전문가(#617)

	@Test void aMemoryOfTwoExpertsIsUsedByBothAndNotByPlainAi() {
		UUID both = sharedBy(savedAt(finance, Agent.FIN, LIMIT_500), "fin", "law");

		assertThat(candidates(Agent.FIN)).containsExactly(both);
		assertThat(candidates(Agent.LAW)).containsExactly(both);
		assertThat(recall(Agent.SOL)).isEqualTo(MemoryRecall.NONE);
		assertThat(recall(null)).isEqualTo(MemoryRecall.NONE);
		doReturn(List.of(new MemorySearcher.Relevant(both, 0.8))).when(searcher).relevant(any(), any(), any());
		assertThat(recall(Agent.LAW).memories()).singleElement().satisfies(used -> assertThat(used.agents()).containsExactly("fin", "law"));
	}

	@Test void theRoomListRequestsAndSavedMarksCarryEveryExpert() {
		UUID answer = UUID.randomUUID();
		UUID waiting = sharedBy(service.save(command(member, answer, LIMIT_300)).saved().id(), "sol", "law");
		sharedBy(save(manager, Agent.FIN, LIMIT_500).saved().id(), "fin", "law");

		RoomMemoriesView list = service.inRoom(room, member);
		assertThat(list.memories()).singleElement().satisfies(memory -> assertThat(memory.agents()).containsExactly("fin", "law"));
		assertThat(list.requests()).singleElement().satisfies(request -> {
			assertThat(request.id()).isEqualTo(waiting);
			assertThat(request.agents()).containsExactly("sol", "law");
		});
		assertThat(service.byAnswer(List.of(answer), member.subject()).get(answer)).singleElement()
				.satisfies(memory -> assertThat(memory.agents()).containsExactly("sol", "law"));
	}

	// ------------------------------------------------------------------ 비슷한 기억을 두고 고르기(#617)

	/** 관리 권한이 있으면 있던 기억에 바로 더한다. 글도 쓰인 기록도 새로 생기지 않고, 다음 답변부터 둘 다 쓴다. */
	@Test void sharingByAManagerAddsTheExpertInPlace() {
		UUID old = savedAt(finance, Agent.FIN, LIMIT_300);
		UUID answer = offered(manager, Agent.LAW, LIMIT_500, old);
		assertThat(choices(answer, manager)).singleElement().satisfies(choice -> {
			assertThat(choice.choosable()).isTrue();
			assertThat(choice.memories()).singleElement().satisfies(memory -> {
				assertThat(memory.fact()).isEqualTo(LIMIT_300);
				assertThat(memory.together()).containsExactly("fin", "law");
			});
		});
		service.ask(room, Map.of(old, LIMIT_300));

		assertThat(choose(manager, answer, Choice.SHARE, old)).isNull();
		assertThat(choose(manager, answer, Choice.SHARE, old)).as("다시 눌러도 같다").isNull();

		assertThat(agents(old)).containsExactly("fin", "law");
		assertThat(memories()).isEqualTo(1);
		assertThat(audits(old)).extracting(audit -> audit.get("evt_kind")).containsExactly("CREATED", "AGENTS_CHANGED");
		assertThat(candidates(Agent.LAW)).containsExactly(old);
		assertThat(service.asked(room)).as("골랐으므로 다음 메시지는 답이 아니다").isFalse();
		assertThat(choices(answer, manager)).containsExactly(new MemoryChoiceView(1, LIMIT_500, List.of("law"), LocalDate.of(2026, 7, 1), List.of(), true, false));
		assertThatThrownBy(() -> choose(manager, answer, Choice.KEEP, null)).isInstanceOf(KnowledgeRequestConflictException.class);
	}

	/** 권한이 없으면 더할 전문가만 담은 요청이 승인을 기다린다. 그동안 있던 기억은 그대로이고, 방의 목록과 답변 아래에 요청으로 보인다. */
	@Test void sharingByOthersWaitsForApproval() {
		UUID old = savedAt(finance, Agent.FIN, LIMIT_300);
		UUID answer = offered(member, Agent.LAW, LIMIT_500, old);

		MemoryView waiting = choose(member, answer, Choice.SHARE, old);

		assertThat(waiting).isEqualTo(new MemoryView(waiting.id(), List.of("law"), "재무팀", LIMIT_300, "CANDIDATE", false, true, true));
		assertThat(choose(member, answer, Choice.SHARE, old)).isEqualTo(waiting);
		assertThat(row(waiting.id())).containsEntry("prv_id", old).containsEntry("ans_msg_id", answer).containsEntry("call_agn", "law").containsEntry("grd", "NORMAL");
		assertThat(agents(old)).containsExactly("fin");
		assertThat(candidates(Agent.FIN)).containsExactly(old);
		assertThat(service.byAnswer(List.of(answer), member.subject()).get(answer)).containsExactly(waiting);
		assertThat(choices(answer, member)).as("요청이 답변 아래에 보인다").isEmpty();
		assertThat(service.inRoom(room, member).requests()).singleElement().satisfies(request -> {
			assertThat(request.share()).isTrue();
			assertThat(request.replaces()).as("대체하지 않는다").isFalse();
		});

		refused("MEMORY_SHARE_WAITING", () -> choose(member, offered(member, Agent.LAW, "다른 답변에서 또", old), Choice.SHARE, old));
		service.cancel(room, waiting.id(), UUID.randomUUID(), member, "CANDIDATE");
		assertThat(row(old)).containsEntry("status", "CONFIRMED");
		assertThat(choose(member, offered(member, Agent.LAW, "거둔 뒤에 다시", old), Choice.SHARE, old).status()).isEqualTo("CANDIDATE");
	}

	/** 다른 사람의 요청이 기다려도 관리 권한이 있으면 바로 더한다. 남은 요청은 승인할 때 닫히기만 한다. */
	@Test void aManagerSharesWhileAnotherRequestWaits() {
		UUID old = savedAt(finance, Agent.FIN, LIMIT_300);
		UUID waiting = choose(member, offered(member, Agent.LAW, LIMIT_500, old), Choice.SHARE, old).id();

		assertThat(choose(manager, offered(manager, Agent.LAW, LIMIT_500, old), Choice.SHARE, old)).isNull();
		assertThat(agents(old)).containsExactly("fin", "law");

		service.confirm(tenant, waiting, UUID.randomUUID(), manager, ThreadMemoryService.Approval.AS_IS);
		assertThat(row(waiting)).containsEntry("status", "REPLACED");
		assertThat(agents(old)).containsExactly("fin", "law");
		assertThat(audits(old)).extracting(audit -> audit.get("evt_kind")).containsExactly("CREATED", "AGENTS_CHANGED");
	}

	/** 둘이 함께 쓸 문장이면 일부만 쓰는 기억은 아직 함께 쓰는 것이 아니다. 요청에는 빠진 전문가만 담는다. */
	@Test void sharingForTwoExpertsAddsTheMissingOne() {
		UUID old = savedAt(finance, Agent.FIN, LIMIT_300);
		UUID asked = offered(member, List.of("fin", "law"), LIMIT_500, old);
		assertThat(choices(asked, member)).singleElement().satisfies(choice -> {
			assertThat(choice.marks()).containsExactly("fin", "law");
			assertThat(choice.memories()).singleElement().satisfies(memory -> assertThat(memory.together()).containsExactly("fin", "law"));
		});
		assertThat(choose(member, asked, Choice.SHARE, old)).extracting(MemoryView::status, MemoryView::agents).containsExactly("CANDIDATE", List.of("law"));
		refused("MEMORY_SHARE_WAITING", () -> choose(member, offered(member, List.of("fin", "law"), LIMIT_500, old), Choice.SHARE, old));
		// 기다리는 요청이 일부만 담았으면 나머지까지 새로 부탁할 수 있다.
		assertThat(choose(member, offered(member, List.of("sol", "law"), LIMIT_500, old), Choice.SHARE, old).agents()).containsExactly("sol", "law");

		UUID direct = offered(manager, List.of("fin", "law"), LIMIT_500, old);
		assertThat(choose(manager, direct, Choice.SHARE, old)).isNull();
		assertThat(agents(old)).containsExactly("fin", "law");
		assertThat(choices(direct, manager)).singleElement().satisfies(choice -> assertThat(choice.shared()).isTrue());
		change(manager, old, Set.of("fin", "law"), Set.of("fin"));
		assertThat(choices(direct, manager)).as("한 명이 빠지면 함께 쓰는 것이 아니다").isEmpty();
	}

	@Test void keepingSeparatelyWorksWhenOnlyOneOfTwoHasTheSentence() {
		UUID old = savedAt(finance, Agent.SOL, LIMIT_300);
		savedAt(finance, Agent.FIN, LIMIT_500);
		UUID answer = offered(manager, List.of("fin", "law"), LIMIT_500, old);
		assertThat(choices(answer, manager)).hasSize(1);

		assertThat(choose(manager, answer, Choice.KEEP, null).agents()).containsExactly("fin", "law");

		UUID again = offered(manager, List.of("fin", "law"), LIMIT_500, old);
		assertThat(choices(again, manager)).as("이제 둘 다 쓴다").isEmpty();
		conflict(() -> choose(manager, again, Choice.KEEP, null));
	}

	/** 그 전문가나 공통이 이미 쓰는 문장이면 고를 것이 없다. 카드를 내면 따로 남기기와 바꾸기가 늘 거절된다. */
	@Test void aSentenceTheExpertAlreadyUsesOffersNoChoice() {
		UUID own = savedAt(finance, Agent.LAW, LIMIT_500);
		UUID others = savedAt(finance, Agent.FIN, LIMIT_300);
		when(searcher.similar(any(), any(), eq(LIMIT_500))).thenAnswer(call -> List.copyOf(call.<Collection<UUID>>getArgument(1)));

		assertThat(save(manager, Agent.LAW, LIMIT_500).similar()).extracting(ThreadMemoryService.Similar::id, ThreadMemoryService.Similar::hidden)
				.containsExactly(tuple(own, false));
		assertThat(service.save(command(manager, Agent.LAW, LIMIT_500, true, null, null, false)).similar())
				.as("모두가 쓰게 해 달라는 부탁은 LAW만 쓰는 것으로 끝나지 않는다").extracting(ThreadMemoryService.Similar::id).containsExactly(own, others);

		service.cancel(room, own, UUID.randomUUID(), manager, "CONFIRMED");
		UUID asked = service.save(command(member, null, LIMIT_500, false, null, null, true)).saved().id();
		assertThat(save(member, Agent.LAW, LIMIT_500)).as("공통으로 부탁해 둔 문장은 하나 더 남기지 않는다").satisfies(outcome -> {
			assertThat(outcome.saved()).isNull();
			assertThat(outcome.similar()).extracting(ThreadMemoryService.Similar::id, ThreadMemoryService.Similar::waiting).containsExactly(tuple(asked, true));
		});
	}

	/** 다른 사람이 공통으로 부탁해 둔 문장이라도 바로 확정할 수 있는 저장은 막지 않는다. 승인을 거칠 저장이면 이미 기다린다고 알린다. */
	@Test void aWaitingCommonRequestDoesNotBlockADirectSave() {
		UUID asked = service.save(command(member, null, LIMIT_500, false, null, null, true)).saved().id();
		SeenGrade secret = SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.SECRET));
		for (var waits : List.of(save(member, Agent.LAW, LIMIT_500), save(manager, LIMIT_500, null, secret))) {
			assertThat(waits.saved()).isNull();
			assertThat(waits.similar()).extracting(ThreadMemoryService.Similar::id, ThreadMemoryService.Similar::waiting).containsExactly(tuple(asked, true));
		}
		assertThat(save(manager, Agent.LAW, LIMIT_500).saved()).extracting(MemoryView::status, MemoryView::agents).containsExactly("CONFIRMED", List.of("law"));
	}

	/** 다른 전문가의 비슷한 기억이 있으면 바로 저장하지 않고 고르게 한다. 그 카드는 새로고침해도 남고, 고르면 된다. */
	@Test void aWaitingCommonRequestStillLetsAManagerChoose() {
		UUID others = savedAt(finance, Agent.FIN, LIMIT_300);
		service.save(command(member, null, LIMIT_500, false, null, null, true));
		when(searcher.similar(any(), any(), eq(LIMIT_500))).thenAnswer(call -> List.copyOf(call.<Collection<UUID>>getArgument(1)));

		assertThat(save(manager, Agent.LAW, LIMIT_500)).satisfies(outcome -> {
			assertThat(outcome.saved()).isNull();
			assertThat(outcome.similar()).extracting(ThreadMemoryService.Similar::id, ThreadMemoryService.Similar::hidden).containsExactly(tuple(others, true));
		});
		UUID byMember = offered(member, Agent.LAW, LIMIT_500, others);
		UUID secret = stored(answering(manager, Agent.LAW, LIMIT_500, others), "{\"grade\":\"SECRET\",\"docs\":{}}");
		for (UUID waits : List.of(byMember, secret)) assertThat(choices(waits, manager)).isEmpty();
		conflict(() -> choose(member, byMember, Choice.KEEP, null));
		conflict(() -> choose(manager, secret, Choice.KEEP, null));

		UUID answer = offered(manager, Agent.LAW, LIMIT_500, others);
		assertThat(choices(answer, manager)).singleElement().satisfies(choice -> assertThat(choice.choosable()).isTrue());
		assertThat(choose(manager, answer, Choice.KEEP, null)).extracting(MemoryView::status, MemoryView::agents).containsExactly("CONFIRMED", List.of("law"));
	}

	/** 방마다 물음을 하나로 기억하지만, 고른 카드와 상관없는 물음은 답을 기다린다. */
	@Test void choosingLeavesTheOtherQuestionsOfTheRoom() {
		UUID old = savedAt(finance, Agent.FIN, LIMIT_300);
		UUID other = UUID.randomUUID();
		service.ask(room, Map.of(old, LIMIT_300, other, "출장비는 월말에 정산한다"));
		UUID answer = offered(manager, Agent.LAW, LIMIT_500, old);
		for (int sent = 0; sent < 2; sent++) choose(manager, answer, Choice.SHARE, old);
		assertThat(service.asked(room)).isTrue();
		assertThat(service.takeAsked(room)).containsOnlyKeys(other);
	}

	/** 시작일이 다르면 함께 쓰는 것이 말한 것과 다를 수 있어 보인다. 이미 시작한 기억은 알릴 것이 없다. */
	@Test void aChoiceShowsWhenTheMemoryStarts() {
		LocalDate march = LocalDate.of(2099, 3, 1);
		UUID later = service.save(command(manager, Agent.FIN, LIMIT_300, false, march, null, true)).saved().id();
		UUID started = savedAt(finance, Agent.FIN, "품의 기준은 400만 원이다");
		assertThat(choices(offered(manager, Agent.LAW, LIMIT_500, later, started), manager)).singleElement().satisfies(choice -> {
			assertThat(choice.startsOn()).isEqualTo(LocalDate.of(2026, 7, 1));
			assertThat(choice.memories()).extracting(MemoryChoiceView.Memory::startsOn).containsExactly(march, null);
		});
		assertThat(save(manager, Agent.LAW, LIMIT_300).similar()).extracting(ThreadMemoryService.Similar::startsOn).containsExactly(march);
	}

	/** 골라 저장한 기억을 관리자가 고쳐 승인하면 답변 아래에서 빠진다. 그래도 저장한 것이 없다고 하지 않는다. */
	@Test void aChosenMemoryEditedOnApprovalDoesNotReadAsNothingSaved() {
		UUID old = savedAt(finance, Agent.FIN, LIMIT_300);
		UUID answer = offered(member, Agent.LAW, LIMIT_500, old);
		UUID kept = choose(member, answer, Choice.KEEP, null).id();
		service.confirm(tenant, kept, UUID.randomUUID(), manager, new ThreadMemoryService.Approval("품의 기준은 600만 원이다", null, false, null));

		var item = history.listMessagesForParticipant(room, null, true, member.subject()).collectList().block().stream()
				.filter(each -> each.id().equals(answer)).findFirst().orElseThrow();
		assertThat(item.memories()).isEmpty();
		assertThat(item.memoryChoices()).isEmpty();
		assertThat(item.nothingSaved()).isFalse();
	}

	/** 화면에서 고른 기억은 부른 전문가가 쓰지 않던 것이어도 바뀐다. 말로 물은 적이 없어도 된다. */
	@Test void choosingReplaceLetsBothExpertsUseTheNewSentence() {
		UUID old = savedAt(finance, Agent.FIN, LIMIT_300);
		MemoryView next = choose(manager, offered(manager, Agent.LAW, LIMIT_500, old), Choice.REPLACE, old);

		assertThat(next).extracting(MemoryView::status, MemoryView::agents, MemoryView::fact, MemoryView::share)
				.containsExactly("CONFIRMED", List.of("fin", "law"), LIMIT_500, false);
		assertThat(row(old)).containsEntry("status", "REPLACED");

		UUID answer = offered(member, Agent.SOL, LIMIT_300, next.id());
		MemoryView waiting = choose(member, answer, Choice.REPLACE, next.id());
		assertThat(waiting).extracting(MemoryView::status, MemoryView::agents).containsExactly("CANDIDATE", List.of("sol"));
		assertThat(choose(member, answer, Choice.REPLACE, next.id())).isEqualTo(waiting);
	}

	@Test void choosingKeepSavesAnotherMemory() {
		UUID old = savedAt(finance, Agent.FIN, LIMIT_300);
		UUID answer = offered(manager, Agent.LAW, LIMIT_500, old);
		MemoryView kept = choose(manager, answer, Choice.KEEP, null);

		assertThat(kept).extracting(MemoryView::status, MemoryView::agents, MemoryView::fact).containsExactly("CONFIRMED", List.of("law"), LIMIT_500);
		assertThat(time(kept.id(), "vld_from")).as("말한 시작일을 지킨다").isEqualTo(Instant.parse("2026-06-30T15:00:00Z"));
		assertThat(choose(manager, answer, Choice.KEEP, null)).isEqualTo(kept);
		assertThat(row(old)).containsEntry("status", "CONFIRMED");
		assertThat(agents(old)).containsExactly("fin");
		assertThat(choices(answer, manager)).isEmpty();
	}

	/** 카드가 뜬 뒤 말로 저장했으면 남은 단추가 같은 문장을 하나 더 만들지 않는다. */
	@Test void choosingKeepAfterSayingKeepIsRefused() {
		UUID old = savedAt(finance, Agent.FIN, LIMIT_300);
		UUID answer = offered(manager, Agent.LAW, LIMIT_500, old);
		service.save(command(manager, Agent.LAW, LIMIT_500, false, null, null, true));

		conflict(() -> choose(manager, answer, Choice.KEEP, null));
		conflict(() -> choose(manager, answer, Choice.REPLACE, old));
		assertThat(memories()).isEqualTo(2);
		assertThat(choices(answer, manager)).as("새로고침하면 고를 것이 없다").isEmpty();
	}

	/** 보고 있는 사이 있던 기억이 옮겨졌거나 끝났으면 이 방의 결정으로 바꾸지 않는다. 문장이 같으면 바꿀 것이 없다. */
	@Test void sharingAMemoryThatMovedAwayIsRefused() {
		UUID moved = savedAt(finance, Agent.FIN, LIMIT_300);
		UUID ended = savedAt(finance, Agent.FIN, "품의 기준은 400만 원이다");
		UUID answer = offered(manager, Agent.LAW, LIMIT_500, moved, ended);
		service.move(tenant, moved, UUID.randomUUID(), manager, finance, node("다른 팀"));
		service.cancel(room, ended, UUID.randomUUID(), manager, "CONFIRMED");

		for (UUID memory : List.of(moved, ended)) for (Choice choice : List.of(Choice.SHARE, Choice.REPLACE)) conflict(() -> choose(manager, answer, choice, memory));
		assertThat(agents(moved)).containsExactly("fin");
		assertThat(choices(answer, manager)).isEmpty();

		UUID same = savedAt(finance, Agent.FIN, LIMIT_500);
		conflict(() -> choose(manager, offered(manager, Agent.LAW, LIMIT_500, same), Choice.REPLACE, same));
		conflict(() -> choose(manager, offered(manager, Agent.FIN, LIMIT_300, same), Choice.SHARE, same));
	}

	@Test void onlyTheAskerChoosesAndOnlyAmongTheOffered() {
		UUID old = savedAt(finance, Agent.FIN, LIMIT_300);
		UUID other = savedAt(finance, Agent.FIN, "출장비는 월말에 정산한다");
		UUID answer = offered(member, Agent.LAW, LIMIT_500, old);

		status(HttpStatus.FORBIDDEN, () -> choose(manager, answer, Choice.SHARE, old));
		status(HttpStatus.NOT_FOUND, () -> choose(actor(), answer, Choice.SHARE, old));
		for (UUID target : new UUID[] { other, UUID.randomUUID(), null }) for (Choice choice : List.of(Choice.SHARE, Choice.REPLACE))
			status(HttpStatus.NOT_FOUND, () -> choose(member, answer, choice, target));
		status(HttpStatus.NOT_FOUND, () -> choose(member, answer, Choice.KEEP, old));
		status(HttpStatus.NOT_FOUND, () -> service.choose(room, answer, 2, Choice.SHARE, old, member));
		status(HttpStatus.NOT_FOUND, () -> choose(member, UUID.randomUUID(), Choice.SHARE, old));
		UUID elsewhere = room(finance);
		status(HttpStatus.NOT_FOUND, () -> service.choose(elsewhere, answer, 1, Choice.SHARE, old, member));
		assertThat(memories()).isEqualTo(2);
		assertThat(choices(answer, manager)).extracting(MemoryChoiceView::choosable).containsExactly(false);
		assertThat(choices(answer, null)).extracting(MemoryChoiceView::choosable).containsExactly(false);
	}

	/** 끝 프레임은 답변을 저장하기 전에 나간다. 그사이 누르면 화면이 다시 보낼 수 있게 따로 알린다. */
	@Test void choosingBeforeTheAnswerIsStoredIsRefused() {
		UUID old = savedAt(finance, Agent.FIN, LIMIT_300);
		UUID answer = answering(manager, Agent.LAW, LIMIT_500, old);
		refused("MEMORY_ANSWER_PENDING", () -> choose(manager, answer, Choice.SHARE, old));
		assertThat(agents(old)).containsExactly("fin");
	}

	/** 새 문장은 답변의 등급을 물려받는다. 남긴 등급이 없으면 기밀로 다룬다. 있던 기억을 함께 쓰는 것은 새 문장이 아니라 바로 된다. */
	@Test void aChoiceUnderASecretAnswerWaitsForApproval() {
		UUID old = savedAt(finance, Agent.FIN, LIMIT_300);
		for (String grade : new String[] { "{\"grade\":\"SECRET\",\"docs\":{}}", null }) {
			UUID answer = stored(answering(manager, Agent.LAW, "문장 " + grade, old), grade);
			assertThat(choose(manager, answer, Choice.KEEP, null)).extracting(MemoryView::status, MemoryView::secret).containsExactly("CANDIDATE", true);
		}
		UUID answer = stored(answering(manager, Agent.LAW, LIMIT_500, old), null);
		assertThat(choose(manager, answer, Choice.SHARE, old)).isNull();
		assertThat(agents(old)).containsExactly("fin", "law");
	}

	@Test void aClosedWorkspaceTakesNoChoice() {
		UUID old = savedAt(finance, Agent.FIN, LIMIT_300);
		UUID answer = offered(manager, Agent.LAW, LIMIT_500, old);
		jdbc.update("update knw_mem set status = 'CANCELLED' where id = ?", old);
		jdbc.update("update thr set wrk_node_id = ? where id = ?", common, room);
		refused("MEMORY_NODE_NOT_ATTACHABLE", () -> choose(manager, answer, Choice.KEEP, null));
	}

	/** 문장이 똑같으면 함께 쓴 뒤 그 문장을 이미 쓰는 것이 된다. 그래도 고른 결과가 남아야 "저장한 기억은 없어요"로 바뀌지 않는다. */
	@Test void sharingTheSameSentenceStillSaysSoAfterReload() {
		UUID old = savedAt(finance, Agent.FIN, LIMIT_500);
		UUID answer = offered(manager, Agent.LAW, LIMIT_500, old);
		choose(manager, answer, Choice.SHARE, old);

		var item = history.listMessagesForParticipant(room, null, true, manager.subject()).collectList().block().stream()
				.filter(each -> each.id().equals(answer)).findFirst().orElseThrow();
		assertThat(item.memoryChoices()).singleElement().satisfies(choice -> assertThat(choice.shared()).isTrue());
	}

	/** 함께 쓰는 중인지는 그 기억의 지금 상태로 정한다. */
	@Test void anEndedOrUndoneShareNoLongerSaysItIsShared() {
		List<Consumer<UUID>> endings = List.of(old -> service.cancel(room, old, UUID.randomUUID(), manager, "CONFIRMED"),
				old -> replace(manager, "대체한 문장 " + old, old.toString()),
				old -> service.changeAgents(tenant, old, UUID.randomUUID(), manager, Set.of("fin", "law"), Set.of("fin")));
		for (Consumer<UUID> ending : endings) {
			UUID old = savedAt(finance, Agent.FIN, LIMIT_300 + UUID.randomUUID());
			UUID direct = offered(manager, Agent.LAW, LIMIT_500, old);
			UUID asked = offered(member, Agent.LAW, LIMIT_500, old);
			UUID request = choose(member, asked, Choice.SHARE, old).id();
			service.confirm(tenant, request, UUID.randomUUID(), manager, ThreadMemoryService.Approval.AS_IS);
			service.changeAgents(tenant, old, UUID.randomUUID(), manager, Set.of("fin", "law"), Set.of("fin"));
			choose(manager, direct, Choice.SHARE, old);
			assertThat(service.byAnswer(List.of(asked), member.subject()).get(asked)).singleElement().satisfies(shared -> {
				assertThat(shared.status()).isEqualTo("CONFIRMED");
				assertThat(shared.share()).isTrue();
				assertThat(shared.cancellable()).as("승인된 뒤에는 관리자가 바꾼다").isFalse();
			});
			assertThat(service.inRoom(room, member).requests()).extracting(RoomMemoriesView.Request::id, RoomMemoriesView.Request::status)
					.containsExactly(tuple(request, "CONFIRMED"));

			ending.accept(old);

			assertThat(service.byAnswer(List.of(asked), member.subject()).get(asked)).extracting(MemoryView::status).containsExactly("CANCELLED");
			assertThat(choices(direct, manager)).isEmpty();
			assertThat(service.inRoom(room, member).requests()).isEmpty();
		}
	}

	// ------------------------------------------------------------------ 답변에 쓰기

	/** 방의 노드와 그 위 노드의 기억만 쓴다. 아래·다른 가지·다른 회사의 것은 색인에 묻지도 않는다. */
	@Test void onlyMemoriesOnThePathToTheRootReachARoom() {
		WorkspaceNode division = child(root, "본부");
		WorkspaceNode team = child(division, "팀");
		WorkspaceNode part = child(team, "파트");
		UUID onTeam = savedAt(team.getId(), Agent.FIN, "팀 사실");
		UUID onDivision = savedAt(division.getId(), Agent.FIN, "본부 사실");
		savedAt(part.getId(), Agent.FIN, "파트 사실");
		savedAt(finance, Agent.FIN, "다른 가지 사실");
		WorkspaceNode home = root;
		UUID mine = tenant;
		tenant = tenants.saveAndFlush(new Tenant("t-" + UUID.randomUUID(), "다른 회사", TenantStatus.ACTIVE)).getId();
		root = nodes.saveAndFlush(WorkspaceNode.root(tenant, "다른 회사"));
		savedAt(node("팀"), Agent.FIN, "다른 회사 사실");
		root = home;
		tenant = mine;
		room = room(team.getId());

		assertThat(candidates(Agent.FIN)).containsExactlyInAnyOrder(onTeam, onDivision);
		verify(searcher).relevant(eq(mine), any(), eq("품의 기준 알려줘"));
	}

	@Test void anExpertUsesItsOwnAndCommonMemoriesAndPlainAiOnlyCommon() {
		UUID fin = savedAt(finance, Agent.FIN, "재무 사실");
		UUID law = savedAt(finance, Agent.LAW, "법률 사실");
		UUID common = savedAt(finance, null, "공통 사실");

		assertThat(candidates(Agent.FIN)).containsExactlyInAnyOrder(fin, common);
		assertThat(candidates(Agent.LAW)).containsExactlyInAnyOrder(law, common);
		assertThat(candidates(null)).containsExactly(common);
	}

	/** 후보·취소·대체·만료, 유효 기간이 끝난 것, 아직 색인되지 않은 것은 쓰지 않는다. 쓸 것이 없으면 색인을 부르지 않는다. */
	@Test void onlyLiveIndexedMemoriesAreUsed() {
		assertThat(recall(Agent.FIN)).isEqualTo(MemoryRecall.NONE);
		indexed(save(member, Agent.FIN, "후보").saved().id());
		UUID expired = indexed(save(member, Agent.FIN, "만료").saved().id());
		jdbc.update("update knw_mem set status = 'EXPIRED' where id = ?", expired);
		service.cancel(room, savedAt(finance, Agent.FIN, "취소"), UUID.randomUUID(), manager, "CONFIRMED");
		UUID old = savedAt(finance, Agent.FIN, LIMIT_300);
		UUID next = indexed(replace(manager, LIMIT_500, old.toString()).saved().id());
		service.cancel(room, next, UUID.randomUUID(), manager, "CONFIRMED");
		assertThat(row(old)).containsEntry("status", "CONFIRMED");
		next = indexed(replace(manager, LIMIT_500, old.toString()).saved().id());
		jdbc.update("update knw_mem set vld_unt = now() - interval '1 second' where id = ?", savedAt(finance, Agent.FIN, "기간 끝"));
		save(manager, Agent.FIN, "막 저장한 것");

		assertThat(candidates(Agent.FIN)).containsExactly(next);

		jdbc.update("update knw_mem set status = 'CANCELLED' where tnn_id = ?", tenant);
		reset(searcher);
		when(searcher.model()).thenReturn("model");
		when(searcher.configured()).thenReturn(true);
		assertThat(recall(Agent.FIN)).isEqualTo(MemoryRecall.NONE);
		verify(searcher, never()).relevant(any(), any(), any());
	}

	/** 앞날부터 바뀌는 대체는 그날까지 이전 값과 "적용 예정" 새 값을 함께 쓰고, 그날부터 새 값만 쓴다. */
	@Test void theOldMemoryIsUsedUntilItsReplacementStarts() {
		LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
		UUID old = savedAt(finance, Agent.FIN, LIMIT_300);
		UUID next = replacedFrom(today.plusMonths(1), LIMIT_500, old);
		when(searcher.configured()).thenReturn(true);
		when(searcher.relevant(any(), any(), any())).thenReturn(List.of(new MemorySearcher.Relevant(old, 0.8), new MemorySearcher.Relevant(next, 0.7)));
		assertThat(recall(Agent.FIN).memories()).extracting(MemoryRecall.Memory::fact, MemoryRecall.Memory::startsOn)
				.containsExactly(tuple(LIMIT_300, null), tuple(LIMIT_500, today.plusMonths(1)));

		jdbc.update("update knw_mem set vld_unt = now() where id = ?", old);
		jdbc.update("update knw_mem set vld_from = now() where id = ?", next);

		assertThat(candidates(Agent.FIN)).containsExactly(next);
		assertThat(recall(Agent.FIN).missed()).isFalse();
	}

	/** 적용 예정이던 것이 시작하기 전에 다시 대체되면 그것은 쓰지 않는다. 맨 처음 값은 뒤를 이은 것이 시작할 때까지만 쓴다. */
	@Test void aReplacedReplacementDoesNotKeepOutdatedMemories() {
		LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
		UUID first = savedAt(finance, Agent.FIN, LIMIT_300);
		UUID second = replacedFrom(today.plusMonths(2), LIMIT_500, first);
		UUID third = replacedFrom(today.plusMonths(1), "품의 기준은 700만 원이다", second);
		assertThat(candidates(Agent.FIN)).containsExactlyInAnyOrder(first, third);

		jdbc.update("update knw_mem set vld_from = now() where id = ?", third);
		assertThat(candidates(Agent.FIN)).containsExactly(third);

		service.cancel(room, third, UUID.randomUUID(), manager, "CONFIRMED");
		assertThat(candidates(Agent.FIN)).as("취소하면 그 전으로 돌아간다").containsExactlyInAnyOrder(first, second);

		service.cancel(room, second, UUID.randomUUID(), manager, "CONFIRMED");
		assertThat(candidates(Agent.FIN)).containsExactly(first);
		assertThat(time(first, "vld_from")).isBeforeOrEqualTo(Instant.now());
		assertThat(row(first)).containsEntry("status", "CONFIRMED").containsEntry("vld_unt", null);
	}

	/** 유효 종료 전이라도 대체된 기억은 저장·취소·노드 끄기에서는 끝난 것이다. 문장을 지웠으면 답변에도 쓰지 않는다. */
	@Test void aReplacedMemoryIsOverForEverythingButAnswers() {
		UUID old = savedAt(finance, Agent.FIN, LIMIT_300);
		UUID next = replacedFrom(LocalDate.now().plusMonths(1), LIMIT_500, old);

		assertThat(save(manager, Agent.FIN, LIMIT_300).similar()).isEmpty();
		conflict(() -> service.cancel(room, old, UUID.randomUUID(), manager, "CONFIRMED"));
		jdbc.update("update knw_mem set fact = null, salt = null where id = ?", old);
		assertThat(candidates(Agent.FIN)).containsExactly(next);
	}

	/** 문장·노드·저장일은 DB의 값이고 순서와 점수는 검색을 따른다. 색인이 준 범위 밖 id는 버린다. 적용 시작이 앞날이면 그 날짜가 붙는다. */
	@Test void whatTheModelReadsComesFromTheDatabase() {
		LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
		UUID now = savedAt(finance, Agent.FIN, LIMIT_300);
		UUID later = indexed(service.save(command(manager, null, LIMIT_500, false, today.plusMonths(1), null, true)).saved().id());
		when(searcher.configured()).thenReturn(true);
		when(searcher.relevant(any(), any(), any())).thenReturn(List.of(new MemorySearcher.Relevant(later, 0.8),
				new MemorySearcher.Relevant(UUID.randomUUID(), 0.7), new MemorySearcher.Relevant(now, 0)));

		assertThat(recall(Agent.FIN)).isEqualTo(new MemoryRecall(List.of(
				new MemoryRecall.Memory(later, LIMIT_500, List.of("common"), "재무팀", today, today.plusMonths(1), 0.8, Grade.NORMAL),
				new MemoryRecall.Memory(now, LIMIT_300, List.of("fin"), "재무팀", today, null, 0, Grade.NORMAL)), false));
	}

	/** 찾다가 늦거나 실패하거나 방에 들어올 수 없으면 기억 없이 답하고 빠졌다고 남긴다. 늦게 끝난 결과는 버린다. */
	@Test void aSlowOrBrokenSearchIsMissedWithoutHoldingTheAnswer() {
		savedAt(finance, Agent.FIN, LIMIT_500);
		when(searcher.configured()).thenReturn(true);
		when(searcher.relevant(any(), any(), any())).thenThrow(new RagUnavailableException("끊김"));
		assertThat(recall(Agent.FIN)).isEqualTo(MemoryRecall.MISSED);

		reset(searcher);
		when(searcher.model()).thenReturn("model");
		when(searcher.configured()).thenReturn(true);
		when(searcher.relevant(any(), any(), any())).thenAnswer(call -> {
			Thread.sleep(20_000);
			return List.of();
		});
		long started = System.nanoTime();
		assertThat(recall(Agent.FIN)).isEqualTo(MemoryRecall.MISSED);
		assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));

		when(view.canViewBlocking(anyString(), any())).thenReturn(false);
		assertThat(recall(Agent.FIN)).isEqualTo(MemoryRecall.MISSED);
	}

	/** 확정한 지 한참 된 기억이 색인에 없으면 찾은 것은 쓰되 빠졌다고 남긴다. */
	@Test void aMemoryThatNeverReachedTheIndexIsCountedAsMissed() {
		UUID found = savedAt(finance, Agent.FIN, LIMIT_500);
		UUID missing = save(manager, Agent.FIN, "출장비는 월말에 정산한다").saved().id();
		when(searcher.configured()).thenReturn(true);
		when(searcher.relevant(any(), any(), any())).thenReturn(List.of(new MemorySearcher.Relevant(found, 0.9)));
		assertThat(recall(Agent.FIN).missed()).as("막 저장한 것은 곧 색인된다").isFalse();

		jdbc.update("update knw_mem set apv_at = now() - interval '3 minutes' where id = ?", missing);

		assertThat(recall(Agent.FIN)).satisfies(recall -> {
			assertThat(recall.missed()).isTrue();
			assertThat(recall.memories()).extracting(MemoryRecall.Memory::id).containsExactly(found);
		});
	}

	@Test void aDeploymentWithoutSearchNeverLooks() {
		savedAt(finance, Agent.FIN, LIMIT_500);
		assertThat(recall(Agent.FIN)).isEqualTo(MemoryRecall.NONE);
		verify(searcher, never()).relevant(any(), any(), any());
	}

	/** 쓰인 기록은 답변과 함께 남거나 함께 남지 않는다. 방이 지워져도 남는다. 새로고침한 이력의 근거는 저장한 그대로다. */
	@Test void theUsageIsWrittenWithTheAnswerAndOutlivesTheRoom() {
		UUID memory = savedAt(finance, Agent.FIN, LIMIT_500);
		UUID answer = answered(room, 1, memory);

		assertThat(used(memory)).containsExactly(answer);
		assertThat(history.listMessagesForParticipant(room, null, true, member.subject()).collectList().block()).singleElement()
				.satisfies(item -> assertThat(item.citations()).containsExactly(cited(memory)));

		UUID pending = pending(room, 2);
		assertThatThrownBy(() -> messages.completeBlocking(pending, "답", null, null, null, List.of(memory, memory)))
				.isInstanceOf(DataAccessException.class);
		assertThat(used(memory)).containsExactly(answer);
		assertThat(jdbc.queryForObject("select status from msg where id = ?", String.class, pending)).isEqualTo("PENDING");

		jdbc.update("delete from thr where id = ?", room);
		assertThat(used(memory)).containsExactly(answer);
		messages.completeBlocking(UUID.randomUUID(), "답", null, null, null, List.of(memory));
		assertThat(used(memory)).as("없는 답변").containsExactly(answer);
	}

	/** 이력의 근거에는 그 기억이 지금 쓰이지 않는지만 얹는다(#625). 저장한 근거는 그대로고, 되살리면 표시도 사라진다. */
	@Test void anAnswerSaysWhenItsMemoryIsNoLongerUsed() {
		UUID memory = savedAt(finance, Agent.FIN, LIMIT_500);
		UUID answer = answered(room, 1, memory);
		message(2, "AGENT", null);
		String stored = jdbc.queryForObject("select src_json::text from msg where id = ?", String.class, answer);
		assertThat(citedIn(answer, null)).containsExactly(cited(memory));

		UUID next = replacedFrom(null, "품의 기준은 700만 원이다", memory);

		assertThat(citedIn(answer, null)).containsExactly(cited(memory).asChanged());
		assertThat(citedIn(answer, 2L)).as("위로 더 볼 때").containsExactly(cited(memory).asChanged());
		assertThat(jdbc.queryForObject("select src_json::text from msg where id = ?", String.class, answer)).isEqualTo(stored);

		service.cancel(room, next, UUID.randomUUID(), manager, "CONFIRMED");
		assertThat(citedIn(answer, null)).as("되살림").containsExactly(cited(memory));
	}

	/** 새 문장, 바꾼 사람, 이유, 무엇이 일어났는지는 화면으로 가지 않는다. */
	@Test void theMarkTellsNothingAboutWhatChanged() {
		UUID memory = savedAt(finance, Agent.FIN, LIMIT_500);
		UUID answer = answered(room, 1, memory);
		service.object(room, memory, UUID.randomUUID(), member, "결산과 다름", null);
		UUID next = replacedFrom(null, "품의 기준은 700만 원이다", memory);

		String sent = new ObjectMapper().writeValueAsString(inHistory(answer, null));

		assertThat(sent).contains("\"changed\":true", LIMIT_500).doesNotContain("700만", next.toString(), manager.subject(), manager.userId().toString(),
				member.subject(), "결산과 다름", "REPLACED");
	}

	/** 기억의 상태를 읽지 못해도 이력은 열린다. 일부만 읽었으면 표시를 모두 비운다. */
	@Test void unreadableMemoryStatesLeaveNoMark() {
		UUID ended = savedAt(finance, Agent.FIN, LIMIT_300);
		replacedFrom(null, LIMIT_500, ended);
		UUID kept = savedAt(finance, Agent.FIN, "출장비는 월말에 정산한다");
		replacedFrom(LocalDate.now().plusMonths(1), "출장비는 바로 정산한다", kept);
		ThreadMemoryService first = reading(new JdbcTemplate(jdbc.getDataSource()) {
			@Override public void query(String sql, RowCallbackHandler rows, Object... args) {
				throw new DataAccessResourceFailureException("끊김");
			}
		});
		ThreadMemoryService second = reading(new JdbcTemplate(jdbc.getDataSource()) {
			@Override public <T> List<T> queryForList(String sql, Class<T> type, Object... args) {
				throw new DataAccessResourceFailureException("끊김");
			}
		});

		assertThat(service.ended(List.of(ended, kept))).containsExactly(ended);
		assertThat(first.ended(List.of(ended, kept))).isEmpty();
		assertThat(second.ended(List.of(ended, kept))).isEmpty();
		assertThat(second.ended(List.of(ended))).as("종료가 앞날인 대체가 없으면 뒤를 이은 기억을 찾지 않는다").containsExactly(ended);
		JdbcTemplate untouched = mock(JdbcTemplate.class);
		assertThat(reading(untouched).ended(List.of())).isEmpty();
		verifyNoInteractions(untouched);
	}

	/** 기억이 나온 방은 보는 사람이 그 방을 볼 수 있을 때만 제목이 나간다. 지워졌으면 지워졌다고 한다. */
	@Test void theOriginRoomIsNamedOnlyForThoseWhoCanSeeIt() {
		UUID origin = room;
		UUID memory = savedAt(finance, Agent.FIN, LIMIT_500);
		room = room(finance);
		answered(room, 1, memory);
		CurrentActor outsider = join(actor());

		assertThat(service.origin(room, memory, member))
				.isEqualTo(new ThreadMemoryService.Origin(manager.subject(), MemorySource.RoomState.VISIBLE, origin, "방"));
		assertThat(service.origin(room, memory, outsider))
				.isEqualTo(new ThreadMemoryService.Origin(manager.subject(), MemorySource.RoomState.HIDDEN, null, null));
		jdbc.update("delete from thr where id = ?", origin);
		assertThat(service.origin(room, memory, outsider))
				.isEqualTo(new ThreadMemoryService.Origin(manager.subject(), MemorySource.RoomState.DELETED, null, null));
	}

	/** 지금 보는 방의 답변에 쓰였거나 쓰일 수 있는 기억만 알려준다. 끝난 기억은 쓰인 방에서만 묻는다. 방에 들어올 수 없는 사람에게는 없는 것과 같다. */
	@Test void onlyMemoriesCitedOrUsableInTheViewedRoomAreExplained() {
		UUID memory = savedAt(finance, Agent.FIN, LIMIT_500);
		UUID origin = room;
		UUID citing = room(finance);
		answered(citing, 1, memory);

		status(HttpStatus.NOT_FOUND, () -> service.origin(room(node("다른 팀")), memory, manager));
		status(HttpStatus.NOT_FOUND, () -> service.origin(citing, UUID.randomUUID(), manager));
		status(HttpStatus.NOT_FOUND, () -> service.origin(citing, memory, actor()));
		assertThat(service.origin(origin, memory, manager).roomState()).as("방 기억 목록에서").isEqualTo(MemorySource.RoomState.VISIBLE);

		service.cancel(origin, memory, UUID.randomUUID(), manager, "CONFIRMED");
		status(HttpStatus.NOT_FOUND, () -> service.origin(origin, memory, manager));
		assertThat(service.origin(citing, memory, manager).roomState()).isEqualTo(MemorySource.RoomState.VISIBLE);
	}

	// ------------------------------------------------------------------ 겹친 요청

	@Test void theSameRequestTwiceAtOnceSavesOneAndADifferentSentenceConflicts() throws Exception {
		var command = command(manager, Agent.FIN, LIMIT_500, false, null, null, false);
		List<Object> results = together(() -> service.save(command), () -> service.save(command));

		assertThat(results).allSatisfy(result -> assertThat(result).isInstanceOf(ThreadMemoryService.Outcome.class));
		assertThat(results).extracting(result -> ((ThreadMemoryService.Outcome) result).saved().id()).containsOnly(
				jdbc.queryForObject("select id from knw_mem where tnn_id = ?", UUID.class, tenant));
		assertThatThrownBy(() -> service.save(new ThreadMemoryService.Save(command.thread(), command.actor(), command.key(), command.originMsg(),
				command.answerMsg(), command.called(), List.of("fin"), LIMIT_300, null, null, false, id -> true, () -> false, SeenGrade.NONE, null))).isInstanceOf(KnowledgeRequestConflictException.class);
	}

	/** 서로 다른 답변이 같은 문장을 동시에 저장해도 둘째는 비슷한 기억으로 걸린다. */
	@Test void theSameSentenceFromTwoAnswersAtOnceSavesOne() throws Exception {
		together(() -> save(manager, Agent.FIN, LIMIT_500), () -> save(manager, Agent.FIN, LIMIT_500));
		assertThat(memories()).isEqualTo(1);
	}

	/** 두 번 누르거나 두 탭에서 눌러도 하나만 되고, 둘 다 같은 답을 받는다. */
	@Test void choosingShareTwiceAtOnceLeavesOneRequest() throws Exception {
		for (CurrentActor asker : List.of(manager, member)) {
			UUID old = savedAt(finance, Agent.FIN, "기준 " + asker.subject());
			UUID answer = offered(asker, Agent.LAW, LIMIT_500, old);
			List<Object> results = together(() -> choose(asker, answer, Choice.SHARE, old), () -> choose(asker, answer, Choice.SHARE, old));

			assertThat(results).noneMatch(Throwable.class::isInstance);
			assertThat(results.get(0)).isEqualTo(results.get(1));
			assertThat(results.get(0) == null).as("관리 권한이 있으면 바로 된다").isEqualTo(asker.equals(manager));
			assertThat(jdbc.queryForObject("select count(*) from knw_mem where prv_id = ?", Integer.class, old)).isEqualTo(asker.equals(manager) ? 0 : 1);
			assertThat(audits(old)).hasSize(asker.equals(manager) ? 2 : 1);
		}
	}

	@Test void twoReplacementsOfTheSameMemoryAtOnceLetOneWin() throws Exception {
		UUID old = save(manager, Agent.FIN, LIMIT_300).saved().id();
		List<Object> results = together(() -> replace(manager, LIMIT_500, old.toString()),
				() -> replace(manager, "품의 기준은 700만 원이다", old.toString()));

		assertThat(results).filteredOn(ThreadMemoryService.Outcome.class::isInstance).hasSize(1);
		assertThat(results).filteredOn(ThreadMemoryService.Refused.class::isInstance).hasSize(1);
		assertThat(jdbc.queryForObject("select count(*) from knw_mem where prv_id = ?", Integer.class, old)).isEqualTo(1);
	}

	/** 방부터 지우면 기억을 취소할 길이 없어진다. 방이 남아 있을 때 기억이 있다고 먼저 알린다. */
	@Test void deactivationTellsAboutMemoriesBeforeRooms() {
		save(manager, Agent.FIN, LIMIT_500);
		assertThatThrownBy(() -> workspaces.deactivateSubtree(
				new WorkspaceManagementService.Actor(manager.userId(), manager.subject(), List.of("USER"), "req-" + UUID.randomUUID()), finance))
				.isInstanceOfSatisfying(RbacStateConflictException.class, refused -> assertThat(refused.getCode()).isEqualTo("WORKSPACE_HAS_KNOWLEDGE"));
	}

	/** 방이 붙은 노드는 원래 끌 수 없어, 방이 지워진 뒤의 확정과 겹치게 한다. */
	@Test void deactivationWaitsForAConfirmationInProgressAndIsThenRefused() throws Exception {
		UUID candidate = save(member, Agent.FIN, LIMIT_500).saved().id();
		jdbc.update("delete from thr where id = ?", room);
		try (Connection held = connect()) {
			// 기록의 사슬 끝을 잡아 두면 확정이 상태를 바꾼 뒤 커밋 직전에 멈춘다.
			execute(held, "select 1 from knw_adt_tail where tnn_id = '" + tenant + "' for update");
			var confirming = threads.submit(() -> service.confirm(tenant, candidate, UUID.randomUUID(), manager, ThreadMemoryService.Approval.AS_IS));
			awaitLockWaits(1);
			var deactivation = threads.submit(() -> workspaces.deactivateSubtree(
					new WorkspaceManagementService.Actor(manager.userId(), manager.subject(), List.of("USER"), "req-" + UUID.randomUUID()), finance));
			awaitLockWaits(2);
			held.commit();

			confirming.get(20, TimeUnit.SECONDS);
			assertThatThrownBy(() -> deactivation.get(20, TimeUnit.SECONDS)).cause().isInstanceOfSatisfying(RbacStateConflictException.class,
					error -> assertThat(error.getCode()).isEqualTo("WORKSPACE_HAS_KNOWLEDGE"));
		}
		assertThat(jdbc.queryForObject("select status from wrk_node where id = ?", String.class, finance)).isEqualTo("ACTIVE");
	}

	/** 방을 옮기고 노드를 끄는 사이에 온 저장은 기다렸다가 옮긴 노드에 붙는다. */
	@Test void aSaveWaitsForAReorganisationAndFollowsTheRoom() throws Exception {
		UUID moved = node("새 팀");
		try (Connection held = connect()) {
			execute(held, "select 1 from tnn where id = '" + tenant + "' for update");
			execute(held, "update thr set wrk_node_id = '" + moved + "' where id = '" + room + "'");
			execute(held, "update wrk_node set status = 'INACTIVE', inactive_at = now() where id = '" + finance + "'");
			var saving = threads.submit(() -> save(manager, Agent.FIN, LIMIT_500));
			awaitLockWaits(1);
			held.commit();
			assertThat(saving.get(20, TimeUnit.SECONDS).saved().nodeName()).isEqualTo("새 팀");
		}
	}

	/** 미리 검사를 거치지 않는 SQL도 트리거가 막는다. 후보와 끝난 기억은 막지 않는다. */
	@Test void theDatabaseItselfGuardsNodesWithConfirmedMemories() {
		UUID candidate = save(member, Agent.FIN, "하나").saved().id();
		UUID confirmed = save(manager, Agent.FIN, "둘").saved().id();
		jdbc.update("delete from thr where id = ?", room);
		String close = "update wrk_node set status = 'INACTIVE', inactive_at = now() where id = ?";
		assertThatThrownBy(() -> jdbc.update(close, finance)).isInstanceOf(DataAccessException.class)
				.hasMessageContaining("a workspace with confirmed memories cannot be deactivated");
		for (UUID node : List.of(common, root.getId()))
			assertThatThrownBy(() -> jdbc.update("update knw_mem set wrk_node_id = ? where id = ?", node, confirmed))
					.hasMessageContaining("confirmed memory requires an active workspace node");

		jdbc.update("update knw_mem set vld_unt = now() - interval '1 second' where id = ?", confirmed);
		assertThat(jdbc.update(close, finance)).isEqualTo(1);
		assertThatThrownBy(() -> jdbc.update("update knw_mem set status = 'CONFIRMED', apv_at = now(), apv_user_id = user_id where id = ?", candidate))
				.hasMessageContaining("confirmed memory requires an active workspace node");
		assertThat(jdbc.update("update knw_mem set status = 'CANCELLED' where id = ?", candidate)).isEqualTo(1);
		assertThat(jdbc.update("update knw_mem set fact = null, salt = null where id = ?", candidate)).as("끝난 기억은 문장을 지울 수 있다").isEqualTo(1);
		assertThatThrownBy(() -> jdbc.update("update knw_mem set fact = null, salt = null where id = ?", confirmed)).isInstanceOf(DataAccessException.class);
	}

	// ------------------------------------------------------------------ 도우미

	/** 둘 다 노드 잠금에서 기다리게 한 뒤 함께 놓는다. 결과나 예외를 돌려준다. */
	private List<Object> together(Callable<?> first, Callable<?> second) throws Exception {
		List<Future<?>> running;
		try (Connection held = connect()) {
			execute(held, "select 1 from wrk_node where id = '" + finance + "' for update");
			running = List.of(threads.submit(first), threads.submit(second));
			awaitLockWaits(2);
			held.commit();
		}
		List<Object> results = new ArrayList<>();
		for (Future<?> future : running) {
			try {
				results.add(future.get(20, TimeUnit.SECONDS));
			} catch (ExecutionException error) {
				results.add(error.getCause());
			}
		}
		return results;
	}

	private ThreadMemoryService.Outcome save(CurrentActor actor, Agent agent, String fact) {
		return service.save(command(actor, agent, fact, false, null, null, false));
	}

	private ThreadMemoryService.Outcome save(CurrentActor actor, String fact) {
		return save(actor, fact, null, SeenGrade.NONE);
	}

	private ThreadMemoryService.Outcome save(CurrentActor actor, String fact, String replaces, SeenGrade seen) {
		return service.save(new ThreadMemoryService.Save(room, actor, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), Agent.FIN, List.of("fin"), fact, null,
				replaces, false, id -> true, () -> false, seen, null));
	}

	private static Map<UUID, Grade> unknown(UUID id) {
		return Collections.singletonMap(id, null);
	}

	/** 등급이 생기기 전에 저장한 기억. */
	private void ungraded(UUID memory) {
		jdbc.update("update knw_mem set grd = null, grd_json = null where id = ?", memory);
	}

	private ThreadMemoryService.Outcome replace(CurrentActor actor, String fact, String replaces) {
		return service.save(command(actor, Agent.FIN, fact, false, null, replaces, false));
	}

	private ThreadMemoryService.Save command(CurrentActor actor, Agent agent, String fact, boolean common, LocalDate validFrom, String replaces,
			boolean keepBoth) {
		return command(actor, agent, fact, common, validFrom, replaces, keepBoth, () -> false);
	}

	private ThreadMemoryService.Save command(CurrentActor actor, Agent agent, String fact, boolean common, LocalDate validFrom, String replaces,
			boolean keepBoth, BooleanSupplier ended) {
		return new ThreadMemoryService.Save(room, actor, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), agent, List.of(common || agent == null ? "common" : agent.key()), fact, validFrom,
				replaces, keepBoth, id -> true, ended, SeenGrade.NONE, null);
	}

	private ThreadMemoryService.Save command(CurrentActor actor, UUID answer, String fact) {
		return new ThreadMemoryService.Save(room, actor, UUID.randomUUID(), UUID.randomUUID(), answer, Agent.FIN, List.of("fin"), fact, null, null, false, id -> true, () -> false, SeenGrade.NONE, null);
	}

	private UUID message(int seq, String kind, UUID author) {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into msg(id, thr_id, seq, ath_kind, thr_mbr_id, status, content, completed_at) values (?, ?, ?, ?, ?, 'COMPLETE', '글', now())",
				id, room, seq, kind, author);
		return id;
	}

	/** asker의 부탁에 답하면서 similar를 두고 고르게 한 답변. 7월 1일부터라고 말했다. */
	private UUID offered(CurrentActor asker, Agent called, String fact, UUID... similar) {
		return stored(answering(asker, called, fact, similar), SeenGrade.NONE.toJson(new ObjectMapper()));
	}

	/** 답변을 이 등급으로 저장한다. */
	private UUID stored(UUID answer, String grade) {
		jdbc.update("update msg set status = 'COMPLETE', completed_at = now(), grd_json = ?::jsonb where id = ?", grade, answer);
		return answer;
	}

	/** 아직 저장되지 않은 그 답변. */
	private UUID answering(CurrentActor asker, Agent called, String fact, UUID... similar) {
		return answering(asker, called, List.of(called.key()), fact, similar);
	}

	/** LAW를 불러 marks의 전문가가 함께 쓰게 해 달라고 한 답변. */
	private UUID offered(CurrentActor asker, List<String> marks, String fact, UUID... similar) {
		return stored(answering(asker, Agent.LAW, marks, fact, similar), SeenGrade.NONE.toJson(new ObjectMapper()));
	}

	private UUID answering(CurrentActor asker, Agent called, List<String> marks, String fact, UUID... similar) {
		int seq = jdbc.queryForObject("select coalesce(max(seq), 0) from msg where thr_id = ?", Integer.class, room);
		UUID question = message(seq + 1, "HUMAN", jdbc.queryForObject("select id from thr_mbr where thr_id = ? and user_id = ?", UUID.class, room, asker.userId()));
		UUID answer = UUID.randomUUID();
		String trace = new AnswerTrace(called, "m", null, null, Map.of(), null, true, null, null, null,
				List.of(new MemoryChoice(1, fact, marks, LocalDate.of(2026, 7, 1), List.of(similar)))).toPylJson(new ObjectMapper());
		jdbc.update("insert into msg(id, thr_id, seq, ath_kind, status, content, rpl_msg_id, pyl_json) values (?, ?, ?, 'AGENT', 'PENDING', '글', ?, ?::jsonb)",
				answer, room, seq + 2, question, trace);
		return answer;
	}

	private MemoryView choose(CurrentActor actor, UUID answer, Choice choice, UUID target) {
		return service.choose(room, answer, 1, choice, target, actor);
	}

	/** 그 답변 아래에서 이 사람에게 보이는 것. */
	private List<MemoryChoiceView> choices(UUID answer, CurrentActor viewer) {
		String trace = jdbc.queryForObject("select pyl_json::text from msg where id = ?", String.class, answer);
		return service.choices(Map.of(answer, AnswerTrace.memoryChoices(new ObjectMapper(), trace)), viewer == null ? null : viewer.subject())
				.getOrDefault(answer, List.of());
	}

	private void change(CurrentActor actor, UUID memory, String expected, String agent) {
		change(actor, memory, Set.of(expected), Set.of(agent));
	}

	private void change(CurrentActor actor, UUID memory, Set<String> expected, Set<String> agents) {
		service.changeRoomAgents(room, memory, UUID.randomUUID(), actor, expected, agents);
	}

	private List<String> agents(UUID memory) {
		return jdbc.queryForObject("select * from knw_mem where id = ?", (rs, row) -> KnowledgeDocumentService.agents(rs), memory);
	}

	/** 이 기억을 쓰는 전문가를 이미 정해 둔 것으로 흉내 낸다. */
	private UUID sharedBy(UUID memory, String... agents) {
		jdbc.update("update knw_mem set agn = ? where id = ?", agents, memory);
		return memory;
	}

	/** ETL이 색인한 것을 흉내 낸다. */
	private UUID indexed(UUID memory) {
		jdbc.update("update knw_mem set idx_status = 'DONE', emb_mdl = 'model' where id = ?", memory);
		return memory;
	}

	/** 이 노드의 방에서 저장해 색인까지 끝난 확정 기억. */
	private UUID savedAt(UUID node, Agent agent, String fact) {
		UUID here = room;
		if (!node.equals(finance)) room = room(node);
		try {
			return indexed(service.save(command(manager, agent, fact, false, null, null, true)).saved().id());
		} finally {
			room = here;
		}
	}

	/** 이날부터 바뀌는 대체. 색인까지 끝났다. */
	private UUID replacedFrom(LocalDate from, String fact, UUID old) {
		return indexed(service.save(command(manager, Agent.FIN, fact, false, from, old.toString(), false)).saved().id());
	}

	private MemoryRecall recall(Agent agent) {
		return service.recall(room, member, agent, "@FIN 품의 기준  알려줘").block();
	}

	/** 색인에 물어본 기억들. */
	private Collection<UUID> candidates(Agent agent) {
		when(searcher.configured()).thenReturn(true);
		List<Collection<UUID>> asked = new ArrayList<>();
		doAnswer(call -> {
			asked.add(List.copyOf(call.<Collection<UUID>>getArgument(1)));
			return List.of();
		}).when(searcher).relevant(any(), any(), any());
		assertThat(recall(agent)).isEqualTo(MemoryRecall.NONE);
		assertThat(asked).hasSize(1);
		return asked.get(0);
	}

	private static Citation cited(UUID memory) {
		return Citation.memory(new MemoryRecall.Memory(memory, LIMIT_500, List.of("fin"), "재무팀", LocalDate.of(2026, 7, 2), null, 0.8, Grade.NORMAL));
	}

	private UUID pending(UUID room, int seq) {
		return messages.createPendingAgentMessageBlocking(UUID.randomUUID(), seq, room, null).getId();
	}

	private UUID answered(UUID room, int seq, UUID memory) {
		UUID answer = pending(room, seq);
		messages.completeBlocking(answer, "답", new ObjectMapper().writeValueAsString(List.of(cited(memory))), null, null, List.of(memory));
		return answer;
	}

	/** 이 답변을 이력으로 다시 읽은 것. before를 주면 그 앞쪽을 받는다. */
	private MsgItem inHistory(UUID answer, Long before) {
		return history.listMessagesForParticipant(room, null, before, 50, true, member.subject()).collectList().block().stream()
				.filter(item -> item.id().equals(answer)).findFirst().orElseThrow();
	}

	private List<Citation> citedIn(UUID answer, Long before) {
		return inHistory(answer, before).citations();
	}

	/** DB만 갈아 끼운 서비스. 기억의 상태를 읽는 데는 다른 것이 쓰이지 않는다. */
	private static ThreadMemoryService reading(JdbcTemplate jdbc) {
		return new ThreadMemoryService(jdbc, null, null, null, null, null, null, null, null, null, Duration.ZERO, "Asia/Seoul");
	}

	private List<UUID> used(UUID memory) {
		return jdbc.queryForList("select msg_id from knw_mem_use where mem_id = ?", UUID.class, memory);
	}

	private Map<String, Object> row(UUID memory) {
		return jdbc.queryForMap("select * from knw_mem where id = ?", memory);
	}

	private Instant time(UUID memory, String column) {
		return jdbc.queryForObject("select " + column + " from knw_mem where id = ?", OffsetDateTime.class, memory).toInstant();
	}

	private int memories() {
		return jdbc.queryForObject("select count(*) from knw_mem where tnn_id = ?", Integer.class, tenant);
	}

	private List<Map<String, Object>> audits(UUID memory) {
		return jdbc.queryForList("select evt_kind, act_kind, src_kind, aft_json::text as aft, aft_content_hash from knw_adt"
				+ " where tnn_id = ? and trg_kind = 'MEMORY' and trg_id = ? order by seq", tenant, memory);
	}

	private UUID node(String name) {
		return child(root, name).getId();
	}

	private WorkspaceNode child(WorkspaceNode parent, String name) {
		return nodes.saveAndFlush(WorkspaceNode.child(tenant, parent.getId(), parent.getPath(), "n-" + UUID.randomUUID(), WorkspaceNodeKind.ORG, name,
				WorkspaceNodeStatus.ACTIVE));
	}

	private UUID room(UUID node) {
		Thr value = Thr.collab(manager.userId(), "방");
		value.placeIn(tenant, node);
		rooms.saveAndFlush(value);
		members.saveAndFlush(new ThrMbr(value.getId(), manager.userId(), ThrMbrRole.OWNER, manager.userId()));
		members.saveAndFlush(new ThrMbr(value.getId(), member.userId(), ThrMbrRole.MEMBER, manager.userId()));
		return value.getId();
	}

	private CurrentActor join(CurrentActor actor) {
		members.saveAndFlush(new ThrMbr(room, actor.userId(), ThrMbrRole.MEMBER, manager.userId()));
		return actor;
	}

	private CurrentActor actor() {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into app_user(id, keycloak_subj) values (?, ?)", id, "mem-" + id);
		return new CurrentActor(id, "mem-" + id, "사람");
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

	private static void status(HttpStatus expected, Runnable call) {
		assertThatThrownBy(call::run).isInstanceOfSatisfying(ResponseStatusException.class,
				error -> assertThat(error.getStatusCode()).isEqualTo(expected));
	}

	private static void conflict(Runnable call) {
		refused("MEMORY_STATE_CONFLICT", call);
	}

	private static void refused(String code, Runnable call) {
		assertThatThrownBy(call::run).isInstanceOfSatisfying(ThreadDocumentException.class, error -> assertThat(error.getCode()).isEqualTo(code));
	}
}
