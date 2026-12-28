package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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
import com.onggijonggi.common.user.AppUserRepository;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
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
import reactor.core.publisher.Mono;

/**
 * Class Name : KnowledgeDocumentPostgresTest.java
 * Description : 서류철 관리(#536)를 최신 스키마(PostgreSQL 16)에서 확인한다 — 등록·버전 교체·다시 처리·표시 변경·이동·삭제, 변경 기록,
 *               원본 정리, 동시 요청과 노드 비활성화의 겹침. 처리(ETL)는 결과만 SQL로 흉내 낸다. 기록은 지울 수 없어 테스트마다 새 회사를 만든다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
@Testcontainers(disabledWithoutDocker = true)
class KnowledgeDocumentPostgresTest {

	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("knowledge_docs").withUsername("test").withPassword("test");

	@DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
		registry.add("spring.flyway.enabled", () -> "true");
		registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
	}

	private static final byte[] FIRST = bytes("첫 파일");
	private static final byte[] SECOND = bytes("둘째 파일");

	@Autowired KnowledgeDocumentService service;
	@Autowired KnowledgeSources sources;
	@Autowired WorkspaceManagementService workspaces;
	@Autowired TenantRepository tenants;
	@Autowired WorkspaceNodeRepository nodes;
	@Autowired JdbcTemplate jdbc;
	@Autowired AppUserRepository users;
	@MockitoBean ThreadSourceStorage storage;
	@MockitoBean DirectManageAuthorizer manage;
	@MockitoBean RbacPolicyRefresh refresh;

	private final ExecutorService threads = Executors.newFixedThreadPool(4);
	private String tenantKey;
	private UUID tenant;
	private WorkspaceNode root;
	private UUID common;
	private UUID sales;
	private UUID dev;
	private CurrentActor admin;

	@BeforeEach void setUp() {
		reset(storage);
		jdbc.update("delete from knw_doc_end");
		tenantKey = "t-" + UUID.randomUUID();
		root = tenant(tenantKey);
		tenant = root.getTenantId();
		common = nodes.saveAndFlush(WorkspaceNode.common(tenant, root.getId(), root.getPath(), "공통")).getId();
		sales = node("sales", WorkspaceNodeStatus.ACTIVE);
		dev = node("dev", WorkspaceNodeStatus.ACTIVE);
		admin = actor();
	}

	@AfterEach void tearDown() {
		threads.shutdownNow();
	}

	// ------------------------------------------------------------------ 등록

	@Test void registrationStoresTheDocumentVersionRunAndRecordTogetherAndClearsTheCleanupReference() {
		var saved = service.register(tenantKey, admin, UUID.randomUUID(), sales, "  예산 규정 ", Set.of("law", "common", "fin"), Grade.INTERNAL, "예산.docx", FIRST);

		assertThat(saved.nodeId()).isEqualTo(sales);
		assertThat(saved.title()).isEqualTo("예산 규정");
		assertThat(saved.agents()).containsExactly("common", "fin", "law");
		assertThat(saved.current()).as("첫 처리가 끝나기 전").isNull();
		assertThat(saved.latest()).satisfies(version -> {
			assertThat(version.seq()).isEqualTo(1);
			assertThat(version.fileName()).isEqualTo("예산.docx");
			assertThat(version.fileSize()).isEqualTo(FIRST.length);
			assertThat(version.status()).isEqualTo("PROCESSING");
			assertThat(version.error()).isNull();
		});
		assertThat(service.list(tenantKey, sales)).containsExactly(saved);
		assertThat(service.list(tenantKey, dev)).isEmpty();
		assertThat(jdbc.queryForList("select ver_id, run_seq, status from knw_doc_run where doc_id = ?", saved.id())).singleElement()
				.satisfies(run -> assertThat(run).containsEntry("ver_id", saved.latest().id()).containsEntry("run_seq", 1)
						.containsEntry("status", "PENDING"));
		assertThat(audits(saved.id())).hasSize(1);
		assertThat(cleanupCount()).isZero();
		// ETL이 같은 자리에서 읽는다: thread 자리는 문서 id, document 자리는 버전 id.
		ArgumentCaptor<Instant> expires = ArgumentCaptor.forClass(Instant.class);
		verify(storage).save(eq(tenant), eq(saved.id()), eq(saved.latest().id()), eq(hash(FIRST)), eq(FIRST), expires.capture(), isNull());
		assertThat(expires.getValue()).as("워커는 125초보다 먼 만료를 거절한다")
				.isCloseTo(Instant.now().plusSeconds(120), within(30, ChronoUnit.SECONDS));
	}

	@Test void onlyActiveNonRootNodesOfTheSameTenantAccept() {
		UUID inactive = node("closed", WorkspaceNodeStatus.INACTIVE);
		String otherKey = "t-" + UUID.randomUUID();
		WorkspaceNode otherRoot = tenant(otherKey);
		UUID foreign = nodes.saveAndFlush(WorkspaceNode.common(otherRoot.getTenantId(), otherRoot.getId(), otherRoot.getPath(), "공통")).getId();
		var document = register(sales, FIRST);

		for (UUID node : List.of(root.getId(), inactive)) {
			code("KNOWLEDGE_NODE_NOT_ATTACHABLE", () -> register(node, SECOND));
			code("KNOWLEDGE_NODE_NOT_ATTACHABLE", () -> service.move(tenantKey, document.id(), admin, UUID.randomUUID(), node));
		}
		status(HttpStatus.NOT_FOUND, () -> register(foreign, SECOND));
		status(HttpStatus.NOT_FOUND, () -> service.move(tenantKey, document.id(), admin, UUID.randomUUID(), foreign));
		status(HttpStatus.NOT_FOUND, () -> service.list(tenantKey, foreign));
		verify(storage, times(1)).save(any(), any(), any(), any(), any(), any(), any());
		assertThat(register(common, SECOND).nodeId()).isEqualTo(common);

		// 서비스를 거치지 않아도 DB가 막는다.
		for (UUID node : List.of(root.getId(), inactive, foreign))
			assertThatThrownBy(() -> jdbc.update("update knw_doc set wrk_node_id = ? where id = ?", node, document.id()))
					.isInstanceOf(DataAccessException.class);
		assertThat(service.list(tenantKey, sales)).hasSize(1);
	}

	@Test void aDocumentIsNeverReachableThroughAnotherTenant() {
		var document = register(sales, FIRST);
		String otherKey = "t-" + UUID.randomUUID();
		tenant(otherKey);

		status(HttpStatus.NOT_FOUND, () -> service.versions(otherKey, document.id()));
		status(HttpStatus.NOT_FOUND, () -> service.history(otherKey, document.id()));
		status(HttpStatus.NOT_FOUND, () -> service.replace(otherKey, document.id(), admin, UUID.randomUUID(), "a.txt", SECOND));
		status(HttpStatus.NOT_FOUND, () -> service.reprocess(otherKey, document.id(), document.latest().id()));
		status(HttpStatus.NOT_FOUND, () -> service.changeAgents(otherKey, document.id(), admin, UUID.randomUUID(), Set.of("sol")));
		status(HttpStatus.NOT_FOUND, () -> service.move(otherKey, document.id(), admin, UUID.randomUUID(), dev));
		status(HttpStatus.NOT_FOUND, () -> service.delete(otherKey, document.id(), admin, UUID.randomUUID()));
		status(HttpStatus.NOT_FOUND, () -> service.list("없는-회사", sales));
		assertThat(audits(document.id())).hasSize(1);

		jdbc.update("update tnn set status = 'INACTIVE', inactive_at = now() where id = ?", tenant);
		status(HttpStatus.NOT_FOUND, () -> service.list(tenantKey, sales));
		status(HttpStatus.NOT_FOUND, () -> register(sales, SECOND));
	}

	@Test void theNodeTreeShowsOnlyWhereDocumentsCanBeAttached() {
		UUID sub = nodes.saveAndFlush(WorkspaceNode.child(tenant, sales, nodes.findById(sales).orElseThrow().getPath(), "sub",
				WorkspaceNodeKind.WORK, "a-sub", WorkspaceNodeStatus.ACTIVE)).getId();
		node("closed", WorkspaceNodeStatus.INACTIVE);
		String otherKey = "t-" + UUID.randomUUID();
		tenant(otherKey);
		register(sales, FIRST);
		register(sales, SECOND);
		service.delete(tenantKey, register(dev, FIRST).id(), admin, UUID.randomUUID());
		register(sub, FIRST);

		assertThat(service.nodes(tenantKey)).isEqualTo(new KnowledgeNodesView(10 * 1024 * 1024,
				Map.of(Grade.NORMAL, "일반", Grade.INTERNAL, "대외비", Grade.SECRET, "기밀"), List.of(
				new KnowledgeNodesView.Node(common, null, "공통", true, 0, 0),
				new KnowledgeNodesView.Node(sub, sales, "a-sub", false, 1, 0),
				new KnowledgeNodesView.Node(dev, null, "dev", false, 0, 0),
				new KnowledgeNodesView.Node(sales, null, "sales", false, 2, 0)), List.of()));
		assertThat(service.nodes(otherKey).nodes()).as("다른 회사의 노드는 섞이지 않는다").isEmpty();

		status(HttpStatus.NOT_FOUND, () -> service.nodes("없는-회사"));
		jdbc.update("update tnn set status = 'INACTIVE', inactive_at = now() where id = ?", tenant);
		status(HttpStatus.NOT_FOUND, () -> service.nodes(tenantKey));
	}

	/** Keycloak에서 이름을 못 찾은 사람은 빠질 뿐이고 이력은 보인다. */
	@Test void namesAreFoundByUserAndMissingOnesAreLeftOut() {
		CurrentActor other = actor();
		RankedDisplayNames displayNames = mock(RankedDisplayNames.class);
		when(displayNames.displayName(admin.subject())).thenReturn(Mono.just(Optional.of("황정민 대리")));
		when(displayNames.displayName(other.subject())).thenReturn(Mono.error(new IllegalStateException("Keycloak 장애")));

		assertThat(new AdminNames(displayNames, users).ofUsers(List.of(admin.userId(), other.userId(), admin.userId())).block())
				.isEqualTo(Map.of(admin.userId(), "황정민 대리"));
	}

	@Test void badInputIsRefusedBeforeAnythingIsStored() {
		Set<String> withNull = new java.util.HashSet<>(Set.of("sol"));
		withNull.add(null);
		for (Set<String> agents : List.of(Set.<String>of(), Set.of("hr"), Set.of("SOL"), withNull))
			status(HttpStatus.BAD_REQUEST, () -> service.register(tenantKey, admin, UUID.randomUUID(), sales, "제목", agents, Grade.NORMAL, "a.txt", FIRST));
		for (String title : List.of("", "  ", "\u00a0\u3000", "a\u0000b", "가".repeat(256)))
			status(HttpStatus.BAD_REQUEST, () -> service.register(tenantKey, admin, UUID.randomUUID(), sales, title, Set.of("sol"), Grade.NORMAL, "a.txt", FIRST));
		status(HttpStatus.BAD_REQUEST, () -> register(sales, "../a.txt", FIRST));
		status(HttpStatus.BAD_REQUEST, () -> register(sales, "a.txt", new byte[0]));
		status(HttpStatus.UNSUPPORTED_MEDIA_TYPE, () -> register(sales, "a.exe", FIRST));
		status(HttpStatus.CONTENT_TOO_LARGE, () -> register(sales, "a.txt", new byte[10 * 1024 * 1024 + 1]));
		verify(storage, never()).save(any(), any(), any(), any(), any(), any(), any());
		assertThat(cleanupCount()).isZero();
	}

	// ------------------------------------------------------------------ 저장하는 동안 끼어드는 일

	@Test void aNodeDeactivatedWhileTheSourceIsBeingStoredRefusesTheRegistration() {
		onSave(() -> jdbc.update("update wrk_node set status = 'INACTIVE', inactive_at = now() where id = ?", sales));

		code("KNOWLEDGE_NODE_NOT_ATTACHABLE", () -> register(sales, FIRST));

		assertThat(documentCount()).isZero();
		assertThat(cleanupCount()).as("저장한 원본은 정리 작업이 지운다").isEqualTo(1);
	}

	@Test void aCleanupThatStartedBeforeConfirmationRollsBackAndTheSameRequestCanBeSentAgain() {
		UUID request = UUID.randomUUID();
		onSave(() -> {
			jdbc.update("update knw_doc_end set next_at = now() - interval '1 second'");
			doThrow(new IllegalStateException("삭제 중 끊김")).when(storage).delete(any(), any(), any(), any(), any());
			sources.cleanupDue();
		});

		code("DOCUMENT_STORAGE_UNAVAILABLE", () -> register(request, sales, FIRST));
		assertThat(documentCount()).isZero();
		assertThat(audits()).isEmpty();
		assertThat(cleanupCount()).isEqualTo(1);

		doNothing().when(storage).save(any(), any(), any(), any(), any(), any(), any());
		var saved = register(request, sales, FIRST);
		assertThat(service.list(tenantKey, sales)).containsExactly(saved);
		assertThat(jdbc.queryForObject("select count(*) from knw_doc_end where doc_id = ?", Integer.class, saved.id())).isZero();
	}

	@Test void aFailedSaveLeavesOnlyTheCleanupReferenceWithItsGracePeriod() {
		doThrow(ThreadDocumentException.storageUnavailable(new IllegalStateException("워커 장애")))
				.when(storage).save(any(), any(), any(), any(), any(), any(), any());
		code("DOCUMENT_STORAGE_UNAVAILABLE", () -> register(sales, FIRST));
		assertThat(documentCount()).isZero();
		sources.cleanupDue();
		verify(storage, never()).delete(any(), any(), any(), any(), any());

		jdbc.update("update knw_doc_end set next_at = now() - interval '1 second'");
		doThrow(new IllegalStateException("정리 실패")).when(storage).delete(any(), any(), any(), any(), any());
		sources.cleanupDue();
		sources.cleanupDue();
		verify(storage, times(1)).delete(any(), any(), any(), any(), any());
		assertThat(jdbc.queryForMap("select att_cnt, err, next_at > now() as later from knw_doc_end"))
				.containsEntry("att_cnt", 1).containsEntry("err", "SOURCE_DELETE_FAILED").containsEntry("later", true);

		jdbc.update("update knw_doc_end set next_at = now() - interval '1 second'");
		doNothing().when(storage).delete(any(), any(), any(), any(), any());
		sources.cleanupDue();
		assertThat(cleanupCount()).isZero();
	}

	@Test void aDocumentDeletedWhileANewVersionIsBeingStoredStaysDeletedAndBothSourcesAreCleaned() {
		var document = register(sales, FIRST);
		finish(document.id());
		onSave(() -> service.delete(tenantKey, document.id(), admin, UUID.randomUUID()));

		status(HttpStatus.NOT_FOUND, () -> replace(document.id(), SECOND));

		assertThat(service.versions(tenantKey, document.id())).hasSize(1);
		jdbc.update("update knw_doc_end set next_at = now() - interval '1 second'");
		sources.cleanupDue();
		verify(storage).delete(eq(tenant), eq(document.id()), eq(document.latest().id()), eq(hash(FIRST)), isNull());
		verify(storage).delete(eq(tenant), eq(document.id()), any(), eq(hash(SECOND)), isNull());
		assertThat(cleanupCount()).isZero();
	}

	// ------------------------------------------------------------------ 재전송

	@Test void aResentRegistrationReturnsTheFirstResultEvenAfterTheNodeClosedOrTheDocumentWasDeleted() {
		UUID request = UUID.randomUUID();
		var saved = register(request, sales, FIRST);
		assertThat(register(request, sales, FIRST)).isEqualTo(saved);

		service.move(tenantKey, saved.id(), admin, UUID.randomUUID(), dev);
		jdbc.update("update wrk_node set status = 'INACTIVE', inactive_at = now() where id = ?", sales);
		assertThat(register(request, sales, FIRST).id()).isEqualTo(saved.id());

		UUID deletion = UUID.randomUUID();
		service.delete(tenantKey, saved.id(), admin, deletion);
		service.delete(tenantKey, saved.id(), admin, deletion);
		assertThat(register(request, sales, FIRST).id()).isEqualTo(saved.id());
		status(HttpStatus.NOT_FOUND, () -> service.delete(tenantKey, saved.id(), admin, UUID.randomUUID()));

		assertThat(documentCount()).isEqualTo(1);
		assertThat(audits(saved.id())).extracting(row -> row.get("evt_kind")).containsExactly("REGISTERED", "NODE_MOVED", "DELETED");
		verify(storage, times(1)).save(any(), any(), any(), any(), any(), any(), any());
	}

	@Test void aRequestKeyUsedForOtherContentIsAConflict() {
		UUID request = UUID.randomUUID();
		var saved = register(request, sales, FIRST);
		assertThatThrownBy(() -> register(request, sales, SECOND)).isInstanceOf(KnowledgeRequestConflictException.class);
		assertThatThrownBy(() -> register(request, dev, FIRST)).isInstanceOf(KnowledgeRequestConflictException.class);
		assertThatThrownBy(() -> service.delete(tenantKey, saved.id(), admin, request)).isInstanceOf(KnowledgeRequestConflictException.class);
		assertThat(service.list(tenantKey, sales)).containsExactly(saved);
	}

	/** 노드를 '이미 끝난 요청인지' 보기 전에 잠그지 않으면 진 쪽이 앞 결과 대신 '같은 파일' 거절을 받는다. */
	@Test void theSameRegistrationSentTwiceAtOnceGivesBothTheSameDocument() throws Exception {
		UUID request = UUID.randomUUID();
		List<Future<KnowledgeDocumentView>> results = confirmTogether(sales, () -> { },
				() -> register(request, sales, FIRST), () -> register(request, sales, FIRST));

		var first = results.get(0).get(20, TimeUnit.SECONDS);
		assertThat(results.get(1).get(20, TimeUnit.SECONDS)).isEqualTo(first);
		assertThat(service.list(tenantKey, sales)).containsExactly(first);
		assertThat(audits(first.id())).hasSize(1);
		assertThat(cleanupCount()).as("진 쪽의 원본은 정리된다").isEqualTo(1);
	}

	// ------------------------------------------------------------------ 같은 파일

	@Test void theSameFileIsRefusedOnlyAgainstCurrentAndProcessingVersionsOfTheNode() {
		var document = register(sales, FIRST);
		code("KNOWLEDGE_DUPLICATE_FILE", () -> register(sales, FIRST));
		finish(document.id());
		code("KNOWLEDGE_DUPLICATE_FILE", () -> register(sales, FIRST));
		code("KNOWLEDGE_DUPLICATE_FILE", () -> replace(document.id(), FIRST));

		var elsewhere = register(dev, FIRST);
		code("KNOWLEDGE_DUPLICATE_FILE", () -> service.move(tenantKey, elsewhere.id(), admin, UUID.randomUUID(), sales));
		assertThat(service.list(tenantKey, dev)).hasSize(1);

		// 실패한 버전과 예전 버전의 파일은 다시 올릴 수 있다.
		replace(document.id(), SECOND);
		fail(document.id(), "EMPTY_TEXT");
		replace(document.id(), SECOND);
		finish(document.id());
		assertThat(replace(document.id(), FIRST).latest().seq()).isEqualTo(4);

		service.delete(tenantKey, document.id(), admin, UUID.randomUUID());
		assertThat(register(sales, FIRST).latest().seq()).isEqualTo(1);
	}

	@Test void twoRegistrationsOfTheSameFileAtOnceLeaveOne() throws Exception {
		var results = confirmTogether(sales, () -> { }, () -> register(sales, FIRST), () -> register(sales, FIRST));
		assertThat(outcomes(results)).containsExactlyInAnyOrder("ok", "KNOWLEDGE_DUPLICATE_FILE");
		assertThat(service.list(tenantKey, sales)).hasSize(1);
	}

	/** 교체는 문서를 잠근 뒤 그 문서가 지금 붙어 있는 노드를 잠근다. 먼저 읽어 둔 노드를 잠그면 옮겨 간 노드의 등록과 줄을 서지 않는다. */
	@Test void replaceMoveAndRegisterOverlappingNeverLeaveTheSameFileTwiceOnANode() throws Exception {
		var document = register(sales, FIRST);
		finish(document.id());
		var results = confirmTogether(dev, () -> service.move(tenantKey, document.id(), admin, UUID.randomUUID(), dev),
				() -> replace(document.id(), SECOND), () -> register(dev, SECOND));

		assertThat(outcomes(results)).containsExactlyInAnyOrder("ok", "KNOWLEDGE_DUPLICATE_FILE");
		assertThat(jdbc.queryForObject("""
				select count(*) from knw_doc d join knw_doc_ver v on v.doc_id = d.id
				where d.wrk_node_id = ? and v.content_hash = ? and v.status = 'PROCESSING'""", Integer.class, dev, hash(SECOND))).isEqualTo(1);
	}

	// ------------------------------------------------------------------ 버전 교체

	@Test void aNewVersionWaitsForProcessingAndKeepsTheCurrentOne() {
		var document = register(sales, FIRST);
		code("KNOWLEDGE_PROCESSING", () -> replace(document.id(), SECOND));
		finish(document.id());

		var replaced = replace(document.id(), SECOND);

		assertThat(replaced.current().id()).as("처리가 끝나기 전에는 이전 버전을 쓴다").isEqualTo(document.latest().id());
		assertThat(replaced.latest().seq()).isEqualTo(2);
		assertThat(jdbc.queryForList("select run_seq from knw_doc_run where doc_id = ? order by run_seq", Integer.class, document.id()))
				.containsExactly(1, 2);
		assertThat(cleanupCount()).as("이전 버전의 원본은 남긴다").isZero();
		assertThat(service.versions(tenantKey, document.id())).extracting(KnowledgeDocumentView.Version::seq).containsExactly(2, 1);
	}

	@Test void twoNewVersionsAtOnceLeaveOne() throws Exception {
		var document = register(sales, FIRST);
		finish(document.id());
		var results = confirmTogether(sales, () -> { }, () -> replace(document.id(), SECOND), () -> replace(document.id(), bytes("셋째")));
		assertThat(outcomes(results)).containsExactlyInAnyOrder("ok", "KNOWLEDGE_PROCESSING");
		assertThat(service.versions(tenantKey, document.id())).hasSize(2);
		assertThat(audits(document.id())).hasSize(2);
	}

	/** 카테고리는 현재 버전의 것만 보인다. 새 버전으로 바뀌면 다시 붙을 때까지 비어 있다. */
	@Test void theCategoryShownIsTheOneOfTheCurrentVersion() {
		var document = register(sales, FIRST);
		finish(document.id());
		assertThat(service.list(tenantKey, sales).get(0).category()).as("태깅 전").isNull();
		tag(document.latest().id(), "재무·회계");
		assertThat(service.list(tenantKey, sales).get(0).category()).isEqualTo("재무·회계");

		UUID second = replace(document.id(), SECOND).latest().id();
		assertThat(service.list(tenantKey, sales).get(0).category()).as("새 버전을 처리하는 동안").isEqualTo("재무·회계");
		finish(document.id());
		assertThat(service.list(tenantKey, sales).get(0).category()).as("새 버전은 아직 태깅 전").isNull();
		tag(second, "법무·규정");
		assertThat(service.list(tenantKey, sales).get(0).category()).isEqualTo("법무·규정");
	}

	// ------------------------------------------------------------------ 다시 처리

	@Test void aFailedVersionIsProcessedAgainWithoutARecord() {
		var document = register(sales, FIRST);
		fail(document.id(), "EMPTY_TEXT");
		assertThat(service.list(tenantKey, sales).get(0).latest()).satisfies(version -> {
			assertThat(version.status()).isEqualTo("FAILED");
			assertThat(version.error()).isEqualTo("EMPTY_TEXT");
		});

		service.reprocess(tenantKey, document.id(), document.latest().id());

		assertThat(service.list(tenantKey, sales).get(0).latest()).satisfies(version -> {
			assertThat(version.status()).isEqualTo("PROCESSING");
			assertThat(version.error()).isNull();
		});
		assertThat(jdbc.queryForList("select run_seq from knw_doc_run where doc_id = ? and status = 'PENDING'", Integer.class, document.id()))
				.containsExactly(2);
		code("KNOWLEDGE_PROCESSING", () -> service.reprocess(tenantKey, document.id(), document.latest().id()));
		assertThat(audits(document.id())).hasSize(1);
		verify(storage, times(1)).save(any(), any(), any(), any(), any(), any(), any());
	}

	@Test void theCurrentVersionStaysCurrentWhileItIsProcessedAgainAndShowsWhyThatFailed() {
		var document = register(sales, FIRST);
		finish(document.id());
		UUID current = document.latest().id();
		// 새 버전이 실패해 있어도 현재 버전을 다시 처리할 수 있다.
		UUID failed = replace(document.id(), SECOND).latest().id();
		fail(document.id(), "EMPTY_TEXT");

		service.reprocess(tenantKey, document.id(), current);
		assertThat(service.list(tenantKey, sales).get(0).current()).satisfies(version -> {
			assertThat(version.id()).isEqualTo(current);
			assertThat(version.status()).isEqualTo("PROCESSING");
		});
		code("KNOWLEDGE_PROCESSING", () -> service.reprocess(tenantKey, document.id(), failed));

		fail(document.id(), "EMBEDDING_FAILED");
		// 청크를 정리한 뒤에도 실패한 이유가 남아 있어야 한다.
		jdbc.update("update knw_doc_run set status = 'PURGED' where doc_id = ? and status = 'FAILED'", document.id());
		var after = service.list(tenantKey, sales).get(0);
		assertThat(after.current()).satisfies(version -> {
			assertThat(version.id()).isEqualTo(current);
			assertThat(version.status()).isEqualTo("READY");
			assertThat(version.error()).isEqualTo("EMBEDDING_FAILED");
		});
		assertThat(after.latest().error()).isEqualTo("EMPTY_TEXT");

		service.reprocess(tenantKey, document.id(), current);
		finish(document.id());
		assertThat(service.list(tenantKey, sales).get(0).current().error()).isNull();
	}

	@Test void onlyTheCurrentOrTheFailedLatestVersionCanBeProcessedAgain() {
		var document = register(sales, FIRST);
		finish(document.id());
		UUID old = document.latest().id();
		UUID middle = replace(document.id(), SECOND).latest().id();
		fail(document.id(), "EMPTY_TEXT");
		replace(document.id(), bytes("셋째"));
		finish(document.id());

		code("DOCUMENT_STATE_CONFLICT", () -> service.reprocess(tenantKey, document.id(), old));
		code("DOCUMENT_STATE_CONFLICT", () -> service.reprocess(tenantKey, document.id(), middle));
		status(HttpStatus.NOT_FOUND, () -> service.reprocess(tenantKey, document.id(), UUID.randomUUID()));
		service.delete(tenantKey, document.id(), admin, UUID.randomUUID());
		status(HttpStatus.NOT_FOUND, () -> service.reprocess(tenantKey, document.id(), old));
	}

	@Test void aFailedVersionIsNotProcessedAgainWhenAnotherDocumentTookTheSameFile() {
		var document = register(sales, FIRST);
		fail(document.id(), "EMPTY_TEXT");
		register(sales, FIRST);
		code("KNOWLEDGE_DUPLICATE_FILE", () -> service.reprocess(tenantKey, document.id(), document.latest().id()));
	}

	// ------------------------------------------------------------------ 표시 변경·이동·삭제

	@Test void agentsAndNodeChangeAtOnceWithoutProcessingAgain() {
		var document = register(sales, FIRST);

		assertThat(service.changeAgents(tenantKey, document.id(), admin, UUID.randomUUID(), Set.of("sol", "common")).agents())
				.containsExactly("common", "sol");
		assertThat(service.move(tenantKey, document.id(), admin, UUID.randomUUID(), dev).nodeId()).isEqualTo(dev);

		assertThat(service.list(tenantKey, sales)).isEmpty();
		assertThat(service.list(tenantKey, dev)).extracting(KnowledgeDocumentView::id).containsExactly(document.id());
		assertThat(jdbc.queryForObject("select count(*) from knw_doc_run where doc_id = ?", Integer.class, document.id())).isEqualTo(1);

		code("DOCUMENT_STATE_CONFLICT", () -> service.changeAgents(tenantKey, document.id(), admin, UUID.randomUUID(), Set.of("common", "sol")));
		code("DOCUMENT_STATE_CONFLICT", () -> service.move(tenantKey, document.id(), admin, UUID.randomUUID(), dev));
		assertThat(audits(document.id())).hasSize(3);
	}

	@Test void deletionQueuesEveryVersionsSourceAndKeepsTheRecords() {
		var document = register(sales, FIRST);
		finish(document.id());
		UUID second = replace(document.id(), SECOND).latest().id();

		service.delete(tenantKey, document.id(), admin, UUID.randomUUID());

		assertThat(service.list(tenantKey, sales)).isEmpty();
		assertThat(jdbc.queryForObject("select status from knw_doc_ver where id = ?", String.class, second)).isEqualTo("CANCELLED");
		assertThat(jdbc.queryForObject("select status from knw_doc_run where ver_id = ?", String.class, second))
				.as("진행 중 회차는 ETL이 스스로 멈춘다").isEqualTo("PENDING");
		sources.cleanupDue();
		verify(storage).delete(tenant, document.id(), document.latest().id(), hash(FIRST), null);
		verify(storage).delete(tenant, document.id(), second, hash(SECOND), null);
		assertThat(cleanupCount()).isZero();

		assertThat(service.versions(tenantKey, document.id())).hasSize(2);
		assertThat(service.history(tenantKey, document.id())).extracting(KnowledgeDocumentView.Event::action)
				.containsExactly("DELETED", "VERSION_REPLACED", "REGISTERED");
		status(HttpStatus.NOT_FOUND, () -> replace(document.id(), bytes("셋째")));
		status(HttpStatus.NOT_FOUND, () -> service.move(tenantKey, document.id(), admin, UUID.randomUUID(), dev));
		status(HttpStatus.NOT_FOUND, () -> service.changeAgents(tenantKey, document.id(), admin, UUID.randomUUID(), Set.of("law")));
	}

	// ------------------------------------------------------------------ 변경 기록

	@Test void everyChangeIsRecordedWithTheActorNodeValuesAndHashes() {
		CurrentActor other = actor();
		var document = register(sales, FIRST);
		finish(document.id());
		replace(document.id(), SECOND);
		finish(document.id());
		service.changeAgents(tenantKey, document.id(), other, UUID.randomUUID(), Set.of("law"));
		service.move(tenantKey, document.id(), admin, UUID.randomUUID(), dev);
		service.delete(tenantKey, document.id(), other, UUID.randomUUID());

		// 옮긴 뒤 노드가 남고, 옛 노드는 before.nodeId에 있다.
		assertThat(audits(document.id())).extracting(row -> row.get("evt_kind"), row -> row.get("wrk_node_id"), row -> row.get("act_user_id"),
				row -> row.get("bfr"), row -> row.get("aft"), row -> row.get("bfr_content_hash"), row -> row.get("aft_content_hash"))
				.containsExactly(
						org.assertj.core.groups.Tuple.tuple("REGISTERED", sales, admin.userId(), null,
								"{\"agents\":[\"sol\"],\"grade\":\"NORMAL\",\"nodeId\":\"" + sales + "\",\"title\":\"제목\",\"version\":1}", null, hash(FIRST)),
						org.assertj.core.groups.Tuple.tuple("VERSION_REPLACED", sales, admin.userId(), "{\"version\":1}", "{\"version\":2}",
								hash(FIRST), hash(SECOND)),
						org.assertj.core.groups.Tuple.tuple("AGENTS_CHANGED", sales, other.userId(), "{\"agents\":[\"sol\"]}",
								"{\"agents\":[\"law\"]}", null, null),
						org.assertj.core.groups.Tuple.tuple("NODE_MOVED", dev, admin.userId(), "{\"nodeId\":\"" + sales + "\"}",
								"{\"nodeId\":\"" + dev + "\"}", null, null),
						org.assertj.core.groups.Tuple.tuple("DELETED", dev, other.userId(),
								"{\"agents\":[\"law\"],\"nodeId\":\"" + dev + "\",\"title\":\"제목\"}", null, hash(SECOND), null));
		assertThat(service.history(tenantKey, document.id()).get(1)).satisfies(event -> {
			assertThat(event.actorUserId()).isEqualTo(admin.userId());
			assertThat(event.before().get("nodeId").asString()).isEqualTo(sales.toString());
			assertThat(event.after().get("nodeId").asString()).isEqualTo(dev.toString());
		});
	}

	@Test void aChangeWhoseRecordCannotBeWrittenIsUndone() {
		var document = register(sales, FIRST);
		jdbc.execute("alter table knw_adt add constraint test_record_failure check (evt_kind not in ('NODE_MOVED', 'REGISTERED')) not valid");
		try {
			assertThatThrownBy(() -> service.move(tenantKey, document.id(), admin, UUID.randomUUID(), dev))
					.isInstanceOf(DataIntegrityViolationException.class);
			assertThatThrownBy(() -> register(sales, SECOND)).isInstanceOf(DataIntegrityViolationException.class);
		} finally { jdbc.execute("alter table knw_adt drop constraint test_record_failure"); }
		assertThat(service.list(tenantKey, sales)).containsExactly(document);
		assertThat(cleanupCount()).as("되돌린 등록의 정리 참조도 되살아난다").isEqualTo(1);
	}

	// ------------------------------------------------------------------ 노드 비활성화와 겹칠 때

	@Test void deactivationWaitsForARegistrationBeingConfirmedAndIsThenRefused() throws Exception {
		jdbc.update("insert into knw_adt_tail(tnn_id, last_seq) values (?, 0)", tenant);
		try (Connection held = connect()) {
			// 기록의 사슬 끝을 잡아 두면 등록이 문서를 넣은 뒤 커밋 직전에 멈춘다.
			execute(held, "select 1 from knw_adt_tail where tnn_id = '" + tenant + "' for update");
			var registration = threads.submit(() -> register(sales, FIRST));
			awaitLockWaits(1);
			var deactivation = threads.submit(() -> workspaces.deactivateSubtree(manager(), sales));
			awaitLockWaits(2);
			held.commit();

			registration.get(20, TimeUnit.SECONDS);
			assertThatThrownBy(() -> deactivation.get(20, TimeUnit.SECONDS)).cause()
					.isInstanceOfSatisfying(RbacStateConflictException.class,
							error -> assertThat(error.getCode()).isEqualTo("WORKSPACE_HAS_KNOWLEDGE"));
		}
		assertThat(jdbc.queryForObject("select status from wrk_node where id = ?", String.class, sales)).isEqualTo("ACTIVE");
	}

	@Test void aRegistrationWaitsForADeactivationInProgressAndIsThenRefused() throws Exception {
		try (Connection held = connect()) {
			execute(held, "select 1 from tnn where id = '" + tenant + "' for update");
			execute(held, "update wrk_node set status = 'INACTIVE', inactive_at = now() where id = '" + sales + "'");
			var registration = threads.submit(() -> register(sales, FIRST));
			awaitLockWaits(1);
			held.commit();
			assertThat(outcomes(List.of(registration))).containsExactly("KNOWLEDGE_NODE_NOT_ATTACHABLE");
		}
	}

	/** 미리 검사를 거치지 않는 SQL끼리 겹쳐도 트리거가 막는다. */
	@Test void theDatabaseItselfRefusesToDeactivateANodeThatIsGettingADocument() throws Exception {
		var document = register(sales, FIRST);
		try (Connection held = connect()) {
			execute(held, "update knw_doc set wrk_node_id = '" + dev + "' where id = '" + document.id() + "'");
			var deactivation = threads.submit(() -> jdbc.update(
					"update wrk_node set status = 'INACTIVE', inactive_at = now() where id = ?", dev));
			awaitLockWaits(1);
			held.commit();
			assertThatThrownBy(() -> deactivation.get(20, TimeUnit.SECONDS)).cause()
					.hasMessageContaining("a workspace with knowledge documents cannot be deactivated");
		}
	}

	// ------------------------------------------------------------------ 도우미

	/**
	 * 두 요청이 모두 원본 저장까지 간 뒤(첫 검사를 통과한 뒤) 확정 단계에서 함께 노드 잠금을 기다리게 한다. between은 둘 다 저장 중일 때
	 * 한 번 실행한다. 잠금을 쥔 연결을 놓으면 둘이 차례로 확정한다.
	 */
	private List<Future<KnowledgeDocumentView>> confirmTogether(UUID node, Runnable between, Callable<KnowledgeDocumentView> first,
			Callable<KnowledgeDocumentView> second) throws Exception {
		CyclicBarrier stored = new CyclicBarrier(3);
		CyclicBarrier released = new CyclicBarrier(3);
		onSave(() -> {
			await(stored);
			await(released);
		});
		var results = List.of(threads.submit(first), threads.submit(second));
		await(stored);
		between.run();
		try (Connection held = connect()) {
			execute(held, "select 1 from wrk_node where id = '" + node + "' for update");
			await(released);
			awaitLockWaits(2);
			held.commit();
		}
		return results;
	}

	private static List<String> outcomes(List<Future<KnowledgeDocumentView>> results) throws Exception {
		List<String> outcomes = new ArrayList<>();
		for (var result : results) {
			try {
				result.get(20, TimeUnit.SECONDS);
				outcomes.add("ok");
			} catch (ExecutionException error) {
				assertThat(error.getCause()).isInstanceOf(ThreadDocumentException.class);
				outcomes.add(((ThreadDocumentException) error.getCause()).getCode());
			}
		}
		return outcomes;
	}

	private static void await(CyclicBarrier barrier) {
		try { barrier.await(20, TimeUnit.SECONDS); }
		catch (Exception error) { throw new IllegalStateException(error); }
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

	private void onSave(Runnable action) {
		doAnswer(invocation -> { action.run(); return null; }).when(storage).save(any(), any(), any(), any(), any(), any(), any());
	}

	/** ETL이 처리를 끝낸 것을 흉내 낸다: 버전 READY, 현재 버전 변경, 회차 DONE. */
	private void finish(UUID document) {
		UUID version = processing(document);
		jdbc.update("update knw_doc_ver set status = 'READY' where id = ?", version);
		jdbc.update("update knw_doc set cur_ver_id = ? where id = ?", version, document);
		jdbc.update("update knw_doc_run set status = 'DONE', err = null where doc_id = ? and status = 'PENDING'", document);
	}

	private void tag(UUID version, String category) {
		jdbc.update("insert into knw_doc_tag(ver_id, ctg, tag_cnf) values (?, ?, 'tag-v1:m')", version, category);
	}

	/** ETL의 처리 실패를 흉내 낸다: 현재 버전이면 READY로 되돌리고 아니면 FAILED로 둔다. */
	private void fail(UUID document, String error) {
		UUID version = processing(document);
		jdbc.update("update knw_doc_ver v set status = case when d.cur_ver_id = v.id then 'READY' else 'FAILED' end from knw_doc d"
				+ " where d.id = v.doc_id and v.id = ?", version);
		jdbc.update("update knw_doc_run set status = 'FAILED', err = ? where doc_id = ? and status = 'PENDING'", error, document);
	}

	private UUID processing(UUID document) {
		return jdbc.queryForObject("select id from knw_doc_ver where doc_id = ? and status = 'PROCESSING'", UUID.class, document);
	}

	private KnowledgeDocumentView register(UUID node, byte[] content) {
		return register(UUID.randomUUID(), node, content);
	}

	private KnowledgeDocumentView register(UUID request, UUID node, byte[] content) {
		return service.register(tenantKey, admin, request, node, "제목", Set.of("sol"), Grade.NORMAL, "a.txt", content);
	}

	private KnowledgeDocumentView register(UUID node, String fileName, byte[] content) {
		return service.register(tenantKey, admin, UUID.randomUUID(), node, "제목", Set.of("sol"), Grade.NORMAL, fileName, content);
	}

	private KnowledgeDocumentView replace(UUID document, byte[] content) {
		return service.replace(tenantKey, document, admin, UUID.randomUUID(), "b.txt", content);
	}

	private List<Map<String, Object>> audits(UUID document) {
		return jdbc.queryForList("""
				select evt_kind, wrk_node_id, act_user_id, bfr_json::text as bfr, aft_json::text as aft, bfr_content_hash, aft_content_hash
				from knw_adt where tnn_id = ? and trg_kind = 'FOLDER' and trg_id = ? order by seq""", tenant, document);
	}

	private List<Map<String, Object>> audits() {
		return jdbc.queryForList("select seq from knw_adt where tnn_id = ?", tenant);
	}

	private int documentCount() {
		return jdbc.queryForObject("select count(*) from knw_doc where tnn_id = ?", Integer.class, tenant);
	}

	private int cleanupCount() {
		return jdbc.queryForObject("select count(*) from knw_doc_end", Integer.class);
	}

	private WorkspaceNode tenant(String key) {
		Tenant saved = tenants.saveAndFlush(new Tenant(key, "회사", TenantStatus.ACTIVE));
		return nodes.saveAndFlush(WorkspaceNode.root(saved.getId(), "회사"));
	}

	private UUID node(String key, WorkspaceNodeStatus status) {
		return nodes.saveAndFlush(WorkspaceNode.child(tenant, root.getId(), root.getPath(), key, WorkspaceNodeKind.ORG, key, status)).getId();
	}

	private WorkspaceManagementService.Actor manager() {
		return new WorkspaceManagementService.Actor(admin.userId(), admin.subject(), List.of("USER"), "req-" + UUID.randomUUID());
	}

	private CurrentActor actor() {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into app_user(id, keycloak_subj) values (?, ?)", id, "knw-" + id);
		return new CurrentActor(id, "knw-" + id, "관리자");
	}

	private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
	private static String hash(byte[] content) { return ThreadDocumentService.digest(content); }

	private static void status(HttpStatus expected, Runnable call) {
		assertThatThrownBy(call::run).isInstanceOfSatisfying(ResponseStatusException.class,
				error -> assertThat(error.getStatusCode()).isEqualTo(expected));
	}

	private static void code(String expected, Runnable call) {
		assertThatThrownBy(call::run).isInstanceOfSatisfying(ThreadDocumentException.class,
				error -> assertThat(error.getCode()).isEqualTo(expected));
	}
}
