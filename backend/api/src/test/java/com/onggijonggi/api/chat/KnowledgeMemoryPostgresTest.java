package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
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
import com.onggijonggi.api.authz.WorkspaceAuthorizer;
import com.onggijonggi.api.authz.WorkspaceManagementService;
import com.onggijonggi.api.chat.KnowledgeAuditView.Revert;
import com.onggijonggi.api.chat.ThreadMemoryService.Approval;
import com.onggijonggi.api.rag.ChunkSearcher;
import com.onggijonggi.api.rag.KnowledgeSearch;
import com.onggijonggi.api.rag.MemorySearcher;
import com.onggijonggi.api.rag.RagUnavailableException;
import com.onggijonggi.api.rag.SearchResult;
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
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;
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
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * Class Name : KnowledgeMemoryPostgresTest.java
 * Description : 기억 관리(#542)를 최신 스키마(PostgreSQL 16)에서 확인한다 — 고쳐 승인·반려·고치기·취소·옮기기·완전 삭제, 이의 요청, 방 기억 목록,
 *               되돌리기(#546), 예전 답변의 근거가 끝난 기억인지(#625), 관리 화면의 조회와 지식 감사가 내보내는 범위, 겹친 요청. 저장과 답변에 쓰기는 ThreadMemoryPostgresTest가 본다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
@Testcontainers(disabledWithoutDocker = true)
class KnowledgeMemoryPostgresTest {

	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("knowledge_memories").withUsername("test").withPassword("test");

	@DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
		registry.add("spring.flyway.enabled", () -> "true");
		registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
	}

	private static final String OLD = "품의 기준은 300만 원이다";
	private static final String NEW = "품의 기준은 500만 원이다";
	private static final String LATEST = "품의 기준은 700만 원이다";

	@Autowired ThreadMemoryService service;
	@Autowired KnowledgeMemoryService reads;
	@Autowired KnowledgeAuditService audits;
	@Autowired KnowledgeRevertService reverts;
	@Autowired WorkspaceManagementService workspaces;
	@Autowired TenantRepository tenants;
	@Autowired WorkspaceNodeRepository nodes;
	@Autowired ThrRepository rooms;
	@Autowired ThrMbrRepository members;
	@Autowired DocumentGrades grades;
	@Autowired JdbcTemplate jdbc;
	@MockitoBean DirectManageAuthorizer manage;
	@MockitoBean WorkspaceAuthorizer view;
	@MockitoBean MemorySearcher searcher;
	@MockitoBean KnowledgeSearch documents;
	@MockitoBean RbacPolicyRefresh refresh;

	private final ExecutorService threads = Executors.newFixedThreadPool(4);
	private String tenantKey;
	private UUID tenant;
	private WorkspaceNode root;
	private UUID common;
	private UUID finance;
	private UUID sales;
	private UUID room;
	/** 방의 노드를 관리한다. */
	private CurrentActor manager;
	private CurrentActor member;
	/** 회사 관리자. 어느 방에도 없고 노드의 관리자도 아니다. */
	private CurrentActor admin;

	@BeforeEach void setUp() {
		reset(manage, view, searcher, documents);
		when(view.canViewBlocking(anyString(), any())).thenReturn(true);
		when(searcher.model()).thenReturn("model");
		company();
		manager = actor();
		member = actor();
		admin = actor();
		when(manage.hasDirectManage(eq(manager.subject()), any())).thenReturn(true);
		room = room(finance);
	}

	@AfterEach void tearDown() {
		threads.shutdownNow();
	}

	// ------------------------------------------------------------------ 승인과 반려

	@Test void anAdministratorEditsAndMovesACandidateWhileApprovingIt() {
		UUID candidate = save(member, OLD);
		UUID request = UUID.randomUUID();
		Approval edited = new Approval("  품의 기준은  500만 원이다 ", sales, false, null);

		service.confirm(tenant, candidate, request, admin, edited);
		service.confirm(tenant, candidate, request, admin, edited);

		assertThat(row(candidate)).containsEntry("status", "CONFIRMED").containsEntry("fact", NEW).containsEntry("wrk_node_id", sales)
				.containsEntry("apv_user_id", admin.userId()).containsEntry("user_id", member.userId());
		assertThat(actions(candidate)).containsExactly("CREATED", "CONFIRMED");
		assertThatThrownBy(() -> service.confirm(tenant, candidate, request, admin, new Approval(LATEST, sales, false, null)))
				.isInstanceOf(KnowledgeRequestConflictException.class);
	}

	/** 승인하면서 바꾼 글과 노드는 관리자가 정한 것이다. 요청한 사람이 끝내지 못하고, 원래 방의 다른 참여자에게 보이지 않는다. */
	@Test void whatAnAdministratorChangedWhileApprovingIsNoLongerTheRequesters() {
		for (Approval approval : List.of(new Approval(NEW, null, false, null), new Approval(null, sales, false, null))) {
			UUID answer = UUID.randomUUID();
			UUID candidate = save(member, OLD, UUID.randomUUID(), answer, null, null);
			assertThat(service.byAnswer(List.of(answer), member.subject())).containsKey(answer);
			service.confirm(tenant, candidate, UUID.randomUUID(), admin, approval);

			status(HttpStatus.FORBIDDEN, () -> service.cancel(room, candidate, UUID.randomUUID(), member, "CONFIRMED"));
			assertThat(service.byAnswer(List.of(answer), member.subject())).isEmpty();
			assertThat(service.inRoom(room, member).requests()).filteredOn(mine -> mine.id().equals(candidate)).singleElement()
					.satisfies(mine -> assertThat(mine.status()).isEqualTo("CONFIRMED"));
			if (approval.node() == null) object(member, candidate, "틀림", null);
			assertThat(row(candidate)).containsEntry("status", "CONFIRMED");
		}

		UUID answer = UUID.randomUUID();
		UUID asIs = save(member, LATEST, UUID.randomUUID(), answer, null, null);
		service.confirm(tenant, asIs, UUID.randomUUID(), admin, new Approval(LATEST, finance, false, null));
		assertThat(service.byAnswer(List.of(answer), member.subject()).get(answer)).extracting(MemoryView::cancellable).containsExactly(true);
		service.cancel(room, asIs, UUID.randomUUID(), member, "CONFIRMED");
		assertThat(row(asIs)).containsEntry("status", "CANCELLED");
	}

	/** 승인 요청으로 보이는 화면에서 누른 취소가, 그사이 확정된 기억을 끝내지 않는다. */
	@Test void aStaleScreenDoesNotEndAMemoryThatWasJustApproved() {
		for (Approval approval : List.of(Approval.AS_IS, new Approval(LATEST, null, false, null))) {
			UUID candidate = save(member, NEW);
			service.confirm(tenant, candidate, UUID.randomUUID(), admin, approval);
			refused("MEMORY_STATE_CONFLICT", () -> service.cancel(room, candidate, UUID.randomUUID(), member, "CANDIDATE"));
			refused("MEMORY_STATE_CONFLICT", () -> service.correct(room, candidate, UUID.randomUUID(), manager, "CANDIDATE", finance, null));
			assertThat(row(candidate)).containsEntry("status", "CONFIRMED");
		}
		UUID request = UUID.randomUUID();
		UUID waiting = save(member, OLD);
		service.cancel(room, waiting, request, member, "CANDIDATE");
		service.cancel(room, waiting, request, member, "CANDIDATE");
		assertThat(actions(waiting)).containsExactly("CREATED", "CANCELLED");
	}

	@Test void aCandidateOfAClosedNodeIsApprovedOnlyByMovingIt() {
		UUID candidate = save(member, NEW);
		jdbc.update("delete from thr where id = ?", room);
		close(finance);

		refused("MEMORY_NODE_NOT_ATTACHABLE", () -> approve(candidate));
		for (UUID node : List.of(common, root.getId()))
			refused("MEMORY_NODE_NOT_ATTACHABLE", () -> service.confirm(tenant, candidate, UUID.randomUUID(), admin, new Approval(null, node, false, null)));
		assertThat(reads.waiting(tenantKey).candidates()).singleElement().satisfies(item -> assertThat(item.nodeActive()).isFalse());

		service.confirm(tenant, candidate, UUID.randomUUID(), admin, new Approval(null, sales, false, null));
		assertThat(row(candidate)).containsEntry("status", "CONFIRMED").containsEntry("wrk_node_id", sales);
	}

	/** 대체하려던 기억이 끝났으면 알고서 확정하게 한다. 그렇게 확정한 것을 취소해도 상관없는 옛 기억이 되살아나지 않는다. */
	@Test void approvingWithoutReplacingCutsTheTieToTheOldMemory() {
		UUID old = save(manager, OLD);
		UUID candidate = replacing(member, NEW, old);
		assertThat(reads.waiting(tenantKey).candidates()).extracting(KnowledgeMemoriesView.Item::previousNodeId).containsExactly(finance);
		refused("MEMORY_STATE_CONFLICT", () -> service.confirm(tenant, candidate, UUID.randomUUID(), admin, new Approval(null, null, true, null)));
		UUID winner = replacing(manager, LATEST, old);
		refused("MEMORY_REPLACEMENT_GONE", () -> approve(candidate));
		assertThat(reads.waiting(tenantKey).candidates()).singleElement().satisfies(item -> {
			assertThat(item.previousFact()).isEqualTo(OLD);
			assertThat(item.replaces()).isTrue();
			assertThat(item.previousNodeId()).as("이미 끝난 기억").isNull();
		});

		service.confirm(tenant, candidate, UUID.randomUUID(), admin, new Approval(null, null, true, null));
		assertThat(row(candidate)).containsEntry("status", "CONFIRMED").containsEntry("prv_id", null);
		service.withdraw(tenant, candidate, UUID.randomUUID(), admin, finance, null);
		assertThat(row(old)).containsEntry("status", "REPLACED");
		assertThat(row(winner)).containsEntry("status", "CONFIRMED");
	}

	/** 승인을 기다리는 사이 옛 기억의 전문가가 바뀌었으면 바뀐 것과 합친다. */
	@Test void approvingAReplacementJoinsTheExpertsOfTheOldMemoryAtThatMoment() {
		UUID old = save(manager, OLD);
		UUID candidate = replacing(member, NEW, old);
		assertThat(agents(candidate)).as("승인 전에는 부탁한 전문가만").containsExactly("fin");
		service.changeAgents(tenant, old, UUID.randomUUID(), admin, Set.of("fin"), Set.of("law"));
		assertThat(reads.waiting(tenantKey).candidates()).singleElement().satisfies(item -> {
			assertThat(item.agents()).containsExactly("fin");
			assertThat(item.together()).containsExactly("fin", "law");
		});

		approve(candidate);

		assertThat(agents(candidate)).containsExactly("fin", "law");
		assertThat(service.byAnswer(List.of((UUID) row(candidate).get("ans_msg_id")), member.subject())).as("답변 아래에 그대로 보인다").hasSize(1);
		KnowledgeDocumentView.Event confirmed = reads.history(tenantKey, candidate).events().get(0);
		assertThat(RecordedChange.agents(confirmed.before())).containsExactly("fin");
		assertThat(RecordedChange.agents(confirmed.after())).containsExactlyInAnyOrder("fin", "law");
	}

	@Test void approvingWithoutReplacingKeepsOnlyTheAskedExpert() {
		UUID old = save(manager, OLD);
		sharedBy(old, "fin", "law");
		UUID candidate = replacing(member, NEW, old);
		service.withdraw(tenant, old, UUID.randomUUID(), admin, finance, null);
		service.confirm(tenant, candidate, UUID.randomUUID(), admin, new Approval(null, null, true, Set.of("fin")));
		assertThat(agents(candidate)).containsExactly("fin");
	}

	@Test void anApprovalOfOtherExpertsThanSeenIsRefused() {
		UUID candidate = save(member, NEW);
		service.changeRoomAgents(room, candidate, UUID.randomUUID(), member, Set.of("fin"), Set.of("fin", "law"));
		refused("MEMORY_STATE_CONFLICT", () -> service.confirm(tenant, candidate, UUID.randomUUID(), admin, new Approval(null, null, false, Set.of("fin"))));
		assertThat(row(candidate)).containsEntry("status", "CANDIDATE");

		UUID request = UUID.randomUUID();
		Approval seen = new Approval(null, null, false, Set.of("law", "fin"));
		service.confirm(tenant, candidate, request, admin, seen);
		service.confirm(tenant, candidate, request, admin, seen);
		assertThat(actions(candidate)).containsExactly("CREATED", "AGENTS_CHANGED", "CONFIRMED");
	}

	// ------------------------------------------------------------------ 함께 쓰기(#617)

	/** 대체하지 않고 있던 기억에 전문가만 더한다. 그래서 글, 쓰인 기록, 색인이 그대로이고 그 기억의 기록 한 줄로 되돌린다. */
	@Test void approvingAShareKeepsTheMemoryItsUsesAndAddsTheExpert() {
		UUID old = indexed(save(manager, OLD));
		jdbc.update("insert into knw_mem_use(mem_id, msg_id) values (?, ?)", old, UUID.randomUUID());
		Map<String, Object> before = row(old);
		UUID candidate = sharing(member, Agent.LAW, old);
		assertThat(reads.waiting(tenantKey).candidates()).singleElement().satisfies(item -> {
			assertThat(item.share()).isTrue();
			assertThat(item.agents()).containsExactly("law");
			assertThat(item.together()).containsExactly("fin", "law");
			assertThat(item.previousNodeId()).isEqualTo(finance);
		});

		UUID request = UUID.randomUUID();
		for (int sent = 0; sent < 2; sent++) service.confirm(tenant, candidate, request, admin, new Approval(null, null, false, Set.of("law")));

		assertThat(agents(old)).containsExactly("fin", "law");
		before.remove("agn");
		assertThat(row(old)).containsAllEntriesOf(before);
		assertThat(item(old).uses()).isEqualTo(1);
		assertThat(usable(room)).containsExactly(OLD);
		assertThat(row(candidate)).containsEntry("status", "REPLACED").containsEntry("apv_user_id", admin.userId()).containsEntry("exp_at", null);
		assertThat(actions(candidate)).containsExactly("CREATED", "CONFIRMED");
		assertThat(actions(old)).containsExactly("CREATED", "AGENTS_CHANGED");
		assertThat(reads.history(tenantKey, candidate).events()).allSatisfy(event -> assertThat(event.after().get("sharedWith").asString()).isEqualTo(old.toString()));
		assertThat(reads.history(tenantKey, old).lineage()).as("대체한 것이 아니다").extracting(KnowledgeMemoriesView.Version::id).containsExactly(old);
		assertThat(reads.ended(tenantKey, null)).singleElement().satisfies(item -> assertThat(item.share()).isTrue());

		assertThat(states(candidate)).containsEntry("CONFIRMED", Revert.MEMORY);
		revert(old, "AGENTS_CHANGED");
		assertThat(agents(old)).containsExactly("fin");
	}

	/** 문장이 같아도 시작일을 바꾸는 부탁은 대체다. 함께 쓰기로 보면 승인해도 시작일이 그대로 남는다. */
	@Test void approvingAReplacementOfOnlyTheStartDateMovesIt() {
		UUID old = save(manager, OLD, UUID.randomUUID(), UUID.randomUUID(), LocalDate.of(2099, 3, 1), null);
		UUID share = sharing(member, Agent.LAW, old);
		UUID earlier = save(member, OLD, UUID.randomUUID(), UUID.randomUUID(), LocalDate.of(2099, 1, 1), old.toString());
		assertThat(reads.waiting(tenantKey).candidates()).extracting(KnowledgeMemoriesView.Item::id, KnowledgeMemoriesView.Item::share)
				.containsExactlyInAnyOrder(tuple(share, true), tuple(earlier, false));

		approve(share);
		assertThat(agents(old)).as("아직 시작하지 않은 기억도 함께 쓴다").containsExactly("fin", "law");
		approve(earlier);

		assertThat(row(earlier)).containsEntry("status", "CONFIRMED");
		assertThat(item(earlier).startsAt()).isEqualTo(Instant.parse("2098-12-31T15:00:00Z"));
		assertThat(agents(earlier)).containsExactly("fin", "law");
		assertThat(row(old)).containsEntry("status", "REPLACED");
	}

	/** 말하지 않은 시작일은 부탁한 때다. 그때부터 쓰려는 것이므로 앞날에 시작하는 같은 문장을 대체한다. */
	@Test void approvingTheSameSentenceFromNowReplacesALaterOne() {
		UUID old = save(manager, OLD, UUID.randomUUID(), UUID.randomUUID(), LocalDate.of(2099, 3, 1), null);
		UUID now = replacing(member, OLD, old);
		approve(now);
		assertThat(row(now)).containsEntry("status", "CONFIRMED");
		assertThat(row(old)).containsEntry("status", "REPLACED");
	}

	/** 먼저 승인된 요청이 이미 더했으면 요청만 닫힌다. 공통이 된 기억도 그렇다. */
	@Test void aShareThatAddsNothingOnlyClosesTheRequest() {
		UUID old = save(manager, OLD);
		UUID candidate = sharing(member, Agent.LAW, old);
		service.changeAgents(tenant, old, UUID.randomUUID(), admin, Set.of("fin"), Set.of("common"));
		approve(candidate);
		assertThat(agents(old)).containsExactly("common");
		assertThat(row(candidate)).containsEntry("status", "REPLACED");
		assertThat(actions(old)).containsExactly("CREATED", "AGENTS_CHANGED");
	}

	/** 대체 요청을 옛 문장으로 고쳐 승인해도 똑같은 문장의 기억이 둘 이어지지 않는다. */
	@Test void editingAReplacementBackToTheOldSentenceSharesAndCanBeResent() {
		UUID old = save(manager, OLD);
		UUID candidate = replacing(member, NEW, old);
		jdbc.update("update knw_mem set agn = '{law}' where id = ?", candidate);
		UUID request = UUID.randomUUID();
		for (int sent = 0; sent < 2; sent++) service.confirm(tenant, candidate, request, admin, new Approval("  품의 기준은 300만 원이다 ", null, false, null));

		assertThat(row(old)).containsEntry("status", "CONFIRMED");
		assertThat(agents(old)).containsExactly("fin", "law");
		assertThat(row(candidate)).containsEntry("status", "REPLACED").containsEntry("fact", OLD);
		assertThat(reads.ended(tenantKey, null)).singleElement().satisfies(item -> assertThat(item.share()).isTrue());

		UUID rewritten = sharing(member, Agent.SOL, old);
		service.confirm(tenant, rewritten, UUID.randomUUID(), admin, new Approval(NEW, null, false, null));
		assertThat(row(old)).as("새 문장으로 고쳐 승인하면 보통의 대체다").containsEntry("status", "REPLACED");
		assertThat(agents(rewritten)).containsExactly("sol", "fin", "law");
	}

	/** 있던 기억이 옮겨졌으면 그 조직을 골라 승인한다. 요청도 그 조직의 것이 되고 어디서 옮겼는지 기록에 남는다. */
	@Test void approvingAShareWhileMovingItToTheMemorysNodeRecordsTheMove() {
		UUID old = save(manager, OLD);
		UUID candidate = sharing(member, Agent.LAW, old);
		service.move(tenant, old, UUID.randomUUID(), admin, finance, sales);
		refused("MEMORY_REPLACEMENT_GONE", () -> approve(candidate));

		service.confirm(tenant, candidate, UUID.randomUUID(), admin, new Approval(null, sales, false, null));

		assertThat(agents(old)).containsExactly("fin", "law");
		assertThat(row(candidate)).containsEntry("wrk_node_id", sales).containsEntry("status", "REPLACED");
		KnowledgeDocumentView.Event confirmed = reads.history(tenantKey, candidate).events().get(0);
		assertThat(confirmed.before().get("nodeId").asString()).isEqualTo(finance.toString());
		assertThat(confirmed.after().get("nodeId").asString()).isEqualTo(sales.toString());
	}

	/** 틀렸다고 거둔 문장이 함께 쓰기 요청 때문에 되살아나지 않는다. */
	@Test void cancellingOrPurgingASharedMemoryBringsNothingBack() {
		List<Consumer<UUID>> endings = List.of(old -> service.withdraw(tenant, old, UUID.randomUUID(), admin, finance, null),
				old -> service.withdraw(tenant, old, UUID.randomUUID(), admin, finance, object(member, old, "틀림", null)),
				old -> service.purge(tenant, old, UUID.randomUUID(), admin, "CONFIRMED"));
		for (Consumer<UUID> ending : endings) {
			UUID old = save(manager, OLD);
			approve(sharing(member, Agent.LAW, old));
			ending.accept(old);
			assertThat(usable(room)).isEmpty();
			assertThat(jdbc.queryForObject("select count(*) from knw_mem where tnn_id = ? and status in ('CONFIRMED', 'CANDIDATE')", Integer.class, tenant)).isZero();
		}
	}

	/** 요청은 그 기억의 문장을 담고 있다. 기다리던 것도 승인된 것도 글을 지우고, 지운 뒤에도 뒤를 이은 기억으로 보이지 않는다. */
	@Test void purgingAMemoryErasesTheSharesThatCopiedIt() {
		UUID old = save(manager, OLD);
		UUID approved = sharing(member, Agent.LAW, old);
		approve(approved);
		UUID waiting = sharing(member, Agent.SOL, old);
		UUID replacing = replacing(member, NEW, old);
		UUID redated = save(member, OLD, UUID.randomUUID(), UUID.randomUUID(), LocalDate.of(2099, 1, 1), old.toString());

		service.purge(tenant, old, UUID.randomUUID(), admin, "CONFIRMED");

		for (UUID share : List.of(approved, waiting, redated)) {
			assertThat(row(share)).containsEntry("fact", null).containsEntry("salt", null);
			assertThat(actions(share)).last().isEqualTo("DELETED");
		}
		assertThat(row(approved)).containsEntry("status", "REPLACED");
		assertThat(row(waiting)).containsEntry("status", "CANCELLED");
		assertThat(row(replacing)).as("다른 문장으로 바꾸려던 요청은 그대로다").containsEntry("status", "CANDIDATE").containsEntry("fact", NEW);
		assertThat(reads.history(tenantKey, old).lineage()).extracting(KnowledgeMemoriesView.Version::id).containsExactly(old);
		assertThat(reads.history(tenantKey, approved).lineage()).extracting(KnowledgeMemoriesView.Version::id).containsExactly(approved);
		assertThat(jdbc.queryForList("select row_to_json(m)::text from knw_mem m where tnn_id = ?", String.class, tenant)).noneMatch(line -> line.contains("300만"));
	}

	// ------------------------------------------------------------------ 전문가 바꾸기

	@Test void theCompanyAdministratorChangesTheExpertsOfConfirmedAndWaitingMemories() {
		for (UUID memory : List.of(save(manager, OLD), save(member, NEW))) {
			UUID request = UUID.randomUUID();
			service.changeAgents(tenant, memory, request, admin, Set.of("fin"), Set.of("law", "sol"));
			service.changeAgents(tenant, memory, request, admin, Set.of("fin"), Set.of("law", "sol"));
			assertThat(agents(memory)).as("정해진 순서로").containsExactly("sol", "law");
			assertThat(actions(memory)).containsExactly("CREATED", "AGENTS_CHANGED");

			refused("MEMORY_STATE_CONFLICT", () -> service.changeAgents(tenant, memory, UUID.randomUUID(), admin, Set.of("fin"), Set.of("law")));
			refused("MEMORY_STATE_CONFLICT", () -> service.changeAgents(tenant, memory, UUID.randomUUID(), admin, Set.of("sol", "law"), Set.of("law", "sol")));
			for (Set<String> bad : List.of(Set.<String>of(), Set.of("누구")))
				status(HttpStatus.BAD_REQUEST, () -> service.changeAgents(tenant, memory, UUID.randomUUID(), admin, Set.of("sol", "law"), bad));
			service.changeAgents(tenant, memory, UUID.randomUUID(), admin, Set.of("sol", "law"), Set.of("common", "fin"));
			assertThat(agents(memory)).as("공통이 들면 공통만").containsExactly("common");
		}
		UUID ended = save(manager, LATEST);
		service.withdraw(tenant, ended, UUID.randomUUID(), admin, finance, null);
		refused("MEMORY_STATE_CONFLICT", () -> service.changeAgents(tenant, ended, UUID.randomUUID(), admin, Set.of("fin"), Set.of("law")));
	}

	/** 전문가 말고는 아무것도 바뀌지 않는다. */
	@Test void aChangeOfExpertsIsRecordedAndGoesBack() {
		for (UUID memory : List.of(save(manager, OLD), save(member, NEW))) {
			Map<String, Object> before = row(memory);
			service.changeAgents(tenant, memory, UUID.randomUUID(), admin, Set.of("fin"), Set.of("fin", "law"));
			before.remove("agn");
			assertThat(row(memory)).containsAllEntriesOf(before);
			assertThat(changes(memory).get(0)).satisfies(change -> {
				assertThat(change.action()).isEqualTo("AGENTS_CHANGED");
				assertThat(change.revert()).isEqualTo(Revert.AVAILABLE);
			});
			KnowledgeDocumentView.Event event = reads.history(tenantKey, memory).events().get(0);
			assertThat(event.actorUserId()).isEqualTo(admin.userId());
			assertThat(RecordedChange.agents(event.before())).containsExactly("fin");
			assertThat(RecordedChange.agents(event.after())).containsExactlyInAnyOrder("fin", "law");

			revert(memory, "AGENTS_CHANGED");
			assertThat(agents(memory)).containsExactly("fin");
			assertThat(actions(memory)).containsExactly("CREATED", "AGENTS_CHANGED", "AGENTS_CHANGED");
		}
	}

	@Test void aLaterChangeOfExpertsBlocksGoingBack() {
		UUID memory = save(manager, OLD);
		service.changeAgents(tenant, memory, UUID.randomUUID(), admin, Set.of("fin"), Set.of("fin", "law"));
		long first = seq(memory, "AGENTS_CHANGED");
		service.changeAgents(tenant, memory, UUID.randomUUID(), admin, Set.of("fin", "law"), Set.of("law"));

		assertThat(changes(memory)).extracting(KnowledgeAuditView.Change::revert).startsWith(Revert.AVAILABLE, Revert.CHANGED);
		notReverted("KNOWLEDGE_REVERT_CHANGED", () -> reverts.revert(tenantKey, admin, first, UUID.randomUUID(), null));
		service.withdraw(tenant, memory, UUID.randomUUID(), admin, finance, null);
		assertThat(states(memory)).containsEntry("AGENTS_CHANGED", Revert.CHANGED);
		assertThat(agents(memory)).containsExactly("law");
	}

	@Test void undoingAReplacementGivesTheOldMemoryBackToItsExperts() {
		UUID old = save(manager, OLD);
		sharedBy(old, "fin", "law");
		UUID next = replacing(manager, NEW, old);
		assertThat(agents(next)).containsExactly("fin", "law");
		service.changeAgents(tenant, next, UUID.randomUUID(), admin, Set.of("fin", "law"), Set.of("fin"));

		revert(old, "REPLACED");
		assertThat(row(old)).containsEntry("status", "CONFIRMED");
		assertThat(agents(old)).containsExactly("fin", "law");
	}

	@Test void aRejectedCandidateKeepsTheReasonForTheRequester() {
		UUID candidate = save(member, NEW);
		UUID request = UUID.randomUUID();
		service.reject(tenant, candidate, request, admin, "근거가  없습니다");
		service.reject(tenant, candidate, request, admin, "근거가 없습니다");

		assertThat(service.inRoom(room, member).requests()).singleElement().satisfies(mine -> {
			assertThat(mine.status()).isEqualTo("REJECTED");
			assertThat(mine.reason()).isEqualTo("근거가 없습니다");
		});
		assertThatThrownBy(() -> service.reject(tenant, candidate, request, admin, "다른 이유")).isInstanceOf(KnowledgeRequestConflictException.class);
		refused("MEMORY_STATE_CONFLICT", () -> service.reject(tenant, candidate, UUID.randomUUID(), admin, "이유"));
		for (String bad : new String[] { null, " ", "가".repeat(301) })
			refused("MEMORY_TEXT_INVALID", () -> service.reject(tenant, candidate, UUID.randomUUID(), admin, bad));
		assertThat(audit()).noneMatch(line -> line.contains("근거가"));
	}

	// ------------------------------------------------------------------ 고치기와 취소

	/** 고친 기억은 고친 사람의 것이다. 원래 요청한 사람이 정정을 취소하거나, 옛 답변 아래에 새 문장이 나타나지 않는다. */
	@Test void aCorrectionBelongsToTheAdministratorAndKeepsItsOrigin() {
		UUID answer = UUID.randomUUID();
		UUID origin = UUID.randomUUID();
		UUID old = save(member, OLD, origin, answer, null, null);
		approve(old);
		UUID request = UUID.randomUUID();
		service.rewrite(tenant, old, request, admin, finance, NEW, null);
		service.rewrite(tenant, old, request, admin, finance, NEW, null);

		UUID next = successor(old);
		assertThat(row(old)).containsEntry("status", "REPLACED");
		assertThat(row(next)).containsEntry("status", "CONFIRMED").containsEntry("fact", NEW).containsEntry("user_id", admin.userId())
				.containsEntry("thr_id", room).containsEntry("msg_id", origin).containsEntry("ans_msg_id", answer).containsEntry("call_agn", "fin");
		assertThat(row(next).get("salt")).isNotEqualTo(row(old).get("salt"));
		status(HttpStatus.FORBIDDEN, () -> service.cancel(room, next, UUID.randomUUID(), member, "CONFIRMED"));
		assertThat(service.byAnswer(List.of(answer), member.subject()).get(answer)).extracting(MemoryView::id).containsExactly(old);
		assertThat(service.inRoom(room, member).requests()).as("끝난 요청").isEmpty();
		assertThatThrownBy(() -> service.rewrite(tenant, old, request, admin, finance, LATEST, null)).isInstanceOf(KnowledgeRequestConflictException.class);
		refused("MEMORY_STATE_CONFLICT", () -> service.rewrite(tenant, next, UUID.randomUUID(), admin, finance, NEW, null));
		refused("MEMORY_STATE_CONFLICT", () -> service.rewrite(tenant, old, UUID.randomUUID(), admin, finance, LATEST, null));
	}

	@Test void correctingAFactThatHasNotStartedKeepsItsStart() {
		UUID old = save(manager, OLD, UUID.randomUUID(), UUID.randomUUID(), LocalDate.now().plusMonths(1), null);
		service.rewrite(tenant, old, UUID.randomUUID(), admin, finance, NEW, null);
		assertThat(row(successor(old)).get("vld_from")).isEqualTo(row(old).get("vld_from"));
		assertThat(usable(room)).containsExactly(NEW);
	}

	/** 방을 지운 뒤에도 거둘 길이 있어야 노드를 정리할 수 있다. */
	@Test void aMemoryIsCancelledAfterItsRoomIsGoneAndThenTheNodeCloses() {
		UUID memory = save(manager, NEW);
		jdbc.update("delete from thr where id = ?", room);
		var actor = new WorkspaceManagementService.Actor(admin.userId(), admin.subject(), List.of("PLATFORM_ADMIN"), "req-" + UUID.randomUUID());
		assertThatThrownBy(() -> workspaces.deactivateSubtree(actor, finance)).hasFieldOrPropertyWithValue("code", "WORKSPACE_HAS_KNOWLEDGE");

		service.withdraw(tenant, memory, UUID.randomUUID(), admin, finance, null);

		assertThat(row(memory)).containsEntry("status", "CANCELLED");
		workspaces.deactivateSubtree(actor, finance);
		assertThat(jdbc.queryForObject("select status from wrk_node where id = ?", String.class, finance)).isEqualTo("INACTIVE");
	}

	@Test void aCandidateIsRejectedRatherThanCancelledByAnAdministrator() {
		UUID candidate = save(member, NEW);
		refused("MEMORY_STATE_CONFLICT", () -> service.withdraw(tenant, candidate, UUID.randomUUID(), admin, finance, null));
	}

	// ------------------------------------------------------------------ 옮기기

	@Test void movingChangesWhereAMemoryIsUsedAndCancellingItThenRestoresNothing() {
		UUID old = save(manager, OLD);
		UUID next = replacing(manager, NEW, old);
		assertThat(item(next).revives()).isTrue();
		UUID request = UUID.randomUUID();
		service.move(tenant, next, request, admin, finance, sales);
		service.move(tenant, next, request, admin, finance, sales);

		assertThat(usable(room)).isEmpty();
		assertThat(usable(room(sales))).containsExactly(NEW);
		assertThat(reads.confirmed(tenantKey, sales)).singleElement().satisfies(item -> assertThat(item.revives()).isFalse());
		refused("MEMORY_STATE_CONFLICT", () -> service.move(tenant, next, UUID.randomUUID(), admin, finance, sales));
		for (UUID node : List.of(common, root.getId()))
			refused("MEMORY_NODE_NOT_ATTACHABLE", () -> service.move(tenant, next, UUID.randomUUID(), admin, sales, node));

		service.withdraw(tenant, next, UUID.randomUUID(), admin, sales, null);
		assertThat(row(old)).as("다른 노드의 옛 기억은 그대로").containsEntry("status", "REPLACED");
	}

	/** 옮긴 범위는 관리자가 정한 것이라 옮겨 승인한 것과 같다. 방의 노드 경로 안이면 이의 요청은 남길 수 있다. */
	@Test void aMovedMemoryIsNoLongerTheRequesters() {
		WorkspaceNode team = child(nodes.findById(finance).orElseThrow(), "팀");
		room = room(team.getId());
		UUID answer = UUID.randomUUID();
		UUID memory = save(member, OLD, UUID.randomUUID(), answer, null, null);
		approve(memory);
		assertThat(service.byAnswer(List.of(answer), member.subject())).containsKey(answer);

		service.move(tenant, memory, UUID.randomUUID(), admin, team.getId(), finance);

		assertThat(service.byAnswer(List.of(answer), member.subject())).isEmpty();
		status(HttpStatus.FORBIDDEN, () -> service.cancel(room, memory, UUID.randomUUID(), member, "CONFIRMED"));
		object(member, memory, "틀림", null);
		assertThat(row(memory)).containsEntry("status", "CONFIRMED");
	}

	/** 옮겨진 기억을 낡은 창에서 끝내면 두 조직 모두에서 사라진다. 옮긴 쪽을 보고 누른 것만 받고, 앞서 끝난 요청의 재전송은 앞 결과다. */
	@Test void aStaleScreenDoesNotEndAMemoryThatWasMoved() {
		WorkspaceNode team = child(nodes.findById(finance).orElseThrow(), "팀");
		room = room(team.getId());
		UUID memory = save(manager, OLD);
		service.move(tenant, memory, UUID.randomUUID(), admin, team.getId(), finance);

		for (Runnable stale : List.<Runnable>of(
				() -> service.withdraw(tenant, memory, UUID.randomUUID(), admin, team.getId(), null),
				() -> service.rewrite(tenant, memory, UUID.randomUUID(), admin, team.getId(), NEW, null),
				() -> service.correct(room, memory, UUID.randomUUID(), manager, "CONFIRMED", team.getId(), null),
				() -> service.correct(room, memory, UUID.randomUUID(), manager, "CONFIRMED", team.getId(), NEW),
				() -> service.cancel(room, memory, UUID.randomUUID(), manager, "CONFIRMED")))
			refused("MEMORY_STATE_CONFLICT", stale);
		assertThat(row(memory)).containsEntry("status", "CONFIRMED");
		assertThat(service.inRoom(room, manager).memories()).extracting(RoomMemoriesView.Usable::nodeId).containsExactly(finance);

		UUID request = UUID.randomUUID();
		service.rewrite(tenant, memory, request, admin, finance, NEW, null);
		UUID next = successor(memory);
		service.move(tenant, next, UUID.randomUUID(), admin, finance, sales);
		service.rewrite(tenant, memory, request, admin, finance, NEW, null);
		service.withdraw(tenant, next, UUID.randomUUID(), admin, sales, null);
		assertThat(row(next)).containsEntry("status", "CANCELLED");
	}

	// ------------------------------------------------------------------ 지식 감사(#546)

	/** 감사자는 방 참여자가 아니다. 기억을 바꾸는 모든 길의 기록에서 글과 이유, 방을 알 수 없어야 한다. */
	@Test void theAuditShowsWhatHappenedButNoTextReasonOrRoom() {
		UUID rejected = save(member, "비밀 후보");
		service.reject(tenant, rejected, UUID.randomUUID(), admin, "비밀 반려 이유");
		UUID candidate = save(member, "비밀 초안");
		service.confirm(tenant, candidate, UUID.randomUUID(), admin, new Approval("비밀 기억", null, false, null));
		object(member, candidate, "비밀 이의", "비밀 제안");
		service.rejectObjection(tenant, objection(candidate), UUID.randomUUID(), admin, "비밀 답");
		object(member, candidate, "비밀 이의", "비밀 제안");
		service.rewrite(tenant, candidate, UUID.randomUUID(), admin, finance, "비밀 제안", objection(candidate));
		UUID next = successor(candidate);
		service.move(tenant, next, UUID.randomUUID(), admin, finance, sales);
		reverts.revert(tenantKey, admin, seq(next, "NODE_MOVED"), UUID.randomUUID(), "비밀 되돌린 이유");
		service.purge(tenant, next, UUID.randomUUID(), admin, "CONFIRMED");

		KnowledgeAuditView.Changes shown = audits.changes(tenantKey, manager,
				new KnowledgeAuditService.Filter(false, KnowledgeTargetKind.MEMORY, null, null, null, null, true, null)).block();

		assertThat(shown.next()).isNull();
		assertThat(shown.items()).hasSize(audit().size());
		assertThat(shown.items()).extracting(KnowledgeAuditView.Change::action).contains("CREATED", "REJECTED", "CONFIRMED", "OBJECTED",
				"OBJECTION_REJECTED", "OBJECTION_ACCEPTED", "REPLACED", "NODE_MOVED", "DELETED");
		assertThat(shown.items()).allSatisfy(change -> {
			assertThat(change.title()).isNull();
			assertThat(change.reason()).isNull();
			assertThat(change.openable()).isFalse();
		});
		assertThat(shown.items()).filteredOn(change -> List.of("CREATED", "CONFIRMED").contains(change.action())).hasSize(4)
				.allSatisfy(change -> assertThat(change.after().get("grade").asString()).isEqualTo("NORMAL"));
		assertThat(new JsonMapper().writeValueAsString(shown)).doesNotContain("비밀", room.toString());
		assertThat(audit()).as("되돌리며 보낸 이유도 저장하지 않는다").noneMatch(row -> row.contains("비밀"));
	}

	// ------------------------------------------------------------------ 이 변경 되돌리기(#546)

	/** 대체는 저장 · 승인 · 고치기 어느 길이든 옛 기억의 기록 하나에서만 되돌린다. 다시 되돌리면 처음과 같다. */
	@Test void aReplacementGoesBackHoweverItWasMade() {
		for (String way : List.of("저장", "승인", "고치기")) {
			company();
			room = room(finance);
			UUID old = save(manager, OLD);
			UUID next = switch (way) {
				case "저장" -> replacing(manager, NEW, old);
				case "승인" -> replacing(member, NEW, old);
				default -> {
					object(member, old, "틀림", NEW);
					service.rewrite(tenant, old, UUID.randomUUID(), admin, finance, NEW, null);
					yield successor(old);
				}
			};
			if (way.equals("승인")) {
				assertThat(states(next)).as("아직 대체하지 않은 후보").containsExactly(Map.entry("CREATED", Revert.MEMORY));
				approve(next);
			}
			assertThat(states(next)).as(way).containsEntry(way.equals("승인") ? "CONFIRMED" : "CREATED", Revert.TOGETHER);
			assertThat(states(old)).containsEntry("REPLACED", Revert.AVAILABLE).containsEntry("CREATED", Revert.MEMORY);
			if (way.equals("고치기")) assertThat(states(old)).containsEntry("OBJECTION_ACCEPTED", Revert.OBJECTION_CLOSED).containsEntry("OBJECTED", Revert.MEMORY);
			UUID objection = object(member, next, "새것이 틀림", null);

			revert(old, "REPLACED");

			assertThat(row(old)).as(way).containsEntry("status", "CONFIRMED").containsEntry("vld_unt", null).containsEntry("fact", OLD);
			assertThat(row(next)).containsEntry("status", "REPLACED");
			assertThat(objectionRow(objection)).containsEntry("status", "ACCEPTED");
			assertThat(usable(room)).containsExactly(OLD);
			assertThat(states(old)).containsEntry("RESTORED", Revert.TOGETHER).containsEntry("REPLACED", Revert.CHANGED);
			assertThat(changes(old).get(0).after().toString()).contains("\"revertedSeq\":" + changes(old).get(1).seq());

			revert(next, "REPLACED");
			assertThat(row(next)).containsEntry("status", "CONFIRMED").containsEntry("vld_unt", null);
			assertThat(row(old)).containsEntry("status", "REPLACED");
			assertThat(usable(room)).containsExactly(NEW);
			assertThat(objectionRow(objection)).as("받아들인 이의 요청은 다시 열지 않는다").containsEntry("status", "ACCEPTED");
			assertThat(states(old)).as("처음과 같다").containsEntry("REPLACED", Revert.AVAILABLE);
		}
	}

	/** 등급은 저장할 때 정한 그대로다. 플랫폼 관리자가 되돌리므로 기밀이거나 등급이 없어도 승인을 다시 기다리지 않는다(#545). */
	@Test void goingBackKeepsEachGradeAndAsksForNoApproval() {
		UUID old = save(manager, OLD);
		UUID next = saveSeeing(SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.SECRET)), NEW, old);
		assertThat(row(next)).as("기밀은 관리자가 저장해도 후보다").containsEntry("status", "CANDIDATE");
		approve(next);
		Object[] grades = { row(old).get("grd_json"), row(next).get("grd_json") };

		revert(old, "REPLACED");
		assertThat(row(old)).containsEntry("status", "CONFIRMED").containsEntry("grd", "NORMAL").containsEntry("grd_json", grades[0]);
		assertThat(row(next)).containsEntry("status", "REPLACED").containsEntry("grd", "SECRET").containsEntry("grd_json", grades[1]);

		revert(next, "REPLACED");
		assertThat(row(next)).containsEntry("status", "CONFIRMED").containsEntry("grd", "SECRET").containsEntry("grd_json", grades[1]).containsEntry("exp_at", null);
		assertThat(row(old)).containsEntry("status", "REPLACED").containsEntry("grd", "NORMAL");
		assertThat(usable(room)).containsExactly(NEW);

		UUID ungraded = save(manager, LATEST);
		jdbc.update("update knw_mem set grd = null, grd_json = null where id = ?", ungraded);
		service.withdraw(tenant, ungraded, UUID.randomUUID(), admin, finance, null);
		revert(ungraded, "CANCELLED");
		assertThat(row(ungraded)).containsEntry("status", "CONFIRMED").containsEntry("grd", null);
		assertThat(reads.waiting(tenantKey).candidates()).isEmpty();
	}

	/** 새 기억이 그 뒤에 바뀌었으면 옛 기억만 되살릴 수 없다. */
	@Test void aReplacementWhoseNewMemoryChangedDoesNotGoBack() {
		List<Consumer<UUID>> later = List.of(next -> service.rewrite(tenant, next, UUID.randomUUID(), admin, finance, LATEST, null),
				next -> service.move(tenant, next, UUID.randomUUID(), admin, finance, sales),
				next -> service.withdraw(tenant, next, UUID.randomUUID(), admin, finance, null));
		for (var change : later) {
			UUID old = save(manager, OLD);
			UUID next = replacing(manager, NEW, old);
			change.accept(next);
			String status = (String) row(old).get("status");
			assertThat(states(old)).containsEntry("REPLACED", Revert.CHANGED);
			notReverted("KNOWLEDGE_REVERT_CHANGED", () -> revert(old, "REPLACED"));
			assertThat(row(old)).containsEntry("status", status);
		}
	}

	@Test void aCancelledMemoryIsConfirmedAgainAndCanBeCancelledAgain() {
		UUID memory = save(manager, OLD);
		service.withdraw(tenant, memory, UUID.randomUUID(), admin, finance, null);

		revert(memory, "CANCELLED");
		assertThat(row(memory)).containsEntry("status", "CONFIRMED").containsEntry("vld_unt", null).containsEntry("apv_user_id", manager.userId());
		assertThat(usable(room)).containsExactly(OLD);
		assertThat(states(memory)).containsEntry("RESTORED", Revert.AVAILABLE).containsEntry("CANCELLED", Revert.CHANGED);

		service.move(tenant, memory, UUID.randomUUID(), admin, finance, sales);
		assertThat(states(memory)).as("옮긴 뒤").containsEntry("RESTORED", Revert.CHANGED);
		notReverted("KNOWLEDGE_REVERT_CHANGED", () -> revert(memory, "RESTORED"));
		revert(memory, "NODE_MOVED");

		revert(memory, "RESTORED");
		assertThat(row(memory)).containsEntry("status", "CANCELLED");
		assertThat(states(memory)).containsEntry("RESTORED", Revert.CHANGED).containsEntry("CANCELLED", Revert.AVAILABLE);
		assertThat(actions(memory)).containsExactly("CREATED", "CANCELLED", "RESTORED", "NODE_MOVED", "NODE_MOVED", "CANCELLED");
	}

	/** 처음 취소한 기록에서 되돌리면, 그 기록이 본 적 없는 조직에서 되살아난다. */
	@Test void anOldCancellationDoesNotReviveAMemoryInAnotherNode() {
		UUID memory = save(manager, OLD);
		service.withdraw(tenant, memory, UUID.randomUUID(), admin, finance, null);
		long first = seq(memory, "CANCELLED");
		revert(memory, "CANCELLED");
		service.move(tenant, memory, UUID.randomUUID(), admin, finance, sales);
		service.withdraw(tenant, memory, UUID.randomUUID(), admin, sales, null);

		assertThat(changes(memory)).filteredOn(change -> change.action().equals("CANCELLED")).extracting(KnowledgeAuditView.Change::revert)
				.containsExactly(Revert.AVAILABLE, Revert.CHANGED);
		notReverted("KNOWLEDGE_REVERT_CHANGED", () -> reverts.revert(tenantKey, admin, first, UUID.randomUUID(), null));
	}

	/** 승인을 거치지 않은 것이 되돌리기로 확정되면 안 된다. */
	@Test void aRequestThatWasNeverApprovedDoesNotComeBack() {
		UUID withdrawn = save(member, OLD);
		service.cancel(room, withdrawn, UUID.randomUUID(), member, "CANDIDATE");
		UUID rejected = save(member, NEW);
		service.reject(tenant, rejected, UUID.randomUUID(), admin, "근거 없음");
		UUID expired = save(member, LATEST);
		jdbc.update("update knw_mem set exp_at = now() where id = ?", expired);
		service.expire();

		Map.of(withdrawn, "CANCELLED", rejected, "REJECTED", expired, "EXPIRED").forEach((memory, action) -> {
			assertThat(states(memory)).containsEntry(action, Revert.REQUEST);
			notReverted("KNOWLEDGE_REVERT_UNAVAILABLE", () -> revert(memory, action));
			assertThat(row(memory)).containsEntry("status", action);
		});
	}

	/** 취소하면 이전 기억이 되살아난다. 그것이나 그 뒤를 이은 것이 쓰이는 동안은, 다른 조직에 있어도 되살리지 않는다. */
	@Test void aCancelledMemoryStaysOutWhileItsLineIsInUse() {
		UUID first = save(manager, OLD);
		UUID second = replacing(manager, NEW, first);
		service.withdraw(tenant, second, UUID.randomUUID(), admin, finance, null);
		assertThat(states(first)).containsEntry("RESTORED", Revert.REVIVED);
		assertThat(states(second)).containsEntry("CANCELLED", Revert.SUCCEEDED);

		UUID third = replacing(manager, LATEST, first);
		service.move(tenant, third, UUID.randomUUID(), admin, finance, sales);
		assertThat(states(second)).containsEntry("CANCELLED", Revert.SUCCEEDED);
		notReverted("KNOWLEDGE_REVERT_CHANGED", () -> revert(second, "CANCELLED"));

		service.withdraw(tenant, third, UUID.randomUUID(), admin, sales, null);
		revert(second, "CANCELLED");
		assertThat(usable(room)).containsExactly(NEW);

		UUID objection = object(member, second, "틀림", null);
		revert(second, "RESTORED");
		assertThat(usable(room)).as("되돌리기 전처럼 이전 기억도 쓰지 않는다").isEmpty();
		assertThat(row(first)).containsEntry("status", "REPLACED");
		assertThat(objectionRow(objection)).containsEntry("status", "ACCEPTED");
	}

	/** 대체하려던 기억이 취소된 뒤 대체하지 않고 승인하면 둘의 연결이 끊긴다. 그래도 취소를 되돌려 둘이 함께 쓰이면 안 된다. */
	@Test void aCancelledMemoryStaysOutWhileTheOneMeantToReplaceItIsInUse() {
		UUID old = save(manager, OLD);
		UUID next = replacing(member, NEW, old);
		service.withdraw(tenant, old, UUID.randomUUID(), admin, finance, null);
		service.confirm(tenant, next, UUID.randomUUID(), admin, new Approval(null, null, true, null));
		assertThat(row(next)).containsEntry("prv_id", null);

		assertThat(states(old)).containsEntry("CANCELLED", Revert.SUCCEEDED);
		notReverted("KNOWLEDGE_REVERT_CHANGED", () -> revert(old, "CANCELLED"));
		service.rewrite(tenant, next, UUID.randomUUID(), admin, finance, LATEST, null);
		assertThat(states(old)).as("그 기억을 고친 뒤").containsEntry("CANCELLED", Revert.SUCCEEDED);

		service.move(tenant, successor(next), UUID.randomUUID(), admin, finance, sales);
		assertThat(states(old)).as("다른 조직으로 옮긴 뒤").containsEntry("CANCELLED", Revert.AVAILABLE);
		revert(old, "CANCELLED");
		assertThat(usable(room)).containsExactly(OLD);
	}

	/** 반대로, 대체하려던 쪽을 취소한 뒤 옛 기억을 되살렸어도 둘이 함께 쓰이면 안 된다. */
	@Test void theOneMeantToReplaceStaysOutWhileTheOldMemoryIsInUse() {
		UUID old = save(manager, OLD);
		UUID next = replacing(member, NEW, old);
		service.withdraw(tenant, old, UUID.randomUUID(), admin, finance, null);
		service.confirm(tenant, next, UUID.randomUUID(), admin, new Approval(null, null, true, null));
		service.withdraw(tenant, next, UUID.randomUUID(), admin, finance, null);
		assertThat(states(next)).containsEntry("CANCELLED", Revert.AVAILABLE);

		revert(old, "CANCELLED");
		assertThat(states(next)).containsEntry("CANCELLED", Revert.SUCCEEDED);
		notReverted("KNOWLEDGE_REVERT_CHANGED", () -> revert(next, "CANCELLED"));
		service.rewrite(tenant, old, UUID.randomUUID(), admin, finance, LATEST, null);
		assertThat(states(next)).as("옛 기억을 고친 뒤").containsEntry("CANCELLED", Revert.SUCCEEDED);
		assertThat(usable(room)).containsExactly(LATEST);

		service.move(tenant, successor(old), UUID.randomUUID(), admin, finance, sales);
		assertThat(states(next)).as("다른 조직으로 옮긴 뒤").containsEntry("CANCELLED", Revert.AVAILABLE);
	}

	/** 대체됐어도 앞날까지 쓰이는 기억이 있으면 취소를 되돌리지 않는다. */
	@Test void aCancelledMemoryStaysOutWhileAReplacedOneIsStillUsed() {
		UUID first = save(manager, OLD);
		UUID cancelled = replacing(manager, NEW, first);
		service.withdraw(tenant, cancelled, UUID.randomUUID(), admin, finance, null);
		UUID third = replacing(manager, LATEST, first);
		UUID later = save(manager, "기준은 900만 원이다", UUID.randomUUID(), UUID.randomUUID(), LocalDate.now().plusMonths(1), third.toString());
		service.move(tenant, later, UUID.randomUUID(), admin, finance, sales);
		service.withdraw(tenant, later, UUID.randomUUID(), admin, sales, null);
		assertThat(usable(room)).containsExactly(LATEST);

		assertThat(states(cancelled)).containsEntry("CANCELLED", Revert.SUCCEEDED);
		notReverted("KNOWLEDGE_REVERT_CHANGED", () -> revert(cancelled, "CANCELLED"));
		assertThat(usable(room)).containsExactly(LATEST);
	}

	/** 앞선 날짜로 대체돼 시작과 함께 끝난 기억은 되돌려 끝난 것이 아니다. 건너뛰면 그것에 밀려난 옛 기억이 다시 쓰인다. */
	@Test void aMemoryReplacedFromAnEarlierDateStillHidesTheOneBeforeIt() {
		UUID oldest = save(manager, OLD);
		UUID later = save(manager, NEW, UUID.randomUUID(), UUID.randomUUID(), LocalDate.now().plusMonths(1), oldest.toString());
		UUID now = replacing(manager, LATEST, later);
		UUID earlier = save(manager, "기준은 900만 원이다", UUID.randomUUID(), UUID.randomUUID(), LocalDate.now().minusDays(1), now.toString());
		assertThat(row(now).get("vld_unt")).isEqualTo(row(now).get("vld_from"));
		service.purge(tenant, now, UUID.randomUUID(), admin, "REPLACED");
		service.withdraw(tenant, earlier, UUID.randomUUID(), admin, finance, null);

		assertThat(usable(room)).isEmpty();
	}

	/** 관리 화면의 어느 보기에서 열지. */
	@Test void aChangeSaysWhereItsMemoryIsNow() {
		UUID memory = save(member, OLD);
		assertThat(place(memory)).isEqualTo(KnowledgeAuditView.MemoryPlace.WAITING);
		approve(memory);
		assertThat(place(memory)).isEqualTo(KnowledgeAuditView.MemoryPlace.CONFIRMED);
		UUID objection = object(member, memory, "틀림", null);
		assertThat(place(memory)).as("이의 요청은 승인 대기에서 처리한다").isEqualTo(KnowledgeAuditView.MemoryPlace.WAITING);
		service.rejectObjection(tenant, objection, UUID.randomUUID(), admin, "맞음");
		assertThat(place(memory)).isEqualTo(KnowledgeAuditView.MemoryPlace.CONFIRMED);
		service.withdraw(tenant, memory, UUID.randomUUID(), admin, finance, null);
		assertThat(place(memory)).isEqualTo(KnowledgeAuditView.MemoryPlace.ENDED);
		service.purge(tenant, memory, UUID.randomUUID(), admin, "CANCELLED");
		assertThat(place(memory)).isNull();
	}

	private KnowledgeAuditView.MemoryPlace place(UUID memory) {
		List<KnowledgeAuditView.Change> changes = changes(memory);
		assertThat(changes).extracting(KnowledgeAuditView.Change::memoryPlace).as("모든 기록이 지금의 것을 가리킨다").containsOnly(changes.get(0).memoryPlace());
		return changes.get(0).memoryPlace();
	}

	private boolean undone(UUID memory) {
		return jdbc.queryForObject("select vld_unt < vld_from from knw_mem where id = ?", Boolean.class, memory);
	}

	@Test void aMovedMemoryGoesBackToItsNode() {
		UUID memory = save(manager, OLD);
		service.move(tenant, memory, UUID.randomUUID(), admin, finance, sales);
		revert(memory, "NODE_MOVED");

		assertThat(row(memory)).containsEntry("wrk_node_id", finance).containsEntry("status", "CONFIRMED");
		assertThat(changes(memory)).extracting(KnowledgeAuditView.Change::action, KnowledgeAuditView.Change::revert).containsExactly(
				tuple("NODE_MOVED", Revert.AVAILABLE), tuple("NODE_MOVED", Revert.CHANGED), tuple("CREATED", Revert.MEMORY));
	}

	@Test void aMemoryDoesNotGoBackToAClosedNode() {
		UUID cancelled = save(manager, OLD);
		UUID moved = save(manager, NEW);
		service.withdraw(tenant, cancelled, UUID.randomUUID(), admin, finance, null);
		service.move(tenant, moved, UUID.randomUUID(), admin, finance, sales);
		jdbc.update("delete from thr where id = ?", room);
		close(finance);

		Map.of(cancelled, "CANCELLED", moved, "NODE_MOVED").forEach((memory, action) -> {
			assertThat(states(memory)).containsEntry(action, Revert.NODE_CLOSED);
			notReverted("KNOWLEDGE_REVERT_UNAVAILABLE", () -> revert(memory, action));
		});
		assertThat(row(moved)).containsEntry("wrk_node_id", sales);
	}

	@Test void aPurgedMemoryHasNothingToGoBackTo() {
		UUID old = save(manager, OLD);
		UUID next = replacing(manager, NEW, old);
		service.purge(tenant, old, UUID.randomUUID(), admin, "REPLACED");
		UUID cancelled = save(manager, LATEST);
		service.withdraw(tenant, cancelled, UUID.randomUUID(), admin, finance, null);
		service.purge(tenant, cancelled, UUID.randomUUID(), admin, "CANCELLED");

		assertThat(states(old).values()).containsOnly(Revert.DELETED);
		assertThat(states(cancelled).values()).containsOnly(Revert.DELETED);
		notReverted("KNOWLEDGE_REVERT_UNAVAILABLE", () -> revert(old, "REPLACED"));
		notReverted("KNOWLEDGE_REVERT_UNAVAILABLE", () -> revert(cancelled, "CANCELLED"));
		assertThat(row(next)).containsEntry("status", "CONFIRMED");
	}

	/** 되돌려 끝난 기억은 쓰인 날이 없던 것이다. 뒤를 이은 것으로 세면, 옛 기억을 앞날부터 바꿀 때 그날까지 옛 기억이 빠진다. */
	@Test void anUndoneReplacementDoesNotHideTheOldMemoryLater() {
		UUID old = save(manager, OLD);
		UUID wrong = save(manager, NEW, UUID.randomUUID(), UUID.randomUUID(), LocalDate.now().minusDays(30), old.toString());
		revert(old, "REPLACED");
		assertThat(undone(wrong)).isTrue();

		save(manager, LATEST, UUID.randomUUID(), UUID.randomUUID(), LocalDate.now().plusMonths(1), old.toString());
		assertThat(usable(room)).containsExactlyInAnyOrder(OLD, LATEST);
	}

	/** 앞날부터 바뀌는 대체를 되돌리면 새 기억은 그날이 와도 쓰이지 않는다. */
	@Test void aReplacementThatHasNotStartedNeverStarts() {
		UUID old = save(manager, OLD);
		UUID next = save(manager, NEW, UUID.randomUUID(), UUID.randomUUID(), LocalDate.now().plusMonths(1), old.toString());
		assertThat(usable(room)).containsExactlyInAnyOrder(OLD, NEW);
		revert(old, "REPLACED");
		assertThat(row(old)).containsEntry("vld_unt", null);
		assertThat(undone(next)).isTrue();
		assertThat(usable(room)).containsExactly(OLD);
	}

	@Test void pressingRevertTwiceChangesTheMemoryOnce() throws Exception {
		UUID old = save(manager, OLD);
		UUID next = replacing(manager, NEW, old);
		long seq = seq(old, "REPLACED");
		UUID request = UUID.randomUUID();
		Runnable same = () -> reverts.revert(tenantKey, admin, seq, request, null);
		assertThat(together(same, same)).containsOnly("끝");
		assertThat(actions(old)).containsExactly("CREATED", "REPLACED", "RESTORED");

		long back = seq(next, "REPLACED");
		Runnable other = () -> reverts.revert(tenantKey, admin, back, UUID.randomUUID(), null);
		assertThat(together(other, other)).filteredOn("끝"::equals).hasSize(1);
		assertThat(actions(next)).containsExactly("CREATED", "REPLACED", "RESTORED");
		same.run();
		assertThat(row(old)).as("앞서 끝난 요청의 재전송은 아무것도 바꾸지 않는다").containsEntry("status", "REPLACED");
	}

	/** 이어진 두 기억이 서로 다른 조직에서 취소됐으면, 겹쳐 되살려도 하나만 살아난다. */
	@Test void overlappingRevertsInDifferentNodesReviveOnlyOne() throws Exception {
		UUID old = save(manager, OLD);
		UUID next = replacing(manager, NEW, old);
		service.withdraw(tenant, next, UUID.randomUUID(), admin, finance, null);
		service.move(tenant, old, UUID.randomUUID(), admin, finance, sales);
		service.withdraw(tenant, old, UUID.randomUUID(), admin, sales, null);
		long first = seq(old, "CANCELLED");
		long second = seq(next, "CANCELLED");

		List<Object> results = together(() -> reverts.revert(tenantKey, admin, first, UUID.randomUUID(), null),
				() -> reverts.revert(tenantKey, admin, second, UUID.randomUUID(), null));

		assertThat(results).filteredOn("끝"::equals).hasSize(1);
		assertThat(results).filteredOn(KnowledgeRevertException.class::isInstance).hasSize(1);
		assertThat(List.of(row(old).get("status"), row(next).get("status"))).containsExactlyInAnyOrder("CONFIRMED", "CANCELLED");
	}

	/** 그 기억의 가장 최근 기록 가운데 그 동작인 것을 되돌린다. 기억은 이유가 없어도 된다. */
	private void revert(UUID memory, String action) {
		reverts.revert(tenantKey, admin, seq(memory, action), UUID.randomUUID(), null);
	}

	private long seq(UUID memory, String action) {
		return jdbc.queryForObject("select max(seq) from knw_adt where trg_kind = 'MEMORY' and trg_id = ? and evt_kind = ?", Long.class, memory, action);
	}

	/** 감사 화면이 읽는 그 기억의 기록. 최근 것부터. */
	private List<KnowledgeAuditView.Change> changes(UUID memory) {
		List<Long> mine = jdbc.queryForList("select seq from knw_adt where trg_kind = 'MEMORY' and trg_id = ?", Long.class, memory);
		return audits.changes(tenantKey, admin, new KnowledgeAuditService.Filter(false, KnowledgeTargetKind.MEMORY, null, null, null, null, true, null))
				.block().items().stream().filter(change -> mine.contains(change.seq())).toList();
	}

	/** 동작마다 가장 최근 기록이 되돌릴 수 있는가. */
	private Map<String, Revert> states(UUID memory) {
		Map<String, Revert> states = new LinkedHashMap<>();
		changes(memory).forEach(change -> states.putIfAbsent(change.action(), change.revert()));
		return states;
	}

	private static void notReverted(String code, Runnable call) {
		assertThatThrownBy(call::run).isInstanceOfSatisfying(KnowledgeRevertException.class, error -> assertThat(error.getCode()).isEqualTo(code));
	}

	// ------------------------------------------------------------------ 완전 삭제

	@Test void purgingLeavesTheSentenceNowhere() {
		UUID old = save(manager, OLD);
		object(member, old, "기준이 바뀌었습니다", NEW);
		UUID next = replacing(manager, NEW, old);
		object(member, next, "비밀 이유", LATEST);
		service.rejectObjection(tenant, objection(next), UUID.randomUUID(), admin, "비밀 답");
		UUID request = UUID.randomUUID();

		service.purge(tenant, next, request, admin, "CONFIRMED");
		service.purge(tenant, next, request, admin, "CONFIRMED");

		assertThat(row(next)).containsEntry("status", "CANCELLED").containsEntry("fact", null).containsEntry("salt", null);
		assertThat(row(old)).as("쓰이던 기억을 지우면 취소처럼 이전 것이 살아난다").containsEntry("status", "CONFIRMED");
		List<String> everything = new ArrayList<>(audit());
		for (String table : List.of("knw_mem", "knw_mem_obj"))
			everything.addAll(jdbc.queryForList("select row_to_json(t)::text from " + table + " t where tnn_id = ?", String.class, tenant));
		assertThat(everything).noneMatch(line -> line.contains("500만") || line.contains("700만") || line.contains("비밀"));
		assertThat(actions(next)).contains("DELETED");
		refused("MEMORY_STATE_CONFLICT", () -> service.purge(tenant, next, UUID.randomUUID(), admin, "CANCELLED"));
		assertThat(reads.ended(tenantKey, null)).as("이미 지운 것").isEmpty();
		assertThat(service.inRoom(room, member).objections()).extracting(RoomMemoriesView.Objection::fact).containsExactly(null, OLD);
	}

	/** 지운 문장이나 거기서 다듬은 제안은 다른 기억에 달린 이의 요청에도 남지 않는다. salt가 남으면 변경 기록의 해시로 맞춰 볼 수 있다. */
	@Test void purgingErasesObjectionsOnOtherMemoriesThatCarryTheSentence() {
		// 뒤를 이은 기억에 옛 문장으로 되돌려 달라고 한 것
		UUID first = save(manager, OLD);
		UUID second = replacing(manager, NEW, first);
		UUID back = object(member, second, "되돌려 주세요", "  품의 기준은   300만 원이다");
		// 관계없는 기억에 같은 문장을 제안한 것. 아직 열려 있다
		UUID other = save(manager, "다른 사실");
		UUID open = object(member, other, "이게 맞습니다", OLD);
		UUID unrelated = object(join(actor()), other, "그대로 둘 이유", "그대로 둘 문장");
		service.rejectObjection(tenant, back, UUID.randomUUID(), admin, "아닙니다");

		service.purge(tenant, first, UUID.randomUUID(), admin, "REPLACED");

		for (UUID erased : List.of(back, open)) assertErased(erased);
		assertThat(objectionRow(unrelated)).containsEntry("rsn", "그대로 둘 이유").containsEntry("fact", "그대로 둘 문장").doesNotContainEntry("salt", null);
		assertThat(reads.waiting(tenantKey).objections()).extracting(KnowledgeMemoriesView.Objection::id, KnowledgeMemoriesView.Objection::reason)
				.containsExactly(tuple(open, null), tuple(unrelated, "그대로 둘 이유"));
		service.rejectObjection(tenant, open, UUID.randomUUID(), admin, "맞는 기억입니다");
		assertThat(objectionRow(open)).containsEntry("status", "REJECTED");
	}

	/** 관리자가 제안을 다듬어 받아들였으면 문장이 서로 다르다. 되살아난 뒤 따로 받아들인 요청은 다른 기억의 것이다. */
	@Test void purgingErasesTheProposalTheMemoryCameFromAndNoOther() {
		UUID memory = save(manager, OLD);
		UUID earlier = object(member, memory, "앞 이유", "앞 제안");
		service.rewrite(tenant, memory, UUID.randomUUID(), admin, finance, "앞 제안을 다듬음", earlier);
		UUID result = successor(memory);
		service.withdraw(tenant, result, UUID.randomUUID(), admin, finance, null);
		UUID later = object(member, memory, "뒤 이유", "뒤 제안");
		service.rewrite(tenant, memory, UUID.randomUUID(), admin, finance, "뒤 제안을 다듬음", later);

		service.purge(tenant, result, UUID.randomUUID(), admin, "CANCELLED");

		assertErased(earlier);
		assertThat(objectionRow(later)).containsEntry("fact", "뒤 제안").containsEntry("rsn", "뒤 이유");
	}

	/** 대체하지 않고 확정하면 이전 기억과의 연결이 끊긴다. 그래도 이전 기억에 남긴 같은 문장을 찾아 지운다. */
	@Test void purgingReachesTheOldMemoryEvenAfterTheTieWasCut() {
		UUID old = save(manager, OLD);
		UUID proposal = object(member, old, "올랐습니다", NEW);
		UUID candidate = replacing(member, NEW, old);
		service.withdraw(tenant, old, UUID.randomUUID(), admin, finance, null);
		service.confirm(tenant, candidate, UUID.randomUUID(), admin, new Approval(null, null, true, null));

		service.purge(tenant, candidate, UUID.randomUUID(), admin, "CONFIRMED");

		assertErased(proposal);
	}

	/** 연결을 끊으면서 문장도 고쳐 승인했으면, 고치기 전과 같은 문장을 제안한 요청을 승인 기록의 해시로 찾는다. */
	@Test void purgingAlsoErasesObjectionsThatCarryTheWordingBeforeApproval() {
		UUID old = save(manager, OLD);
		UUID proposal = object(member, old, "올랐습니다", NEW);
		UUID unrelated = object(join(actor()), old, "그대로 둘 이유", LATEST);
		UUID candidate = replacing(member, NEW, old);
		service.withdraw(tenant, old, UUID.randomUUID(), admin, finance, null);
		service.confirm(tenant, candidate, UUID.randomUUID(), admin, new Approval("품의 기준은 오백만 원이다", null, true, null));

		service.purge(tenant, candidate, UUID.randomUUID(), admin, "CONFIRMED");

		assertErased(proposal);
		assertThat(objectionRow(unrelated)).containsEntry("fact", LATEST);
	}

	/** 대체된 가운데 것을 지워도 상태가 남아야 맨 처음 것이 다시 쓰이지 않는다. */
	@Test void purgingTheMiddleOfAChainDoesNotBringBackTheFirst() {
		UUID first = save(manager, OLD);
		UUID second = save(manager, NEW, UUID.randomUUID(), UUID.randomUUID(), LocalDate.now().plusMonths(2), first.toString());
		UUID third = replacing(manager, LATEST, second);
		assertThat(usable(room)).containsExactly(LATEST);

		refused("MEMORY_STATE_CONFLICT", () -> service.purge(tenant, second, UUID.randomUUID(), admin, "CONFIRMED"));
		service.purge(tenant, second, UUID.randomUUID(), admin, "REPLACED");

		assertThat(row(second)).containsEntry("status", "REPLACED").containsEntry("fact", null);
		assertThat(usable(room)).containsExactly(LATEST);
		assertThat(reads.history(tenantKey, third).lineage()).extracting(KnowledgeMemoriesView.Version::id, KnowledgeMemoriesView.Version::fact)
				.containsExactly(tuple(first, OLD), tuple(second, null), tuple(third, LATEST));
		service.withdraw(tenant, third, UUID.randomUUID(), admin, finance, null);
		assertThat(row(second)).as("지운 것은 되살리지 않는다").containsEntry("status", "REPLACED");
	}

	// ------------------------------------------------------------------ 예전 답변의 근거(#625)

	@Test void aReplacedCancelledOrPurgedMemoryIsEnded() {
		UUID old = save(manager, OLD);
		UUID next = replacing(manager, NEW, old);
		UUID cancelled = save(manager, "출장비는 월말에 정산한다");
		service.withdraw(tenant, cancelled, UUID.randomUUID(), admin, finance, null);
		UUID purged = save(manager, "휴가는 사흘 전에 신청한다");
		service.purge(tenant, purged, UUID.randomUUID(), admin, "CONFIRMED");

		assertThat(ended(old, next, cancelled, purged)).containsExactlyInAnyOrder(old, cancelled, purged);
	}

	/** 새 기준이 시작하기 전이라 아직 쓰이던 기억도, 문장을 지우면 그 순간 쓰이지 않는다. */
	@Test void purgingAReplacedMemoryStillInForceEndsItAtOnce() {
		UUID old = save(manager, OLD);
		UUID next = replacing(manager, NEW, old, LocalDate.now().plusMonths(1));
		assertThat(ended(old, next)).isEmpty();

		service.purge(tenant, old, UUID.randomUUID(), admin, "REPLACED");

		assertThat(ended(old, next)).containsExactly(old);
	}

	/** 시작하기 전에 더 이른 날의 기억으로 바뀌면 쓰일 날이 없다. 유효 종료가 앞날이어도 그렇다. */
	@Test void aReplacementReplacedBeforeItStartedIsEnded() {
		UUID first = save(manager, OLD);
		UUID second = replacing(manager, NEW, first, LocalDate.now().plusMonths(2));
		UUID third = replacing(manager, LATEST, second, LocalDate.now().plusMonths(1));

		assertThat(ended(first, second, third)).containsExactly(second);
	}

	@Test void aMovedOrReassignedMemoryIsNotEnded() {
		UUID moved = save(manager, OLD);
		service.move(tenant, moved, UUID.randomUUID(), admin, finance, sales);
		UUID reassigned = save(manager, NEW);
		service.changeAgents(tenant, reassigned, UUID.randomUUID(), admin, Set.of("fin"), Set.of("law"));

		assertThat(ended(moved, reassigned)).isEmpty();
	}

	@Test void aMemoryBroughtBackIsNotEndedButTheUndoneOneIs() {
		UUID old = save(manager, OLD);
		UUID next = replacing(manager, NEW, old);
		service.withdraw(tenant, next, UUID.randomUUID(), admin, finance, null);
		assertThat(ended(old, next)).as("새 기억을 취소함").containsExactly(next);

		UUID cancelled = save(manager, "출장비는 월말에 정산한다");
		service.withdraw(tenant, cancelled, UUID.randomUUID(), admin, finance, null);
		revert(cancelled, "CANCELLED");
		assertThat(ended(cancelled)).as("취소를 되돌림").isEmpty();

		UUID kept = save(manager, "휴가는 사흘 전에 신청한다");
		UUID undone = replacing(manager, "휴가는 하루 전에 신청한다", kept, LocalDate.now().plusMonths(1));
		revert(kept, "REPLACED");
		assertThat(ended(kept, undone)).as("앞날에 시작하는 대체를 되돌림").containsExactly(undone);

		UUID left = save(manager, "회의는 월요일에 한다");
		UUID moved = replacing(manager, "회의는 화요일에 한다", left);
		service.move(tenant, moved, UUID.randomUUID(), admin, finance, sales);
		service.withdraw(tenant, moved, UUID.randomUUID(), admin, sales, null);
		assertThat(ended(left, moved)).as("다른 조직으로 옮긴 뒤 취소하면 옛 기억은 되살아나지 않는다").containsExactlyInAnyOrder(left, moved);
	}

	@Test void aLaterReplacementEndsTheOldMemoryOnlyOnceItStarts() {
		UUID old = save(manager, "회의는 월요일에 한다");
		UUID next = replacing(manager, "회의는 화요일에 한다", old, LocalDate.now().plusMonths(1));
		UUID postponed = replacing(manager, "회의는 수요일에 한다", next, LocalDate.now().plusMonths(2));
		assertThat(ended(old, next, postponed)).as("아직 아무것도 시작하지 않음").isEmpty();
		jdbc.update("update knw_mem set vld_unt = now() where id = ?", old);
		jdbc.update("update knw_mem set vld_from = now() where id = ?", next);
		assertThat(ended(old, next, postponed)).as("그날이 됨").containsExactly(old);

		UUID first = save(manager, OLD);
		UUID second = replacing(manager, NEW, first, LocalDate.now().plusMonths(2));
		UUID third = replacing(manager, LATEST, second, LocalDate.now().plusMonths(1));
		jdbc.update("update knw_mem set vld_from = now() where id = ?", third);
		assertThat(ended(first, second, third)).as("더 이른 것이 먼저 시작함").containsExactlyInAnyOrder(first, second);

		service.withdraw(tenant, third, UUID.randomUUID(), admin, finance, null);
		assertThat(row(first)).containsEntry("status", "REPLACED");
		assertThat(ended(first, second, third)).as("그것을 취소하면 다시 쓰인다").containsExactly(third);
	}

	/** 여러 사슬을 한 번에 물어도 다른 사슬의 뒤 기억 때문에 끝난 것이 되지 않는다. */
	@Test void chainsAskedTogetherDoNotMix() {
		LocalDate today = LocalDate.now();
		UUID waiting = save(manager, "가"), waitingNext = replacing(manager, "나", waiting, today.plusMonths(1));
		UUID passed = save(manager, "다"), skipped = replacing(manager, "라", passed, today.plusMonths(2));
		UUID started = replacing(manager, "마", skipped, today.plusMonths(1));
		jdbc.update("update knw_mem set vld_from = now() where id = ?", started);
		UUID revived = save(manager, "바"), undone = replacing(manager, "사", revived, today.minusDays(30));
		revert(revived, "REPLACED");
		UUID revivedNext = replacing(manager, "아", revived, today.plusMonths(1));
		UUID replaced = save(manager, "자"), current = replacing(manager, "차", replaced);
		UUID cancelled = save(manager, "카");
		service.withdraw(tenant, cancelled, UUID.randomUUID(), admin, finance, null);
		UUID purged = save(manager, "타"), purgedNext = replacing(manager, "파", purged, today.plusMonths(1));
		service.purge(tenant, purged, UUID.randomUUID(), admin, "REPLACED");
		UUID moved = save(manager, "하");
		service.move(tenant, moved, UUID.randomUUID(), admin, finance, sales);
		UUID untilUnknown = save(manager, "거"), successor = replacing(manager, "너", untilUnknown);
		jdbc.update("update knw_mem set vld_unt = null where id = ?", untilUnknown);
		// 시작하기 전에 더 뒤로 미룸
		UUID delayed = save(manager, "더"), delayedNext = replacing(manager, "러", delayed, today.plusMonths(1));
		UUID delayedLast = replacing(manager, "머", delayedNext, today.plusMonths(2));
		// 먼저 시작한 것을 취소해, 대체된 채로 다시 쓰임
		UUID again = save(manager, "버"), againNext = replacing(manager, "서", again, today.plusMonths(2));
		UUID withdrawn = replacing(manager, "어", againNext, today.plusMonths(1));
		jdbc.update("update knw_mem set vld_from = now() where id = ?", withdrawn);
		service.withdraw(tenant, withdrawn, UUID.randomUUID(), admin, finance, null);
		UUID purgedLive = save(manager, "저");
		service.purge(tenant, purgedLive, UUID.randomUUID(), admin, "CONFIRMED");
		UUID left = save(manager, "처"), movedNext = replacing(manager, "커", left);
		service.move(tenant, movedNext, UUID.randomUUID(), admin, finance, sales);
		service.withdraw(tenant, movedNext, UUID.randomUUID(), admin, sales, null);
		UUID reassigned = save(manager, "터");
		service.changeAgents(tenant, reassigned, UUID.randomUUID(), admin, Set.of("fin"), Set.of("law"));
		UUID confirmedAgain = save(manager, "퍼");
		service.withdraw(tenant, confirmedAgain, UUID.randomUUID(), admin, finance, null);
		revert(confirmedAgain, "CANCELLED");

		assertThat(ended(waiting, waitingNext, passed, skipped, started, revived, undone, revivedNext, replaced, current, cancelled, purged, purgedNext,
				moved, untilUnknown, successor, delayed, delayedNext, delayedLast, again, againNext, withdrawn, purgedLive, left, movedNext, reassigned,
				confirmedAgain)).containsExactlyInAnyOrder(passed, skipped, undone, replaced, cancelled, purged, untilUnknown, withdrawn, purgedLive, left,
						movedNext);
	}

	// ------------------------------------------------------------------ 이의 요청

	@Test void aMemberObjectsAndSeesHowItWasHandled() {
		UUID memory = save(manager, OLD);
		assertThat(service.inRoom(room, member).memories()).singleElement().satisfies(each -> {
			assertThat(each.action()).isEqualTo(RoomMemoriesView.Action.OBJECT);
			assertThat(each.objected()).isFalse();
		});
		status(HttpStatus.FORBIDDEN, () -> service.correct(room, memory, UUID.randomUUID(), member, "CONFIRMED", finance, null));
		UUID request = UUID.randomUUID();
		service.object(room, memory, request, member, "올랐습니다", NEW);
		service.object(room, memory, request, member, "올랐습니다", NEW);
		assertThatThrownBy(() -> service.object(room, memory, request, member, "올랐습니다", null)).isInstanceOf(KnowledgeRequestConflictException.class);
		refused("MEMORY_OBJECTION_OPEN", () -> object(member, memory, "또", null));
		assertThat(usable(room)).as("처리될 때까지 쓰인다").containsExactly(OLD);

		service.rejectObjection(tenant, objection(memory), UUID.randomUUID(), admin, "아직 300만 원입니다");
		assertThat(service.inRoom(room, member).objections()).singleElement().satisfies(mine -> {
			assertThat(mine.status()).isEqualTo("REJECTED");
			assertThat(mine.answer()).isEqualTo("아직 300만 원입니다");
		});

		object(member, memory, "정말 올랐습니다", NEW);
		service.rewrite(tenant, memory, UUID.randomUUID(), admin, finance, NEW, objection(memory));
		assertThat(service.inRoom(room, member).objections()).extracting(RoomMemoriesView.Objection::status).containsExactly("ACCEPTED", "REJECTED");
		assertThat(actions(memory)).containsExactly("CREATED", "OBJECTED", "OBJECTION_REJECTED", "OBJECTED", "OBJECTION_ACCEPTED", "REPLACED");
		assertThat(audit()).noneMatch(line -> line.contains("올랐습니다") || line.contains("만 원"));
		// 관리자가 모르던 방이 이력으로 드러나지 않는다.
		assertThat(reads.history(tenantKey, memory).events()).isNotEmpty().noneMatch(event -> event.toString().contains(room.toString()));
		for (UUID each : List.of(memory, successor(memory)))
			assertThat(reads.history(tenantKey, each).events()).allSatisfy(event -> {
				if (event.before() != null) assertThat(event.before().propertyNames()).isSubsetOf("status", "nodeId", "replaces", "withoutReplacing", "grade", "agents");
				if (event.after() != null) assertThat(event.after().propertyNames()).isSubsetOf("status", "nodeId", "replaces", "withoutReplacing", "grade", "agents");
			});
		assertThat(reads.history(tenantKey, successor(memory)).events().get(0).after().get("replaces").asString()).isEqualTo(memory.toString());
	}

	@Test void everyOpenObjectionClosesWhenTheMemoryEnds() {
		UUID memory = save(manager, OLD);
		CurrentActor other = join(actor());
		object(member, memory, "하나", null);
		object(other, memory, "둘", null);
		assertThat(reads.waiting(tenantKey).objections()).extracting(KnowledgeMemoriesView.Objection::reason).containsExactly("하나", "둘");

		service.cancel(room, memory, UUID.randomUUID(), manager, "CONFIRMED");

		assertThat(jdbc.queryForList("select status from knw_mem_obj where mem_id = ?", String.class, memory)).containsExactly("ACCEPTED", "ACCEPTED");
		assertThat(reads.waiting(tenantKey).objections()).isEmpty();
		assertThat(service.inRoom(room, other).objections()).as("내 것만").singleElement().satisfies(mine -> assertThat(mine.reason()).isEqualTo("둘"));
	}

	@Test void theNodesManagerCorrectsOrWithdrawsAtOnce() {
		UUID memory = save(manager, OLD);
		assertThat(service.inRoom(room, manager).memories()).extracting(RoomMemoriesView.Usable::action).containsExactly(RoomMemoriesView.Action.DIRECT);
		service.correct(room, memory, UUID.randomUUID(), manager, "CONFIRMED", finance, NEW);
		assertThat(usable(room)).containsExactly(NEW);
		assertThat(service.inRoom(room, manager).memories()).extracting(RoomMemoriesView.Usable::revives).as("거두면 되살아날 문장").containsExactly(OLD);
		assertThat(service.inRoom(room, member).memories()).extracting(RoomMemoriesView.Usable::revives).as("거둘 수 없는 사람").containsOnlyNulls();
		service.correct(room, successor(memory), UUID.randomUUID(), manager, "CONFIRMED", finance, null);
		assertThat(usable(room)).containsExactly(OLD);
	}

	/** 방에서는 기밀로 다루는 기억을 거두기만 한다. 새 문장은 회사 관리자가 확인한다. */
	@Test void theNodesManagerOnlyWithdrawsASecretOrUngradedMemory() {
		UUID secret = saveSeeing(SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.SECRET)), OLD);
		approve(secret);
		UUID ungraded = save(manager, LATEST);
		jdbc.update("update knw_mem set grd = null, grd_json = null where id = ?", ungraded);

		assertThat(service.inRoom(room, manager).memories()).hasSize(2).extracting(RoomMemoriesView.Usable::action).containsOnly(RoomMemoriesView.Action.WITHDRAW);
		assertThat(service.inRoom(room, member).memories()).extracting(RoomMemoriesView.Usable::action).containsOnly(RoomMemoriesView.Action.OBJECT);
		for (UUID memory : List.of(secret, ungraded)) {
			status(HttpStatus.FORBIDDEN, () -> service.correct(room, memory, UUID.randomUUID(), manager, "CONFIRMED", finance, NEW));
			assertThat(row(memory)).containsEntry("status", "CONFIRMED");
			object(manager, memory, "기준이 바뀌었다", NEW);
			service.correct(room, memory, UUID.randomUUID(), manager, "CONFIRMED", finance, null);
			assertThat(row(memory)).containsEntry("status", "CANCELLED");
		}
	}

	/** 관리자가 고쳐 승인하거나 옮기거나 정정해도 등급은 저장할 때의 것이다. 정정한 새 기억은 옛 등급을 잇는다. */
	@Test void whatAnAdministratorDoesNeverChangesTheGrade() {
		SeenGrade seen = SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.SECRET));
		UUID memory = saveSeeing(seen, OLD);
		service.confirm(tenant, memory, UUID.randomUUID(), admin, new Approval(NEW, null, false, null));
		service.move(tenant, memory, UUID.randomUUID(), admin, finance, sales);
		service.rewrite(tenant, memory, UUID.randomUUID(), admin, sales, LATEST, null);
		UUID next = successor(memory);

		for (UUID id : List.of(memory, next)) {
			assertThat(row(id)).containsEntry("grd", "SECRET");
			assertThat(SeenGrade.fromJson(JsonMapper.shared(), row(id).get("grd_json").toString()).knowledge()).isEqualTo(seen.knowledge());
		}
		assertThat(reads.confirmed(tenantKey, sales)).extracting(KnowledgeMemoriesView.Item::grade).containsExactly(Grade.SECRET);
		assertThat(reads.history(tenantKey, memory).events()).filteredOn(event -> List.of("CREATED", "CONFIRMED").contains(event.action())).hasSize(2)
				.allSatisfy(event -> assertThat(event.after().get("grade").asString()).isEqualTo("SECRET"));

		UUID ungraded = save(manager, "옛 기억");
		jdbc.update("update knw_mem set grd = null, grd_json = null where id = ?", ungraded);
		service.rewrite(tenant, ungraded, UUID.randomUUID(), admin, finance, "옛 기억을 고쳤다", null);
		assertThat(row(successor(ungraded))).containsEntry("grd", null).containsEntry("grd_json", null);
		assertThat(reads.confirmed(tenantKey, finance)).extracting(KnowledgeMemoriesView.Item::grade).containsOnlyNulls();
	}

	/** 등급이 생기기 전의 답변은 기억의 등급을 모른다. 기억을 완전히 지운 뒤에도 그 답변의 등급을 풀 수 있다. */
	@Test void aPurgedMemoryStillGradesOldAnswers() {
		UUID memory = saveSeeing(SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.INTERNAL)), OLD);
		SeenGrade old = SeenGrade.memories(Collections.singletonMap(memory, null));
		assertThat(old.effective()).isEqualTo(Grade.SECRET);
		service.purge(tenant, memory, UUID.randomUUID(), admin, "CONFIRMED");
		assertThat(grades.resolve(old).effective()).isEqualTo(Grade.INTERNAL);
	}

	/** 승인하는 관리자가 볼 수 없는 방의 문서는 몇 건인지만 안다. 지운 문서의 이름도 나가지 않는다. */
	@Test void theGroundsNameOnlyWhatTheAdministratorCanSee() {
		UUID mine = room(finance);
		members.saveAndFlush(new ThrMbr(mine, admin.userId(), ThrMbrRole.MEMBER, manager.userId()));
		UUID visible = threadDocument(mine, "보이는 문서.docx", Grade.SECRET);
		UUID hidden = threadDocument(room, "인수 협상안.docx", Grade.NORMAL);
		jdbc.update("update thr_doc set chc_grd = 'INTERNAL' where id = ?", hidden);
		UUID deleted = threadDocument(mine, "지운 문서.docx", null);
		jdbc.update("update thr_doc set status = 'DELETED', deleted_at = now() where id = ?", deleted);
		UUID filed = UUID.randomUUID();
		jdbc.update("insert into knw_doc(id, tnn_id, wrk_node_id, title, agn, user_id) values (?, ?, ?, '취업규칙', '{fin}', ?)", filed, tenant, finance, admin.userId());
		UUID gone = UUID.randomUUID();
		Map<UUID, Grade> docs = new HashMap<>(Map.of(visible, Grade.INTERNAL, hidden, Grade.SECRET, deleted, Grade.NORMAL));
		docs.put(gone, Grade.INTERNAL);
		SeenGrade seen = new SeenGrade(Grade.NORMAL, docs).plus(SeenGrade.knowledge(Map.of(filed, Grade.INTERNAL)))
				.plus(SeenGrade.memories(Map.of(UUID.randomUUID(), Grade.INTERNAL, UUID.randomUUID(), Grade.NORMAL)));
		UUID memory = saveSeeing(seen, OLD);

		KnowledgeMemoriesView.Grounds grounds = reads.grounds(tenantKey, memory, admin);

		assertThat(grounds.documents()).extracting(KnowledgeMemoriesView.GroundDocument::kind, KnowledgeMemoriesView.GroundDocument::title,
				KnowledgeMemoriesView.GroundDocument::saved).containsExactlyInAnyOrder(
						tuple(KnowledgeMemoriesView.GroundKind.THREAD_DOCUMENT, "보이는 문서.docx", "INTERNAL"),
						tuple(KnowledgeMemoriesView.GroundKind.THREAD_DOCUMENT, null, "NORMAL"),
						tuple(KnowledgeMemoriesView.GroundKind.THREAD_DOCUMENT, null, "INTERNAL"),
						tuple(KnowledgeMemoriesView.GroundKind.KNOWLEDGE_DOCUMENT, "취업규칙", "INTERNAL"));
		assertThat(grounds.documents()).filteredOn(document -> "보이는 문서.docx".equals(document.title())).singleElement()
				.satisfies(document -> assertThat(document.now()).as("지금 등급").isEqualTo("SECRET"));
		assertThat(grounds.others()).containsExactly(new KnowledgeMemoriesView.GroundGroup(KnowledgeMemoriesView.GroundKind.HIDDEN_DOCUMENT, 1, "SECRET", "NORMAL"),
				new KnowledgeMemoriesView.GroundGroup(KnowledgeMemoriesView.GroundKind.MEMORY, 2, "INTERNAL", null));
		assertThat(grounds.raised()).as("근거로 설명되는 등급").isFalse();
		assertThat(JsonMapper.shared().writeValueAsString(grounds)).doesNotContain("인수 협상안", hidden.toString(), room.toString());

		UUID ungraded = save(manager, NEW);
		jdbc.update("update knw_mem set grd = null, grd_json = null where id = ?", ungraded);
		assertThat(reads.grounds(tenantKey, ungraded, admin)).isEqualTo(new KnowledgeMemoriesView.Grounds(List.of(), List.of(), false));
	}

	/** 스킬을 읽을 때 고른 등급이 뒤의 판정보다 높았으면 기억의 등급은 그대로인데, 근거에는 판정만 남는다. */
	@Test void theGroundsTellWhenTheyDoNotExplainTheGrade() {
		SeenGrade.SkillRead read = new SeenGrade.SkillRead(UUID.randomUUID(), 1, true);
		UUID lowered = saveSeeing(new SeenGrade(Grade.INTERNAL, Map.of(), Map.of(), Map.of(), Map.of(read, Grade.NORMAL)), OLD);
		assertThat(row(lowered)).containsEntry("grd", "INTERNAL");
		assertThat(reads.grounds(tenantKey, lowered, admin)).isEqualTo(new KnowledgeMemoriesView.Grounds(List.of(),
				List.of(new KnowledgeMemoriesView.GroundGroup(KnowledgeMemoriesView.GroundKind.SKILL, 1, "NORMAL", null)), true));

		UUID unreadable = save(manager, NEW);
		jdbc.update("update knw_mem set grd = 'SECRET', grd_json = '{}' where id = ?", unreadable);
		assertThat(reads.grounds(tenantKey, unreadable, admin)).isEqualTo(new KnowledgeMemoriesView.Grounds(List.of(), List.of(), true));
	}

	/** 판정 전인 것이 있으면 그것 때문에 기밀이다. 아무것도 보지 않은 기억도 어긋나지 않는다. */
	@Test void theGroundsOfAnOrdinaryMemoryExplainItsGrade() {
		UUID waiting = save(manager, OLD);
		jdbc.update("update knw_mem set grd = 'SECRET', grd_json = ?::jsonb where id = ?",
				"{\"grade\":\"SECRET\",\"floor\":\"INTERNAL\",\"docs\":{},\"skills\":{\"" + UUID.randomUUID() + ":1\":null}}", waiting);
		assertThat(reads.grounds(tenantKey, waiting, admin)).isEqualTo(new KnowledgeMemoriesView.Grounds(List.of(),
				List.of(new KnowledgeMemoriesView.GroundGroup(KnowledgeMemoriesView.GroundKind.SKILL, 1, "PENDING", null)), false));
		assertThat(reads.grounds(tenantKey, save(manager, NEW), admin)).isEqualTo(new KnowledgeMemoriesView.Grounds(List.of(), List.of(), false));
	}

	// ------------------------------------------------------------------ 방 기억 목록

	@Test void onlyRoomsThatCanKeepMemoriesSaySo() {
		assertThat(service.inRoom(room, member).savable()).as("임베딩이 없는 배포").isFalse();
		when(searcher.configured()).thenReturn(true);
		assertThat(service.inRoom(room, member).savable()).isTrue();
		assertThat(service.inRoom(room(common), member).savable()).as("모든 협업방이 쓰는 노드").isFalse();
	}

	/** 다른 사람의 후보, 방의 노드 경로 밖 기억, 1:1 방은 있는지도 알리지 않는다. */
	@Test void theRoomListShowsOnlyWhatReachesTheRoomAndMyOwnRequests() {
		UUID mine = save(member, "내 요청");
		UUID theirs = save(join(actor()), "남의 요청");
		UUID here = save(manager, NEW);
		UUID elsewhere = saveAt(sales, "다른 가지");

		RoomMemoriesView list = service.inRoom(room, member);
		assertThat(list.memories()).extracting(RoomMemoriesView.Usable::id).containsExactly(here);
		assertThat(list.requests()).extracting(RoomMemoriesView.Request::id).containsExactly(mine);
		for (UUID hidden : List.of(theirs, elsewhere, UUID.randomUUID())) {
			status(HttpStatus.NOT_FOUND, () -> object(member, hidden, "이유", null));
			status(HttpStatus.NOT_FOUND, () -> service.correct(room, hidden, UUID.randomUUID(), manager, "CONFIRMED", finance, null));
		}
		status(HttpStatus.NOT_FOUND, () -> service.inRoom(room, actor()));

		Thr alone = Thr.direct(UUID.randomUUID(), member.userId(), "혼자");
		alone.placeIn(tenant, finance);
		UUID direct = rooms.saveAndFlush(alone).getId();
		members.saveAndFlush(new ThrMbr(direct, member.userId(), ThrMbrRole.OWNER, member.userId()));
		status(HttpStatus.NOT_FOUND, () -> service.inRoom(direct, member));
	}

	// ------------------------------------------------------------------ 관리 화면의 조회

	@Test void theListsSeparateConfirmedWaitingStaleAndEnded() {
		UUID fresh = save(manager, "새것");
		UUID stale = save(manager, "묵은 것");
		UUID used = save(manager, "묵었지만 쓰인 것");
		UUID soon = save(member, "곧 만료");
		UUID later = save(member, "나중 만료");
		UUID expired = save(member, "만료");
		jdbc.update("update knw_mem set apv_at = now() - interval '181 days' where id in (?, ?)", stale, used);
		jdbc.update("insert into knw_mem_use(msg_id, mem_id) values (?, ?)", UUID.randomUUID(), used);
		jdbc.update("update knw_mem set exp_at = now() + interval '6 days' where id = ?", soon);
		jdbc.update("update knw_mem set exp_at = now() - interval '1 minute' where id = ?", expired);
		object(member, fresh, "틀림", null);

		assertThat(reads.confirmed(tenantKey, finance)).extracting(KnowledgeMemoriesView.Item::id).containsExactlyInAnyOrder(fresh, stale, used);
		assertThat(reads.waiting(tenantKey).candidates()).extracting(KnowledgeMemoriesView.Item::id, KnowledgeMemoriesView.Item::expiring)
				.containsExactly(tuple(soon, true), tuple(later, false));
		assertThat(reads.counts(tenantKey)).isEqualTo(new KnowledgeMemoriesView.Counts(3, Map.of(finance, 3)));
		assertThat(reads.stale(tenantKey)).extracting(KnowledgeMemoriesView.Item::id).containsExactly(stale);
		assertThat(reads.ended(tenantKey, null)).extracting(KnowledgeMemoriesView.Item::id).containsExactly(expired);
		assertThat(reads.ended(tenantKey, expired)).isEmpty();

		jdbc.update("update knw_mem_use set created_at = now() - interval '181 days' where mem_id = ?", used);
		assertThat(reads.stale(tenantKey)).extracting(KnowledgeMemoriesView.Item::id).containsExactlyInAnyOrder(stale, used);
	}

	/** 앞날부터 바뀌는 대체면 옛 기억은 끝난 것으로 보이지만 그날까지 답변에 쓰인다. */
	@Test void aReplacedMemoryStillInUseSaysSo() {
		UUID old = save(manager, OLD);
		save(manager, NEW, UUID.randomUUID(), UUID.randomUUID(), LocalDate.now().plusMonths(1), old.toString());
		UUID gone = save(manager, "끝난 사실");
		service.withdraw(tenant, gone, UUID.randomUUID(), admin, finance, null);
		assertThat(reads.ended(tenantKey, null)).extracting(KnowledgeMemoriesView.Item::id, KnowledgeMemoriesView.Item::usable)
				.containsExactly(tuple(gone, false), tuple(old, true));
	}

	@Test void endedMemoriesArePagedWithoutGapsOrRepeats() {
		List<UUID> all = new ArrayList<>();
		for (int index = 0; index < KnowledgeMemoryService.PAGE + 2; index++) {
			UUID id = save(member, "문장 " + index);
			all.add(id);
		}
		// 같은 때 만들어진 것이 페이지 경계에 걸려도 빠지지 않는다.
		jdbc.update("update knw_mem set status = 'EXPIRED', created_at = date_trunc('day', now()) where tnn_id = ?", tenant);
		List<KnowledgeMemoriesView.Item> first = reads.ended(tenantKey, null);
		List<KnowledgeMemoriesView.Item> second = reads.ended(tenantKey, first.get(first.size() - 1).id());
		assertThat(first).hasSize(KnowledgeMemoryService.PAGE);
		assertThat(java.util.stream.Stream.concat(first.stream(), second.stream()).map(KnowledgeMemoriesView.Item::id)).containsExactlyInAnyOrderElementsOf(all);
	}

	/** 원문은 그 기억이 나온 방의 앞 5개와 뒤 5개뿐이다. 같은 회사의 다른 방 글과 섞이지 않고, 처리가 끝나면 닫힌다. */
	@Test void theSourceShowsOnlyTheMessagesAroundTheOrigin() {
		UUID other = room(finance);
		for (int seq = 1; seq <= 20; seq++) message(other, seq, "HUMAN", "다른 방 " + seq, "COMPLETE");
		UUID origin = null;
		for (int seq = 1; seq <= 16; seq++) {
			UUID id = message(room, seq, seq == 9 ? "AGENT" : "HUMAN", "글 " + seq, "COMPLETE");
			if (seq == 8) origin = id;
		}
		message(room, 17, "AGENT", "", "PENDING");
		UUID candidate = save(member, NEW, origin, UUID.randomUUID(), null, null);

		KnowledgeMemoriesView.Source source = reads.source(tenantKey, candidate, admin);
		assertThat(source.deleted()).isFalse();
		assertThat(source.messages()).extracting(KnowledgeMemoriesView.Message::content)
				.containsExactly("글 3", "글 4", "글 5", "글 6", "글 7", "글 8", "글 9", "글 10", "글 11", "글 12", "글 13");
		assertThat(source.messages()).filteredOn(KnowledgeMemoriesView.Message::origin).extracting(KnowledgeMemoriesView.Message::content)
				.containsExactly("글 8");
		assertThat(source.messages().get(6)).extracting(KnowledgeMemoriesView.Message::agent, KnowledgeMemoriesView.Message::userId)
				.containsExactly("ai", null);

		approve(candidate);
		status(HttpStatus.NOT_FOUND, () -> reads.source(tenantKey, candidate, admin));
		object(member, candidate, "틀림", null);
		assertThat(reads.source(tenantKey, candidate, admin).messages()).hasSize(11);
		service.rejectObjection(tenant, objection(candidate), UUID.randomUUID(), admin, "맞음");
		status(HttpStatus.NOT_FOUND, () -> reads.source(tenantKey, candidate, admin));
	}

	@Test void aSourceThatIsGoneOrPointsOutsideItsRoomIsDeleted() {
		UUID other = room(finance);
		UUID outside = message(other, 1, "HUMAN", "다른 방의 글", "COMPLETE");
		UUID mismatched = save(member, OLD, outside, UUID.randomUUID(), null, null);
		UUID inside = save(member, NEW, message(room, 1, "HUMAN", "글", "COMPLETE"), UUID.randomUUID(), null, null);
		assertThat(reads.source(tenantKey, mismatched, admin)).isEqualTo(new KnowledgeMemoriesView.Source(true, List.of(), null));

		jdbc.update("delete from thr where id = ?", room);
		assertThat(reads.source(tenantKey, inside, admin)).isEqualTo(new KnowledgeMemoriesView.Source(true, List.of(), null));
	}

	@Test void aMemoryOfAnotherCompanyIsNotFoundAnywhere() {
		UUID memory = save(manager, NEW, message(room, 1, "HUMAN", "글", "COMPLETE"), UUID.randomUUID(), null, null);
		UUID node = finance;
		object(member, memory, "틀림", null);
		UUID objection = objection(memory);
		company();
		UUID request = UUID.randomUUID();
		for (Runnable call : List.<Runnable>of(
				() -> reads.confirmed(tenantKey, node), () -> reads.source(tenantKey, memory, admin), () -> reads.similar(tenantKey, memory),
				() -> reads.documents(tenantKey, memory).block(), () -> reads.uses(tenantKey, memory, admin), () -> reads.history(tenantKey, memory),
				() -> reads.grounds(tenantKey, memory, admin),
				() -> service.confirm(tenant, memory, request, admin, Approval.AS_IS), () -> service.reject(tenant, memory, request, admin, "이유"),
				() -> service.rewrite(tenant, memory, request, admin, finance, LATEST, null), () -> service.withdraw(tenant, memory, request, admin, finance, null),
				() -> service.move(tenant, memory, request, admin, node, sales), () -> service.purge(tenant, memory, request, admin, "CONFIRMED"),
				() -> service.rejectObjection(tenant, objection, request, admin, "이유")))
			status(HttpStatus.NOT_FOUND, call);
		assertThat(reads.waiting(tenantKey).objections()).isEmpty();
		assertThat(reads.ended(tenantKey, null)).isEmpty();
		assertThat(reads.counts(tenantKey)).isEqualTo(new KnowledgeMemoriesView.Counts(0, Map.of()));
		UUID mine = saveAt(finance, OLD);
		status(HttpStatus.NOT_FOUND, () -> service.move(tenant, mine, UUID.randomUUID(), admin, finance, node));
	}

	/** 색인이 덜 됐거나 검색이 실패하면 없다고 단정하지 않는다. 다른 가지의 기억은 견주지 않는다. */
	@Test void similarMemoriesComeFromTheNodeAndAboveAndSayWhenUnchecked() {
		WorkspaceNode team = child(nodes.findById(finance).orElseThrow(), "팀");
		UUID above = indexed(save(manager, OLD));
		saveAt(sales, NEW);
		UUID here = room;
		room = room(team.getId());
		UUID candidate = save(member, NEW);
		room = here;
		when(searcher.configured()).thenReturn(true);
		when(searcher.similar(tenant, List.of(above), NEW)).thenReturn(List.of(above));

		KnowledgeMemoriesView.SimilarMemories found = reads.similar(tenantKey, candidate);
		assertThat(found.checked()).isTrue();
		assertThat(found.memories()).extracting(KnowledgeMemoriesView.Item::id).containsExactly(above);

		UUID same = save(manager, NEW);
		found = reads.similar(tenantKey, candidate);
		assertThat(found.checked()).as("아직 색인되지 않은 것이 있다").isFalse();
		assertThat(found.memories()).extracting(KnowledgeMemoriesView.Item::id).containsExactly(same, above);

		when(searcher.similar(any(), any(), any())).thenThrow(new RagUnavailableException("끊김"));
		indexed(same);
		assertThat(reads.similar(tenantKey, candidate)).satisfies(broken -> {
			assertThat(broken.checked()).isFalse();
			assertThat(broken.memories()).extracting(KnowledgeMemoriesView.Item::id).containsExactly(same);
		});
		reset(searcher);
		assertThat(reads.similar(tenantKey, candidate).checked()).isFalse();
		verify(searcher, never()).similar(any(), any(), any());
	}

	@Test void relatedDocumentsAreTheBestPartOfThreeDocuments() {
		UUID candidate = save(member, NEW);
		List<KnowledgeSearch.Found> found = new ArrayList<>();
		for (int index = 0; index < 5; index++) {
			var target = new KnowledgeScope.Target(UUID.randomUUID(), UUID.randomUUID(), 2, "규정 " + index, "재무팀", null, 1, "model", 3, null);
			found.add(new KnowledgeSearch.Found(hit("첫 부분 " + index), target));
			found.add(new KnowledgeSearch.Found(hit("다음 부분 " + index), target));
		}
		when(documents.searchFrom(tenant, finance, List.of("common", "fin"), NEW)).thenReturn(
				Mono.just(new KnowledgeSearch.Result(SearchResult.Status.FOUND, null, found)),
				Mono.just(new KnowledgeSearch.Result(SearchResult.Status.UNAVAILABLE, SearchResult.Reason.NOT_CONFIGURED, List.of())));

		KnowledgeMemoriesView.RelatedDocuments related = reads.documents(tenantKey, candidate).block();
		assertThat(related.checked()).isTrue();
		assertThat(related.documents()).extracting(KnowledgeMemoriesView.Excerpt::content).containsExactly("첫 부분 0", "첫 부분 1", "첫 부분 2");
		assertThat(reads.documents(tenantKey, candidate).block()).isEqualTo(new KnowledgeMemoriesView.RelatedDocuments(false, List.of()));
	}

	/** 관리자가 볼 수 없는 방의 제목은 나가지 않는다. 답변이나 방이 지워졌어도 센다. */
	@Test void usesCountEveryAnswerButNameOnlyVisibleRooms() {
		UUID memory = save(manager, NEW);
		UUID hidden = message(room, 1, "AGENT", "답", "COMPLETE");
		UUID here = room;
		room = room(finance);
		join(admin);
		UUID visible = message(room, 1, "AGENT", "답", "COMPLETE");
		int age = 0;
		for (UUID answer : List.of(visible, hidden, UUID.randomUUID()))
			jdbc.update("insert into knw_mem_use(msg_id, mem_id, created_at) values (?, ?, now() - make_interval(days => ?))", answer, memory, age++);

		KnowledgeMemoriesView.Uses uses = reads.uses(tenantKey, memory, admin);
		assertThat(uses.total()).isEqualTo(3);
		assertThat(uses.answers()).extracting(KnowledgeMemoriesView.Use::roomState, KnowledgeMemoriesView.Use::threadId, KnowledgeMemoriesView.Use::title)
				.containsExactly(tuple(MemorySource.RoomState.VISIBLE, room, "방"), tuple(MemorySource.RoomState.HIDDEN, null, null),
						tuple(MemorySource.RoomState.DELETED, null, null));
		assertThat(here).isNotEqualTo(room);
	}

	@Test void theHistoryFollowsReplacementsButNotUnapprovedCandidates() {
		UUID first = save(manager, OLD);
		UUID waiting = replacing(member, "승인 전 문장", first);
		UUID second = replacing(manager, NEW, first);

		KnowledgeMemoriesView.History history = reads.history(tenantKey, first);
		assertThat(history.lineage()).extracting(KnowledgeMemoriesView.Version::id).containsExactly(first, second).doesNotContain(waiting);
		assertThat(history.lineage()).extracting(KnowledgeMemoriesView.Version::usable).containsExactly(false, true);
		assertThat(reads.history(tenantKey, waiting).lineage()).extracting(version -> version.expiresAt() != null).containsExactly(false, true);
		assertThat(history.events()).extracting(KnowledgeDocumentView.Event::action).containsExactly("REPLACED", "CREATED");
	}

	/** 여럿이 쓰는 기억이면 목록과 이력에 모두 보인다(#617). */
	@Test void theAdminListAndHistoryCarryEveryExpert() {
		UUID old = save(manager, OLD);
		sharedBy(old, "fin", "law");
		UUID next = replacing(manager, NEW, old);

		assertThat(reads.ended(tenantKey, null)).singleElement().satisfies(item -> assertThat(item.agents()).containsExactly("fin", "law"));
		assertThat(reads.history(tenantKey, next).lineage()).first().satisfies(version -> assertThat(version.agents()).containsExactly("fin", "law"));
		assertThat(reads.history(tenantKey, next).events()).singleElement().satisfies(event -> assertThat(event.after().has("agents")).isTrue());
	}

	// ------------------------------------------------------------------ 겹친 요청

	@Test void approvalAndRejectionAtOnceLetOneWin() throws Exception {
		UUID candidate = save(member, NEW);
		oneWins(together(() -> approve(candidate), () -> service.reject(tenant, candidate, UUID.randomUUID(), admin, "이유")));
		assertThat(actions(candidate)).hasSize(2);
	}

	/** 어느 쪽이 먼저든 승인하는 사람이 보지 못한 전문가로 확정되지 않는다. */
	@Test void approvalAndAChangeOfExpertsAtOnceNeverConfirmUnseenExperts() throws Exception {
		UUID candidate = save(member, NEW);
		List<Object> results = together(() -> service.confirm(tenant, candidate, UUID.randomUUID(), admin, new Approval(null, null, false, Set.of("fin"))),
				() -> service.changeRoomAgents(room, candidate, UUID.randomUUID(), member, Set.of("fin"), Set.of("law")));

		assertThat(results).filteredOn("끝"::equals).hasSize(1);
		if (row(candidate).get("status").equals("CONFIRMED")) assertThat(agents(candidate)).containsExactly("fin");
		else assertThat(agents(candidate)).containsExactly("law");
	}

	/** 바꾸기가 먼저면 바뀐 것과 합치고, 승인이 먼저면 바꾸기가 거절된다. */
	@Test void aReplacementApprovedWhileTheOldExpertsChangeKeepsThemAll() throws Exception {
		UUID old = save(manager, OLD);
		UUID candidate = replacing(member, NEW, old);
		List<Object> results = together(() -> approve(candidate),
				() -> service.changeAgents(tenant, old, UUID.randomUUID(), admin, Set.of("fin"), Set.of("fin", "law")));

		assertThat(row(candidate)).containsEntry("status", "CONFIRMED");
		if (results.get(1).equals("끝")) assertThat(agents(candidate)).containsExactly("fin", "law");
		else assertThat(agents(candidate)).containsExactly("fin");
		assertThat(agents(candidate)).containsAll(agents(old));
	}

	/** 취소가 먼저면 승인이 거절되고, 승인이 먼저면 더한 뒤에 취소된다. 어느 쪽이든 그 문장은 더 쓰이지 않는다. */
	@Test void aShareApprovedWhileTheMemoryIsCancelledLeavesNothingInUse() throws Exception {
		UUID old = save(manager, OLD);
		UUID candidate = sharing(member, Agent.LAW, old);
		List<Object> results = together(() -> approve(candidate), () -> service.withdraw(tenant, old, UUID.randomUUID(), admin, finance, null));

		assertThat(results.get(1)).isEqualTo("끝");
		if (!results.get(0).equals("끝")) assertThat(results.get(0)).hasFieldOrPropertyWithValue("code", "MEMORY_REPLACEMENT_GONE");
		assertThat(row(old)).containsEntry("status", "CANCELLED");
		assertThat(usable(room)).isEmpty();
	}

	/** 만료가 행을 먼저 잡으면 승인은 409다. */
	@Test void approvalWaitsForAnExpiryAndIsRefused() throws Exception {
		UUID candidate = save(member, NEW);
		try (Connection held = connect()) {
			execute(held, "select 1 from knw_mem where id = '" + candidate + "' for update");
			execute(held, "update knw_mem set exp_at = now() - interval '1 minute' where id = '" + candidate + "'");
			Future<?> approving = threads.submit(() -> approve(candidate));
			awaitLockWaits(1);
			held.commit();
			assertThatThrownBy(() -> approving.get(20, TimeUnit.SECONDS)).cause().hasFieldOrPropertyWithValue("code", "MEMORY_STATE_CONFLICT");
		}
		service.expire();
		assertThat(row(candidate)).containsEntry("status", "EXPIRED");
		assertThat(actions(candidate)).containsExactly("CREATED", "EXPIRED");
	}

	@Test void expiryAndApprovalAtOnceLeaveOneOutcome() throws Exception {
		UUID candidate = save(member, NEW);
		jdbc.update("update knw_mem set exp_at = now() + interval '300 milliseconds' where id = ?", candidate);
		try (Connection held = connect()) {
			execute(held, "select 1 from knw_mem where id = '" + candidate + "' for update");
			Future<?> approving = threads.submit(() -> approve(candidate));
			awaitLockWaits(1);
			Thread.sleep(400);
			Future<?> expiring = threads.submit(service::expire);
			awaitLockWaits(2);
			held.commit();
			expiring.get(20, TimeUnit.SECONDS);
			try {
				approving.get(20, TimeUnit.SECONDS);
			} catch (ExecutionException refused) {
				assertThat(refused.getCause()).hasFieldOrPropertyWithValue("code", "MEMORY_STATE_CONFLICT");
			}
		}
		assertThat(actions(candidate)).hasSize(2).last().isIn("CONFIRMED", "EXPIRED");
	}

	@Test void rejectingAnObjectionAndCancellingTheMemoryAtOnceProcessItOnce() throws Exception {
		UUID memory = save(manager, OLD);
		object(member, memory, "틀림", null);
		UUID objection = objection(memory);
		List<Object> results = together(() -> service.rejectObjection(tenant, objection, UUID.randomUUID(), admin, "맞음"),
				() -> service.withdraw(tenant, memory, UUID.randomUUID(), admin, finance, objection));

		oneWins(results);
		assertThat(actions(memory)).filteredOn(action -> action.startsWith("OBJECTION_")).hasSize(1);
	}

	/** 응답이 늦어 같은 요청을 다시 보냈는데 앞 시도가 그사이 끝났으면, 노드가 달라졌어도 거절이 아니라 앞 결과다. */
	@Test void aResentMoveThatOverlapsTheFirstSucceeds() throws Exception {
		UUID memory = save(manager, OLD);
		UUID request = UUID.randomUUID();
		Runnable move = () -> service.move(tenant, memory, request, admin, finance, sales);
		assertThat(together(move, move)).containsOnly("끝");
		assertThat(actions(memory)).containsExactly("CREATED", "NODE_MOVED");

		UUID candidate = save(member, NEW);
		UUID approval = UUID.randomUUID();
		Runnable approve = () -> service.confirm(tenant, candidate, approval, admin, new Approval(null, sales, false, null));
		assertThat(together(approve, approve)).containsOnly("끝");
		assertThat(actions(candidate)).containsExactly("CREATED", "CONFIRMED");
	}

	/** 같은 문장을 담은 이의 요청을 함께 지우는 완전 삭제가 겹쳐도 서로 기다리다 멈추지 않는다. */
	@Test void overlappingPurgesBothFinish() throws Exception {
		UUID one = save(manager, OLD);
		UUID two = saveAt(sales, OLD);
		UUID here = object(member, one, "하나", OLD);
		UUID salesRoom = room(sales);
		service.object(salesRoom, two, UUID.randomUUID(), member, "둘", OLD);
		assertThat(together(() -> service.purge(tenant, one, UUID.randomUUID(), admin, "CONFIRMED"),
				() -> service.purge(tenant, two, UUID.randomUUID(), admin, "CONFIRMED"))).containsOnly("끝");
		assertErased(here);
	}

	/** 기억을 끝내며 닫는 이의 요청도 완전 삭제와 같이 id 순서로 잠근다. 앞의 것을 기다리는 동안 뒤의 것을 쥐고 있으면 서로 멈춘다. */
	@Test void closingObjectionsLocksThemInOrder() throws Exception {
		UUID memory = save(manager, OLD);
		List<UUID> ids = Stream.of(UUID.randomUUID(), UUID.randomUUID()).sorted(Comparator.comparing(UUID::toString)).toList();
		List<UUID> people = Stream.of(member.userId(), join(actor()).userId()).sorted(Comparator.comparing(UUID::toString)).toList();
		// 넣은 순서로도, (기억, 사람) 색인의 순서로도 뒤의 id가 먼저 나온다.
		for (int each : List.of(0, 1))
			jdbc.update("insert into knw_mem_obj(id, tnn_id, mem_id, user_id, thr_id, rsn, salt) values (?, ?, ?, ?, ?, '틀림', 'salt')", ids.get(1 - each),
					tenant, memory, people.get(each), room);
		try (Connection held = connect()) {
			execute(held, "select 1 from knw_mem_obj where id = '" + ids.get(0) + "' for update");
			Future<?> closing = threads.submit(() -> service.withdraw(tenant, memory, UUID.randomUUID(), admin, finance, null));
			awaitLockWaits(1);
			execute(held, "select 1 from knw_mem_obj where id = '" + ids.get(1) + "' for update nowait");
			held.commit();
			closing.get(20, TimeUnit.SECONDS);
		}
		assertThat(jdbc.queryForList("select status from knw_mem_obj where mem_id = ?", String.class, memory)).containsExactly("ACCEPTED", "ACCEPTED");
	}

	/** 서로 반대로 옮겨도 노드를 같은 순서로 잠가 멈추지 않는다. */
	@Test void oppositeMovesAtOnceBothFinish() throws Exception {
		UUID one = save(manager, OLD);
		UUID two = saveAt(sales, NEW);
		assertThat(together(() -> service.move(tenant, one, UUID.randomUUID(), admin, finance, sales),
				() -> service.move(tenant, two, UUID.randomUUID(), admin, sales, finance))).containsOnly("끝");
		assertThat(row(one)).containsEntry("wrk_node_id", sales);
		assertThat(row(two)).containsEntry("wrk_node_id", finance);
	}

	// ------------------------------------------------------------------ 도우미

	/** 둘 다 노드 잠금에서 기다리게 한 뒤 함께 놓는다. */
	private List<Object> together(Runnable first, Runnable second) throws Exception {
		List<Future<?>> running;
		try (Connection held = connect()) {
			execute(held, "select 1 from wrk_node where tnn_id = '" + tenant + "' for update");
			running = List.of(threads.submit(first), threads.submit(second));
			awaitLockWaits(2);
			held.commit();
		}
		List<Object> results = new ArrayList<>();
		for (Future<?> future : running) {
			try {
				future.get(20, TimeUnit.SECONDS);
				results.add("끝");
			} catch (ExecutionException error) {
				results.add(error.getCause());
			}
		}
		return results;
	}

	private static void oneWins(List<Object> results) {
		assertThat(results).filteredOn("끝"::equals).hasSize(1);
		assertThat(results).filteredOn(ThreadDocumentException.class::isInstance).singleElement()
				.hasFieldOrPropertyWithValue("code", "MEMORY_STATE_CONFLICT");
	}

	private void company() {
		tenantKey = "t-" + UUID.randomUUID();
		tenant = tenants.saveAndFlush(new Tenant(tenantKey, "회사", TenantStatus.ACTIVE)).getId();
		root = nodes.saveAndFlush(WorkspaceNode.root(tenant, "회사"));
		common = nodes.saveAndFlush(WorkspaceNode.common(tenant, root.getId(), root.getPath(), "공통")).getId();
		finance = child(root, "재무팀").getId();
		sales = child(root, "영업팀").getId();
	}

	private UUID save(CurrentActor actor, String fact) {
		return save(actor, fact, UUID.randomUUID(), UUID.randomUUID(), null, null);
	}

	private UUID replacing(CurrentActor actor, String fact, UUID old) {
		return save(actor, fact, UUID.randomUUID(), UUID.randomUUID(), null, old.toString());
	}

	private UUID replacing(CurrentActor actor, String fact, UUID old, LocalDate from) {
		return save(actor, fact, UUID.randomUUID(), UUID.randomUUID(), from, old.toString());
	}

	/** 이 가운데 쓰이지 않게 된 기억. 답변에 쓰는 조건(USABLE)의 반대와 늘 같아야 한다. */
	private Set<UUID> ended(UUID... memories) {
		Set<UUID> ended = service.ended(List.of(memories));
		assertThat(ended).containsExactlyInAnyOrderElementsOf(jdbc.queryForList(
				"select m.id from knw_mem m where m.id = any(?) and " + ThreadMemoryService.USABLE + " is not true", UUID.class, (Object) memories));
		return ended;
	}

	private UUID save(CurrentActor actor, String fact, UUID origin, UUID answer, LocalDate from, String replaces) {
		return service.save(new ThreadMemoryService.Save(room, actor, UUID.randomUUID(), origin, answer, Agent.FIN, List.of("fin"), fact, from, replaces, true,
				id -> true, () -> false, SeenGrade.NONE, null)).saved().id();
	}

	/** old를 called도 함께 쓰게 해 달라고 답변 아래에서 고른 요청. */
	private UUID sharing(CurrentActor asker, Agent called, UUID old) {
		int seq = jdbc.queryForObject("select coalesce(max(seq), 0) from msg where thr_id = ?", Integer.class, room);
		UUID question = message(room, seq + 1, "HUMAN", "기억해줘", "COMPLETE");
		UUID answer = message(room, seq + 2, "AGENT", "아래에서 골라 주세요", "PENDING");
		String trace = new AnswerTrace(called, "m", null, null, Map.of(), null, true, null, null, null,
				List.of(new MemoryChoice(1, "남기려던 문장", List.of(called.key()), null, List.of(old)))).toPylJson(new ObjectMapper());
		jdbc.update("update msg set status = 'COMPLETE', completed_at = now(), rpl_msg_id = ?, pyl_json = ?::jsonb where id = ?", question, trace, answer);
		return service.choose(room, answer, 1, ThreadMemoryService.Choice.SHARE, old, asker).id();
	}

	private UUID saveSeeing(SeenGrade seen, String fact) {
		return saveSeeing(seen, fact, null);
	}

	private UUID saveSeeing(SeenGrade seen, String fact, UUID replaces) {
		return service.save(new ThreadMemoryService.Save(room, manager, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), Agent.FIN, List.of("fin"), fact, null,
				replaces == null ? null : replaces.toString(), true, id -> true, () -> false, seen, null)).saved().id();
	}

	private UUID threadDocument(UUID thread, String name, Grade grade) {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into thr_doc(id, tnn_id, thr_id, user_id, file_name, file_size, src_key, src_att_id, status, ans_grd, hmn_grd, hmn_grd_user_id)"
				+ " values (?, ?, ?, ?, ?, 1, ?, ?, 'READY', null, ?, ?)", id, tenant, thread, manager.userId(), name,
				ThreadDocumentService.digest(name.getBytes(StandardCharsets.UTF_8)), UUID.randomUUID(), grade == null ? null : grade.name(),
				grade == null ? null : manager.userId());
		return id;
	}

	private UUID saveAt(UUID node, String fact) {
		UUID here = room;
		room = room(node);
		try {
			return save(manager, fact);
		} finally {
			room = here;
		}
	}

	private void approve(UUID candidate) {
		service.confirm(tenant, candidate, UUID.randomUUID(), admin, Approval.AS_IS);
	}

	private UUID object(CurrentActor actor, UUID memory, String why, String fact) {
		service.object(room, memory, UUID.randomUUID(), actor, why, fact);
		return jdbc.queryForObject("select id from knw_mem_obj where mem_id = ? and user_id = ? and status = 'OPEN'", UUID.class, memory, actor.userId());
	}

	private Map<String, Object> objectionRow(UUID objection) {
		return jdbc.queryForMap("select * from knw_mem_obj where id = ?", objection);
	}

	private void assertErased(UUID objection) {
		assertThat(objectionRow(objection)).containsEntry("rsn", null).containsEntry("fact", null).containsEntry("salt", null).containsEntry("prc_rsn", null);
	}

	private UUID objection(UUID memory) {
		return jdbc.queryForObject("select id from knw_mem_obj where mem_id = ? and status = 'OPEN'", UUID.class, memory);
	}

	private UUID successor(UUID memory) {
		return jdbc.queryForObject("select id from knw_mem where prv_id = ?", UUID.class, memory);
	}

	private KnowledgeMemoriesView.Item item(UUID memory) {
		return reads.confirmed(tenantKey, finance).stream().filter(item -> item.id().equals(memory)).findFirst().orElseThrow();
	}

	private List<String> usable(UUID thread) {
		return service.inRoom(thread, manager).memories().stream().map(RoomMemoriesView.Usable::fact).toList();
	}

	private UUID indexed(UUID memory) {
		jdbc.update("update knw_mem set idx_status = 'DONE', emb_mdl = 'model' where id = ?", memory);
		return memory;
	}

	private List<String> agents(UUID memory) {
		return jdbc.queryForObject("select * from knw_mem where id = ?", (rs, row) -> KnowledgeDocumentService.agents(rs), memory);
	}

	private void sharedBy(UUID memory, String... agents) {
		jdbc.update("update knw_mem set agn = ? where id = ?", agents, memory);
	}

	private static ChunkSearcher.Hit hit(String content) {
		return new ChunkSearcher.Hit(UUID.randomUUID().toString(), "문서", "버전", 1, 1, "1쪽", content, 0.9, null);
	}

	private Map<String, Object> row(UUID memory) {
		return jdbc.queryForMap("select * from knw_mem where id = ?", memory);
	}

	private List<String> actions(UUID memory) {
		return jdbc.queryForList("select evt_kind from knw_adt where trg_kind = 'MEMORY' and trg_id = ? order by seq", String.class, memory);
	}

	private List<String> audit() {
		return jdbc.queryForList("select row_to_json(a)::text from knw_adt a where tnn_id = ?", String.class, tenant);
	}

	private void close(UUID node) {
		jdbc.update("update wrk_node set status = 'INACTIVE', inactive_at = now() where id = ?", node);
	}

	private UUID message(UUID room, int seq, String kind, String content, String status) {
		UUID id = UUID.randomUUID();
		UUID author = kind.equals("AGENT") ? null
				: jdbc.queryForObject("select id from thr_mbr where thr_id = ? and user_id = ?", UUID.class, room, member.userId());
		jdbc.update("insert into msg(id, thr_id, seq, ath_kind, thr_mbr_id, status, content, completed_at) values (?, ?, ?, ?, ?, ?, ?,"
				+ " case when ? = 'PENDING' then null else now() end)", id, room, seq, kind, author, status, content, status);
		return id;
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

	private static void refused(String code, Runnable call) {
		assertThatThrownBy(call::run).isInstanceOfSatisfying(ThreadDocumentException.class, error -> assertThat(error.getCode()).isEqualTo(code));
	}
}
