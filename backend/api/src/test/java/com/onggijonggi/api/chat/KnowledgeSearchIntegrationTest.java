package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.authz.DirectManageAuthorizer;
import com.onggijonggi.api.authz.RbacPolicyRefresh;
import com.onggijonggi.api.authz.WorkspaceAuthorizer;
import com.onggijonggi.api.rag.KnowledgeSearch;
import com.onggijonggi.api.rag.MemorySearcher;
import com.onggijonggi.api.rag.SearchResult;
import com.onggijonggi.api.rag.StubHttpServer;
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
import com.onggijonggi.common.document.ChunkIndexContract;
import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.document.KnowledgeChunkIndexContract;
import com.onggijonggi.common.document.MemoryIndexContract;
import com.onggijonggi.common.document.TagPrompt;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : KnowledgeSearchIntegrationTest.java
 * Description : 서류철 검색(#537)을 실제 PostgreSQL(Flyway)과 nori Elasticsearch, 가짜 임베딩으로 확인한다. 방의 노드에서 ROOT까지와
 *               COMMON만 나오는지, 전문가 표시·버전·회차를 지키는지, 색인이 없으면 근거 없음이 아니라 UNAVAILABLE인지 본다. 처리(ETL)는
 *               결과만 SQL로 흉내 낸다. chat 패키지에 두는 까닭은 ThreadDocumentSearchIntegrationTest와 같다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
@Testcontainers(disabledWithoutDocker = true)
class KnowledgeSearchIntegrationTest {

	private static final int DIMENSIONS = 1024;
	private static final String INDEX = "knw_doc_chunk_v1";
	private static final String ALIAS = KnowledgeChunkIndexContract.ALIAS;

	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("knowledge_search").withUsername("test").withPassword("test");
	@Container static final GenericContainer<?> ELASTICSEARCH = new GenericContainer<>(new ImageFromDockerfile("ogjg-test/elasticsearch-nori", false)
			.withFileFromPath(".", Path.of("../../infra/elasticsearch")))
			.withEnv("discovery.type", "single-node").withEnv("xpack.security.enabled", "false")
			.withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m").withExposedPorts(9200)
			.waitingFor(Wait.forHttp("/_cluster/health").forPort(9200).withStartupTimeout(Duration.ofMinutes(4)));
	static final StubHttpServer EMBEDDING;

	static {
		try {
			EMBEDDING = new StubHttpServer();
		} catch (IOException error) {
			throw new IllegalStateException(error);
		}
	}

	@DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
		r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		r.add("spring.datasource.username", POSTGRES::getUsername);
		r.add("spring.datasource.password", POSTGRES::getPassword);
		r.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
		r.add("spring.flyway.enabled", () -> "true");
		r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
		r.add("app.rag.elasticsearch.url", KnowledgeSearchIntegrationTest::elasticsearchUrl);
		r.add("app.rag.embedding.url", EMBEDDING::url);
	}

	@AfterAll static void stopEmbedding() {
		EMBEDDING.close();
	}

	@Autowired KnowledgeSearch search;
	@Autowired MemorySearcher memories;
	@Autowired KnowledgeScopeService scopes;
	@Autowired KnowledgeDocumentService documents;
	@Autowired TenantRepository tenants;
	@Autowired WorkspaceNodeRepository nodes;
	@Autowired ThrRepository threads;
	@Autowired ThrMbrRepository members;
	@Autowired JdbcTemplate jdbc;
	@Autowired ObjectMapper json;
	@MockitoBean ThreadSourceStorage storage;
	@MockitoBean WorkspaceAuthorizer authorizer;
	@MockitoBean DirectManageAuthorizer manage;
	@MockitoBean RbacPolicyRefresh refresh;

	private String tenantKey;
	private WorkspaceNode root;
	private WorkspaceNode common;
	/** ROOT > 본부 > 팀 > 파트. 방은 팀에 있다. */
	private WorkspaceNode division;
	private WorkspaceNode team;
	private WorkspaceNode part;
	private WorkspaceNode otherDivision;
	private CurrentActor owner;
	private UUID room;

	@BeforeEach void setUp() throws IOException {
		reset(authorizer);
		when(authorizer.canViewBlocking(anyString(), any())).thenReturn(true);
		tenantKey = "t-" + UUID.randomUUID();
		root = tenant(tenantKey);
		common = nodes.saveAndFlush(WorkspaceNode.common(root.getTenantId(), root.getId(), root.getPath(), "공통"));
		division = child(root, "본부");
		team = child(division, "팀");
		part = child(team, "파트");
		otherDivision = child(root, "다른 본부");
		owner = actor();
		room = room(team, owner);
		EMBEDDING.requests.clear();
		EMBEDDING.reply("/v1/embeddings", 200, json.writeValueAsString(Map.of("model", "bge-m3", "data",
				List.of(Map.of("index", 0, "embedding", unit(0))))));
		recreateIndex();
	}

	// ------------------------------------------------------------------ 범위(DB)

	/** 가까운 노드부터, COMMON은 맨 뒤다. 하위·다른 가지·다른 회사의 것은 나오지 않는다. */
	@Test void theScopeIsThePathToTheRootAndCommon() {
		UUID onCommon = ready(common, "공통 규정", "common");
		UUID onDivision = ready(division, "본부 규정", "common");
		UUID older = ready(team, "팀 옛 규정", "common");
		UUID newer = ready(team, "팀 새 규정", "common");
		jdbc.update("update knw_doc set updated_at = now() - interval '1 day' where id = ?", older);
		ready(part, "파트 규정", "common");
		ready(otherDivision, "다른 본부 규정", "common");
		String mine = tenantKey;
		tenantKey = "t-" + UUID.randomUUID();
		WorkspaceNode otherRoot = tenant(tenantKey);
		ready(nodes.saveAndFlush(WorkspaceNode.common(otherRoot.getTenantId(), otherRoot.getId(), otherRoot.getPath(), "공통")), "다른 회사 규정", "common");
		tenantKey = mine;

		KnowledgeScope scope = scopes.scope(room, owner, null);

		assertThat(scope.tenant()).isEqualTo(root.getTenantId());
		assertThat(scope.targets()).extracting(KnowledgeScope.Target::document, KnowledgeScope.Target::node).containsExactly(
				tuple(newer, "팀"), tuple(older, "팀"), tuple(onDivision, "본부"), tuple(onCommon, "공통"));

		assertThat(scopes.scope(room(common, owner), owner, null).targets()).as("COMMON의 방에서 두 번 나오지 않는다")
				.extracting(KnowledgeScope.Target::document).containsExactly(onCommon);
	}

	/** 답변은 방의 모두가 보므로 부른 사람의 노드 권한으로 거르지 않는다. */
	@Test void everyParticipantGetsTheSameScope() {
		ready(division, "본부 규정", "common");
		ready(team, "팀 규정", "common");
		CurrentActor narrow = actor();
		members.saveAndFlush(new ThrMbr(room, narrow.userId(), ThrMbrRole.MEMBER, owner.userId()));
		when(authorizer.canViewBlocking(eq(narrow.subject()), any())).thenReturn(false);
		when(authorizer.canViewBlocking(narrow.subject(), team.getId())).thenReturn(true);

		assertThat(scopes.scope(room, narrow, null)).isEqualTo(scopes.scope(room, owner, null))
				.satisfies(scope -> assertThat(scope.targets()).hasSize(2));
		assertThatThrownBy(() -> scopes.scope(room, actor(), null)).isInstanceOfSatisfying(ResponseStatusException.class,
				error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
	}

	@Test void onlyDocumentsMarkedForTheExpertOrEveryoneAreUsed() {
		UUID shared = ready(team, "모두", "common");
		UUID fin = ready(team, "재무", "fin");
		UUID both = ready(team, "재무 법률", "fin", "law");

		assertThat(ids(null)).containsExactly(shared);
		assertThat(ids(Agent.FIN)).containsExactlyInAnyOrder(shared, fin, both);
		assertThat(ids(Agent.LAW)).containsExactlyInAnyOrder(shared, both);
	}

	/** 첫 처리가 끝나기 전과 지운 것은 없다. 카테고리는 현재 버전의 것이고 미분류는 싣지 않는다. */
	@Test void onlyLiveDocumentsWithAFinishedVersionAreUsed() {
		register(team, "처리 중", "common");
		UUID deleted = ready(team, "지운 것", "common");
		documents.delete(tenantKey, deleted, owner, UUID.randomUUID());
		UUID tagged = ready(team, "태그", "common");
		UUID unclassified = ready(team, "미분류", "common");
		jdbc.update("insert into knw_doc_tag(ver_id, ctg, tag_cnf) values (?, '재무·회계', 'tag-v1:m')", current(tagged));
		jdbc.update("insert into knw_doc_tag(ver_id, ctg, tag_cnf) values (?, ?, 'tag-v1:m')", current(unclassified), TagPrompt.UNCLASSIFIED);

		assertThat(scopes.scope(room, owner, null).targets()).extracting(KnowledgeScope.Target::document, KnowledgeScope.Target::category)
				.containsExactlyInAnyOrder(tuple(tagged, "재무·회계"), tuple(unclassified, null));
	}

	// ------------------------------------------------------------------ 검색(색인)

	@Test void onlyChunksInTheScopeAreFound() {
		UUID mine = ready(team, "팀 규정", "common");
		UUID below = ready(part, "파트 규정", "common");
		UUID forLaw = ready(team, "법률 규정", "law");
		index(mine, current(mine), root.getTenantId(), 1, 1, "예산은 11월까지 편성한다.");
		index(below, current(below), root.getTenantId(), 1, 1, "파트 예산은 12월까지 편성한다.");
		index(forLaw, current(forLaw), root.getTenantId(), 1, 1, "예산 계약은 법무 검토를 받는다.");
		index(mine, current(mine), UUID.randomUUID(), 1, 2, "다른 회사의 예산 편성.");
		refreshIndex();

		assertThat(search("예산 편성").found()).singleElement().satisfies(found -> {
			assertThat(found.chunk().content()).isEqualTo("예산은 11월까지 편성한다.");
			assertThat(found.chunk().chunkId()).isEqualTo(ChunkIndexContract.chunkId(current(mine), 1, 1));
			assertThat(found.document()).extracting(KnowledgeScope.Target::document, KnowledgeScope.Target::title,
					KnowledgeScope.Target::node, KnowledgeScope.Target::versionSeq).containsExactly(mine, "팀 규정", "팀", 1);
		});
		assertThat(search.search(room, owner, Agent.LAW, "예산 편성").block().found()).extracting(found -> found.document().document())
				.containsExactlyInAnyOrder(mine, forLaw);
	}

	/** 다시 처리하는 동안에도 앞 회차로 찾고, 끝난 직후에는 정리되지 않은 앞 회차의 조각이 섞이지 않는다. */
	@Test void reprocessingKeepsTheDocumentSearchableAndNeverMixesRuns() {
		UUID document = ready(team, "규정", "common");
		UUID version = current(document);
		index(document, version, root.getTenantId(), 1, 1, "앞 회차의 예산 편성.");
		refreshIndex();
		documents.reprocess(tenantKey, document, version);
		assertThat(jdbc.queryForObject("select status from knw_doc_ver where id = ?", String.class, version)).isEqualTo("PROCESSING");
		index(document, version, root.getTenantId(), 2, 1, "새 회차의 예산 편성.");
		refreshIndex();

		assertThat(contents()).containsExactly("앞 회차의 예산 편성.");
		finish(document);
		assertThat(contents()).containsExactly("새 회차의 예산 편성.");
	}

	/** 새 버전을 처리하는 동안에는 앞 버전만, 끝나면 새 버전만 나온다. */
	@Test void aNewVersionReplacesTheOldOneOnlyWhenItIsReady() {
		UUID document = ready(team, "규정", "common");
		UUID first = current(document);
		index(document, first, root.getTenantId(), 1, 1, "첫 버전의 예산 편성.");
		documents.replace(tenantKey, document, owner, UUID.randomUUID(), "b.txt", bytes("둘째 " + document));
		UUID second = jdbc.queryForObject("select id from knw_doc_ver where doc_id = ? and status = 'PROCESSING'", UUID.class, document);
		// 회차는 버전이 바뀌어도 문서 안에서 이어진다.
		index(document, second, root.getTenantId(), 2, 1, "둘째 버전의 예산 편성.");
		refreshIndex();

		assertThat(contents()).containsExactly("첫 버전의 예산 편성.");
		finish(document);
		assertThat(contents()).containsExactly("둘째 버전의 예산 편성.");
		assertThat(search("예산 편성").found().get(0).document().versionSeq()).isEqualTo(2);
	}

	/** 색인을 아직 만들지 않은 배포에서는 확인하지 못한 것이다. 쓸 서류철이 없으면 임베딩도 색인도 부르지 않는다. */
	@Test void aMissingIndexIsUnavailableOnlyWhenThereIsSomethingToSearch() {
		es().delete().uri("/" + INDEX).retrieve().toBodilessEntity();

		assertThat(search.available(room, owner, null).block()).isEmpty();
		assertThat(search("예산 편성").status()).isEqualTo(SearchResult.Status.NO_EVIDENCE);
		assertThat(EMBEDDING.requests).isEmpty();

		ready(team, "규정", "common");
		assertThat(search.available(room, owner, null).block()).hasSize(1);
		assertThat(search("예산 편성").status()).isEqualTo(SearchResult.Status.UNAVAILABLE);
	}

	/** 색인을 잃으면 ETL이 빈 색인을 다시 만든다. 다시 처리할 때까지 근거가 없다고 말하지 않는다. */
	@Test void anIndexRecreatedEmptyIsUnavailableUntilTheDocumentIsProcessedAgain() throws IOException {
		UUID document = ready(team, "규정", "common");
		assertThat(search("예산 편성").status()).isEqualTo(SearchResult.Status.UNAVAILABLE);

		index(document, current(document), root.getTenantId(), 1, 1, "휴가 신청 절차");
		refreshIndex();
		EMBEDDING.reply("/v1/embeddings", 200, json.writeValueAsString(Map.of("model", "bge-m3", "data",
				List.of(Map.of("index", 0, "embedding", unit(5))))));
		assertThat(search("예산 편성").status()).as("조각은 있는데 맞는 것이 없다").isEqualTo(SearchResult.Status.NO_EVIDENCE);
	}

	// ------------------------------------------------------------------ 도우미

	private List<UUID> ids(Agent agent) {
		return scopes.scope(room, owner, agent).targets().stream().map(KnowledgeScope.Target::document).toList();
	}

	private KnowledgeSearch.Result search(String question) {
		return search.search(room, owner, null, question).block();
	}

	private List<String> contents() {
		return search("예산 편성").found().stream().map(found -> found.chunk().content()).toList();
	}

	private UUID register(WorkspaceNode node, String title, String... agents) {
		return documents.register(tenantKey, owner, UUID.randomUUID(), node.getId(), title, Set.of(agents), Grade.NORMAL, "a.txt", bytes(title)).id();
	}

	/** 등록하고 첫 처리까지 끝난 서류철. */
	private UUID ready(WorkspaceNode node, String title, String... agents) {
		UUID document = register(node, title, agents);
		finish(document);
		return document;
	}

	/** 처리 중인 버전이 끝나 현재 버전이 된다. */
	private void finish(UUID document) {
		UUID version = jdbc.queryForObject("select id from knw_doc_ver where doc_id = ? and status = 'PROCESSING'", UUID.class, document);
		jdbc.update("update knw_doc_ver set status = 'READY' where id = ?", version);
		jdbc.update("update knw_doc set cur_ver_id = ? where id = ?", version, document);
		jdbc.update("update knw_doc_run set status = 'DONE', emb_mdl = 'bge-m3', emb_dim = ? where doc_id = ? and status = 'PENDING'",
				DIMENSIONS, document);
	}

	// ------------------------------------------------------------------ 저장된 기억(#541)

	/** 같은 형태소 분석과 벡터로, DB가 고른 id·회사·모델 안에서만 찾는다. 낱말과 뜻이 모두 멀면 나오지 않는다. */
	@Test void relevantMemoriesAreFoundByWordsOrMeaningOnlyAmongTheGivenIds() throws IOException {
		recreateIndex("knw_mem_v1", MemoryIndexContract.ALIAS, MemoryIndexContract.MAPPING);
		UUID tenant = root.getTenantId();
		UUID close = memory(tenant, "출장비는 월말에 정산한다", 0, "bge-m3");
		// 뜻은 기준에 못 미치지만(코사인 0.5) 낱말이 들어맞는다.
		List<Float> half = unit(1);
		half.set(0, 0.57735f);
		UUID words = memory(tenant, "품의 기준은 500만 원이다", half, "bge-m3");
		UUID onlyWords = memory(tenant, "품의 기준이라는 말만 같다", unit(1), "bge-m3");
		UUID far = memory(tenant, "회의실은 3층이다", 1, "bge-m3");
		UUID otherModel = memory(tenant, "예전 모델로 넣은 기억", 0, "old");
		UUID otherTenant = memory(UUID.randomUUID(), "품의 기준은 다르다", 0, "bge-m3");
		UUID notGiven = memory(tenant, "품의 기준은 300만 원이다", 0, "bge-m3");
		es().post().uri("/" + MemoryIndexContract.ALIAS + "/_refresh").retrieve().toBodilessEntity();

		var found = memories.relevant(tenant, List.of(close, words, onlyWords, far, otherModel, otherTenant), "품의 기준");

		assertThat(found).extracting(MemorySearcher.Relevant::id).containsExactlyInAnyOrder(close, words).doesNotContain(notGiven);
		assertThat(found).filteredOn(each -> each.id().equals(close)).singleElement().satisfies(each -> assertThat(each.score()).isGreaterThan(0.99));
		assertThat(found).filteredOn(each -> each.id().equals(words)).singleElement().satisfies(each -> assertThat(each.score()).isCloseTo(0.5, within(0.01)));
	}

	private UUID memory(UUID tenant, String fact, int axis, String model) {
		return memory(tenant, fact, unit(axis), model);
	}

	private UUID memory(UUID tenant, String fact, List<Float> vector, String model) {
		UUID id = UUID.randomUUID();
		es().put().uri("/" + MemoryIndexContract.ALIAS + "/_doc/" + id).contentType(MediaType.APPLICATION_JSON).body(bytes(json.writeValueAsString(Map.of(
				MemoryIndexContract.MEM_ID, id.toString(), ChunkIndexContract.TNN_ID, tenant.toString(), MemoryIndexContract.FACT, fact,
				ChunkIndexContract.EMB, vector, ChunkIndexContract.EMB_MDL, model)))).retrieve().toBodilessEntity();
		return id;
	}

	private UUID current(UUID document) {
		return jdbc.queryForObject("select cur_ver_id from knw_doc where id = ?", UUID.class, document);
	}

	private WorkspaceNode tenant(String key) {
		Tenant saved = tenants.saveAndFlush(new Tenant(key, "회사", TenantStatus.ACTIVE));
		return nodes.saveAndFlush(WorkspaceNode.root(saved.getId(), "회사"));
	}

	private WorkspaceNode child(WorkspaceNode parent, String name) {
		return nodes.saveAndFlush(WorkspaceNode.child(root.getTenantId(), parent.getId(), parent.getPath(), "n-" + UUID.randomUUID().toString().substring(0, 8),
				WorkspaceNodeKind.ORG, name, WorkspaceNodeStatus.ACTIVE));
	}

	private UUID room(WorkspaceNode node, CurrentActor owner) {
		Thr value = Thr.collab(owner.userId(), "서류철 방");
		value.placeIn(node.getTenantId(), node.getId());
		threads.saveAndFlush(value);
		members.saveAndFlush(new ThrMbr(value.getId(), owner.userId(), ThrMbrRole.OWNER, owner.userId()));
		return value.getId();
	}

	private CurrentActor actor() {
		UUID id = UUID.randomUUID();
		String subject = "knw-" + id;
		jdbc.update("insert into app_user(id, keycloak_subj) values (?, ?)", id, subject);
		return new CurrentActor(id, subject, subject);
	}

	private void index(UUID document, UUID version, UUID tenant, int runSeq, int seq, String content) {
		Map<String, Object> source = new LinkedHashMap<>();
		source.put(ChunkIndexContract.CHUNK_ID, ChunkIndexContract.chunkId(version, runSeq, seq));
		source.put(ChunkIndexContract.DOC_ID, document.toString());
		source.put(KnowledgeChunkIndexContract.VER_ID, version.toString());
		source.put(ChunkIndexContract.TNN_ID, tenant.toString());
		source.put(ChunkIndexContract.RUN_SEQ, runSeq);
		source.put(ChunkIndexContract.SEQ, seq);
		source.put(ChunkIndexContract.CONTENT, content);
		source.put(ChunkIndexContract.LOC, "para=" + seq);
		source.put(ChunkIndexContract.EMB, unit(0));
		source.put(ChunkIndexContract.EMB_MDL, "bge-m3");
		es().post().uri("/" + ALIAS + "/_doc").contentType(MediaType.APPLICATION_JSON)
				.body(json.writeValueAsString(source).getBytes(StandardCharsets.UTF_8)).retrieve().toBodilessEntity();
	}

	private static void refreshIndex() {
		es().post().uri("/" + ALIAS + "/_refresh").retrieve().toBodilessEntity();
	}

	/** 공용 매핑(ETL이 쓰는 것과 같은 파일)으로 색인과 별칭을 새로 만든다. */
	private static void recreateIndex() throws IOException {
		recreateIndex(INDEX, ALIAS, KnowledgeChunkIndexContract.MAPPING);
	}

	private static void recreateIndex(String index, String alias, String resource) throws IOException {
		try {
			es().delete().uri("/" + index).retrieve().toBodilessEntity();
		} catch (HttpClientErrorException.NotFound absent) {
			// 처음에는 없다.
		}
		try (InputStream mapping = new ClassPathResource(resource).getInputStream()) {
			es().put().uri("/" + index).contentType(MediaType.APPLICATION_JSON).body(mapping.readAllBytes()).retrieve().toBodilessEntity();
		}
		es().put().uri("/" + index + "/_alias/" + alias).retrieve().toBodilessEntity();
	}

	private static List<Float> unit(int axis) {
		List<Float> vector = new ArrayList<>(DIMENSIONS);
		for (int i = 0; i < DIMENSIONS; i++) vector.add(i == axis ? 1f : 0f);
		return vector;
	}

	private static byte[] bytes(String text) {
		return text.getBytes(StandardCharsets.UTF_8);
	}

	private static String elasticsearchUrl() {
		return "http://" + ELASTICSEARCH.getHost() + ":" + ELASTICSEARCH.getMappedPort(9200);
	}

	private static RestClient es() {
		return RestClient.create(elasticsearchUrl());
	}
}
