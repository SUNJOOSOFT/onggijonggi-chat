package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.chat.KnowledgeAuditView.Change;
import com.onggijonggi.api.chat.KnowledgeAuditView.ReviewState;
import com.onggijonggi.api.chat.KnowledgeAuditView.Signal;
import com.onggijonggi.api.knowledge.KnowledgeAuditVerifier;
import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.document.KnowledgeGrade;
import com.onggijonggi.common.knowledge.KnowledgeActor;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import com.onggijonggi.common.knowledge.KnowledgeChange;
import com.onggijonggi.common.knowledge.KnowledgeRequest;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import com.onggijonggi.common.user.AppUser;
import com.onggijonggi.common.user.AppUserRepository;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.assertj.core.groups.Tuple;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.unit.DataSize;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * Class Name : KnowledgeAuditPostgresTest.java
 * Description : 지식 감사(#546)의 거르기, 위험 신호, [확인함], [재확인 필요], 내용 보기, 무결성 검사를 최신 스키마(PostgreSQL 16)에서 확인한다.
 *               기록은 실제 KnowledgeAuditWriter로 쓰고, 오래된 기록만 트리거를 끄고 시각을 옮긴다. 기록은 지울 수 없어 테스트마다 새 회사를 만든다.
 */
@Testcontainers(disabledWithoutDocker = true)
class KnowledgeAuditPostgresTest {

	@Container
	static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("knowledge_audit").withUsername("test").withPassword("test");

	private static JdbcTemplate jdbc;
	private static DataSourceTransactionManager manager;

	private final AppUserRepository users = mock(AppUserRepository.class);
	private final RankedDisplayNames displayNames = mock(RankedDisplayNames.class);
	private final ThreadSourceStorage storage = mock(ThreadSourceStorage.class);
	private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
	private final Logger logger = (Logger) LoggerFactory.getLogger(KnowledgeAuditService.class);
	private KnowledgeAuditWriter writer;
	private KnowledgeAuditVerifier verifier;
	private AgentInstructionStore instructions;
	private KnowledgeAuditService service;
	private String tenant;
	private UUID tenantId;
	private UUID common;
	private UUID top;
	private UUID deep;
	private CurrentActor admin;
	private CurrentActor auditor;

	@BeforeAll
	static void migrate() {
		DriverManagerDataSource dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "test", "test");
		Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
		jdbc = new JdbcTemplate(dataSource);
		manager = new DataSourceTransactionManager(dataSource);
	}

	@BeforeEach
	void setUp() {
		writer = new KnowledgeAuditWriter(jdbc, manager);
		verifier = new KnowledgeAuditVerifier(jdbc, new JsonMapper());
		instructions = new AgentInstructionStore(jdbc, manager, new AgentDefinitions(), writer);
		service = service(writer, verifier);
		tenantId = newTenant();
		tenant = "t-" + tenantId;
		UUID root = node(null, "ROOT", "회사");
		common = node(root, "COMMON", "공통");
		top = node(root, "ORG", "경영본부");
		deep = node(top, "WORK", "재무팀");
		admin = newUser();
		auditor = newUser();
		when(displayNames.displayName(any())).thenReturn(Mono.just(Optional.empty()));
		logs.start();
		logger.addAppender(logs);
	}

	@AfterEach
	void tearDown() {
		logger.detachAppender(logs);
	}

	// ------------------------------------------------------------------ 최근 바뀐 것

	@Test
	void changesAreReadNewestFirstInPagesEvenWhileMoreAreRecorded() {
		for (int index = 0; index < 60; index++) record(newUser(), deep, "NODE_MOVED");

		KnowledgeAuditView.Changes first = changes(filter());
		record(admin, deep, "NODE_MOVED");
		KnowledgeAuditView.Changes second = service.changes(tenant, auditor,
				new KnowledgeAuditService.Filter(false, null, null, null, null, null, false, first.next())).block();

		assertThat(first.items()).hasSize(50);
		List<Long> read = new ArrayList<>(seqs(first));
		read.addAll(seqs(second));
		assertThat(read).hasSize(60).startsWith(60L).endsWith(1L).doesNotHaveDuplicates();
		assertThat(second.next()).isNull();
	}

	@Test
	void systemChangesAreHiddenUnlessAsked() {
		long byPerson = record(admin, deep, "NODE_MOVED");
		long bySystem = record(null, deep, "RAISED");

		assertThat(seqs(changes(filter()))).containsExactly(byPerson);
		assertThat(changes(new KnowledgeAuditService.Filter(false, null, null, null, null, null, true, null)).items())
				.extracting(Change::seq, Change::source).containsExactly(tuple(bySystem, "ETL"), tuple(byPerson, null));
	}

	@Test
	void changesAreFilteredByKindNodePersonAndPeriod() {
		CurrentActor other = newUser();
		long folder = record(admin, deep, "NODE_MOVED");
		long grade = record(other, KnowledgeTargetKind.GRADE, UUID.randomUUID(), top, "RAISED", null, Map.of("grade", "SECRET"));
		long moved = record(admin, KnowledgeTargetKind.FOLDER, UUID.randomUUID(), top, "NODE_MOVED", Map.of("nodeId", deep.toString()),
				Map.of("nodeId", top.toString()));
		age(folder, Duration.ofDays(3));
		Instant yesterday = Instant.now().minus(Duration.ofDays(1));

		assertThat(seqs(changes(new KnowledgeAuditService.Filter(false, KnowledgeTargetKind.GRADE, null, null, null, null, false, null))))
				.containsExactly(grade);
		assertThat(seqs(changes(new KnowledgeAuditService.Filter(false, null, deep, null, null, null, false, null))))
				.as("떠난 노드에서도 보인다").containsExactly(moved, folder);
		assertThat(seqs(changes(new KnowledgeAuditService.Filter(false, null, null, other.userId(), null, null, false, null))))
				.containsExactly(grade);
		assertThat(seqs(changes(new KnowledgeAuditService.Filter(false, null, null, null, yesterday, null, false, null))))
				.containsExactly(moved, grade);
		assertThat(seqs(changes(new KnowledgeAuditService.Filter(false, null, null, null, null, yesterday, false, null))))
				.containsExactly(folder);
	}

	@Test
	void recordsCarryTheirTitleNamesAndValues() {
		knownAs(admin, "황정민 대리");
		UUID document = document(deep, "예산 규정");
		record(admin, KnowledgeTargetKind.FOLDER, document, deep, "AGENTS_CHANGED", Map.of("agents", List.of("fin")),
				Map.of("agents", List.of("law")));
		instructions.saveBlocking(tenantId, Agent.FIN, "글", KnowledgeActor.user(admin.userId()), UUID.randomUUID(), 0);
		UUID room = UUID.randomUUID();
		record(admin, KnowledgeTargetKind.GRADE, room, deep, "LOWERED", Map.of("grade", "SECRET"), Map.of("grade", "NORMAL"));

		List<Change> found = changes(filter()).items();
		assertThat(found).extracting(Change::kind, Change::title, Change::actorName, Change::openable).containsExactly(
				tuple("GRADE", null, "황정민 대리", false), tuple("INSTRUCTION", "fin", "황정민 대리", true),
				tuple("FOLDER", "예산 규정", "황정민 대리", true));
		assertThat(found.get(2).before().at("/agents/0").asString()).isEqualTo("fin");
		assertThat(found.get(2).after().at("/agents/0").asString()).isEqualTo("law");
		assertThat(found.get(2).nodeId()).isEqualTo(deep);
	}

	/** 방 문서의 등급을 바꾼 이유는 방 참여자가 쓴 글이다. 이유가 있다는 것만 알리고 글은 응답 어디에도 싣지 않는다. */
	@Test
	void theReasonIsSentOnlyForTheGradeOfADocument() {
		UUID document = document(deep, "급여 기준");
		record(admin, KnowledgeTargetKind.GRADE, document, deep, "LOWERED", "공개된 자료", null,
				KnowledgeGrade.recorded(KnowledgeGrade.DOCUMENT, Grade.NORMAL, Grade.NORMAL, 1));
		Map<String, Object> room = Map.of("of", "THREAD_DOCUMENT", "grade", "NORMAL");
		long lowered = record(admin, KnowledgeTargetKind.GRADE, UUID.randomUUID(), deep, "LOWERED", "방 안의 글", room, room);
		long raised = record(admin, KnowledgeTargetKind.GRADE, UUID.randomUUID(), deep, "RAISED", "방 안의 글", room, room);
		long unknown = record(admin, KnowledgeTargetKind.GRADE, UUID.randomUUID(), deep, "RAISED", "방 안의 글", null, Map.of("grade", "SECRET"));
		long bare = record(admin, KnowledgeTargetKind.GRADE, UUID.randomUUID(), deep, "RAISED", "방 안의 글", null, null);
		long memory = record(admin, KnowledgeTargetKind.MEMORY, UUID.randomUUID(), deep, "CANCELLED", "방 안의 글", null, null);
		record(admin, KnowledgeTargetKind.GRADE, UUID.randomUUID(), deep, "RAISED", null, room, room);

		assertThat(changes(filter()).items()).extracting(Change::reason, Change::reasonHidden).containsExactly(tuple(null, false),
				tuple(null, true), tuple(null, true), tuple(null, true), tuple(null, true), tuple(null, true), tuple("공개된 자료", false));
		List<Object> answers = new ArrayList<>(List.of(changes(filter()), attention()));
		for (long seq : List.of(lowered, raised, unknown, bare, memory)) answers.add(service.review(tenant, auditor, false, seq).block());
		assertThat(new JsonMapper().writeValueAsString(answers)).contains("공개된 자료").doesNotContain("방 안의 글");
	}

	// ------------------------------------------------------------------ 위험 신호

	/** 빼낸 곳이 넓으면 그 아래의 많은 방에서 사라진다. */
	@ParameterizedTest
	@EnumSource(value = KnowledgeTargetKind.class, names = {"FOLDER", "SKILL"})
	void movingOutOfAWideNodeIsFlagged(KnowledgeTargetKind kind) {
		UUID other = node(top, "WORK", "회계팀");
		for (UUID from : List.of(common, top, other))
			record(newUser(), kind, UUID.randomUUID(), deep, "NODE_MOVED", Map.of("nodeId", from.toString()), Map.of("nodeId", deep.toString()));
		record(newUser(), kind, UUID.randomUUID(), deep, "NODE_MOVED", Map.of("nodeId", "고친 값"), Map.of("nodeId", deep.toString()));

		assertThat(changes(filter()).items()).extracting(Change::signals).containsExactly(List.of(), List.of(), List.of(Signal.WIDE_SCOPE),
				List.of(Signal.WIDE_SCOPE));
		assertThat(seqs(attention())).containsExactly(2L, 1L);
	}

	@Test
	void changesOfTheCommonAndTopNodesAndLoweredGradesAreFlagged() {
		record(newUser(), common, "NODE_MOVED");
		record(newUser(), top, "NODE_MOVED");
		record(newUser(), deep, "NODE_MOVED");
		record(newUser(), KnowledgeTargetKind.GRADE, UUID.randomUUID(), null, "LOWERED", null, null);
		record(newUser(), KnowledgeTargetKind.GRADE, UUID.randomUUID(), null, "RAISED", null, null);

		assertThat(changes(filter()).items()).extracting(Change::signals).containsExactly(List.of(), List.of(Signal.GRADE_LOWERED),
				List.of(), List.of(Signal.WIDE_SCOPE), List.of(Signal.WIDE_SCOPE));
		assertThat(seqs(attention())).containsExactly(4L, 2L, 1L);
	}

	/** 서류철의 등급(#545)은 서류철처럼 이름을 보이고 열린다. 서류철로 걸러도 나오고, 확인한 기록도 함께 나온다. */
	@Test
	void theGradeOfADocumentIsShownLikeTheDocument() {
		UUID document = document(deep, "급여 기준");
		UUID version = version(document, 1, true);
		long lowered = record(admin, KnowledgeTargetKind.GRADE, document, deep, "LOWERED", KnowledgeGrade.recorded(KnowledgeGrade.DOCUMENT, Grade.SECRET, Grade.SECRET, null),
				KnowledgeGrade.recorded(KnowledgeGrade.DOCUMENT, Grade.NORMAL, Grade.NORMAL, null));
		record(admin, KnowledgeTargetKind.GRADE, UUID.randomUUID(), deep, "RAISED", Map.of("of", "THREAD_DOCUMENT", "grade", "NORMAL"),
				Map.of("of", "THREAD_DOCUMENT", "grade", "SECRET"));

		assertThat(changes(filter()).items()).extracting(Change::title, Change::openable).containsExactly(tuple(null, false),
				tuple("급여 기준", true));
		assertThat(seqs(attention())).containsExactly(lowered);
		assertThat(service.content(tenant, auditor, lowered).block().versions()).singleElement()
				.satisfies(shown -> assertThat(shown.current() && shown.file().id().equals(version)).isTrue());

		service.review(tenant, auditor, false, lowered).block();
		assertThat(changes(new KnowledgeAuditService.Filter(false, KnowledgeTargetKind.FOLDER, null, null, null, null, false, null)).items())
				.extracting(Change::action, Change::title).containsExactly(tuple("REVIEWED", "급여 기준"), tuple("LOWERED", "급여 기준"));
	}

	/** 스킬은 회사의 것이라 이름과 글을 보인다. 기억은 방 참여자의 글이라 목록에도 내용에도 나오지 않는다. */
	@Test
	void aSkillShowsItsTextButAMemoryNeverDoes() {
		UUID skill = skill("주간 보고");
		UUID memory = UUID.randomUUID();
		jdbc.update("insert into knw_mem(id, tnn_id, wrk_node_id, agn, fact, salt, status, thr_id, msg_id, ans_msg_id, user_id, exp_at)"
				+ " values (?, ?, ?, '{common}', '품의 기준은 오백만 원', 'salt', 'CANDIDATE', ?, ?, ?, ?, now())", memory, tenantId, deep,
				UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), admin.userId());
		long made = record(admin, KnowledgeTargetKind.SKILL, skill, deep, "CREATED", null, Map.of("version", 1));
		long remembered = record(admin, KnowledgeTargetKind.MEMORY, memory, deep, "CREATED", null, Map.of("status", "CANDIDATE"));

		KnowledgeAuditView.Changes all = changes(filter());
		assertThat(all.items()).extracting(Change::title, Change::openable).containsExactly(tuple(null, false), tuple("주간 보고", true));
		assertThat(new JsonMapper().writeValueAsString(all)).doesNotContain("품의", "오백만");
		assertThat(service.content(tenant, auditor, made).block().versions()).extracting(KnowledgeAuditView.Version::text)
				.containsExactly("주간 보고\n설명\n\n본문");
		assertStatus(HttpStatus.NOT_FOUND, () -> service.content(tenant, auditor, remembered).block());
	}

	/** 스킬의 등급(#540)도 서류철의 등급처럼 이름과 이유를 보이고, 낮췄으면 먼저 볼 것에 든다. 스킬로 걸러도 나오고, 확인한 기록도 함께 나온다. */
	@Test
	void theGradeOfASkillIsShownLikeTheSkill() {
		UUID skill = skill("주간 보고");
		long lowered = record(admin, KnowledgeTargetKind.GRADE, skill, deep, "LOWERED", "공개된 양식",
				KnowledgeGrade.recorded(KnowledgeGrade.SKILL, Grade.SECRET, Grade.INTERNAL, 1),
				KnowledgeGrade.recorded(KnowledgeGrade.SKILL, Grade.NORMAL, Grade.NORMAL, 1));
		record(admin, KnowledgeTargetKind.GRADE, document(deep, "급여 기준"), deep, "RAISED", null,
				KnowledgeGrade.recorded(KnowledgeGrade.DOCUMENT, Grade.SECRET, Grade.SECRET, 1));
		Map<String, Object> room = Map.of("of", "THREAD_DOCUMENT", "grade", "NORMAL");
		record(admin, KnowledgeTargetKind.GRADE, UUID.randomUUID(), deep, "RAISED", "방 안의 글", room, room);

		assertThat(changes(filter()).items()).extracting(Change::title, Change::gradeOf, Change::reason, Change::reasonHidden, Change::openable)
				.containsExactly(tuple(null, null, null, true, false), tuple("급여 기준", KnowledgeTargetKind.FOLDER, null, false, true),
						tuple("주간 보고", KnowledgeTargetKind.SKILL, "공개된 양식", false, true));
		assertThat(attention().items()).extracting(Change::seq, Change::signals)
				.containsExactly(tuple(lowered, List.of(Signal.GRADE_LOWERED)));
		assertThat(service.content(tenant, auditor, lowered).block().versions()).extracting(KnowledgeAuditView.Version::version,
				KnowledgeAuditView.Version::graded, KnowledgeAuditView.Version::current).containsExactly(tuple(1, true, true));

		service.review(tenant, auditor, false, lowered).block();
		assertThat(attention().items()).isEmpty();
		assertThat(changes(new KnowledgeAuditService.Filter(false, KnowledgeTargetKind.SKILL, null, null, null, null, false, null)).items())
				.extracting(Change::action, Change::title, Change::gradeOf).containsExactly(
						tuple("REVIEWED", "주간 보고", KnowledgeTargetKind.SKILL), tuple("LOWERED", "주간 보고", KnowledgeTargetKind.SKILL));
	}

	/** 초안을 반려한 이유는 관리자가 쓴 것이라 보인다. 초안의 이름과 앞뒤 값은 다른 스킬처럼 보인다. */
	@Test
	void aSkillDraftIsShownLikeASkillWithTheReasonItWasRejected() {
		UUID skill = skill("품의 확인");
		long drafted = record(admin, KnowledgeTargetKind.SKILL, skill, deep, "DRAFTED", null, Map.of("status", "DRAFT", "version", 1));
		record(admin, KnowledgeTargetKind.SKILL, skill, deep, "APPROVED", Map.of("status", "DRAFT"), Map.of("status", "ACTIVE", "grade", "NORMAL"));
		record(admin, KnowledgeTargetKind.SKILL, skill, deep, "REJECTED", "이미 있는 스킬", Map.of("status", "DRAFT"), null);
		record(admin, KnowledgeTargetKind.SKILL, skill, deep, "DELETED", "모르는 글", Map.of("status", "ACTIVE"), null);

		assertThat(changes(filter()).items()).extracting(Change::action, Change::title, Change::gradeOf, Change::reason, Change::reasonHidden)
				.containsExactly(tuple("DELETED", "품의 확인", null, null, true), tuple("REJECTED", "품의 확인", null, "이미 있는 스킬", false),
						tuple("APPROVED", "품의 확인", null, null, false), tuple("DRAFTED", "품의 확인", null, null, false));
		assertStatus(HttpStatus.NOT_FOUND, () -> service.content(tenant, auditor, drafted).block());
	}

	/** 공통 지침은 그 회사의 모든 전문가 답변에 들어간다. 전문가 한 명의 칸은 아니다. */
	@Test
	void changesOfTheCommonInstructionAreFlagged() {
		KnowledgeActor person = KnowledgeActor.user(admin.userId());
		instructions.saveBlocking(tenantId, null, "공통", person, UUID.randomUUID(), 0);
		instructions.saveBlocking(tenantId, Agent.FIN, "재무", person, UUID.randomUUID(), 0);

		assertThat(changes(filter()).items()).extracting(Change::title, Change::signals)
				.containsExactly(tuple("fin", List.of()), tuple("common", List.of(Signal.WIDE_SCOPE)));
		assertThat(seqs(attention())).containsExactly(1L);
	}

	/** 기준은 열 건이다. 아홉 건까지는 붙지 않고, 열 번째가 생기면 앞의 아홉에도 붙는다. 다른 사람과 확인 기록은 세지 않는다. */
	@Test
	void manyChangesByOnePersonInAShortTimeAreFlaggedTogether() {
		for (int index = 0; index < 9; index++) record(admin, deep, "NODE_MOVED");
		long others = record(newUser(), deep, "NODE_MOVED");
		service.review(tenant, admin, false, others).block();
		assertThat(seqs(attention())).isEmpty();

		record(admin, deep, "NODE_MOVED");
		assertThat(seqs(attention())).containsExactly(12L, 9L, 8L, 7L, 6L, 5L, 4L, 3L, 2L, 1L);
	}

	/** 기억 하나를 고치면 옛 기억과 이의 요청의 기록도 함께 남는다. 사람이 바꾼 것은 하나다. 지침이나 기억을 되돌린 것은 이름이 같아도 센다. */
	@Test
	void recordsLeftAlongWithAMemoryChangeAreNotCounted() {
		for (int index = 0; index < 3; index++) {
			record(admin, KnowledgeTargetKind.MEMORY, UUID.randomUUID(), deep, "CREATED", null, null);
			for (String along : List.of("OBJECTION_ACCEPTED", "REPLACED", "RESTORED"))
				record(admin, KnowledgeTargetKind.MEMORY, UUID.randomUUID(), deep, along, null, null);
		}
		for (int index = 0; index < 5; index++) record(admin, KnowledgeTargetKind.INSTRUCTION, UUID.randomUUID(), null, "RESTORED", null, null);
		record(admin, KnowledgeTargetKind.MEMORY, UUID.randomUUID(), deep, "RESTORED", null, Map.of("status", "CONFIRMED", "revertedSeq", 1));
		assertThat(seqs(attention())).isEmpty();

		record(admin, deep, "NODE_MOVED");
		assertThat(seqs(attention())).containsExactly(19L, 18L, 17L, 16L, 15L, 14L, 13L, 9L, 5L, 1L);
	}

	/** 함께 쓰기를 승인하면 요청과 있던 기억에 하나씩 남는다(#617). 사람이 바꾼 것은 하나다. 직접 전문가를 바꾼 것과 되돌린 것은 센다. */
	@Test
	void anApprovedShareCountsOnceAsAChange() {
		UUID request = UUID.randomUUID();
		for (int index = 0; index < 5; index++) {
			record(admin, KnowledgeTargetKind.MEMORY, request, deep, "CONFIRMED", null, Map.of("status", "REPLACED", "sharedWith", UUID.randomUUID().toString()));
			record(admin, KnowledgeTargetKind.MEMORY, UUID.randomUUID(), deep, "AGENTS_CHANGED", null, Map.of("sharedFrom", request.toString()));
		}
		for (int index = 0; index < 4; index++) record(admin, KnowledgeTargetKind.MEMORY, UUID.randomUUID(), deep, "AGENTS_CHANGED", null, null);
		assertThat(seqs(attention())).isEmpty();

		record(admin, KnowledgeTargetKind.MEMORY, UUID.randomUUID(), deep, "AGENTS_CHANGED", null, Map.of("revertedSeq", 2));
		assertThat(seqs(attention())).containsExactly(15L, 14L, 13L, 12L, 11L, 9L, 7L, 5L, 3L, 1L);
	}

	/** 기준은 세 번이다. 이의 요청은 처리하면 신호가 사라진다. */
	@Test
	void widelyUsedMemoriesAndOpenObjectionsAreFlagged() {
		UUID memory = memory(deep);
		long saved = record(admin, KnowledgeTargetKind.MEMORY, memory, deep, "CREATED", null, null);
		UUID objection = UUID.randomUUID();
		jdbc.update("insert into knw_mem_obj(id, tnn_id, mem_id, user_id, thr_id, rsn, salt) values (?, ?, ?, ?, ?, '틀림', 'salt')", objection, tenantId,
				memory, admin.userId(), UUID.randomUUID());
		long objected = record(admin, KnowledgeTargetKind.MEMORY, memory, deep, "OBJECTED", null, Map.of("objectionId", objection.toString()));
		used(memory, 2);
		assertThat(changes(filter()).items()).extracting(Change::signals).containsExactly(List.of(Signal.OBJECTION_OPEN), List.of());
		assertThat(seqs(attention())).containsExactly(objected);

		used(memory, 1);
		jdbc.update("update knw_mem_obj set status = 'REJECTED', prc_user_id = ?, prc_at = now() where id = ?", admin.userId(), objection);
		assertThat(changes(filter()).items()).extracting(Change::signals).containsExactly(List.of(Signal.WIDELY_USED), List.of(Signal.WIDELY_USED));
		assertThat(seqs(attention())).containsExactly(objected, saved);
	}

	@Test
	void manyChangesSpreadOverALongerTimeAreNotFlagged() {
		for (int index = 0; index < 10; index++) record(admin, deep, "NODE_MOVED");
		age(1, Duration.ofMinutes(11));

		assertThat(seqs(attention())).isEmpty();
	}

	/** 무결성 검사가 찾아낼 조작이다. 목록이 닫히면 어디가 어긋났는지 볼 수 없다. */
	@Test
	void aRecordWhoseTimeWasTamperedToInfinityDoesNotCloseTheList() {
		for (int index = 0; index < 12; index++) record(admin, deep, "NODE_MOVED");
		tamper("update knw_adt set created_at = 'infinity' where tnn_id = ? and seq = 5", tenantId);
		tamper("update knw_adt set created_at = '-infinity' where tnn_id = ? and seq = 6", tenantId);

		KnowledgeAuditView.Changes all = changes(filter());
		assertThat(all.items()).hasSize(12);
		assertThat(new JsonMapper().writeValueAsString(all)).contains("\"seq\":5");
		assertThat(seqs(attention())).as("나머지 열 건의 신호는 그대로다").contains(12L, 1L).doesNotContain(5L, 6L);
	}

	/** 신호는 거르기 전의 기록으로 센다. 한 종류만 봐도 여러 종류에 걸친 많은 변경이 드러난다. */
	@Test
	void filtersDoNotHideWhyAChangeWasFlagged() {
		for (int index = 0; index < 9; index++) record(admin, deep, "NODE_MOVED");
		long grade = record(admin, KnowledgeTargetKind.GRADE, UUID.randomUUID(), deep, "RAISED", null, null);

		assertThat(seqs(changes(new KnowledgeAuditService.Filter(true, KnowledgeTargetKind.GRADE, null, null, null, null, false, null))))
				.containsExactly(grade);
	}

	@Test
	void onlyTheLastNinetyDaysAreSearched() {
		record(admin, common, "NODE_MOVED");
		record(newUser(), common, "NODE_MOVED");
		age(1, Duration.ofDays(91));

		assertThat(seqs(attention())).containsExactly(2L);
	}

	// ------------------------------------------------------------------ 확인함

	@Test
	void aReviewIsRecordedOnTheSameTargetAndTakesTheChangeOutOfAttention() {
		knownAs(auditor, "감사자");
		UUID target = UUID.randomUUID();
		long seq = record(admin, KnowledgeTargetKind.FOLDER, target, common, "NODE_MOVED", null, null);

		Change reviewed = service.review(tenant, auditor, false, seq).block();

		assertThat(reviewed.review()).isEqualTo(ReviewState.REVIEWED);
		assertThat(reviewed.reviews()).extracting(KnowledgeAuditView.Review::name).containsExactly("감사자");
		assertThat(seqs(attention())).isEmpty();
		assertThat(jdbc.queryForMap("select trg_kind, trg_id, wrk_node_id, evt_kind, act_user_id, aft_json::text as after from knw_adt"
				+ " where tnn_id = ? and seq = 2", tenantId)).containsEntry("trg_kind", "FOLDER").containsEntry("trg_id", target)
				.containsEntry("wrk_node_id", common).containsEntry("evt_kind", "REVIEWED").containsEntry("act_user_id", auditor.userId())
				.containsEntry("after", "{\"reviewedSeq\":1}");
		assertThat(verifier.verify(tenantId).breakCount()).as("확인 기록을 더해도 사슬은 이어진다").isZero();
	}

	@Test
	void aReviewItselfHasNoSignalAndCannotBeReviewed() {
		service.review(tenant, auditor, false, record(admin, common, "NODE_MOVED")).block();

		Change review = changes(filter()).items().get(0);
		assertThat(review.action()).isEqualTo("REVIEWED");
		assertThat(review.signals()).isEmpty();
		assertThat(review.review()).isEqualTo(ReviewState.NONE);
		assertStatus(HttpStatus.BAD_REQUEST, () -> service.review(tenant, admin, false, review.seq()).block());
	}

	@Test
	void nobodyReviewsTheirOwnChangeButAnyoneReviewsASystemChange() throws Exception {
		long own = record(admin, common, "NODE_MOVED");
		long system = record(null, common, "RAISED");

		assertThat(changes(filter()).items()).extracting(Change::review).containsExactly(ReviewState.OWN);
		for (CompletableFuture<Throwable> refused : together(4, () -> service.review(tenant, admin, false, own).block()))
			assertThat(refused.get(20, TimeUnit.SECONDS)).isInstanceOfSatisfying(ResponseStatusException.class,
					failure -> assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
		assertThat(reviewCount()).isZero();

		assertThat(service.review(tenant, admin, false, system).block().review()).isEqualTo(ReviewState.REVIEWED);
	}

	@Test
	void pressingTwiceLeavesOneReviewPerPerson() throws Exception {
		long seq = record(admin, common, "NODE_MOVED");
		CurrentActor other = newUser();

		for (CompletableFuture<Throwable> pressed : together(4, () -> service.review(tenant, auditor, false, seq).block()))
			assertThat(pressed.get(20, TimeUnit.SECONDS)).isNull();
		service.review(tenant, auditor, false, seq).block();
		assertThat(reviewCount()).isEqualTo(1);

		assertThat(service.review(tenant, other, false, seq).block().reviews()).hasSize(2);
	}

	/** 요청 키를 남이 미리 알 수 있으면, 그 키로 다른 변경을 먼저 남겨 이 사람의 확인을 영영 막을 수 있다. */
	@Test
	void theKeyOfAReviewCannotBeForeseen() {
		CurrentActor other = newUser();
		long first = record(admin, common, "NODE_MOVED");
		service.review(tenant, auditor, false, first).block();
		String known = "review:" + tenantId + ":" + first + ":" + auditor.userId() + ":0";

		assertThat(jdbc.queryForObject("select req_key from knw_adt where tnn_id = ? and seq = 2", UUID.class, tenantId))
				.isNotEqualTo(UUID.nameUUIDFromBytes(known.getBytes(StandardCharsets.UTF_8)));
		assertThat(service.review(tenant, other, false, first).block().reviews()).hasSize(2);
	}

	/** 순번은 회사마다 1부터라 같은 번호가 다른 회사에도 있다. 이 회사에 없는 번호는 404다. */
	@Test
	void anotherCompanysRecordsCannotBeReached() {
		UUID mine = tenantId;
		String myKey = tenant;
		UUID myNode = deep;
		record(admin, deep, "NODE_MOVED");
		tenantId = newTenant();
		tenant = "t-" + tenantId;
		UUID root = node(null, "ROOT", "다른 회사");
		UUID document = document(node(root, "ORG", "본부"), "남의 문서");
		UUID version = version(document, 1, true);
		record(admin, deep, "NODE_MOVED");
		long foreign = record(admin, KnowledgeTargetKind.FOLDER, document, null, "REGISTERED", null, Map.of("version", 1));

		assertThat(foreign).isEqualTo(2);
		assertStatus(HttpStatus.NOT_FOUND, () -> service.review(myKey, auditor, false, foreign).block());
		assertStatus(HttpStatus.NOT_FOUND, () -> service.content(myKey, auditor, foreign).block());
		assertStatus(HttpStatus.NOT_FOUND, () -> service.original(myKey, auditor, foreign, version).block());
		// 우리 회사 기록에 남의 버전 id를 붙여도 열리지 않는다.
		tenantId = mine;
		UUID own = document(myNode, "우리 문서");
		long seq = record(admin, KnowledgeTargetKind.FOLDER, own, myNode, "REGISTERED", null, Map.of("version", 1));
		assertStatus(HttpStatus.NOT_FOUND, () -> service.original(myKey, auditor, seq, version).block());
		verify(storage, never()).readKnowledge(any(), any(), any(), any(), anyInt());
	}

	@Test
	void aClosedCompanyIsNotListedOrOpened() {
		record(admin, deep, "NODE_MOVED");
		jdbc.update("update tnn set status = 'INACTIVE', inactive_at = now() where id = ?", tenantId);

		assertThat(service.tenants(true).block().tenants()).extracting(KnowledgeAuditView.Tenant::key).doesNotContain(tenant);
		assertStatus(HttpStatus.NOT_FOUND, () -> changes(filter()));
		assertStatus(HttpStatus.NOT_FOUND, () -> service.review(tenant, auditor, false, 1).block());
		assertStatus(HttpStatus.NOT_FOUND, () -> service.verify(tenant).block());
	}

	// ------------------------------------------------------------------ 재확인 필요

	@Test
	void whatNobodyTouchedForAYearNeedsRecheckUntilSomeoneElseReviewsIt() {
		UUID document = document(deep, "예산 규정");
		version(document, 1, true);
		long seq = record(admin, KnowledgeTargetKind.FOLDER, document, deep, "REGISTERED", null, Map.of("version", 1));
		assertThat(service.recheck(tenant, auditor, false).block().items()).as("막 바꾼 것").isEmpty();
		age(seq, Duration.ofDays(366));

		assertThat(service.recheck(tenant, admin, false).block().items()).extracting(KnowledgeAuditView.RecheckItem::review)
				.containsExactly(ReviewState.OWN);
		KnowledgeAuditView.Recheck due = service.recheck(tenant, auditor, false).block();
		assertThat(due.total()).isEqualTo(1);
		assertThat(due.items()).extracting(KnowledgeAuditView.RecheckItem::seq, KnowledgeAuditView.RecheckItem::title,
				KnowledgeAuditView.RecheckItem::review).containsExactly(tuple(seq, "예산 규정", ReviewState.REVIEWABLE));

		service.review(tenant, auditor, false, seq).block();
		assertThat(service.recheck(tenant, auditor, false).block().items()).isEmpty();
	}

	/** 1년 전에 확인한 사람도 다시 확인할 수 있어야 목록에서 빠진다. */
	@Test
	void theSamePersonCanReviewAgainAfterTheirReviewGrowsOld() {
		UUID document = document(deep, "예산 규정");
		version(document, 1, true);
		long seq = record(admin, KnowledgeTargetKind.FOLDER, document, deep, "REGISTERED", null, Map.of("version", 1));
		service.review(tenant, auditor, false, seq).block();
		age(seq, Duration.ofDays(800));
		age(seq + 1, Duration.ofDays(400));
		assertThat(service.recheck(tenant, auditor, false).block().items()).hasSize(1);

		service.review(tenant, auditor, false, seq).block();
		service.review(tenant, auditor, false, seq).block();

		assertThat(reviewCount()).isEqualTo(2);
		assertThat(service.recheck(tenant, auditor, false).block().items()).isEmpty();
	}

	/** 자기가 마지막으로 바꾼 것은 남의 옛 기록이나 그 뒤의 시스템 기록을 확인해도 넘어가지 않는다. */
	@Test
	void reviewingAnotherRecordDoesNotRefreshMyOwnLastChange() {
		CurrentActor other = newUser();
		UUID document = document(deep, "예산 규정");
		version(document, 1, true);
		long first = record(other, KnowledgeTargetKind.FOLDER, document, deep, "REGISTERED", null, Map.of("version", 1));
		long mine = record(admin, KnowledgeTargetKind.FOLDER, document, deep, "AGENTS_CHANGED", null, null);
		long system = record(null, KnowledgeTargetKind.FOLDER, document, deep, "RAISED", null, null);
		for (long seq : List.of(first, mine, system)) age(seq, Duration.ofDays(400));

		service.review(tenant, admin, false, first).block();
		service.review(tenant, admin, false, system).block();
		service.review(tenant, auditor, false, first).block();

		assertThat(service.recheck(tenant, auditor, false).block().items()).extracting(KnowledgeAuditView.RecheckItem::seq).containsExactly(mine);
		service.review(tenant, auditor, false, mine).block();
		assertThat(service.recheck(tenant, auditor, false).block().items()).isEmpty();
	}

	/** 스킬도 서류철처럼 다시 본다. 쓰지 않는 스킬과 초안은 답변에 들어가지 않아 부르지 않는다. */
	@Test
	void onlySkillsInUseNeedRecheck() {
		for (String status : List.of("ACTIVE", "DISABLED", "DRAFT")) {
			UUID skill = skill(status);
			jdbc.update("update knw_skl set name = ?, status = ? where id = ?", status.toLowerCase(Locale.ROOT), status, skill);
			age(record(admin, KnowledgeTargetKind.SKILL, skill, deep, "CREATED", null, Map.of("version", 1)), Duration.ofDays(400));
		}

		assertThat(service.recheck(tenant, auditor, false).block().items()).extracting(KnowledgeAuditView.RecheckItem::kind,
				KnowledgeAuditView.RecheckItem::title, KnowledgeAuditView.RecheckItem::nodeId, KnowledgeAuditView.RecheckItem::review)
				.containsExactly(tuple("SKILL", "ACTIVE", deep, ReviewState.REVIEWABLE));
		service.review(tenant, auditor, false, 1).block();
		assertThat(service.recheck(tenant, auditor, false).block().items()).isEmpty();
	}

	/** 역할 설명이나 등급의 변경을 확인한 것은 글을 다시 읽은 것이 아니다. */
	@Test
	void reviewingARoleOrAGradeIsNotReadingTheTextAgain() {
		instructions.saveBlocking(tenantId, Agent.FIN, "재무", KnowledgeActor.user(admin.userId()), UUID.randomUUID(), 0);
		instructions.changeRoleBlocking(tenantId, Agent.FIN, "자금 검토", KnowledgeActor.user(admin.userId()), UUID.randomUUID());
		UUID document = document(deep, "예산 규정");
		version(document, 1, true);
		record(admin, KnowledgeTargetKind.FOLDER, document, deep, "REGISTERED", null, Map.of("version", 1));
		record(admin, KnowledgeTargetKind.GRADE, document, deep, "RAISED", null, KnowledgeGrade.recorded(KnowledgeGrade.DOCUMENT, Grade.SECRET, Grade.SECRET, 1));
		for (long seq = 1; seq <= 4; seq++) age(seq, Duration.ofDays(400));

		service.review(tenant, auditor, false, 2).block();
		service.review(tenant, auditor, false, 4).block();
		assertThat(service.recheck(tenant, auditor, false).block().items()).extracting(KnowledgeAuditView.RecheckItem::seq)
				.containsExactlyInAnyOrder(1L, 3L);

		service.review(tenant, auditor, false, 1).block();
		service.review(tenant, auditor, false, 3).block();
		assertThat(service.recheck(tenant, auditor, false).block().items()).isEmpty();
	}

	/** 감사자는 기억의 글을 볼 수 없다. 변경은 확인할 수 있지만 내용을 다시 본 것으로 치지 않는다. 이의 요청이 들어온 것도 다시 본 것이 아니다. */
	@Test
	void aMemoryIsRecheckedOnlyBySomeoneWhoCanReadIt() {
		UUID memory = memory(deep);
		used(memory, 2);
		long saved = record(admin, KnowledgeTargetKind.MEMORY, memory, deep, "CREATED", null, null);
		age(saved, Duration.ofDays(400));
		long objected = record(newUser(), KnowledgeTargetKind.MEMORY, memory, deep, "OBJECTED", null, null);
		CurrentActor other = newUser();

		KnowledgeAuditView.Recheck due = service.recheck(tenant, auditor, false).block();
		assertThat(due.items()).singleElement().satisfies(item -> {
			assertThat(item).extracting(KnowledgeAuditView.RecheckItem::seq, KnowledgeAuditView.RecheckItem::kind, KnowledgeAuditView.RecheckItem::title,
					KnowledgeAuditView.RecheckItem::nodeId, KnowledgeAuditView.RecheckItem::review)
					.containsExactly(saved, "MEMORY", null, deep, ReviewState.MANAGER);
			assertThat(item.memory()).extracting(KnowledgeAuditView.Memory::agents, KnowledgeAuditView.Memory::uses).containsExactly(List.of("common"), 2);
		});
		assertThat(new JsonMapper().writeValueAsString(due)).doesNotContain("품의");
		assertThat(service.recheck(tenant, admin, true).block().items()).extracting(KnowledgeAuditView.RecheckItem::review).containsExactly(ReviewState.OWN);

		for (long seq : List.of(saved, objected)) assertThat(service.review(tenant, auditor, false, seq).block().review()).isEqualTo(ReviewState.REVIEWED);
		service.review(tenant, other, true, objected).block();
		assertThat(service.recheck(tenant, other, true).block().items()).extracting(KnowledgeAuditView.RecheckItem::review)
				.containsExactly(ReviewState.REVIEWABLE);
		service.review(tenant, other, true, saved).block();
		assertThat(service.recheck(tenant, other, true).block().items()).isEmpty();

		jdbc.update("update knw_mem set status = 'CANCELLED' where id = ?", memory);
		for (long seq = 1; seq <= 6; seq++) age(seq, Duration.ofDays(400));
		assertThat(service.recheck(tenant, other, true).block().items()).as("쓰지 않는 기억").isEmpty();
	}

	@Test
	void theRecheckListCarriesEveryExpertOfAMemory() {
		UUID memory = memory(deep);
		jdbc.update("update knw_mem set agn = '{fin,law}' where id = ?", memory);
		age(record(admin, KnowledgeTargetKind.MEMORY, memory, deep, "CREATED", null, null), Duration.ofDays(400));

		assertThat(service.recheck(tenant, auditor, false).block().items()).singleElement()
				.satisfies(item -> assertThat(item.memory().agents()).containsExactly("fin", "law"));
	}

	/** 확인할 수 없는 줄은 줄지 않는다. 그것이 100자리를 다 채우면 확인할 수 있는 것이 끝내 나오지 않는다. */
	@Test
	void whatTheViewerCannotReviewDoesNotFillTheRecheckList() {
		for (int index = 0; index < 101; index++)
			record(admin, KnowledgeTargetKind.MEMORY, memory(deep), deep, "CREATED", null, null);
		tamper("update knw_adt set created_at = created_at - interval '500 days' where tnn_id = ?", tenantId);
		UUID document = document(deep, "예산 규정");
		version(document, 1, true);
		long folder = record(admin, KnowledgeTargetKind.FOLDER, document, deep, "REGISTERED", null, Map.of("version", 1));
		age(folder, Duration.ofDays(400));
		CurrentActor other = newUser();
		UUID theirs = document(deep, "출장 규정");
		version(theirs, 1, true);
		long later = record(other, KnowledgeTargetKind.FOLDER, theirs, deep, "REGISTERED", null, Map.of("version", 1));
		age(later, Duration.ofDays(390));

		KnowledgeAuditView.Recheck mine = service.recheck(tenant, auditor, false).block();
		assertThat(mine.total()).isEqualTo(103);
		assertThat(mine.items()).hasSize(100).extracting(KnowledgeAuditView.RecheckItem::review).startsWith(ReviewState.REVIEWABLE, ReviewState.REVIEWABLE,
				ReviewState.MANAGER);
		assertThat(mine.items()).extracting(KnowledgeAuditView.RecheckItem::seq).startsWith(folder, later);
		assertThat(service.recheck(tenant, admin, true).block().items()).as("자기가 바꾼 것도 뒤로").extracting(KnowledgeAuditView.RecheckItem::seq)
				.startsWith(later, 1L);
	}

	/** 감사자일 때 확인한 사람이 관리자가 되면 글을 보고 다시 확인할 수 있어야 한다. */
	@Test
	void anAuditorWhoBecomesAManagerCanStillRecheckAMemory() {
		UUID memory = memory(deep);
		long saved = record(admin, KnowledgeTargetKind.MEMORY, memory, deep, "CREATED", null, null);
		age(saved, Duration.ofDays(400));
		service.review(tenant, auditor, false, saved).block();

		service.review(tenant, auditor, true, saved).block();
		service.review(tenant, auditor, true, saved).block();

		assertThat(service.recheck(tenant, auditor, true).block().items()).isEmpty();
		assertThat(reviewCount()).isEqualTo(2);
	}

	@Test
	void deletedUnfinishedAndEmptyKnowledgeIsNotListedForRecheck() {
		UUID deleted = document(deep, "삭제됨");
		version(deleted, 1, true);
		UUID unfinished = document(deep, "처리 중");
		version(unfinished, 1, false);
		for (UUID document : List.of(deleted, unfinished))
			record(admin, KnowledgeTargetKind.FOLDER, document, deep, "REGISTERED", null, Map.of("version", 1));
		jdbc.update("update knw_doc set status = 'DELETED', deleted_at = now() where id = ?", deleted);
		instructions.saveBlocking(tenantId, Agent.LAW, "법무", KnowledgeActor.user(admin.userId()), UUID.randomUUID(), 0);
		instructions.saveBlocking(tenantId, Agent.LAW, "", KnowledgeActor.user(admin.userId()), UUID.randomUUID(), 1);
		instructions.importBlocking(newTenant(), Map.of("fin", "다른 회사"));
		instructions.saveBlocking(tenantId, Agent.FIN, "재무", KnowledgeActor.user(admin.userId()), UUID.randomUUID(), 0);
		for (long seq = 1; seq <= 5; seq++) age(seq, Duration.ofDays(400));

		assertThat(service.recheck(tenant, auditor, false).block().items()).extracting(KnowledgeAuditView.RecheckItem::kind,
				KnowledgeAuditView.RecheckItem::title).containsExactly(tuple("INSTRUCTION", "fin"));
	}

	/** 설치 파일에서 들여온 지침은 사람이 바꾼 적이 없다. 들여온 때부터 재고 누구나 확인할 수 있다. */
	@Test
	void anImportedInstructionIsCountedFromTheImport() {
		instructions.importBlocking(tenantId, Map.of("fin", "파일의 재무"));
		assertThat(service.recheck(tenant, admin, false).block().items()).isEmpty();
		age(1, Duration.ofDays(400));

		assertThat(service.recheck(tenant, admin, false).block().items()).extracting(KnowledgeAuditView.RecheckItem::seq,
				KnowledgeAuditView.RecheckItem::changedBy, KnowledgeAuditView.RecheckItem::source, KnowledgeAuditView.RecheckItem::review)
				.containsExactly(tuple(1L, null, "IMPORT", ReviewState.REVIEWABLE));
	}

	/** 역할 설명은 지침 글이 아니다. 먼저 바꿔 둔 사람과 때가 뒤에 들여온 지침의 것으로 보이면 안 된다. */
	@Test
	void changingOnlyTheRoleIsNotAChangeOfTheInstruction() {
		instructions.changeRoleBlocking(tenantId, Agent.FIN, "자금 검토", KnowledgeActor.user(admin.userId()), UUID.randomUUID());
		age(1, Duration.ofDays(800));
		instructions.importBlocking(tenantId, Map.of("fin", "파일의 재무"));
		assertThat(service.recheck(tenant, admin, false).block().items()).as("막 들여온 것").isEmpty();
		age(2, Duration.ofDays(400));
		instructions.changeRoleBlocking(tenantId, Agent.FIN, "자금과 회계", KnowledgeActor.user(admin.userId()), UUID.randomUUID());

		assertThat(service.recheck(tenant, admin, false).block().items()).extracting(KnowledgeAuditView.RecheckItem::seq,
				KnowledgeAuditView.RecheckItem::source, KnowledgeAuditView.RecheckItem::review)
				.containsExactly(tuple(2L, "IMPORT", ReviewState.REVIEWABLE));
	}

	// ------------------------------------------------------------------ 내용

	@Test
	void anInstructionShowsTheTextBeforeAfterAndNow() {
		KnowledgeActor person = KnowledgeActor.user(admin.userId());
		instructions.saveBlocking(tenantId, Agent.FIN, "처음", person, UUID.randomUUID(), 0);
		instructions.saveBlocking(tenantId, Agent.FIN, "둘째", person, UUID.randomUUID(), 1);
		instructions.saveBlocking(tenantId, Agent.FIN, "셋째", person, UUID.randomUUID(), 2);
		instructions.changeRoleBlocking(tenantId, Agent.FIN, "자금 검토", person, UUID.randomUUID());

		assertThat(service.content(tenant, auditor, 2).block().versions()).extracting(KnowledgeAuditView.Version::text,
				KnowledgeAuditView.Version::before, KnowledgeAuditView.Version::after, KnowledgeAuditView.Version::current)
				.containsExactly(tuple("처음", true, false, false), tuple("둘째", false, true, false), tuple("셋째", false, false, true));
		assertThat(service.content(tenant, auditor, 4).block().versions()).extracting(KnowledgeAuditView.Version::text).containsExactly("셋째");
	}

	/** 방의 초안은 방의 대화에서 나온 글이라, 관리자가 승인한 글부터 보인다. 승인한 뒤에도 고치기 전의 초안은 보이지 않는다. */
	@Test
	void aSkillFromARoomShowsOnlyWhatWasApproved() {
		UUID skill = skill("품의 확인");
		new TransactionTemplate(manager).executeWithoutResult(tx -> {
			jdbc.update("update knw_skl set status = 'DRAFT', src_thr_id = ? where id = ?", UUID.randomUUID(), skill);
			jdbc.update("update knw_skl_ver set content = '방에서 나온 글' where skl_id = ?", skill);
		});
		long moved = record(admin, KnowledgeTargetKind.SKILL, skill, deep, "NODE_MOVED", null, null);
		assertThat(service.content(tenant, auditor, moved).block().versions()).isEmpty();

		jdbc.update("insert into knw_skl_ver(skl_id, ver, lbl, dsc, content, user_id) values (?, 2, '품의 확인', '설명', '승인한 글', ?)", skill,
				admin.userId());
		jdbc.update("update knw_skl set status = 'ACTIVE', cur_ver = 2 where id = ?", skill);
		long approved = record(admin, KnowledgeTargetKind.SKILL, skill, deep, "APPROVED", Map.of("version", 1), Map.of("version", 2));
		for (long seq : List.of(moved, approved))
			assertThat(service.content(tenant, auditor, seq).block().versions()).extracting(KnowledgeAuditView.Version::text)
					.containsExactly("품의 확인\n설명\n\n승인한 글");
	}

	/** 등급을 바꾼 뒤 새 버전이 올라와도, 감사자가 확인할 것은 그때의 파일이다. */
	@Test
	void theGradeOfADocumentShowsTheVersionItWasSetOn() {
		UUID document = document(deep, "급여 기준");
		version(document, 1, true);
		long old = record(admin, KnowledgeTargetKind.GRADE, document, deep, "RAISED", KnowledgeGrade.recorded(KnowledgeGrade.DOCUMENT, Grade.NORMAL, Grade.NORMAL, null),
				KnowledgeGrade.recorded(KnowledgeGrade.DOCUMENT, Grade.SECRET, Grade.SECRET, null));
		long graded = record(admin, KnowledgeTargetKind.GRADE, document, deep, "LOWERED", KnowledgeGrade.recorded(KnowledgeGrade.DOCUMENT, Grade.SECRET, Grade.SECRET, 1),
				KnowledgeGrade.recorded(KnowledgeGrade.DOCUMENT, Grade.NORMAL, Grade.NORMAL, 1));
		assertThat(shown(graded)).containsExactly(tuple(1, false, false, true, true));

		version(document, 2, true);
		assertThat(shown(graded)).containsExactly(tuple(1, false, false, true, false), tuple(2, false, false, false, true));
		assertThat(shown(old)).as("버전을 남기지 않은 기록").containsExactly(tuple(2, false, false, false, true));
	}

	private List<Tuple> shown(long seq) {
		return service.content(tenant, auditor, seq).block().versions().stream()
				.map(each -> tuple(each.version(), each.before(), each.after(), each.graded(), each.current())).toList();
	}

	@Test
	void openingContentIsLoggedButListingIsNot() {
		UUID document = document(deep, "비밀 제목");
		UUID version = version(document, 1, true);
		long seq = record(admin, KnowledgeTargetKind.FOLDER, document, deep, "REGISTERED", null, Map.of("version", 1));
		byte[] bytes = "규정 본문".getBytes(StandardCharsets.UTF_8);
		when(storage.readKnowledge(eq(tenantId), eq(document), eq(version), any(), eq(20 * 1024 * 1024))).thenReturn(bytes);
		jdbc.update("update knw_doc_ver set content_hash = ? where id = ?", ThreadDocumentService.digest(bytes), version);

		changes(filter());
		service.recheck(tenant, auditor, false).block();
		assertThat(logs.list).isEmpty();

		assertThat(service.content(tenant, auditor, seq).block().versions()).singleElement().satisfies(shown -> {
			assertThat(shown.file()).isEqualTo(new KnowledgeAuditView.File(version, "규정.txt", 10));
			assertThat(shown.after() && shown.current()).isTrue();
		});
		ThreadDocumentService.Original original = service.original(tenant, auditor, seq, version).block();
		assertThat(original.bytes()).isEqualTo(bytes);
		assertThat(original.fileName()).isEqualTo("규정.txt");
		assertThat(logs.list).hasSize(2).allSatisfy(event -> assertThat(event.getFormattedMessage())
				.contains(auditor.userId().toString(), tenantId.toString(), "seq=" + seq, document.toString()).doesNotContain("비밀 제목", "규정.txt"));
	}

	@Test
	void aDeletedDocumentHasNoContentEvenWhenItDisappearsWhileReading() {
		UUID document = document(deep, "예산 규정");
		UUID version = version(document, 1, true);
		long seq = record(admin, KnowledgeTargetKind.FOLDER, document, deep, "REGISTERED", null, Map.of("version", 1));
		byte[] bytes = "규정 본문".getBytes(StandardCharsets.UTF_8);
		jdbc.update("update knw_doc_ver set content_hash = ? where id = ?", ThreadDocumentService.digest(bytes), version);
		when(storage.readKnowledge(any(), any(), any(), any(), anyInt())).thenAnswer(call -> {
			jdbc.update("update knw_doc set status = 'DELETED', deleted_at = now() where id = ?", document);
			return bytes;
		});

		assertStatus(HttpStatus.NOT_FOUND, () -> service.original(tenant, auditor, seq, version).block());
		assertThat(logs.list).isEmpty();
		assertThat(service.content(tenant, auditor, seq).block()).isEqualTo(new KnowledgeAuditView.Content(true, List.of()));
		assertThat(changes(filter()).items()).extracting(Change::title).as("제목은 남는다").containsExactly("예산 규정");
	}

	/** 방 문서는 방 참여자만 볼 수 있다. 등급 변경은 보여도 문서는 열리지 않는다. */
	@Test
	void roomDocumentsAreNeverOpened() {
		long seq = record(admin, KnowledgeTargetKind.GRADE, UUID.randomUUID(), deep, "LOWERED", null, null);
		assertStatus(HttpStatus.NOT_FOUND, () -> service.content(tenant, auditor, seq).block());
		assertStatus(HttpStatus.NOT_FOUND, () -> service.original(tenant, auditor, seq, UUID.randomUUID()).block());
	}

	// ------------------------------------------------------------------ 거르기의 선택지

	@Test
	void theChoicesIncludeClosedNodesAndEveryoneWhoLeftARecord() {
		knownAs(admin, "황정민 대리");
		record(admin, deep, "NODE_MOVED");
		record(null, deep, "RAISED");
		jdbc.update("update wrk_node set status = 'INACTIVE', inactive_at = now() where id = ?", deep);

		KnowledgeAuditView.Options options = service.options(tenant).block();
		assertThat(options.nodes()).containsExactly(new KnowledgeAuditView.Node(common, null, "공통", true),
				new KnowledgeAuditView.Node(top, null, "경영본부", true), new KnowledgeAuditView.Node(deep, top, "재무팀", false));
		assertThat(options.people()).containsExactly(new KnowledgeAuditView.Person(admin.userId(), "황정민 대리"));
		assertThat(options.gradeNames()).hasSize(3);
	}

	// ------------------------------------------------------------------ 무결성 검사

	@Test
	void aBrokenChainIsReportedAfterTheCheck() {
		record(admin, deep, "NODE_MOVED");
		record(admin, deep, "NODE_MOVED");
		assertThat(service.verification(tenant).block()).isEqualTo(new KnowledgeAuditView.Verification(false, null, 0, 0, List.of()));
		tamper("update knw_adt set rsn = '바꾼 이유' where tnn_id = ? and seq = 1", tenantId);

		service.verify(tenant).block();

		KnowledgeAuditView.Verification done = finished();
		assertThat(done.breakCount()).isEqualTo(1);
		assertThat(done.lastSeq()).isEqualTo(2);
		assertThat(done.breaks()).containsExactly(new KnowledgeAuditView.Break(1, "RECORD_CHANGED"));
	}

	@Test
	void aRunningCheckIsNotStartedAgainAndAFailedOneCanBeRetried() throws Exception {
		record(admin, deep, "NODE_MOVED");
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		List<UUID> asked = Collections.synchronizedList(new ArrayList<>());
		verifier = new KnowledgeAuditVerifier(jdbc, new JsonMapper()) {
			@Override
			public Report verify(UUID id) {
				if (!id.equals(tenantId)) return null;
				asked.add(id);
				started.countDown();
				try {
					release.await(20, TimeUnit.SECONDS);
				} catch (InterruptedException stopped) {
					throw new IllegalStateException(stopped);
				}
				if (asked.size() == 1) throw new IllegalStateException("DB 장애");
				return super.verify(id);
			}
		};
		service = service(writer, verifier);

		assertThat(service.verify(tenant).block().running()).isTrue();
		assertThat(started.await(20, TimeUnit.SECONDS)).isTrue();
		assertThat(service.verify(tenant).block().running()).isTrue();
		verifier.verifyAll();
		assertThat(asked).as("단추를 또 누르거나 주기 검사가 돌아도").hasSize(1);
		release.countDown();
		assertThat(finished().checkedAt()).as("실패한 검사는 결과를 남기지 않는다").isNull();

		service.verify(tenant).block();
		assertThat(finished().checkedAt()).isNotNull();
	}

	// ------------------------------------------------------------------ 도우미

	private KnowledgeAuditService service(KnowledgeAuditWriter writer, KnowledgeAuditVerifier verifier) {
		KnowledgeSources sources = new KnowledgeSources(jdbc, storage, DataSize.ofMegabytes(20));
		GradeProperties grades = new GradeProperties("", "", null, null);
		JsonMapper json = new JsonMapper();
		KnowledgeRevertService reverts = new KnowledgeRevertService(jdbc, json, instructions,
				new KnowledgeDocumentService(jdbc, manager, writer, sources, json, grades, DataSize.ofMegabytes(10)),
				new KnowledgeSkillService(jdbc, manager, writer, new SkillDefinitions(6000), json, grades, mock(ThreadOutputService.class), 6000), mock(ThreadMemoryService.class));
		return new KnowledgeAuditService(jdbc, manager, writer, verifier, sources, reverts, new AdminNames(displayNames, users), grades, json, 10, Duration.ofMinutes(10), 3, Duration.ofDays(365));
	}

	/** 확정 기억. */
	private UUID memory(UUID node) {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into knw_mem(id, tnn_id, wrk_node_id, agn, fact, salt, status, thr_id, msg_id, ans_msg_id, user_id, apv_user_id, apv_at)"
				+ " values (?, ?, ?, '{common}', '품의 기준은 오백만 원', 'salt', 'CONFIRMED', ?, ?, ?, ?, ?, now())", id, tenantId, node,
				UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), admin.userId(), admin.userId());
		return id;
	}

	private void used(UUID memory, int answers) {
		for (int index = 0; index < answers; index++) jdbc.update("insert into knw_mem_use(mem_id, msg_id) values (?, ?)", memory, UUID.randomUUID());
	}

	private static KnowledgeAuditService.Filter filter() {
		return new KnowledgeAuditService.Filter(false, null, null, null, null, null, false, null);
	}

	private KnowledgeAuditView.Changes changes(KnowledgeAuditService.Filter filter) {
		return service.changes(tenant, admin, filter).block();
	}

	private KnowledgeAuditView.Changes attention() {
		return changes(new KnowledgeAuditService.Filter(true, null, null, null, null, null, false, null));
	}

	private static List<Long> seqs(KnowledgeAuditView.Changes changes) {
		return changes.items().stream().map(Change::seq).toList();
	}

	private long reviewCount() {
		return jdbc.queryForObject("select count(*) from knw_adt where tnn_id = ? and evt_kind = 'REVIEWED'", Long.class, tenantId);
	}

	private KnowledgeAuditView.Verification finished() {
		Instant limit = Instant.now().plusSeconds(20);
		while (Instant.now().isBefore(limit)) {
			KnowledgeAuditView.Verification state = service.verification(tenant).block();
			if (!state.running()) return state;
		}
		throw new AssertionError("검사가 끝나지 않는다");
	}

	/** 함께 시작한 여러 요청. 성공이면 null, 실패면 그 예외다. */
	private static List<CompletableFuture<Throwable>> together(int count, Runnable work) {
		CountDownLatch ready = new CountDownLatch(count);
		List<CompletableFuture<Throwable>> results = new ArrayList<>();
		for (int index = 0; index < count; index++) {
			CompletableFuture<Throwable> result = new CompletableFuture<>();
			results.add(result);
			new Thread(() -> {
				try {
					ready.countDown();
					ready.await();
					work.run();
					result.complete(null);
				} catch (Throwable failure) {
					result.complete(failure);
				}
			}).start();
		}
		return results;
	}

	private long record(CurrentActor actor, UUID node, String action) {
		return record(actor, KnowledgeTargetKind.FOLDER, UUID.randomUUID(), node, action, null, null);
	}

	private long record(CurrentActor actor, KnowledgeTargetKind kind, UUID target, UUID node, String action, Map<String, Object> before,
			Map<String, Object> after) {
		return record(actor, kind, target, node, action, null, before, after);
	}

	private long record(CurrentActor actor, KnowledgeTargetKind kind, UUID target, UUID node, String action, String reason,
			Map<String, Object> before, Map<String, Object> after) {
		KnowledgeActor by = actor == null ? KnowledgeActor.system(KnowledgeActor.Source.ETL) : KnowledgeActor.user(actor.userId());
		return new TransactionTemplate(manager).execute(tx -> writer.record(
				new KnowledgeRequest(tenantId, UUID.randomUUID(), by, kind, target, action, reason, null),
				new KnowledgeChange(target, node, before, after, null, null))).seq();
	}

	/** 기록의 시각을 옮긴다. 사슬은 어긋나므로 검사를 보는 테스트에서는 쓰지 않는다. */
	private void age(long seq, Duration age) {
		tamper("update knw_adt set created_at = created_at - ? * interval '1 second' where tnn_id = ? and seq = ?", age.toSeconds(), tenantId, seq);
	}

	private static void tamper(String sql, Object... values) {
		new TransactionTemplate(manager).executeWithoutResult(tx -> {
			jdbc.execute("alter table knw_adt disable trigger trg_knw_adt_append_only");
			assertThat(jdbc.update(sql, values)).isPositive();
			jdbc.execute("alter table knw_adt enable always trigger trg_knw_adt_append_only");
		});
	}

	private void knownAs(CurrentActor person, String name) {
		AppUser user = mock(AppUser.class);
		when(user.getId()).thenReturn(person.userId());
		when(user.getKeycloakSubj()).thenReturn(person.subject());
		when(users.findAllById(any())).thenReturn(List.of(user));
		when(displayNames.displayName(person.subject())).thenReturn(Mono.just(Optional.of(name)));
	}

	private UUID document(UUID node, String title) {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into knw_doc(id, tnn_id, wrk_node_id, title, agn, user_id) values (?, ?, ?, ?, '{fin}', ?)", id, tenantId, node,
				title, admin.userId());
		return id;
	}

	private UUID skill(String label) {
		UUID id = UUID.randomUUID();
		new TransactionTemplate(manager).executeWithoutResult(tx -> {
			jdbc.update("insert into knw_skl(id, tnn_id, wrk_node_id, name, agn, cur_ver) values (?, ?, ?, 'weekly', '{common}', 1)", id,
					tenantId, deep);
			jdbc.update("insert into knw_skl_ver(skl_id, ver, lbl, dsc, content, user_id) values (?, 1, ?, '설명', '본문', ?)", id, label,
					admin.userId());
		});
		return id;
	}

	private UUID version(UUID document, int seq, boolean current) {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into knw_doc_ver(id, doc_id, ver_seq, file_name, file_size, content_hash, status, user_id)"
				+ " values (?, ?, ?, '규정.txt', 10, ?, ?, ?)", id, document, seq, "0".repeat(64), current ? "READY" : "PROCESSING", admin.userId());
		if (current) jdbc.update("update knw_doc set cur_ver_id = ? where id = ?", id, document);
		return id;
	}

	private static UUID newTenant() {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into tnn(id, tnn_key, name) values (?, ?, '회사')", id, "t-" + id);
		return id;
	}

	private static CurrentActor newUser() {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into app_user (id, keycloak_subj) values (?, ?)", id, "kc-" + id);
		return new CurrentActor(id, "kc-" + id, "이름");
	}

	private static void assertStatus(HttpStatus status, Runnable work) {
		assertThatThrownBy(work::run).isInstanceOfSatisfying(ResponseStatusException.class,
				refused -> assertThat(refused.getStatusCode()).isEqualTo(status));
	}

	private UUID node(UUID parent, String kind, String name) {
		UUID id = UUID.randomUUID();
		String key = switch (kind) {
			case "ROOT", "COMMON" -> kind.toLowerCase(Locale.ROOT);
			default -> "n-" + id;
		};
		jdbc.update("""
				insert into wrk_node (id, tnn_id, prn_id, node_key, kind, name, path)
				values (?, ?, ?::uuid, ?, ?, ?, coalesce((select path from wrk_node where id = ?::uuid), '{}') || ?)""",
				id, tenantId, parent, key, kind, name, parent, id);
		return id;
	}
}
