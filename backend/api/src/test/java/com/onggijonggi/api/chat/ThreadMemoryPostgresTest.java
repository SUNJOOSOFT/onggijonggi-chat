package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.authz.DirectManageAuthorizer;
import com.onggijonggi.api.authz.RbacPolicyRefresh;
import com.onggijonggi.api.authz.RbacStateConflictException;
import com.onggijonggi.api.authz.WorkspaceAuthorizer;
import com.onggijonggi.api.authz.WorkspaceManagementService;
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
import com.onggijonggi.common.knowledge.KnowledgeRequestConflictException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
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
 * Class Name : ThreadMemoryPostgresTest.java
 * Description : 방에서 남긴 기억(#541)을 최신 스키마(PostgreSQL 16)에서 확인한다 — 권한에 따른 확정·후보, 비슷한 기억, 대체, 취소와 되살리기,
 *               만료, 변경 기록, 노드 비활성화, 겹친 요청. 벡터 검색은 찾은 id만 흉내 낸다. 기록은 지울 수 없어 테스트마다 새 회사를 만든다.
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
	@Autowired WorkspaceManagementService workspaces;
	@Autowired TenantRepository tenants;
	@Autowired WorkspaceNodeRepository nodes;
	@Autowired ThrRepository rooms;
	@Autowired ThrMbrRepository members;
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

		assertThat(confirmed).isEqualTo(new MemoryView(confirmed.id(), "fin", "재무팀", LIMIT_500, "CONFIRMED", true));
		assertThat(row(confirmed.id())).containsEntry("apv_user_id", manager.userId()).containsEntry("user_id", manager.userId())
				.containsEntry("call_agn", "fin").containsEntry("exp_at", null).containsEntry("idx_status", "NONE");
		assertThat(candidate.status()).isEqualTo("CANDIDATE");
		assertThat(candidate.cancellable()).isTrue();
		assertThat(row(candidate.id())).containsEntry("apv_user_id", null).containsEntry("apv_at", null);
		assertThat(time(candidate.id(), "exp_at")).isCloseTo(Instant.now().plus(30, ChronoUnit.DAYS), within(1, ChronoUnit.HOURS));
	}

	@Test void theMarkIsTheCalledAgentUnlessCommonWasAskedAndPlainAiIsAlwaysCommon() {
		assertThat(save(manager, Agent.LAW, "하나").saved().agent()).isEqualTo("law");
		assertThat(service.save(command(manager, Agent.LAW, "둘", true, null, null, false)).saved().agent()).isEqualTo("common");
		MemoryView plain = save(manager, null, "셋").saved();
		assertThat(plain.agent()).isEqualTo("common");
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

	// ------------------------------------------------------------------ 비슷한 기억

	@Test void aSimilarConfirmedMemoryIsReturnedInsteadOfSaving() {
		UUID old = indexed(save(manager, Agent.FIN, LIMIT_300).saved().id());
		when(searcher.similar(eq(tenant), eq(List.of(old)), eq(LIMIT_500))).thenReturn(List.of(old));

		var outcome = save(manager, Agent.FIN, LIMIT_500);

		assertThat(outcome.saved()).isNull();
		assertThat(outcome.similar()).containsExactly(new ThreadMemoryService.Similar(old, LIMIT_300, LocalDate.now(ZoneId.of("Asia/Seoul")), false));
		assertThat(memories()).isEqualTo(1);
		assertThat(service.save(command(manager, Agent.FIN, LIMIT_500, false, null, null, true)).saved()).as("따로 남기기").isNotNull();
	}

	/** 다른 표시·다른 노드·끝난 기억은 비교하지 않는다. 비교할 것이 없으면 색인을 부르지 않는다. */
	@Test void onlyLiveMemoriesOfTheSameNodeAndMarkAreCompared() {
		indexed(save(manager, Agent.LAW, LIMIT_300).saved().id());
		UUID cancelled = indexed(save(manager, Agent.FIN, LIMIT_300).saved().id());
		service.cancel(room, cancelled, UUID.randomUUID(), manager);
		UUID here = room;
		room = room(node("다른 팀"));
		indexed(save(manager, Agent.FIN, LIMIT_300).saved().id());
		room = here;

		assertThat(save(manager, Agent.FIN, LIMIT_300).saved()).isNotNull();
		verify(searcher, never()).similar(any(), any(), any());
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
		assertThat(save(manager, Agent.LAW, LIMIT_500).similarityChecked()).as("비교하지 않는 표시는 보지 않는다").isTrue();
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

	@Test void aCandidateReplacesOnlyWhenItIsConfirmed() {
		UUID old = save(manager, Agent.FIN, LIMIT_300).saved().id();
		UUID candidate = replace(member, LIMIT_500, old.toString()).saved().id();
		assertThat(row(old)).containsEntry("status", "CONFIRMED").containsEntry("vld_unt", null);

		UUID request = UUID.randomUUID();
		service.confirm(tenant, candidate, request, manager);
		service.confirm(tenant, candidate, request, manager);

		assertThat(row(old)).containsEntry("status", "REPLACED");
		assertThat(row(candidate)).containsEntry("status", "CONFIRMED").containsEntry("apv_user_id", manager.userId()).containsEntry("exp_at", null);
		assertThat(audits(candidate)).extracting(audit -> audit.get("evt_kind")).containsExactly("CREATED", "CONFIRMED");
	}

	@Test void aCandidateIsNotConfirmedOnceItExpiredOrItsTargetEndedOrTheNodeClosed() {
		UUID expired = save(member, Agent.FIN, "하나").saved().id();
		jdbc.update("update knw_mem set exp_at = now() where id = ?", expired);
		conflict(() -> service.confirm(tenant, expired, UUID.randomUUID(), manager));

		UUID old = save(manager, Agent.FIN, LIMIT_300).saved().id();
		UUID replacing = replace(member, LIMIT_500, old.toString()).saved().id();
		service.cancel(room, old, UUID.randomUUID(), manager);
		conflict(() -> service.confirm(tenant, replacing, UUID.randomUUID(), manager));

		UUID orphan = save(member, Agent.FIN, "둘").saved().id();
		jdbc.update("delete from thr where id = ?", room);
		jdbc.update("update wrk_node set status = 'INACTIVE', inactive_at = now() where id = ?", finance);
		conflict(() -> service.confirm(tenant, orphan, UUID.randomUUID(), manager));
		status(HttpStatus.NOT_FOUND, () -> service.confirm(tenant, UUID.randomUUID(), UUID.randomUUID(), manager));
	}

	// ------------------------------------------------------------------ 취소와 만료

	@Test void theSaverOrAManagerCancelsAndNobodyElse() {
		UUID mine = save(member, Agent.FIN, "하나").saved().id();
		UUID managers = save(manager, Agent.FIN, "둘").saved().id();
		CurrentActor other = join(actor());

		for (UUID id : List.of(mine, managers))
			status(HttpStatus.FORBIDDEN, () -> service.cancel(room, id, UUID.randomUUID(), other));
		status(HttpStatus.FORBIDDEN, () -> service.cancel(room, managers, UUID.randomUUID(), member));
		status(HttpStatus.NOT_FOUND, () -> service.cancel(room, mine, UUID.randomUUID(), actor()));

		UUID request = UUID.randomUUID();
		service.cancel(room, mine, request, member);
		service.cancel(room, mine, request, member);
		service.cancel(room, managers, UUID.randomUUID(), manager);

		assertThat(row(mine)).containsEntry("status", "CANCELLED");
		assertThat(audits(mine)).extracting(audit -> audit.get("evt_kind")).containsExactly("CREATED", "CANCELLED");
		conflict(() -> service.cancel(room, mine, UUID.randomUUID(), member));
	}

	@Test void aMemoryOfAnotherRoomIsNotFound() {
		UUID memory = save(manager, Agent.FIN, LIMIT_500).saved().id();
		UUID other = room(finance);
		status(HttpStatus.NOT_FOUND, () -> service.cancel(other, memory, UUID.randomUUID(), manager));
		assertThat(row(memory)).containsEntry("status", "CONFIRMED");
	}

	@Test void cancellingAReplacementRestoresTheMemoryItReplaced() {
		UUID old = save(manager, Agent.FIN, LIMIT_300).saved().id();
		UUID next = replace(manager, LIMIT_500, old.toString()).saved().id();

		service.cancel(room, next, UUID.randomUUID(), manager);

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
		service.cancel(room, next, UUID.randomUUID(), manager);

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

	@Test void theHistoryShowsTheCurrentStateAndWhoCanCancel() {
		UUID answer = UUID.randomUUID();
		var first = service.save(command(member, answer, "하나")).saved();
		var second = service.save(command(member, answer, "둘")).saved();
		service.cancel(room, first.id(), UUID.randomUUID(), member);

		assertThat(service.byAnswer(List.of(answer, UUID.randomUUID()), member.subject())).containsOnlyKeys(answer).extractingByKey(answer)
				.isEqualTo(List.of(new MemoryView(first.id(), "fin", "재무팀", "하나", "CANCELLED", false), second));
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

	// ------------------------------------------------------------------ 겹친 요청

	@Test void theSameRequestTwiceAtOnceSavesOneAndADifferentSentenceConflicts() throws Exception {
		var command = command(manager, Agent.FIN, LIMIT_500, false, null, null, false);
		List<Object> results = together(() -> service.save(command), () -> service.save(command));

		assertThat(results).allSatisfy(result -> assertThat(result).isInstanceOf(ThreadMemoryService.Outcome.class));
		assertThat(results).extracting(result -> ((ThreadMemoryService.Outcome) result).saved().id()).containsOnly(
				jdbc.queryForObject("select id from knw_mem where tnn_id = ?", UUID.class, tenant));
		assertThatThrownBy(() -> service.save(new ThreadMemoryService.Save(command.thread(), command.actor(), command.key(), command.originMsg(),
				command.answerMsg(), command.called(), false, LIMIT_300, null, null, false, () -> false))).isInstanceOf(KnowledgeRequestConflictException.class);
	}

	/** 서로 다른 답변이 같은 문장을 동시에 저장해도 둘째는 비슷한 기억으로 걸린다. */
	@Test void theSameSentenceFromTwoAnswersAtOnceSavesOne() throws Exception {
		together(() -> save(manager, Agent.FIN, LIMIT_500), () -> save(manager, Agent.FIN, LIMIT_500));
		assertThat(memories()).isEqualTo(1);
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
			var confirming = threads.submit(() -> service.confirm(tenant, candidate, UUID.randomUUID(), manager));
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

	private ThreadMemoryService.Outcome replace(CurrentActor actor, String fact, String replaces) {
		return service.save(command(actor, Agent.FIN, fact, false, null, replaces, false));
	}

	private ThreadMemoryService.Save command(CurrentActor actor, Agent agent, String fact, boolean common, LocalDate validFrom, String replaces,
			boolean keepBoth) {
		return command(actor, agent, fact, common, validFrom, replaces, keepBoth, () -> false);
	}

	private ThreadMemoryService.Save command(CurrentActor actor, Agent agent, String fact, boolean common, LocalDate validFrom, String replaces,
			boolean keepBoth, BooleanSupplier ended) {
		return new ThreadMemoryService.Save(room, actor, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), agent, common, fact, validFrom,
				replaces, keepBoth, ended);
	}

	private ThreadMemoryService.Save command(CurrentActor actor, UUID answer, String fact) {
		return new ThreadMemoryService.Save(room, actor, UUID.randomUUID(), UUID.randomUUID(), answer, Agent.FIN, false, fact, null, null, false, () -> false);
	}

	private UUID message(int seq, String kind, UUID author) {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into msg(id, thr_id, seq, ath_kind, thr_mbr_id, status, content, completed_at) values (?, ?, ?, ?, ?, 'COMPLETE', '글', now())",
				id, room, seq, kind, author);
		return id;
	}

	/** ETL이 색인한 것을 흉내 낸다. */
	private UUID indexed(UUID memory) {
		jdbc.update("update knw_mem set idx_status = 'DONE', emb_mdl = 'model' where id = ?", memory);
		return memory;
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
		return nodes.saveAndFlush(WorkspaceNode.child(tenant, root.getId(), root.getPath(), "n-" + UUID.randomUUID(), WorkspaceNodeKind.ORG, name,
				WorkspaceNodeStatus.ACTIVE)).getId();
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
		assertThatThrownBy(call::run).isInstanceOfSatisfying(ThreadDocumentException.class,
				error -> assertThat(error.getCode()).isEqualTo("MEMORY_STATE_CONFLICT"));
	}
}
