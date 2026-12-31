package com.onggijonggi.api.chat;

import static com.onggijonggi.api.chat.MeetingLines.Kind.DECIDED;
import static com.onggijonggi.api.chat.MeetingLines.Kind.OPEN;
import static com.onggijonggi.api.chat.MeetingLines.Kind.TODO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.authz.DirectManageAuthorizer;
import com.onggijonggi.api.authz.WorkspaceAuthorizer;
import com.onggijonggi.api.chat.MeetingLines.DraftLine;
import com.onggijonggi.api.chat.MeetingLines.Kind;
import com.onggijonggi.api.chat.MeetingLines.Rejected;
import com.onggijonggi.api.chat.MeetingLines.Relation;
import com.onggijonggi.api.chat.MeetingLines.Text;
import com.onggijonggi.api.chat.MeetingService.LineRequest;
import com.onggijonggi.api.chat.MeetingService.SaveRequest;
import com.onggijonggi.api.chat.MeetingService.SendRequest;
import com.onggijonggi.api.chat.MeetingView.MemoryState;
import com.onggijonggi.api.rag.MemorySearcher;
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
import com.onggijonggi.common.chat.domain.ThrMbrStatus;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import com.onggijonggi.common.chat.persistence.ThrRepository;
import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.knowledge.KnowledgeRequestConflictException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : MeetingPostgresTest.java
 * Description : 회의 기록(#619)을 최신 스키마(PostgreSQL 16)에서 확인한다 — 누가 쓸 수 있는지, 초안을 남기고 고치고 지우기, 다시 만든 회의록을 견주어
 *               남기기, 초안 만들기, 등급, 기억으로 보내기, 겹친 요청. 모델은 흉내 내고, 초안을 만드는 것을 보지 않는 테스트는 초안을 바로 적어 둔다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
@Testcontainers(disabledWithoutDocker = true)
class MeetingPostgresTest {

	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("meetings").withUsername("test").withPassword("test");

	@DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
		registry.add("spring.flyway.enabled", () -> "true");
		registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
	}

	/** seq 1이 이날 아침이다. 번호가 하나 늘 때마다 1분씩 지난다. */
	private static final Instant MORNING = Instant.parse("2026-12-22T01:00:00Z");

	@Autowired MeetingService service;
	@Autowired ThreadMemoryService memories;
	@Autowired KnowledgeMemoryService reads;
	@Autowired KnowledgeRevertService reverts;
	@Autowired ThreadMessageQueryService history;
	@Autowired TenantRepository tenants;
	@Autowired WorkspaceNodeRepository nodes;
	@Autowired ThrRepository rooms;
	@Autowired ThrMbrRepository members;
	@Autowired MeetingDrafter drafter;
	@Autowired MsgRepository messages;
	@Autowired ThreadConversationReader reader;
	@Autowired DocumentGrades grades;
	@Autowired CurrentTimeTool time;
	@Autowired JdbcTemplate jdbc;
	@Value("${app.thread.ai.model:${spring.ai.openai.chat.options.model}}") String defaultModel;
	/** 회의록 답변에 적어 둘 모델. */
	private String answering;
	@Autowired ObjectMapper json;
	@MockitoBean DirectManageAuthorizer manage;
	@MockitoBean WorkspaceAuthorizer view;
	@MockitoBean MeetingDraftModel model;
	@MockitoBean MemorySearcher searcher;

	private final ExecutorService threads = Executors.newFixedThreadPool(4);
	private UUID tenant;
	private UUID team;
	private UUID room;
	private CurrentActor manager;
	private CurrentActor member;
	private UUID answer;

	@BeforeEach void setUp() {
		reset(manage, view, model, searcher);
		when(searcher.configured()).thenReturn(true);
		when(searcher.model()).thenReturn("model");
		// 다른 테스트가 남긴 것까지 이어 만들지 않게 한다.
		jdbc.update("delete from thr_mtn where status = 'DRAFTING'");
		when(view.canViewBlocking(anyString(), any())).thenReturn(true);
		tenant = tenants.saveAndFlush(new Tenant("t-" + UUID.randomUUID(), "회사", TenantStatus.ACTIVE)).getId();
		WorkspaceNode root = nodes.saveAndFlush(WorkspaceNode.root(tenant, "회사"));
		team = nodes.saveAndFlush(WorkspaceNode.child(tenant, root.getId(), root.getPath(), "n-" + UUID.randomUUID(), WorkspaceNodeKind.ORG, "재무팀",
				WorkspaceNodeStatus.ACTIVE)).getId();
		manager = actor();
		member = actor();
		when(manage.hasDirectManage(eq(manager.subject()), any())).thenReturn(true);
		room = room();
		answer = minutes(1, 23);
	}

	@AfterEach void tearDown() {
		threads.shutdownNow();
	}

	// ------------------------------------------------------------------ 누가

	@Test void onlyParticipantsStartReadAndSave() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "A사로 한다", 3));
		CurrentActor outsider = actor();
		for (Runnable call : calls(outsider, saved)) status(HttpStatus.NOT_FOUND, call);
		when(view.canViewBlocking(anyString(), any())).thenReturn(false);
		for (Runnable call : calls(member, saved)) status(HttpStatus.NOT_FOUND, call);
	}

	@Test void whoLeftCanNoLongerRead() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "A사로 한다", 3));
		jdbc.update("update thr_mbr set status = 'LEFT', ended_at = now(), end_rsn = 'LEFT' where thr_id = ? and user_id = ?", room, member.userId());
		for (Runnable call : calls(member, saved)) status(HttpStatus.NOT_FOUND, call);
	}

	@Test void aDirectChatHasNoMeetings() {
		Thr direct = Thr.direct(member.userId(), member.userId(), "혼자");
		direct.placeIn(tenant, team);
		rooms.saveAndFlush(direct);
		members.saveAndFlush(new ThrMbr(direct.getId(), member.userId(), ThrMbrRole.OWNER, member.userId()));
		room = direct.getId();
		UUID alone = minutes(1, 5);
		status(HttpStatus.NOT_FOUND, () -> service.start(room, alone, member));
		status(HttpStatus.NOT_FOUND, () -> service.list(room, member));
	}

	@Test void anAnswerOfAnotherRoomIsRefused() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "A사로 한다", 3));
		UUID other = room();
		status(HttpStatus.NOT_FOUND, () -> service.start(other, answer, member));
		status(HttpStatus.NOT_FOUND, () -> service.get(other, saved.id(), member));
		status(HttpStatus.NOT_FOUND, () -> service.save(other, saved.id(), member, edit(saved, written(TODO, "할 일"))));
		status(HttpStatus.NOT_FOUND, () -> service.delete(other, saved.id(), manager, saved.version()));
		assertThat(service.list(other, member)).isEmpty();
	}

	@Test void onlyTheSaverOrAManagerDeletes() {
		CurrentActor other = join(actor());
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "A사로 한다", 3));
		assertThat(service.get(room, saved.id(), other).deletable()).isFalse();
		assertThat(saved.deletable()).isTrue();
		assertThat(service.get(room, saved.id(), manager).deletable()).isTrue();
		status(HttpStatus.FORBIDDEN, () -> service.delete(room, saved.id(), other, saved.version()));
		conflict(() -> service.delete(room, saved.id(), manager, saved.version() - 1));

		service.delete(room, saved.id(), manager, saved.version());

		MeetingView deleted = service.get(room, saved.id(), other);
		assertThat(deleted).extracting(MeetingView::status, MeetingView::savedBy, MeetingView::deletedBy, MeetingView::deletable)
				.containsExactly("DELETED", member.subject(), manager.subject(), false);
		assertThat(deleted.lines()).isEmpty();
		assertThat(jdbc.queryForMap("select tpc, content, rsn, opt_json, own from thr_mtn_item where mtn_id = ?", saved.id()).values()).containsOnlyNulls();
		assertThat(service.list(room, other)).extracting(MeetingView::id).containsExactly(saved.id());
		conflict(() -> service.delete(room, saved.id(), manager, deleted.version()));
		assertThat(service.start(room, answer, other).id()).as("지운 뒤에는 새로 만든다").isNotEqualTo(saved.id());
		MeetingView mine = keep(member, minutes(1, 5), written(TODO, "할 일"));
		service.delete(room, mine.id(), member, mine.version());
	}

	@Test void aLockedRoomIsReadOnly() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "A사로 한다", 3));
		UUID failed = start(member, minutes(1, 5)).id();
		failed(failed);
		jdbc.update("update thr set status = 'LOCKED', locked_at = now() where id = ?", room);
		refused("MEETING_ROOM_CLOSED", () -> service.start(room, answer, member));
		refused("MEETING_ROOM_CLOSED", () -> service.retry(room, failed, member));
		refused("MEETING_ROOM_CLOSED", () -> service.save(room, saved.id(), member, edit(saved, written(TODO, "할 일"))));
		refused("MEETING_ROOM_CLOSED", () -> service.delete(room, saved.id(), member, saved.version()));
		assertThat(service.get(room, saved.id(), member).lines()).hasSize(1);
		assertThat(service.get(room, saved.id(), member).deletable()).isFalse();
		assertThat(service.list(room, member)).hasSize(1);
	}

	// ------------------------------------------------------------------ 초안 시작

	@Test void startingRemembersWhatTheMinutesRead() {
		MeetingView started = start(member, answer);
		assertThat(started).extracting(MeetingView::status, MeetingView::version, MeetingView::basis, MeetingView::progress, MeetingView::grade)
				.containsExactly("DRAFTING", 0, 0, new MeetingView.Progress(0, 0), "NORMAL");
		assertThat(started.range()).isEqualTo(new MeetingView.Range(at(1), at(23), 23, null));
		assertThat(started.savedBy()).isNull();
		assertThat(jdbc.queryForObject("select seq_json::text from thr_mtn where id = ?", String.class, started.id())).as("부탁한 메시지는 뺀다").isEqualTo("[[1, 23]]");
		assertThat(start(manager, answer).id()).isEqualTo(started.id());
	}

	@Test void onlyFinishedMinutesCanStart() {
		UUID plain = message(50, "AGENT", null, "COMPLETE", "답", null, null, null);
		UUID pending = message(51, "AGENT", null, "PENDING", "", null, null, null);
		UUID person = say(52, "그냥 말");
		refused("MEETING_NOT_MINUTES", () -> start(member, plain));
		refused("MEETING_ANSWER_PENDING", () -> start(member, pending));
		status(HttpStatus.NOT_FOUND, () -> start(member, person));
		UUID empty = message(60, "AGENT", say(59, "@SOL 회의록"), "COMPLETE", "회의록", "[[55,58]]", null, null);
		refused("MEETING_NOT_MINUTES", () -> start(member, empty));
	}

	@Test void twoPressesMakeOneDraft() throws Exception {
		List<Object> results = together(() -> start(member, answer), () -> start(manager, answer));
		assertThat(results).extracting(result -> ((MeetingView) result).id()).hasSize(2).containsOnly(((MeetingView) results.get(0)).id());
		assertThat(jdbc.queryForObject("select count(*) from thr_mtn where thr_id = ?", Integer.class, room)).isEqualTo(1);
	}

	@Test void retryingAFailedDraftStartsAgain() {
		UUID id = start(member, answer).id();
		conflict(() -> service.retry(room, id, member));
		failed(id);
		MeetingView again = service.retry(room, id, member);
		assertThat(again).extracting(MeetingView::status, MeetingView::version, MeetingView::progress)
				.containsExactly("DRAFTING", 2, new MeetingView.Progress(0, 0));
		conflict(() -> service.save(room, id, member, new SaveRequest(2, 0, List.of(written(TODO, "할 일")), null)));
	}

	@Test void writingByHandAfterAFailedDraftSaves() {
		UUID id = start(member, answer).id();
		failed(id);
		invalid(() -> service.save(room, id, member, new SaveRequest(1, 0, List.of(pick("d1", DECIDED, "앞 조각의 줄")), null)));
		MeetingView saved = service.save(room, id, member, new SaveRequest(1, 0, List.of(written(DECIDED, "A사로 한다")), null));
		assertThat(saved.status()).isEqualTo("SAVED");
		assertThat(saved.lines()).hasSize(1).first().satisfies(line -> {
			assertThat(line.written()).isTrue();
			assertThat(line.date()).as("직접 쓴 줄은 회의 날").isEqualTo(LocalDate.of(2026, 12, 22));
		});
	}

	// ------------------------------------------------------------------ 남기기

	@Test void aDraftIsKeptAsThePersonConfirmedIt() {
		UUID id = drafted(answer, line("d1", DECIDED, "A사로 한다", 3, 4), line("d2", OPEN, "기간", 8));
		MeetingView draft = service.get(room, id, member);
		assertThat(draft.draft()).extracting(MeetingView.Draft::match).containsExactly("NEW", "NEW");
		assertThat(draft.lines()).isEmpty();

		MeetingView saved = service.save(room, id, member, new SaveRequest(draft.version(), draft.basis(), List.of(
				new LineRequest(null, null, "d1", null, null, " ERP  교체 ", "DECIDED", "B사로\n한다", " ", List.of(new Rejected("A사", "비싸다")), "2027-01-01",
						"무시할 담당", "2027-02-01", List.of("law", "fin")),
				new LineRequest(null, null, null, null, null, "회식", "TODO", "장소 알아보기", null, null, "2027-01-01", "이도윤 과장", "2027-01-08", List.of())), List.of()));

		assertThat(saved).extracting(MeetingView::status, MeetingView::version, MeetingView::basis, MeetingView::savedBy, MeetingView::updatedBy)
				.containsExactly("SAVED", 2, 2, member.subject(), null);
		assertThat(saved.draft()).isEmpty();
		assertThat(saved.lines()).extracting(MeetingView.Line::line).containsExactly(
				new Text("ERP 교체", DECIDED, "B사로 한다", null, List.of(new Rejected("A사", "비싸다")), LocalDate.of(2027, 1, 1), null, null, List.of("fin", "law")),
				new Text("회식", TODO, "장소 알아보기", null, List.of(), null, "이도윤 과장", LocalDate.of(2027, 1, 8), List.of()));
		assertThat(saved.lines()).extracting(MeetingView.Line::written).containsExactly(false, true);
		assertThat(jdbc.queryForList("select msg_seq::text from thr_mtn_item where mtn_id = ? order by item_seq", String.class, id)).containsExactly("{3,4}", "{}");
	}

	@Test void linesThatCannotBeKeptAreRefused() {
		UUID id = drafted(answer, line("d1", DECIDED, "A사로 한다", 3));
		LineRequest good = pick("d1", DECIDED, "A사로 한다");
		for (LineRequest bad : Arrays.asList(null, pick("d9", DECIDED, "모르는 줄"), pick("d1", DECIDED, " "), pick("d1", DECIDED, "가".repeat(301)),
				pick("d1", DECIDED, "가\u0000"), request("d1", "안건", "MAYBE", "글", null, null, List.of()), request("d1", "안건", null, "글", null, null, List.of()),
				request("d1", null, "DECIDED", "글", null, null, List.of()), request("d1", "가".repeat(61), "DECIDED", "글", null, null, List.of()),
				request("d1", "안건", "DECIDED", "글", null, null, null), request("d1", "안건", "DECIDED", "글", null, null, List.of("common")),
				request("d1", "안건", "DECIDED", "글", null, null, Arrays.asList("fin", null)), request("d1", "안건", "DECIDED", "글", "내일", null, List.of()),
				request("d1", "안건", "TODO", "글", null, "2027-02-30", List.of()),
				new LineRequest(null, null, "d1", null, null, "안건", "DECIDED", "글", null, Arrays.asList((Rejected) null), null, null, null, List.of()),
				new LineRequest(UUID.randomUUID(), null, null, null, null, "안건", "DECIDED", "글", null, null, null, null, null, List.of())))
			invalid(() -> service.save(room, id, member, new SaveRequest(1, 0, Arrays.asList(bad), null)));
		invalid(() -> service.save(room, id, member, new SaveRequest(1, 0, List.of(good, good), null)));
		invalid(() -> service.save(room, id, member, new SaveRequest(1, 0, null, null)));
		invalid(() -> service.save(room, id, member, new SaveRequest(1, null, List.of(good), null)));
		invalid(() -> service.save(room, id, member, new SaveRequest(null, 0, List.of(good), null)));
		assertThat(service.save(room, id, member, new SaveRequest(1, 0, List.of(good), null)).lines()).hasSize(1);
	}

	@Test void savingTheSameMinutesAgainAddsNothing() {
		MeetingView first = keep(member, answer, line("d1", DECIDED, "A사로 한다", 3, 4), line("d2", OPEN, "기간", 8));
		UUID again = drafted(minutes(1, 23), line("d1", DECIDED, "A사로 바꾼다", 3), line("d2", OPEN, "기간", 8));
		MeetingView draft = service.get(room, again, member);
		assertThat(draft.draft()).extracting(MeetingView.Draft::match).containsOnly("SAME");
		assertThat(draft.draft()).extracting(MeetingView.Draft::changed).containsExactly(true, false);
		assertThat(draft.draft()).extracting(line -> line.saved().lineId()).isEqualTo(first.lines().stream().map(MeetingView.Line::id).toList());
		invalid(() -> service.save(room, again, member, new SaveRequest(1, draft.basis(), List.of(pick("d1", DECIDED, "A사로 바꾼다")), null)));
		invalid(() -> service.save(room, again, member, new SaveRequest(1, draft.basis(), null, List.of(swap(first.lines().get(1).id(), "d1", "A사로 바꾼다")))));

		MeetingView kept = service.save(room, again, manager, new SaveRequest(1, draft.basis(), null, List.of(swap(first.lines().get(0).id(), "d1", "A사로 바꾼다"))));

		assertThat(kept.status()).isEqualTo("SAVED");
		assertThat(kept.lines()).isEmpty();
		assertThat(service.list(room, member)).as("바꾸기만 한 기록은 목록에 없다").extracting(MeetingView::id).containsExactly(first.id());
		MeetingView changed = service.get(room, first.id(), member);
		assertThat(changed.lines()).extracting(line -> line.line().text()).containsExactly("A사로 바꾼다", "기간");
		assertThat(changed).extracting(MeetingView::version, MeetingView::updatedBy, MeetingView::savedBy)
				.containsExactly(first.version() + 1, manager.subject(), member.subject());
		assertThat(service.byAnswer(List.of(answer, kept.answerId())).values()).extracting(MsgItem.MeetingRef::status).containsExactly("SAVED", "SAVED");
	}

	@Test void aWiderRangeLeavesOneCurrentDecision() {
		MeetingView morning = keep(member, answer, line("d1", DECIDED, "2,000만 원", 20, 21), line("d2", OPEN, "기간", 8));
		for (int seq = 30; seq <= 60; seq++) say(seq, "말 " + seq);
		UUID wide = drafted(minutes(1, 60), line("d1", DECIDED, "3,000만 원", 20, 21, 40), line("d2", OPEN, "기간", 8), line("d3", TODO, "공지하기", 50));
		MeetingView draft = service.get(room, wide, member);
		assertThat(draft.draft()).extracting(MeetingView.Draft::match).containsExactly("NEW", "SAME", "NEW");
		assertThat(draft.draft().get(0).previous()).extracting(MeetingView.Previous::relation, MeetingView.Previous::overlap)
				.containsExactly(Relation.CHANGED, true);

		MeetingView saved = service.save(room, wide, member, new SaveRequest(1, draft.basis(), List.of(pick("d1", DECIDED, "3,000만 원"), pick("d3", TODO, "공지하기")), null));

		assertThat(saved.lines()).extracting(MeetingView.Line::current).containsExactly(true, true);
		assertThat(saved.lines().get(0).previous().lineId()).isEqualTo(morning.lines().get(0).id());
		MeetingView before = service.get(room, morning.id(), member);
		assertThat(before.lines()).extracting(MeetingView.Line::current).containsExactly(false, true);
		assertThat(before.lines().get(0).later()).isEqualTo(new MeetingView.After(saved.lines().get(0).id(), LocalDate.of(2026, 12, 22), Relation.CHANGED, true));
		assertThat(before.lines().get(0).line().text()).as("지난 줄의 글은 그대로다").isEqualTo("2,000만 원");
		assertThat(service.list(room, member)).extracting(MeetingView::id).as("최근 회의부터").containsExactly(saved.id(), morning.id());

		service.delete(room, saved.id(), member, saved.version());
		assertThat(service.get(room, morning.id(), member).lines()).extracting(MeetingView.Line::current).as("뒤의 줄이 지워지면 돌아온다").containsOnly(true);
	}

	@Test void aLinkThePersonRefusedIsNotKept() {
		MeetingView morning = keep(member, answer, line("d1", DECIDED, "2,000만 원", 20, 21));
		say(40, "말");
		UUID wide = drafted(minutes(1, 40), line("d1", DECIDED, "3,000만 원", 20, 21, 40));
		LineRequest apart = new LineRequest(null, null, "d1", false, null, "안건", "DECIDED", "3,000만 원", null, null, null, null, null, List.of());
		assertThat(service.save(room, wide, member, new SaveRequest(1, morning.basis(), List.of(apart), null)).lines().get(0).previous()).isNull();
		assertThat(service.get(room, morning.id(), member).lines().get(0).current()).isTrue();
	}

	@Test void aLineTurnedIntoATodoLetsGoOfTheOpenItem() {
		MeetingView morning = keep(member, answer, line("d1", OPEN, "기간", 20, 21));
		say(40, "말");
		UUID wide = drafted(minutes(1, 40), line("d1", OPEN, "3년과 5년으로 갈림", 20, 21, 40));
		MeetingView todo = service.save(room, wide, member, new SaveRequest(1, morning.basis(), List.of(pick("d1", TODO, "기간 알아보기")), null));
		assertThat(todo.lines().get(0).previous()).isNull();
		assertThat(jdbc.queryForObject("select prv_id from thr_mtn_item where mtn_id = ?", UUID.class, wide)).isNull();
		assertThat(service.get(room, morning.id(), member).lines().get(0)).extracting(MeetingView.Line::current, MeetingView.Line::later).containsExactly(true, null);
	}

	@Test void aSavedLineEditedIntoATodoLetsGoOfTheOpenItem() {
		MeetingView morning = keep(member, answer, line("d1", OPEN, "기간", 20, 21));
		say(40, "말");
		UUID wide = drafted(minutes(1, 40), line("d1", OPEN, "3년과 5년으로 갈림", 20, 21, 40));
		MeetingView saved = service.save(room, wide, member, new SaveRequest(1, morning.basis(), List.of(pick("d1", OPEN, "3년과 5년으로 갈림")), null));
		assertThat(saved.lines().get(0).previous()).isNotNull();
		service.save(room, wide, member, edit(saved, change(saved.lines().get(0).id(), TODO, "기간 알아보기", false)));
		assertThat(jdbc.queryForObject("select prv_id from thr_mtn_item where mtn_id = ?", UUID.class, wide)).isNull();
	}

	/** 바꾼 글은 새 초안에서 왔으므로, 그 줄이 든 기록의 등급에 새 초안의 등급을 더한다. */
	@Test void replacingALineWithASecretDraftRaisesTheRecordsGrade() {
		MeetingView plain = keep(member, answer, line("d1", DECIDED, "A사로 한다", 3, 4));
		assertThat(plain.grade()).isEqualTo("NORMAL");
		SeenGrade seen = SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.SECRET));
		UUID secret = drafted(minutes(1, 23, seen), line("d1", DECIDED, "A사로 바꾼다", 3, 4));
		MeetingView draft = service.get(room, secret, member);
		assertThat(draft.grade()).isEqualTo("SECRET");

		service.save(room, secret, member, new SaveRequest(1, draft.basis(), null, List.of(swap(plain.lines().get(0).id(), "d1", "A사로 바꾼다"))));

		assertThat(service.get(room, plain.id(), member).grade()).isEqualTo("SECRET");
	}

	@Test void aReplacedLineTakesTheNewDraftsMessagesAndDay() {
		MeetingView morning = keep(member, answer, line("d1", TODO, "계약서 받기", 20));
		say(2000, "다음 날 말");
		UUID wide = drafted(minutes(1, 2000), new DraftLine("d1", new Text("안건", TODO, "계약서 받기", null, List.of(), null, null, LocalDate.of(2027, 1, 15), null),
				seqs(20, 2000), at(2000), null));
		MeetingView draft = service.get(room, wide, member);
		assertThat(draft.draft().get(0).changed()).isTrue();
		service.save(room, wide, member, new SaveRequest(1, draft.basis(), null, List.of(new LineRequest(null, morning.lines().get(0).id(), "d1", null, null, "안건",
				"TODO", "계약서 받기", null, null, null, null, "2027-01-15", List.of()))));
		MeetingView.Line line = service.get(room, morning.id(), member).lines().get(0);
		assertThat(line.date()).isEqualTo(LocalDate.ofInstant(at(2000), ZoneOffset.ofHours(9)));
		assertThat(line.line().due()).isEqualTo(LocalDate.of(2027, 1, 15));
		assertThat(jdbc.queryForObject("select msg_seq::text from thr_mtn_item where id = ?", String.class, line.id())).isEqualTo("{20,2000}");
	}

	// ------------------------------------------------------------------ 고치기

	@Test void aSavedMeetingIsEditedAsAWhole() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "A사로 한다", 3), line("d2", OPEN, "기간", 8), line("d3", TODO, "공지하기", 9));
		List<UUID> ids = saved.lines().stream().map(MeetingView.Line::id).toList();

		MeetingView edited = service.save(room, saved.id(), manager, edit(saved, change(ids.get(1), OPEN, "기간", true), change(ids.get(0), DECIDED, "B사로 한다", false),
				written(TODO, "새 할 일")));

		assertThat(edited.lines()).extracting(line -> line.line().text()).containsExactly("기간", "B사로 한다", "새 할 일");
		assertThat(edited.lines()).extracting(MeetingView.Line::current).as("닫은 줄은 쓰이지 않는다").containsExactly(false, true, true);
		assertThat(edited.lines().get(0).closed().by()).isEqualTo(manager.subject());
		assertThat(edited).extracting(MeetingView::version, MeetingView::savedBy, MeetingView::updatedBy)
				.containsExactly(saved.version() + 1, member.subject(), manager.subject());
		assertThat(jdbc.queryForObject("select content from thr_mtn_item where id = ? and deleted_at is not null", String.class, ids.get(2))).isNull();

		conflict(() -> service.save(room, saved.id(), member, edit(saved, change(ids.get(0), DECIDED, "늦은 글", false))));
		conflict(() -> service.save(room, saved.id(), member, edit(edited, change(ids.get(2), TODO, "뺀 줄을 되살림", false))));
		conflict(() -> service.save(room, saved.id(), member, edit(edited, change(ids.get(0), DECIDED, "가", false), change(ids.get(0), DECIDED, "나", false))));
		invalid(() -> service.save(room, saved.id(), member, edit(edited, pick("d1", DECIDED, "초안의 줄"))));
		invalid(() -> service.save(room, saved.id(), member, edit(edited)));
		assertThat(service.save(room, saved.id(), member, edit(edited, change(ids.get(1), OPEN, "기간", false))).lines().get(0))
				.extracting(MeetingView.Line::closed, MeetingView.Line::current).as("다시 열기").containsExactly(null, true);
	}

	/** 사람이 고친 글은 회의록을 다시 만들어도 그대로다. */
	@Test void aPersonsWordingIsNotOverwritten() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "A사로 한다", 3));
		service.save(room, saved.id(), member, edit(saved, change(saved.lines().get(0).id(), DECIDED, "A사와 계약한다", false)));
		UUID again = drafted(minutes(1, 23), line("d1", DECIDED, "A사로 한다", 3), line("d2", OPEN, "기간", 8));
		MeetingView draft = service.get(room, again, member);
		service.save(room, again, member, new SaveRequest(1, draft.basis(), List.of(pick("d2", OPEN, "기간")), null));
		assertThat(service.get(room, saved.id(), member).lines()).extracting(line -> line.line().text()).containsExactly("A사와 계약한다");
	}

	// ------------------------------------------------------------------ 겹친 요청

	@Test void twoSavesOfOneDraftKeepTheFirst() throws Exception {
		UUID id = drafted(answer, line("d1", DECIDED, "A사로 한다", 3));
		SaveRequest request = new SaveRequest(1, 0, List.of(pick("d1", DECIDED, "A사로 한다")), null);
		oneWins(together(() -> service.save(room, id, member, request), () -> service.save(room, id, manager, request)));
		assertThat(jdbc.queryForObject("select count(*) from thr_mtn_item where thr_id = ?", Integer.class, room)).isEqualTo(1);
	}

	/** 두 사람이 다른 회의록 답변으로 같은 회의를 함께 남겨도 같은 줄이 둘 생기지 않는다. */
	@Test void aRecordSavedMeanwhileMakesTheOtherDraftStale() throws Exception {
		UUID one = drafted(answer, line("d1", DECIDED, "A사로 한다", 3));
		UUID two = drafted(minutes(1, 23), line("d1", DECIDED, "A사로 한다", 3));
		SaveRequest request = new SaveRequest(1, 0, List.of(pick("d1", DECIDED, "A사로 한다")), null);
		oneWins(together(() -> service.save(room, one, member, request), () -> service.save(room, two, manager, request)));
		UUID left = Stream.of(one, two).filter(id -> service.get(room, id, member).status().equals("DRAFTED")).findFirst().orElseThrow();
		assertThat(service.get(room, left, member).draft()).extracting(MeetingView.Draft::match).containsExactly("SAME");
	}

	/** 저장하는 사이 다른 곳에서 줄의 글이 지워지면, 열어 둔 옛 글로 되살리지 않는다. 줄을 고칠 때와 바꿀 때가 같다. */
	@Test void purgingWhileEditingDoesNotBringTheTextBack() throws Exception {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "A사로 한다", 3), line("d2", OPEN, "기간", 8));
		UUID line = saved.lines().get(0).id();
		whileClearing(line, () -> service.save(room, saved.id(), member, edit(saved, change(line, DECIDED, "A사로 한다", false))));

		UUID other = saved.lines().get(1).id();
		UUID again = drafted(minutes(1, 23), line("d2", OPEN, "기간을 다시 봄", 8));
		int basis = service.get(room, again, member).basis();
		whileClearing(other, () -> service.save(room, again, member, new SaveRequest(1, basis, null,
				List.of(new LineRequest(null, other, "d2", null, null, "안건", "OPEN", "기간을 다시 봄", null, null, null, null, null, List.of())))));
	}

	// ------------------------------------------------------------------ 이력과 등급, 방 지우기

	@Test void theHistoryShowsTheMeetingOfAnAnswer() {
		assertThat(meetingOf(answer)).isNull();
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "A사로 한다", 3));
		assertThat(meetingOf(answer)).isEqualTo(new MsgItem.MeetingRef(saved.id(), "SAVED"));
		service.delete(room, saved.id(), member, saved.version());
		assertThat(meetingOf(answer)).isNull();
	}

	/** 범위 안 메시지의 첨부도 등급에 든다. 정해지지 않은 것이 있으면 그렇다고 알린다. */
	@Test void attachmentsInTheRangeCount() {
		UUID file = UUID.randomUUID();
		jdbc.update("insert into msg_file(id, user_id, msg_id, file_name, file_text) select ?, ?, id, '표.xlsx', '글' from msg where thr_id = ? and seq = 5",
				file, member.userId(), room);
		UUID id = start(member, answer).id();
		assertThat(SeenGrade.fromJson(json, jdbc.queryForObject("select grd_json::text from thr_mtn where id = ?", String.class, id)).unjudged())
				.containsExactly(file);
		assertThat(service.get(room, id, member).grade()).as("방 문서로 등록하지 않은 첨부는 세지 않는다").isEqualTo("NORMAL");
		Map<UUID, Grade> unknown = new HashMap<>();
		unknown.put(UUID.randomUUID(), null);
		assertThat(start(member, minutes(1, 5, SeenGrade.knowledge(unknown))).grade()).isEqualTo("PENDING");
		assertThat(start(member, minutes(1, 5, SeenGrade.knowledge(unknown).plus(SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.SECRET))))).grade())
				.isEqualTo("SECRET");
	}

	@Test void deletingTheRoomTakesItsMeetingsAndOnlyCutsLinksFromElsewhere() {
		UUID line = keep(member, answer, line("d1", OPEN, "기간", 3)).lines().get(0).id();
		UUID here = room;
		room = room();
		UUID later = keep(member, minutes(1, 5), line("d1", DECIDED, "3년", 3)).lines().get(0).id();
		jdbc.update("update thr_mtn_item set prv_id = ? where id = ?", line, later);
		jdbc.update("delete from thr where id = ?", here);
		assertThat(jdbc.queryForObject("select count(*) from thr_mtn where thr_id = ?", Integer.class, here)).isZero();
		assertThat(jdbc.queryForObject("select count(*) from thr_mtn_item where thr_id = ?", Integer.class, here)).isZero();
		assertThat(jdbc.queryForMap("select prv_id, content from thr_mtn_item where id = ?", later)).containsEntry("prv_id", null).containsEntry("content", "3년");
	}

	@Test void theTablesRefuseBrokenRows() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "A사로 한다", 3));
		UUID line = saved.lines().get(0).id();
		for (String change : List.of("deleted_at = now()", "content = null", "content = ' '", "agn = array['common']", "prv_id = id", "end_at = now()"))
			assertThatThrownBy(() -> jdbc.update("update thr_mtn_item set " + change + " where id = ?", line)).as(change)
					.isInstanceOf(DataIntegrityViolationException.class);
		for (String change : List.of("status = 'DRAFTED'", "status = 'DELETED'", "drf_json = '{}'", "user_id = null", "deleted_at = now()"))
			assertThatThrownBy(() -> jdbc.update("update thr_mtn set " + change + " where id = ?", saved.id())).as(change)
					.isInstanceOf(DataIntegrityViolationException.class);
	}

	// ------------------------------------------------------------------ 초안 만들기

	@Test void aDraftIsWrittenFromWhatPeopleSaid() {
		UUID old = room();
		room = old;
		say(1, "점심 뭐 먹죠");
		say(2, "@SOL 회의록 써줘");
		message(3, "AGENT", idOf(2), "COMPLETE", "어제 회의록 글", "[[1,1]]", null, null);
		say(4, "A사로 하죠");
		say(5, "@FIN 비용은?");
		message(6, "AGENT", idOf(5), "COMPLETE", "1억 원입니다", null, null, null);
		message(7, "SYSTEM", null, "COMPLETE", "들어왔습니다", null, null, null);
		UUID asked = say(8, "3,000만 원으로 확정하고 회의록 써줘");
		UUID answer = message(9, "AGENT", asked, "COMPLETE", "새 회의록 글", "[[1,7]]", null, null);
		answers(topics("ERP", decided("A사로 한다", "", 4), decided("3,000만 원", "", 4, 8), decided("부탁한 말만 댄 것", "", 8), decided("참고만 본 것", "", 6)));

		UUID id = start(member, answer).id();
		drafter.draft(id);

		String user = asked().get(0);
		assertThat(user).contains("<request>[").contains("#1 [").contains("#2 [").contains("#4 [").contains("(참고) [").contains("1억 원입니다")
				.contains("새 회의록 글").doesNotContain("어제 회의록 글").doesNotContain("#6").doesNotContain("#8").doesNotContain("들어왔습니다");
		MeetingView draft = service.get(room, id, member);
		assertThat(draft).extracting(MeetingView::status, MeetingView::version, MeetingView::skipped, MeetingView::progress).containsExactly("DRAFTED", 1, 0, null);
		assertThat(draft.draft()).extracting(line -> line.line().text()).as("AI의 답이나 부탁한 말만 근거로 댄 줄은 버린다").containsExactly("A사로 한다", "3,000만 원");
		assertThat(draft.draft()).extracting(MeetingView.Draft::key).containsExactly("d1", "d2");
	}

	/** 앞서 쓴 회의록과 부탁한 말뿐이면 근거로 댈 것이 없어 모델을 부르지 않는다. */
	@Test void aRangeWhereNobodySaidAnythingMakesAnEmptyDraft() {
		room = room();
		UUID first = say(1, "@SOL 회의록 써줘");
		message(2, "AGENT", first, "COMPLETE", "앞 회의록", "[[1,1]]", null, null);
		UUID asked = say(3, "@SOL 회의록 다시 써줘");
		UUID id = start(member, message(4, "AGENT", asked, "COMPLETE", "회의록", "[[2,2]]", null, null)).id();
		drafter.draft(id);
		verifyNoInteractions(model);
		assertThat(service.get(room, id, member)).extracting(MeetingView::status, MeetingView::draft).containsExactly("DRAFTED", List.of());
	}

	/** 끊긴 자리까지의 줄은 두고 다음 조각부터 읽는다. */
	@Test void aDraftContinuesFromTheNextPartAfterARestart() throws Exception {
		room = room();
		UUID id = start(member, minutes(1, 45)).id();
		jdbc.update("update thr_mtn set drf_json = ?::jsonb where id = ?",
				json.writeValueAsString(new MeetingService.Draft(1, 2, 0, false, List.of(line("d1", DECIDED, "A사로 한다", 3)))), id);
		answers(topics("ERP", decided("B사로 바꾼다", "P1", 40), open("기간", "", 41)));

		continued();
		drafter.resumeAll();
		await(() -> status(id).equals("DRAFTED"));

		assertThat(asked()).hasSize(1);
		assertThat(asked().get(0)).doesNotContain("#23 [").contains("#24 [").contains("P1. 안건 / 12-22 / 정함: A사로 한다");
		assertThat(jdbc.queryForObject("select drf_json -> 'lines' -> 0 ->> 'messages' from thr_mtn where id = ?", String.class, id)).as("앞 줄을 대신하고 근거는 합친다")
				.isEqualTo("[3, 40]");
		assertThat(service.get(room, id, member).draft()).extracting(line -> line.line().text()).containsExactly("B사로 바꾼다", "기간");
	}

	/** 앞 조각에서 정한 것을 뒤 조각이 다시 이야기하기만 했으면 정한 것은 남는다. 두 줄이 같은 줄을 대도 하나를 잃지 않는다. */
	@Test void aLaterPartDoesNotLoseWhatAnEarlierPartDecided() {
		room = room();
		UUID id = start(member, minutes(1, 70)).id();
		answers(topics("ERP", decided("A사로 한다", "", 3), open("기간", "", 4)), topics("ERP", open("A사를 다시 볼지", "P1", 40), open("3년", "P2", 41), decided("5년", "P2", 42)),
				topics("ERP", decided("자료는 따로 둔다", "", 65)));
		continued();
		drafter.draft(id);
		assertThat(service.get(room, id, member).draft()).extracting(line -> line.key() + " " + line.line().text())
				.containsExactly("d1 A사로 한다", "d2 5년", "d3 A사를 다시 볼지", "d4 3년", "d5 자료는 따로 둔다");
	}

	@Test void aRangeOverThreeHundredMessagesIsReadToTheEnd() {
		room = room();
		UUID id = start(member, minutes(1, 330)).id();
		answers("{\"topics\":[]}");
		drafter.draft(id);
		assertThat(asked()).hasSize(14);
		assertThat(numbers()).hasSize(330);
		MeetingView draft = service.get(room, id, member);
		assertThat(draft).extracting(MeetingView::status, MeetingView::skipped).containsExactly("DRAFTED", 0);
	}

	/** 조각의 상한을 넘으면 최근 쪽을 쓰고, 담지 못한 앞부분을 센다. */
	@Test void aVeryLongRangeDropsItsBeginningAndSaysSo() {
		room = room();
		UUID id = start(member, minutes(1, 620)).id();
		answers("{\"topics\":[]}");
		drafter.draft(id);
		assertThat(asked()).hasSize(MeetingDrafter.MAX_PARTS);
		assertThat(numbers()).hasSize(495).contains(126L, 620L).doesNotContain(125L);
		assertThat(service.get(room, id, member).skipped()).isEqualTo(125);
	}

	@Test void aBrokenAnswerFailsTheDraft() {
		UUID id = start(member, answer).id();
		answers("회의 내용이 없습니다.");
		drafter.draft(id);
		assertThat(service.get(room, id, member)).extracting(MeetingView::status, MeetingView::version).containsExactly("FAILED", 1);
		drafter.draft(id);
		assertThat(asked()).as("저절로 다시 하지 않는다").hasSize(1);
	}

	/** 새 번호만 댄 줄은 번호로 이을 수 없어, 보여 준 지난 줄을 모델이 대야 옛 결정과 함께 쓰이지 않는다. */
	@Test void aChangeCitingOnlyNewMessagesStillReplacesTheOldDecision() {
		MeetingView morning = keep(member, answer, line("d1", DECIDED, "2,000만 원부터 승인", 20, 21));
		for (int seq = 30; seq <= 45; seq++) say(seq, "말 " + seq);
		UUID id = start(member, minutes(24, 45)).id();
		answers(topics("승인 기준", decided("3,000만 원부터 승인", "P1", 40, 45)));
		drafter.draft(id);
		assertThat(asked().get(0)).contains("P1. 안건 / 12-22 / 정함: 2,000만 원부터 승인");
		MeetingView draft = service.get(room, id, member);
		service.save(room, id, member, new SaveRequest(draft.version(), draft.basis(), List.of(pick("d1", DECIDED, "3,000만 원부터 승인")), null));
		assertThat(service.get(room, morning.id(), member).lines()).extracting(MeetingView.Line::current).containsExactly(false);
		assertThat(service.get(room, id, member).lines()).extracting(MeetingView.Line::current).containsExactly(true);
	}

	/** 부탁한 뒤에도 이야기가 이어지면 부탁한 메시지가 읽은 구간의 가운데에 있다. */
	@Test void theRequestIsLeftOutEvenInTheMiddleOfTheRange() {
		room = room();
		say(1, "말");
		UUID asked = say(2, "@SOL 회의록 써줘");
		say(3, "말");
		UUID id = start(member, message(4, "AGENT", asked, "COMPLETE", "회의록", "[[1,3]]", null, null)).id();
		assertThat(jdbc.queryForObject("select seq_json::text from thr_mtn where id = ?", String.class, id)).isEqualTo("[[1, 1], [3, 3]]");
	}

	/** 앞 회의록을 부탁하면서 바꾼 것은 앞 기록에 담기지 않았다. 이미 남긴 이야기로 접지 않는다. */
	@Test void aDecisionMadeWhileAskingIsNewToTheNextMeeting() {
		keep(member, answer, line("d1", DECIDED, "2,000만 원부터 승인", 20, 21));
		say(40, "말");
		answers(topics("기준", decided("3,000만 원부터 승인", "", 20, 21, 24)));
		UUID id = start(member, minutes(1, 40)).id();
		drafter.draft(id);
		MeetingView.Draft draft = service.get(room, id, member).draft().get(0);
		assertThat(draft.match()).isEqualTo("NEW");
		assertThat(relation(draft)).isEqualTo("CHANGED");
	}

	@Test void aSecretEarlierLineIsNotShownToAnOrdinaryDraft() {
		Map<UUID, Grade> unknown = new HashMap<>();
		unknown.put(UUID.randomUUID(), null);
		keep(member, answer, line("d1", DECIDED, "보통 줄", 3));
		keep(member, minutes(1, 23, SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.SECRET))), line("d1", DECIDED, "기밀 줄", 5));
		answers("{\"topics\":[]}");
		for (SeenGrade seen : List.of(SeenGrade.NONE, SeenGrade.knowledge(unknown), SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.SECRET))))
			drafter.draft(start(member, minutes(1, 23, seen)).id());
		assertThat(asked()).hasSize(3).allSatisfy(user -> assertThat(user).contains("보통 줄"));
		assertThat(asked()).extracting(user -> user.contains("기밀 줄")).containsExactly(false, false, true);
	}

	/** 앞의 시도가 늦게 끝나도, 뒤에 다시 시작한 것이 적은 초안을 덮지 않는다. */
	@Test void anOlderAttemptCannotOverwriteANewerOne() {
		UUID id = start(member, answer).id();
		when(model.write(anyString(), eq(MeetingDraftPrompt.DRAFT), anyString())).thenAnswer(first -> {
			drafter.draft(id);
			return topics("ERP", decided("늦은 답", "", 3));
		}).thenReturn(topics("ERP", decided("새 답", "", 3)));
		drafter.draft(id);
		assertThat(service.get(room, id, member).draft()).extracting(line -> line.line().text()).containsExactly("새 답");
		assertThat(service.get(room, id, member).version()).isEqualTo(1);
	}

	/** 뒤에 시작한 것이 아직 읽는 중이어도 앞의 시도는 결과도 실패도 적지 않는다. */
	@ParameterizedTest @ValueSource(booleans = { false, true })
	void anOlderAttemptWritesNothingWhileANewerOneRuns(boolean failing) {
		UUID id = start(member, answer).id();
		when(model.write(anyString(), eq(MeetingDraftPrompt.DRAFT), anyString())).thenAnswer(older -> {
			jdbc.update("update thr_mtn set att_cnt = att_cnt + 1 where id = ?", id);
			return failing ? "모르겠습니다" : topics("ERP", decided("늦은 답", "", 3));
		});
		drafter.draft(id);
		assertThat(status(id)).isEqualTo("DRAFTING");
		assertThat(jdbc.queryForObject("select jsonb_array_length(drf_json -> 'lines') from thr_mtn where id = ?", Integer.class, id)).isZero();
	}

	@Test void aDraftOfADeletedRoomStopsQuietly() {
		room = room();
		UUID id = start(member, minutes(1, 45)).id();
		when(model.write(anyString(), eq(MeetingDraftPrompt.DRAFT), anyString())).thenAnswer(call -> {
			jdbc.update("delete from thr where id = ?", room);
			return "{\"topics\":[]}";
		});
		drafter.draft(id);
		verify(model).write(anyString(), eq(MeetingDraftPrompt.DRAFT), anyString());
	}

	/** 이은 줄을 확인하다 꺼져도 확인하지 못한 채로 적지 않는다. */
	@ParameterizedTest @ValueSource(booleans = { false, true })
	void stoppingTheServerDoesNotFailTheDraft(boolean checking) throws Exception {
		keep(member, answer, line("d1", OPEN, "기간", 3));
		UUID id = start(member, minutes(1, 23)).id();
		CountDownLatch called = new CountDownLatch(1);
		CountDownLatch over = new CountDownLatch(1);
		MeetingDrafter dying = new MeetingDrafter(jdbc, service, messages, reader, grades, (name, ask, user) -> {
			if (checking && ask == MeetingDraftPrompt.DRAFT) return topics("기간", decided("3년", "P1", 10));
			called.countDown();
			try {
				Thread.sleep(20_000);
				return "{\"topics\":[]}";
			} catch (InterruptedException stopped) {
				over.countDown();
				throw new IllegalStateException(stopped);
			}
		}, json, time, "모델");
		dying.resume(id);
		assertThat(called.await(20, TimeUnit.SECONDS)).isTrue();
		dying.stop();
		assertThat(over.await(20, TimeUnit.SECONDS)).isTrue();
		Thread.sleep(300);
		assertThat(status(id)).isEqualTo("DRAFTING");
		answers("{\"topics\":[]}");
		drafter.resumeAll();
		await(() -> status(id).equals("DRAFTED"));
	}

	@Test void aDraftBeingWrittenIsNotStartedTwice() throws Exception {
		UUID id = start(member, answer).id();
		CountDownLatch go = new CountDownLatch(1);
		when(model.write(anyString(), eq(MeetingDraftPrompt.DRAFT), anyString())).thenAnswer(call -> {
			go.await(20, TimeUnit.SECONDS);
			return "{\"topics\":[]}";
		});
		for (int press = 0; press < 5; press++) drafter.resume(id);
		go.countDown();
		await(() -> status(id).equals("DRAFTED"));
		verify(model).write(anyString(), eq(MeetingDraftPrompt.DRAFT), anyString());
	}

	@Test void theModelThatAnsweredWritesTheDraft() {
		answers("{\"topics\":[]}");
		drafter.draft(start(member, answer).id());
		verify(model).write(eq(defaultModel), any(), anyString());
		answering = "고른-모델";
		UUID other = minutes(1, 23);
		drafter.draft(start(member, other).id());
		verify(model).write(eq("고른-모델"), any(), anyString());
	}

	/** 한 개만 남는 조각이 없게 나눈다. */
	@Test void partsAreEven() {
		room = room();
		UUID id = start(member, minutes(1, 51)).id();
		answers("{\"topics\":[]}");
		drafter.draft(id);
		assertThat(asked()).extracting(user -> Pattern.compile("(?m)^#\\d+ \\[").matcher(user).results().count()).containsExactly(17L, 17L, 17L);
	}

	/** 긴 메시지는 같은 번호로 나누어 끝까지 읽는다. 앞뒤 대화의 순서는 그대로다. */
	@Test void aLongMessageIsReadToTheEnd() {
		room = room();
		say(1, "먼저 한 말");
		say(2, "가".repeat(5_990) + " 가운데 " + "나".repeat(8_000) + " 끝에서 정한 말");
		say(3, "나중에 한 말");
		answers(topics("녹취", decided("끝에서 정한 말", "", 2)));
		UUID id = start(member, minutes(1, 3)).id();
		drafter.draft(id);
		String all = String.join("\n", asked());
		assertThat(all).containsSubsequence("먼저 한 말", "#2 [", "가운데", "#2 [", "끝에서 정한 말", "나중에 한 말");
		assertThat(asked()).allSatisfy(user -> assertThat(user.length()).isLessThan(MeetingDrafter.PART_CHARS + 500));
		MeetingView draft = service.get(room, id, member);
		assertThat(draft.status()).isEqualTo("DRAFTED");
		assertThat(draft.draft().get(0).line().text()).isEqualTo("끝에서 정한 말");
	}

	/** 한 조각에 같은 메시지의 토막이 둘 있어도 읽고, 담지 못한 것은 토막이 아니라 메시지로 센다. */
	@Test void piecesOfOneMessageCountAsOne() {
		room = room();
		say(1, "가".repeat(3_001) + " " + "나".repeat(2_990) + "다".repeat(100));
		UUID id = start(member, minutes(1, 1)).id();
		answers("{\"topics\":[]}");
		drafter.draft(id);
		assertThat(status(id)).isEqualTo("DRAFTED");
		room = room();
		say(1, "다".repeat(6_000 * 3));
		for (int seq = 2; seq <= 20; seq++) say(seq, "라".repeat(5_900));
		UUID full = start(member, minutes(1, 20)).id();
		drafter.draft(full);
		assertThat(service.get(room, full, member).skipped()).isEqualTo(1);
	}

	/** 잘 읽은 다른 조각까지 버리지 않는다. 끝까지 쓸 줄이 하나도 없을 때만 실패다. */
	@Test void aPartWithNothingUsableIsPassedOver() {
		room = room();
		UUID id = start(member, minutes(1, 70)).id();
		answers(topics("ERP", decided("A사로 한다", "", 3)), "{\"topics\":[{\"name\":\"ERP\",\"rejected\":[{\"text\":\"B사\",\"messages\":[30]}]}]}",
				topics("ERP", decided("지어낸 줄", "", 9_999)));
		drafter.draft(id);
		assertThat(service.get(room, id, member)).extracting(MeetingView::status, view -> view.draft().stream().map(line -> line.line().text()).toList())
				.containsExactly("DRAFTED", List.of("A사로 한다", "B사"));

		UUID nothing = start(member, minutes(1, 70)).id();
		answers(topics("ERP", decided("지어낸 줄", "", 9_999)), "{\"topics\":[]}");
		drafter.draft(nothing);
		assertThat(status(nothing)).isEqualTo("FAILED");
	}

	/** 확인하지 못했는데 이으면 앞 조각의 글이 흔적 없이 없어진다. 둘 다 두고 사람이 뺀다. */
	@Test void anUncheckedLinkDoesNotEraseTheEarlierPart() {
		for (String said : new String[] { null, "모르겠습니다", "{\"pairs\":[]}" }) {
			room = room();
			UUID id = start(member, minutes(1, 45)).id();
			answers(topics("카드", decided("한도는 300만 원", "", 3)), topics("카드", decided("분실하면 그날 알린다", "P1", 40)));
			when(model.write(anyString(), eq(MeetingDraftPrompt.LINK), anyString())).thenReturn(said);
			drafter.draft(id);
			assertThat(service.get(room, id, member).draft()).extracting(line -> line.line().text()).containsExactly("한도는 300만 원", "분실하면 그날 알린다");
		}
	}

	/** 뒤 조각이 같은 결정을 다시 적어도 앞에서 말한 까닭과 고르지 않은 안이 남는다. */
	@Test void aDecisionOverTwoPartsKeepsItsReason() {
		room = room();
		UUID id = start(member, minutes(1, 45)).id();
		answers("{\"topics\":[{\"name\":\"ERP\",\"decided\":[{\"text\":\"A사로 한다\",\"reason\":\"3월 전에 된다\",\"experts\":[\"FIN\"],\"messages\":[3]}],"
				+ "\"rejected\":[{\"text\":\"B사\",\"reason\":\"석 달 걸림\",\"messages\":[4]}]}]}", topics("ERP", decided("A사로 하고 1월에 계약한다", "P1", 40)));
		continued();
		drafter.draft(id);
		assertThat(service.get(room, id, member).draft()).singleElement().extracting(MeetingView.Draft::line).isEqualTo(new Text("ERP", DECIDED,
				"A사로 하고 1월에 계약한다", "3월 전에 된다", List.of(new MeetingLines.Rejected("B사", "석 달 걸림")), null, null, null, List.of("fin")));
	}

	/** 앞 조각에 고르지 않은 안만 있었어도, 뒤에 정한 줄에 그 안과 까닭이 남는다. */
	@Test void anOptionRejectedBeforeTheDecisionStaysWithIt() {
		room = room();
		UUID id = start(member, minutes(1, 45)).id();
		answers("{\"topics\":[{\"name\":\"ERP\",\"rejected\":[{\"text\":\"B사\",\"reason\":\"연결에 석 달이 걸린다\",\"messages\":[4]}]}]}",
				topics("ERP", decided("A사로 한다", "P1", 40)));
		continued();
		drafter.draft(id);
		assertThat(service.get(room, id, member).draft()).singleElement().extracting(MeetingView.Draft::line).isEqualTo(new Text("ERP", DECIDED, "A사로 한다", null,
				List.of(new MeetingLines.Rejected("B사", "연결에 석 달이 걸린다")), null, null, null, null));
	}

	/** 옛 회의를 나중에 남겨도 새 결정이 그대로 쓰인다. 모델에도 뒤의 줄을 보이지 않는다. */
	@Test void savingAnOlderMeetingLaterKeepsTheNewDecision() {
		UUID older = answer;
		for (int seq = 30; seq <= 45; seq++) say(seq, "말 " + seq);
		MeetingView newer = keep(member, minutes(30, 45), line("d1", DECIDED, "3,000만 원부터 승인", 40));
		UUID id = start(member, older).id();
		answers(topics("승인 기준", decided("2,000만 원부터 승인", "P1", 20)));
		drafter.draft(id);
		assertThat(asked().get(0)).doesNotContain("3,000만 원부터 승인");
		// 앞서 만들어 둔 초안이 뒤의 줄을 대고 있어도 잇지 않는다.
		jdbc.update("update thr_mtn set drf_json = jsonb_set(drf_json, '{lines,0,before}', to_jsonb(?::text)) where id = ?", newer.lines().get(0).id().toString(), id);
		MeetingView draft = service.get(room, id, member);
		assertThat(relation(draft.draft().get(0))).isEqualTo("NEW");
		service.save(room, id, member, new SaveRequest(draft.version(), draft.basis(), List.of(pick("d1", DECIDED, "2,000만 원부터 승인")), null));
		assertThat(service.get(room, newer.id(), member).lines()).extracting(MeetingView.Line::current).containsExactly(true);
	}

	@Test void theDraftIsShownLinesByTheSavedGrade() {
		keep(member, minutes(1, 23, SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.SECRET))), line("d1", DECIDED, "기밀 줄", 5));
		UUID file = UUID.randomUUID();
		jdbc.update("insert into msg_file(id, user_id, msg_id, file_name, file_text) select ?, ?, id, '표.xlsx', '글' from msg where thr_id = ? and seq = 5",
				file, member.userId(), room);
		jdbc.update("insert into thr_doc(id, tnn_id, thr_id, user_id, file_name, file_size, src_key, src_att_id, status, hmn_grd, hmn_grd_user_id)"
				+ " values (?, ?, ?, ?, '표.xlsx', 1, ?, ?, 'READY', 'SECRET', ?)", file, tenant, room, manager.userId(),
				ThreadDocumentService.digest(file.toString().getBytes(StandardCharsets.UTF_8)), UUID.randomUUID(), manager.userId());
		UUID id = start(member, answer).id();
		assertThat(service.get(room, id, member).grade()).isEqualTo("SECRET");
		answers("{\"topics\":[]}");
		drafter.draft(id);
		assertThat(asked().get(0)).doesNotContain("기밀 줄");
	}

	/** 조각이 하나면 읽는 내내 기다리는 것으로 보이지 않게, 읽기 전에 조각 수를 적는다. */
	@Test void theNumberOfPartsIsKnownBeforeTheFirstOneIsRead() {
		UUID id = start(member, answer).id();
		List<MeetingView.Progress> seen = new ArrayList<>();
		when(model.write(anyString(), eq(MeetingDraftPrompt.DRAFT), anyString())).thenAnswer(call -> {
			seen.add(service.get(room, id, member).progress());
			return "{\"topics\":[]}";
		});
		drafter.draft(id);
		assertThat(seen).containsExactly(new MeetingView.Progress(0, 1));
	}

	/** 긴 초안 하나가 한 자리를 오래 써도, 기다리던 것은 다른 자리가 비는 대로 만든다. */
	@Test void waitingDraftsTakeWhicheverPlaceIsFree() throws Exception {
		List<UUID> ids = new ArrayList<>();
		for (int each = 0; each < 4; each++) ids.add(start(member, minutes(1, 23)).id());
		CountDownLatch both = new CountDownLatch(2);
		CountDownLatch second = new CountDownLatch(1);
		CountDownLatch end = new CountDownLatch(1);
		AtomicInteger order = new AtomicInteger();
		when(model.write(anyString(), eq(MeetingDraftPrompt.DRAFT), anyString())).thenAnswer(call -> {
			int turn = order.incrementAndGet();
			if (turn <= 2) {
				both.countDown();
				(turn == 1 ? end : second).await(30, TimeUnit.SECONDS);
			}
			return "{\"topics\":[]}";
		});
		try {
			ids.forEach(drafter::resume);
			assertThat(both.await(20, TimeUnit.SECONDS)).isTrue();
			second.countDown();
			await(() -> ids.stream().filter(id -> status(id).equals("DRAFTED")).count() == 3);
		} finally {
			end.countDown();
		}
		await(() -> ids.stream().allMatch(id -> status(id).equals("DRAFTED")));
	}

	/** 긴 메시지가 있으면 글자 수로 먼저 끊는다. */
	@Test void longMessagesFillAPartEarlier() {
		room = room();
		for (int seq = 1; seq <= 3; seq++) say(seq, "가".repeat(3_500));
		UUID id = start(member, minutes(1, 3)).id();
		answers("{\"topics\":[]}");
		drafter.draft(id);
		assertThat(asked()).hasSize(3);
	}

	/** 안건 이름만 같은 다른 이야기는 잇지 않는다. 앞 조각의 줄도 마찬가지다. */
	@Test void aLineAboutSomethingElseIsNotLinked() {
		room = room();
		UUID first = minutes(1, 45);
		keep(member, first, line("d1", DECIDED, "한 달 한도는 300만 원", 3), line("d2", OPEN, "쓰는 곳", 4));
		UUID id = start(member, minutes(1, 45)).id();
		answers(topics("카드", decided("분실하면 그날 알린다", "P1", 10), decided("출장에만 쓴다", "P2", 11)), topics("카드", decided("영수증을 붙인다", "P3", 40)));
		when(model.write(anyString(), eq(MeetingDraftPrompt.LINK), anyString())).thenReturn(
				"{\"pairs\":[{\"no\":1,\"relation\":\"따로\"},{\"no\":2,\"relation\":\"이어짐\"}]}", "{\"pairs\":[{\"no\":1,\"relation\":\"따로\"}]}");
		drafter.draft(id);
		List<MeetingView.Draft> draft = service.get(room, id, member).draft();
		assertThat(draft).extracting(line -> line.line().text()).containsExactly("분실하면 그날 알린다", "출장에만 쓴다", "영수증을 붙인다");
		assertThat(draft).extracting(MeetingPostgresTest::relation).containsExactly("NEW", "SETTLED", "NEW");
	}

	/** 확인하지 못해도 초안은 만든다. 이은 것은 그대로 두고 사람이 푼다. */
	@Test void aFailedLinkCheckKeepsTheLink() {
		keep(member, answer, line("d1", OPEN, "기간", 3));
		answers(topics("기간", decided("3년", "P1", 10)));
		when(model.write(anyString(), eq(MeetingDraftPrompt.LINK), anyString())).thenThrow(new IllegalStateException("닿지 않는다")).thenReturn("모르겠습니다");
		for (int turn = 0; turn < 2; turn++) {
			UUID id = start(member, minutes(1, 23)).id();
			drafter.draft(id);
			assertThat(service.get(room, id, member).draft()).extracting(MeetingPostgresTest::relation).containsExactly("SETTLED");
		}
	}

	@Test void onlyLinkedLinesAreCheckedTenAtATime() {
		keep(member, answer, line("d1", OPEN, "기간", 3));
		answers(topics("기간", decided("이은 것이 없는 줄", "", 10)),
				topics("기간", IntStream.range(0, 12).mapToObj(each -> decided("줄 " + each, "P1", 10)).toArray(String[]::new)));
		drafter.draft(start(member, minutes(1, 23)).id());
		verify(model, never()).write(anyString(), eq(MeetingDraftPrompt.LINK), anyString());
		drafter.draft(start(member, minutes(1, 23)).id());
		verify(model, times(2)).write(anyString(), eq(MeetingDraftPrompt.LINK), anyString());
	}

	private static String relation(MeetingView.Draft line) {
		return line.previous() == null ? "NEW" : line.previous().relation().name();
	}

	private void answers(String first, String... rest) {
		when(model.write(anyString(), eq(MeetingDraftPrompt.DRAFT), anyString())).thenReturn(first, rest);
	}

	/** 이은 줄을 물으면 모두 이어진다고 답한다. */
	private void continued() {
		when(model.write(anyString(), eq(MeetingDraftPrompt.LINK), anyString())).thenReturn("{\"pairs\":[" + IntStream.rangeClosed(1, 10)
				.mapToObj(no -> "{\"no\":" + no + ",\"relation\":\"이어짐\"}").collect(Collectors.joining(",")) + "]}");
	}

	/** 모델이 받은 글. */
	private List<String> asked() {
		ArgumentCaptor<String> user = ArgumentCaptor.forClass(String.class);
		verify(model, atLeastOnce()).write(anyString(), eq(MeetingDraftPrompt.DRAFT), user.capture());
		return user.getAllValues();
	}

	/** 대화로 보인 번호 모두. */
	private Set<Long> numbers() {
		return asked().stream().flatMap(user -> Pattern.compile("(?m)^#(\\d+) \\[").matcher(user).results()).map(found -> Long.valueOf(found.group(1)))
				.collect(Collectors.toSet());
	}

	private static String topics(String name, String... lines) {
		return "{\"topics\":[{\"name\":\"" + name + "\",\"decided\":[" + Arrays.stream(lines).filter(line -> line.startsWith("D")).map(line -> line.substring(1))
				.collect(Collectors.joining(",")) + "],\"open\":[" + Arrays.stream(lines).filter(line -> line.startsWith("O")).map(line -> line.substring(1))
				.collect(Collectors.joining(",")) + "]}]}";
	}

	private static String decided(String text, String before, long... messages) {
		return "D{\"text\":\"" + text + "\",\"before\":\"" + before + "\",\"messages\":" + Arrays.toString(messages) + "}";
	}

	private static String open(String text, String before, long... messages) {
		return "O" + decided(text, before, messages).substring(1);
	}

	private String status(UUID id) {
		return jdbc.queryForObject("select status from thr_mtn where id = ?", String.class, id);
	}

	private UUID idOf(long seq) {
		return jdbc.queryForObject("select id from msg where thr_id = ? and seq = ?", UUID.class, room, seq);
	}

	private static void await(BooleanSupplier done) throws InterruptedException {
		for (int attempt = 0; attempt < 400; attempt++) {
			if (done.getAsBoolean()) return;
			Thread.sleep(50);
		}
		throw new AssertionError("20초 안에 되지 않았다");
	}

	// ------------------------------------------------------------------ 기억으로 보내기

	private static final String FACT = "용역비는 3,000만 원부터 재무실장이 승인한다";

	/** 관리 권한이 있으면 바로 확정되고, 없으면 승인을 기다린다. 줄의 시작일과 정한 메시지, 전문가 여럿이 그대로 간다. */
	@Test void severalExpertsAreStoredTogether() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3, 7), line("d2", DECIDED, "출장비", 8));
		jdbc.update("update thr_mtn_item set vld_from = '2099-01-01' where mtn_id = ? and item_seq = 0", saved.id());

		MeetingView.Memory confirmed = sent(manager, saved, 0, FACT, "law", "fin");
		MeetingView.Memory waiting = sent(member, saved, 1, "출장비는 월말에 정산한다", "common");

		assertThat(confirmed).isEqualTo(new MeetingView.Memory(confirmed.id(), MemoryState.CONFIRMED, FACT, List.of("fin", "law"),
				LocalDate.of(2099, 1, 1), "CONFIRMED", false, true, true, false));
		assertThat(waiting).isEqualTo(new MeetingView.Memory(waiting.id(), MemoryState.WAITING, "출장비는 월말에 정산한다", List.of("common"), null, "CANDIDATE",
				false, true, false, false));
		assertThat(memory(confirmed.id())).containsEntry("ans_msg_id", answer).containsEntry("msg_id", idOf(7)).containsEntry("user_id", manager.userId())
				.containsEntry("call_agn", null).containsEntry("grd", "NORMAL");
		assertThat(service.get(room, saved.id(), member).lines().get(0).memory().cancellable()).as("남이 보낸 확정된 기억").isFalse();
		assertThat(service.get(room, saved.id(), member).version()).as("보내도 기록의 버전은 그대로다").isEqualTo(saved.version());
		assertThat(audit(confirmed.id(), "CREATED")).contains("\"meeting\":true").doesNotContain(FACT);
	}

	@Test void sendingWithoutExpertsIsRefused() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3), line("d2", OPEN, "기간", 5));
		UUID line = saved.lines().get(0).id();
		UUID some = UUID.randomUUID();
		for (List<String> agents : Arrays.asList(null, List.<String>of(), List.of("common", "fin"), List.of("hr"), Arrays.asList("fin", null)))
			invalid(() -> service.send(room, saved.id(), line, manager, new SendRequest(UUID.randomUUID(), FACT, agents, null, null, false)));
		invalid(() -> service.send(room, saved.id(), line, manager, new SendRequest(UUID.randomUUID(), FACT, List.of("fin"), some, some, false)));
		invalid(() -> service.send(room, saved.id(), line, manager, new SendRequest(UUID.randomUUID(), FACT, List.of("fin"), some, null, true)));
		for (String fact : new String[] { null, " ", "가".repeat(301) })
			refused("MEMORY_TEXT_INVALID", () -> service.send(room, saved.id(), line, manager, request(fact, "fin")));
		invalid(() -> service.send(room, saved.id(), saved.lines().get(1).id(), manager, request(FACT, "fin")));
		assertThat(memories()).isZero();
	}

	/** 맡을 전문가가 없는 줄도 고르지 않고는 보낼 수 없고, 말없이 공통이 되지 않는다. */
	@Test void aLineWithoutAnExpertIsNeverSentAsCommon() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		assertThat(saved.lines().get(0).line().agents()).isEmpty();
		invalid(() -> service.send(room, saved.id(), saved.lines().get(0).id(), manager, request(FACT)));
		assertThat(sent(manager, saved, 0, FACT, "sol").agents()).containsExactly("sol");
	}

	@Test void onlyParticipantsSendFromAnOpenRoomThatKeepsMemories() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		UUID line = saved.lines().get(0).id();
		status(HttpStatus.NOT_FOUND, () -> service.send(room, saved.id(), line, actor(), request(FACT, "fin")));
		UUID other = room();
		status(HttpStatus.NOT_FOUND, () -> service.send(other, saved.id(), line, manager, request(FACT, "fin")));
		status(HttpStatus.NOT_FOUND, () -> service.send(room, saved.id(), UUID.randomUUID(), manager, request(FACT, "fin")));
		when(searcher.configured()).thenReturn(false);
		assertThat(service.get(room, saved.id(), member).memorySavable()).isFalse();
		refused("MEMORY_NODE_NOT_ATTACHABLE", () -> service.send(room, saved.id(), line, manager, request(FACT, "fin")));
		when(searcher.configured()).thenReturn(true);
		jdbc.update("update thr set status = 'LOCKED', locked_at = now() where id = ?", room);
		refused("MEETING_ROOM_CLOSED", () -> service.send(room, saved.id(), line, manager, request(FACT, "fin")));
		assertThat(memories()).isZero();
	}

	// 등급

	@Test void aSecretMeetingWaitsForApprovalEvenForAManager() {
		MeetingView secret = keep(member, minutes(1, 23, SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.SECRET))), line("d1", DECIDED, "3,000만 원", 3));
		assertThat(sent(manager, secret, 0, FACT, "fin").state()).isEqualTo(MemoryState.WAITING);
		Map<UUID, Grade> unknown = new HashMap<>();
		unknown.put(UUID.randomUUID(), null);
		MeetingView pending = keep(member, minutes(1, 5, SeenGrade.knowledge(unknown)), written(DECIDED, "출장비"));
		assertThat(pending.grade()).isEqualTo("PENDING");
		MeetingView.Memory waiting = sent(manager, pending, 0, "출장비는 월말에 정산한다", "fin");
		assertThat(waiting.state()).isEqualTo(MemoryState.WAITING);
		assertThat(memory(waiting.id())).containsEntry("grd", "SECRET");
	}

	/** 판정을 기다리던 근거가 일반으로 정해진 뒤에 보내면 바로 확정된다. */
	@Test void anUnjudgedSourceCountsAsSecretUntilJudged() {
		UUID source = UUID.randomUUID();
		jdbc.update("insert into knw_doc(id, tnn_id, wrk_node_id, title, agn, user_id) values (?, ?, ?, '제목', '{sol}', ?)", source, tenant, team, manager.userId());
		Map<UUID, Grade> unjudged = new HashMap<>();
		unjudged.put(source, null);
		MeetingView saved = keep(member, minutes(1, 23, SeenGrade.knowledge(unjudged)), line("d1", DECIDED, "3,000만 원", 3), line("d2", DECIDED, "출장비", 8));
		assertThat(sent(manager, saved, 0, FACT, "fin").state()).isEqualTo(MemoryState.WAITING);
		jdbc.update("update knw_doc set hmn_grd = 'NORMAL', hmn_grd_user_id = ? where id = ?", manager.userId(), source);
		assertThat(sent(manager, saved, 1, "출장비는 월말에 정산한다", "fin").state()).isEqualTo(MemoryState.CONFIRMED);
	}

	/** 새 문장이 생기지 않아, 기밀 기록에서도 관리 권한이 있으면 바로 함께 쓴다. */
	@Test void aManagerSharesAtOnceEvenFromASecretMeeting() {
		UUID old = said(manager, FACT, "fin");
		MeetingView secret = keep(member, minutes(1, 23, SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.SECRET))), line("d1", DECIDED, "3,000만 원", 3));
		assertThat(share(manager, secret, 0, old, "law")).extracting(MeetingView.Memory::state, MeetingView.Memory::agents)
				.containsExactly(MemoryState.CONFIRMED, List.of("fin", "law"));
	}

	/** [바꾸기]로 기밀 회의록의 글이 들어온 일반 기록도 승인을 기다린다. */
	@Test void aLineReplacedFromASecretDraftWaitsForApproval() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		UUID again = drafted(minutes(1, 23, SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.SECRET))), line("d1", DECIDED, "5,000만 원", 3));
		service.save(room, again, member, new SaveRequest(1, service.get(room, again, member).basis(), null, List.of(swap(saved.lines().get(0).id(), "d1", "5,000만 원"))));
		assertThat(sent(manager, saved, 0, FACT, "fin").state()).isEqualTo(MemoryState.WAITING);
	}

	// 비슷한 기억

	@Test void aSimilarMemoryIsReturnedInsteadOfSaving() {
		UUID old = said(manager, "용역비는 2,000만 원부터 승인한다", "fin");
		indexed(old);
		when(searcher.similar(any(), any(), eq(FACT))).thenReturn(List.of(old));
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));

		MeetingService.Sent asked = service.send(room, saved.id(), saved.lines().get(0).id(), manager, request(FACT, "law"));

		assertThat(asked.meeting()).isNull();
		assertThat(asked.similar()).containsExactly(new MeetingView.Similar(old, "용역비는 2,000만 원부터 승인한다", LocalDate.now(ZoneId.of("Asia/Seoul")), null,
				List.of("fin"), List.of("fin", "law"), false));
		assertThat(service.get(room, saved.id(), member).lines().get(0).memory()).isNull();

		MeetingView.Memory replaced = sent(manager, saved, 0, new SendRequest(UUID.randomUUID(), FACT, List.of("law"), old, null, false));
		assertThat(replaced).extracting(MeetingView.Memory::state, MeetingView.Memory::agents, MeetingView.Memory::share)
				.containsExactly(MemoryState.CONFIRMED, List.of("fin", "law"), false);
		assertThat(memory(old)).containsEntry("status", "REPLACED");
	}

	/** 고른 전문가 가운데 하나라도 쓰는 기억은 다른 전문가의 기억에 밀리지 않게 따로 찾는다. */
	@Test void memoriesOfAnyChosenExpertAreSearchedApartFromTheRest() {
		UUID fin = said(manager, "용역비는 2,000만 원부터 승인한다", "fin");
		UUID sol = said(manager, "출장비는 월말에 정산한다", "sol");
		indexed(fin);
		indexed(sol);
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		sent(manager, saved, 0, FACT, "fin", "law");
		verify(searcher).similar(tenant, List.of(fin), FACT);
		verify(searcher).similar(tenant, List.of(sol), FACT);
	}

	/** 같은 문장을 그 전문가가 이미 쓰면 하나 더 남기지 않는다. 일부만 쓰면 함께 쓰게 할 수 있다. */
	@Test void aSentenceAlreadyInUseIsNotSavedAgain() {
		UUID old = said(manager, FACT, "fin");
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		UUID line = saved.lines().get(0).id();
		assertThat(service.send(room, saved.id(), line, manager, request(FACT, "fin")).similar()).extracting(MeetingView.Similar::id).containsExactly(old);
		refused("MEMORY_STATE_CONFLICT", () -> service.send(room, saved.id(), line, manager, new SendRequest(UUID.randomUUID(), FACT, List.of("fin"), null, null, true)));
		refused("MEMORY_STATE_CONFLICT", () -> service.send(room, saved.id(), line, manager, new SendRequest(UUID.randomUUID(), FACT, List.of("fin"), null, old, false)));
		assertThat(memories()).isEqualTo(1);

		MeetingView.Memory shared = share(manager, saved, 0, old, "fin", "law");
		assertThat(shared).isEqualTo(new MeetingView.Memory(old, MemoryState.CONFIRMED, FACT, List.of("fin", "law"), null, "CONFIRMED", true, false, true, false));
	}

	@Test void anApprovedShareShowsTheSharedMemory() {
		UUID old = said(manager, FACT, "fin");
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		MeetingView.Memory asked = share(member, saved, 0, old, "law", "sol");
		assertThat(asked).extracting(MeetingView.Memory::state, MeetingView.Memory::agents, MeetingView.Memory::share, MeetingView.Memory::cancellable)
				.containsExactly(MemoryState.WAITING, List.of("sol", "law"), true, true);

		approve(asked.id(), null, null);

		assertThat(memoryOf(saved, 0, member)).isEqualTo(new MeetingView.Memory(old, MemoryState.CONFIRMED, FACT, List.of("sol", "fin", "law"), null, "CONFIRMED", true, false,
				true, false));
		UUID next = said(manager, "용역비는 5,000만 원부터 승인한다", old, "fin");
		assertThat(memoryOf(saved, 0, member)).extracting(MeetingView.Memory::id, MeetingView.Memory::state).containsExactly(next, MemoryState.CHANGED);
	}

	/** 부탁한 전문가가 그 뒤 빠졌으면 말로 저장한 것처럼 끝난 것이고, 다시 보낼 수 있다. */
	@Test void aShareEndsWhenTheAskedExpertIsRemoved() {
		UUID old = said(manager, FACT, "fin");
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		UUID asked = share(member, saved, 0, old, "law").id();
		approve(asked, null, null);
		memories.changeAgents(tenant, old, UUID.randomUUID(), manager, Set.of("fin", "law"), Set.of("fin"));
		assertThat(memoryOf(saved, 0, member)).extracting(MeetingView.Memory::id, MeetingView.Memory::state, MeetingView.Memory::share, MeetingView.Memory::resendable,
				MeetingView.Memory::replaceable, MeetingView.Memory::cancellable).containsExactly(asked, MemoryState.CANCELLED, true, true, false, false);
		assertThat(share(member, saved, 0, old, "law").state()).isEqualTo(MemoryState.WAITING);
	}

	/** 줄이 만든 기억을 그 줄에서 다른 전문가도 쓰게 해도, 이 줄의 기억이라 그대로 취소할 수 있다. */
	@Test void sharingItsOwnMemoryKeepsItTheLinesOwn() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		UUID own = sent(manager, saved, 0, FACT, "fin").id();
		MeetingView.Memory asked = share(member, saved, 0, own, "law");
		assertThat(asked).extracting(MeetingView.Memory::state, MeetingView.Memory::share, MeetingView.Memory::cancellable).containsExactly(MemoryState.WAITING, true, true);
		approve(asked.id(), null, null);
		MeetingView.Memory shared = memoryOf(saved, 0, manager);
		assertThat(shared).extracting(MeetingView.Memory::id, MeetingView.Memory::state, MeetingView.Memory::agents, MeetingView.Memory::share, MeetingView.Memory::cancellable)
				.containsExactly(own, MemoryState.CONFIRMED, List.of("fin", "law"), false, true);
		memories.cancel(room, own, UUID.randomUUID(), manager, shared.status());
		assertThat(memoryOf(saved, 0, manager).state()).isEqualTo(MemoryState.CANCELLED);
	}

	@Test void aSentenceWaitingForApprovalLeavesNothingToChoose() {
		UUID waiting = said(member, FACT, "fin");
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		UUID line = saved.lines().get(0).id();
		for (CurrentActor actor : List.of(manager, member)) {
			assertThat(service.send(room, saved.id(), line, actor, request(FACT, "fin")).similar()).extracting(MeetingView.Similar::id, MeetingView.Similar::waiting)
					.containsExactly(tuple(waiting, true));
			for (SendRequest chosen : List.of(new SendRequest(UUID.randomUUID(), FACT, List.of("fin"), null, null, true),
					new SendRequest(UUID.randomUUID(), FACT, List.of("fin"), waiting, null, false), new SendRequest(UUID.randomUUID(), FACT, List.of("fin"), null, waiting, false)))
				refused("MEMORY_STATE_CONFLICT", () -> service.send(room, saved.id(), line, actor, chosen));
		}
		assertThat(memories()).isEqualTo(1);
	}

	@Test void aShareAlreadyWaitingIsNotAskedTwice() {
		UUID old = said(manager, FACT, "fin");
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3), line("d2", DECIDED, "출장비", 8));
		share(member, saved, 0, old, "law");
		refused("MEMORY_SHARE_WAITING", () -> share(member, saved, 1, old, "law"));
	}

	/** 다른 조직이나 다른 고객사의 기억은 바꾸거나 함께 쓸 수 없다. */
	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void memoriesOfAnotherNodeOrTenantAreRefused(boolean sameTenant) {
		UUID other = said(manager, "남의 문장", "fin");
		if (sameTenant) jdbc.update("update knw_mem set wrk_node_id = ? where id = ?", node(), other);
		else {
			UUID company = tenants.saveAndFlush(new Tenant("t-" + UUID.randomUUID(), "다른 회사", TenantStatus.ACTIVE)).getId();
			WorkspaceNode root = nodes.saveAndFlush(WorkspaceNode.root(company, "다른 회사"));
			jdbc.update("update knw_mem set tnn_id = ?, wrk_node_id = ? where id = ?", company, nodes.saveAndFlush(WorkspaceNode.child(company, root.getId(), root.getPath(),
					"n-" + UUID.randomUUID(), WorkspaceNodeKind.ORG, "다른 팀", WorkspaceNodeStatus.ACTIVE)).getId(), other);
		}
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		UUID line = saved.lines().get(0).id();
		String row = "select m::text from knw_mem m where id = ?";
		String before = jdbc.queryForObject(row, String.class, other);
		for (CurrentActor actor : List.of(manager, member)) {
			refused("MEMORY_STATE_CONFLICT", () -> service.send(room, saved.id(), line, actor, new SendRequest(UUID.randomUUID(), FACT, List.of("law"), other, null, false)));
			Runnable sharing = () -> service.send(room, saved.id(), line, actor, new SendRequest(UUID.randomUUID(), FACT, List.of("law"), null, other, false));
			if (sameTenant) refused("MEMORY_STATE_CONFLICT", sharing);
			else status(HttpStatus.NOT_FOUND, sharing);
		}
		assertThat(jdbc.queryForObject(row, String.class, other)).isEqualTo(before);
		assertThat(memoryOf(saved, 0, manager)).isNull();
		assertThat(jdbc.queryForObject("select count(*) from knw_mem where thr_id = ?", Integer.class, room)).isEqualTo(1);
	}

	/** 앞날부터 바뀌는 대체가 끼어도 끝까지 따라가고, 대체를 되돌리면 옛 줄은 다시 쓰이고 새 줄은 끝난 것이다. */
	@Test void aReplacementStartingLaterIsFollowedAndCanBeUndone() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3), line("d2", DECIDED, "5,000만 원", 8));
		UUID old = sent(manager, saved, 0, "하나", "fin").id();
		jdbc.update("update thr_mtn_item set vld_from = '2099-01-01' where id = ?", saved.lines().get(1).id());
		UUID later = sent(manager, saved, 1, new SendRequest(UUID.randomUUID(), "둘", List.of("fin"), old, null, false)).id();
		assertThat(memoryOf(saved, 0, member)).extracting(MeetingView.Memory::id, MeetingView.Memory::state, MeetingView.Memory::startsOn)
				.containsExactly(later, MemoryState.CHANGED, LocalDate.of(2099, 1, 1));
		UUID last = said(manager, "셋", later, "fin");
		for (int line : List.of(0, 1)) assertThat(memoryOf(saved, line, member)).extracting(MeetingView.Memory::id, MeetingView.Memory::state)
				.containsExactly(last, MemoryState.CHANGED);

		undoReplacing(later);
		assertThat(memoryOf(saved, 1, member)).extracting(MeetingView.Memory::id, MeetingView.Memory::state).containsExactly(later, MemoryState.CONFIRMED);
		undoReplacing(old);
		assertThat(memoryOf(saved, 0, member)).extracting(MeetingView.Memory::id, MeetingView.Memory::state).containsExactly(old, MemoryState.CONFIRMED);
		assertThat(memoryOf(saved, 1, member)).extracting(MeetingView.Memory::id, MeetingView.Memory::state, MeetingView.Memory::resendable)
				.containsExactly(later, MemoryState.CANCELLED, true);
	}

	/** 같은 회의의 다른 줄이 만든 기억을 함께 써도, 이 줄에서 취소하면 그 줄의 것까지 없어지므로 취소할 수 없다. */
	@Test void aMemoryAnotherLineMadeIsNotCancelledFromThisOne() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3), line("d2", DECIDED, "계약서에도 적는다", 8));
		MeetingView.Memory first = sent(manager, saved, 0, FACT, "fin");
		assertThat(share(manager, saved, 1, first.id(), "law")).extracting(MeetingView.Memory::id, MeetingView.Memory::share, MeetingView.Memory::cancellable)
				.containsExactly(first.id(), true, false);
		assertThat(memoryOf(saved, 0, manager)).extracting(MeetingView.Memory::share, MeetingView.Memory::cancellable).containsExactly(false, true);
	}

	// 보낸 뒤의 상태

	@Test void aSentMemoryShowsWhatHappenedToIt() {
		CurrentActor other = join(actor());
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		UUID line = saved.lines().get(0).id();

		MeetingView.Memory first = sent(member, saved, 0, "하나", "fin");
		assertThat(memoryOf(saved, 0, other).cancellable()).isFalse();
		assertThat(memoryOf(saved, 0, manager).cancellable()).isTrue();
		memories.cancel(room, first.id(), UUID.randomUUID(), member, first.status());
		ended(saved, first.id(), MemoryState.WITHDRAWN, "하나");

		UUID rejected = sent(member, saved, 0, "둘", "fin").id();
		memories.reject(tenant, rejected, UUID.randomUUID(), manager, "아님");
		ended(saved, rejected, MemoryState.REJECTED, "둘");

		UUID overdue = sent(member, saved, 0, "셋", "fin").id();
		jdbc.update("update knw_mem set exp_at = now() - interval '1 second' where id = ?", overdue);
		ended(saved, overdue, MemoryState.EXPIRED, "셋");
		memories.expire();
		ended(saved, overdue, MemoryState.EXPIRED, "셋");

		UUID edited = sent(member, saved, 0, "넷", "fin").id();
		approve(edited, "넷을 고침", null);
		assertThat(memoryOf(saved, 0, member)).isEqualTo(new MeetingView.Memory(edited, MemoryState.CHANGED, "넷을 고침", List.of("fin"), null, "CONFIRMED", false, false,
				true, false));

		// 관리자가 다시 고치면 뒤를 이은 기억을 따라간다.
		memories.rewrite(tenant, edited, UUID.randomUUID(), manager, team, "넷을 또 고침", null);
		MeetingView.Memory next = memoryOf(saved, 0, manager);
		assertThat(next).extracting(MeetingView.Memory::state, MeetingView.Memory::text, MeetingView.Memory::cancellable)
				.containsExactly(MemoryState.CHANGED, "넷을 또 고침", false);
		assertThat(next.id()).isNotEqualTo(edited);
		memories.withdraw(tenant, next.id(), UUID.randomUUID(), manager, team, null);
		assertThat(memoryOf(saved, 0, member)).as("취소하면 옛 기억이 되살아난다").extracting(MeetingView.Memory::id, MeetingView.Memory::state)
				.containsExactly(edited, MemoryState.CHANGED);
		memories.withdraw(tenant, edited, UUID.randomUUID(), manager, team, null);
		ended(saved, edited, MemoryState.CANCELLED, "넷을 고침");

		UUID moved = sent(member, saved, 0, "다섯", "fin").id();
		approve(moved, "다섯을 고침", node());
		assertThat(memoryOf(saved, 0, manager)).as("다른 조직의 문장은 싣지 않는다").isEqualTo(new MeetingView.Memory(moved, MemoryState.ELSEWHERE, null, List.of(), null,
				"CONFIRMED", false, false, false, false));
		conflict(() -> service.send(room, saved.id(), line, manager, request("여섯", "fin")));
	}

	@Test void endedOnesCanBeSentAgainAndLiveOnesCannot() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		UUID line = saved.lines().get(0).id();
		MeetingView.Memory waiting = sent(member, saved, 0, "하나", "fin");
		conflict(() -> service.send(room, saved.id(), line, manager, request("둘", "fin")));
		memories.cancel(room, waiting.id(), UUID.randomUUID(), member, "CANDIDATE");
		MeetingView.Memory live = sent(manager, saved, 0, "둘", "fin");
		conflict(() -> service.send(room, saved.id(), line, manager, request("셋", "fin")));
		conflict(() -> service.send(room, saved.id(), line, manager, new SendRequest(UUID.randomUUID(), "셋", List.of("fin"), null, null, true)));

		MeetingView.Memory next = sent(manager, saved, 0, new SendRequest(UUID.randomUUID(), "셋", List.of("fin"), live.id(), null, false));

		assertThat(next.state()).isEqualTo(MemoryState.CONFIRMED);
		assertThat(memory(live.id())).containsEntry("status", "REPLACED");
	}

	/** 바꾸려던 요청이 반려돼도 앞서 보낸 것은 쓰인다. 그것이 보여야 다시 보낼 때 둘이 되지 않는다. */
	@Test void aRejectedReplacementShowsTheMemoryStillInUse() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		UUID live = sent(manager, saved, 0, "하나", "fin").id();
		UUID next = sent(member, saved, 0, new SendRequest(UUID.randomUUID(), "둘", List.of("fin"), live, null, false)).id();
		assertThat(memoryOf(saved, 0, member)).extracting(MeetingView.Memory::id, MeetingView.Memory::state).containsExactly(next, MemoryState.WAITING);
		memories.reject(tenant, next, UUID.randomUUID(), manager, "아님");
		assertThat(memoryOf(saved, 0, member)).extracting(MeetingView.Memory::id, MeetingView.Memory::state, MeetingView.Memory::replaceable)
				.containsExactly(live, MemoryState.CONFIRMED, true);
		conflict(() -> service.send(room, saved.id(), saved.lines().get(0).id(), manager, request("셋", "fin")));
	}

	@Test void editingALineLeavesTheMemory() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		UUID id = sent(manager, saved, 0, FACT, "fin").id();
		UUID line = saved.lines().get(0).id();
		MeetingView edited = service.save(room, saved.id(), member, edit(saved, change(line, DECIDED, "5,000만 원", false)));
		assertThat(edited.lines().get(0).memory()).extracting(MeetingView.Memory::id, MeetingView.Memory::text, MeetingView.Memory::state)
				.containsExactly(id, FACT, MemoryState.CONFIRMED);
		service.delete(room, saved.id(), member, edited.version());
		assertThat(memory(id)).containsEntry("status", "CONFIRMED").containsEntry("fact", FACT);
	}

	/** 줄의 시작일만 고쳤어도 기억을 바꿀 수 있다. 바뀌는 것이 없으면 거절한다. */
	@Test void onlyTheStartDateOfALineCanReplaceItsMemory() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		UUID line = saved.lines().get(0).id();
		UUID id = sent(manager, saved, 0, FACT, "fin").id();
		refused("MEMORY_STATE_CONFLICT", () -> service.send(room, saved.id(), line, manager, new SendRequest(UUID.randomUUID(), FACT, List.of("fin"), id, null, false)));
		jdbc.update("update thr_mtn_item set vld_from = '2099-01-01' where id = ?", line);
		assertThat(sent(manager, saved, 0, new SendRequest(UUID.randomUUID(), FACT, List.of("fin"), id, null, false))).extracting(MeetingView.Memory::startsOn)
				.isEqualTo(LocalDate.of(2099, 1, 1));
	}

	/** 이미 쓰이는 기억을 지난 날부터로 바꾸라는 것은 바뀌는 것이 없다. */
	@Test void aPastStartDateDoesNotReplaceAMemoryAlreadyInUse() {
		UUID old = said(manager, FACT, "fin");
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		UUID line = saved.lines().get(0).id();
		for (LocalDate since : List.of(LocalDate.of(2020, 1, 1), LocalDate.now(ZoneId.of("Asia/Seoul")))) {
			jdbc.update("update thr_mtn_item set vld_from = ? where id = ?", since, line);
			for (CurrentActor actor : List.of(manager, member))
				refused("MEMORY_STATE_CONFLICT", () -> service.send(room, saved.id(), line, actor, new SendRequest(UUID.randomUUID(), FACT, List.of("fin"), old, null, false)));
		}
		assertThat(memories()).isEqualTo(1);
	}

	/** 다음 회의의 초안에도 지난 줄의 기억이 어느 기록의 것이고 지금 어떤지 온다. */
	@Test void theDraftShowsTheMemoryOfTheEarlierLine() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		MeetingView.Memory waiting = sent(member, saved, 0, FACT, "fin");
		UUID next = drafted(minutes(1, 40), new DraftLine("d1", new Text("안건", DECIDED, "5,000만 원", null, List.of(), null, null, null, null), seqs(30), at(30),
				saved.lines().get(0).id()), line("d2", DECIDED, "3,000만 원", 3));
		List<MeetingView.Draft> draft = service.get(room, next, member).draft();
		for (MeetingView.Ref ref : List.of(draft.get(0).previous().line(), draft.get(1).saved()))
			assertThat(ref).extracting(MeetingView.Ref::meetingId, MeetingView.Ref::memory).containsExactly(saved.id(), waiting);
	}

	// 저장 표시와 승인 화면

	/** 회의에서 보낸 것은 말로 저장한 것처럼 보이지 않는다. 줄이나 기록을 지운 뒤에도 그렇다. */
	@Test void memoriesSentFromAMeetingAreNotShownUnderTheAnswer() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3), line("d2", DECIDED, "출장비", 8));
		UUID confirmed = sent(manager, saved, 0, FACT, "fin").id();
		sent(member, saved, 1, "출장비는 월말에 정산한다", "fin");
		assertThat(shownUnder(answer)).isEmpty();
		memories.rewrite(tenant, confirmed, UUID.randomUUID(), manager, team, "고친 문장", null);
		assertThat(shownUnder(answer)).isEmpty();
		service.delete(room, saved.id(), member, saved.version());
		assertThat(shownUnder(answer)).isEmpty();
	}

	/** 같은 회의록 답변에서 말로 저장한 것은, 나중에 회의의 줄이 함께 쓰게 돼도 그대로 보인다. */
	@Test void aMemorySavedByWordsInTheSameAnswerStillIs() {
		UUID words = said(manager, FACT, answer, null, "fin");
		assertThat(shownUnder(answer)).containsExactly(words);
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		share(manager, saved, 0, words, "law");
		assertThat(shownUnder(answer)).containsExactly(words);
	}

	@Test void theApproverSeesThatItCameFromAMeeting() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3, 5), written(DECIDED, "출장비"));
		UUID discussed = sent(member, saved, 0, FACT, "fin").id();
		UUID written = sent(member, saved, 1, "출장비는 월말에 정산한다", "fin").id();
		UUID words = said(member, "말로 남긴 것", answer, null, "fin");
		assertThat(source(discussed).meeting()).isEqualTo(KnowledgeMemoriesView.Meeting.DISCUSSED);
		assertThat(source(discussed).messages()).filteredOn(KnowledgeMemoriesView.Message::origin).extracting(KnowledgeMemoriesView.Message::content).containsExactly("말 5");
		assertThat(source(written).meeting()).isEqualTo(KnowledgeMemoriesView.Meeting.WRITTEN);
		assertThat(source(written).messages()).filteredOn(KnowledgeMemoriesView.Message::origin).extracting(KnowledgeMemoriesView.Message::content)
				.containsExactly("@SOL 회의록 써줘");
		assertThat(source(words).meeting()).isNull();
		assertThat(reads.history(key(), discussed).events().get(0).after().get("meeting").asBoolean()).isTrue();

		// 관리자가 고친 기억에 이의가 와도 출처는 그 회의다.
		approve(discussed, null, null);
		memories.rewrite(tenant, discussed, UUID.randomUUID(), manager, team, "고친 문장", null);
		UUID next = memoryOf(saved, 0, member).id();
		memories.object(room, next, UUID.randomUUID(), member, "틀림", null);
		assertThat(source(next).meeting()).isEqualTo(KnowledgeMemoriesView.Meeting.DISCUSSED);
	}

	// 완전 삭제

	/** 줄이 만든 기억이 없어지면 그 뒤 고친 글도 남지 않는다. 다른 줄은 그대로다. */
	@Test void aPurgedMemoryClearsItsLine() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3), line("d2", DECIDED, "출장비", 12));
		UUID id = sent(manager, saved, 0, FACT, "fin").id();
		UUID kept = sent(manager, saved, 1, "출장비는 월말에 정산한다", "fin").id();

		memories.purge(tenant, id, UUID.randomUUID(), manager, "CONFIRMED");

		assertThat(contents(saved)).containsExactly(null, "출장비");
		assertThat(service.get(room, saved.id(), member).lines()).extracting(MeetingView.Line::id).containsExactly(saved.lines().get(1).id());
		assertThat(jdbc.queryForMap("select tpc, rsn, opt_json, own from thr_mtn_item where id = ?", saved.lines().get(0).id()).values()).containsOnlyNulls();
		assertThat(memory(kept)).containsEntry("status", "CONFIRMED");
		// 옛 글을 열어 둔 사람이 저장해도 되살아나지 않는다.
		conflict(() -> service.save(room, saved.id(), member, edit(saved, change(saved.lines().get(0).id(), DECIDED, "3,000만 원", false))));
	}

	/** 있던 기억을 함께 쓰려고 이은 줄은 글이 지우는 문장과 같을 때만 비운다. 부탁해 승인됐든, 반려됐든, 관리자가 바로 했든 같다. */
	@Test void purgingASharedMemoryClearsOnlyLinesWithTheSameSentence() {
		UUID old = said(manager, FACT, "fin");
		MeetingView saved = keep(member, answer, line("d1", DECIDED, FACT, 3), line("d2", DECIDED, "5,000만 원", 5), line("d3", DECIDED, FACT, 7),
				line("d4", DECIDED, "7,000만 원", 9), line("d5", DECIDED, "9,000만 원", 11));
		approve(share(member, saved, 0, old, "law").id(), null, null);
		share(manager, saved, 2, old, "sol");
		share(manager, saved, 3, old, "common");
		memories.changeAgents(tenant, old, UUID.randomUUID(), manager, Set.of("common"), Set.of("fin"));
		memories.reject(tenant, share(member, saved, 1, old, "law").id(), UUID.randomUUID(), manager, "아님");
		approve(share(member, saved, 4, old, "sol").id(), null, null);

		memories.purge(tenant, old, UUID.randomUUID(), manager, "CONFIRMED");

		assertThat(contents(saved)).containsExactly(null, "5,000만 원", null, "7,000만 원", "9,000만 원");
		assertThat(service.get(room, saved.id(), member).lines()).extracting(MeetingView.Line::memory).containsOnlyNulls();
		assertThat(jdbc.queryForList("select cardinality(mem_id) from thr_mtn_item where mtn_id = ? and deleted_at is null", Integer.class, saved.id())).containsOnly(0);
	}

	/** 남의 기억을 함께 쓰려던 요청이 반려된 뒤 자기 문장으로 보냈으면, 그 남의 기억을 지워도 줄과 자기 기억은 그대로다. */
	@Test void purgingAMemoryOnceAskedForKeepsTheLinesOwnMemory() {
		UUID old = said(manager, FACT, "fin");
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "5,000만 원", 3));
		memories.reject(tenant, share(member, saved, 0, old, "law").id(), UUID.randomUUID(), manager, "아님");
		MeetingView.Memory own = sent(manager, saved, 0, "용역비는 5,000만 원부터 승인한다", "law");
		memories.purge(tenant, old, UUID.randomUUID(), manager, "CONFIRMED");
		assertThat(contents(saved)).containsExactly("5,000만 원");
		assertThat(memoryOf(saved, 0, manager)).isEqualTo(own);
	}

	/** 줄을 고치는 중에 완전 삭제하면 기다렸다가 고친 글까지 비운다. */
	@Test void purgingWaitsForALineBeingEditedAndClearsIt() throws Exception {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		UUID line = saved.lines().get(0).id();
		UUID id = sent(manager, saved, 0, FACT, "fin").id();
		assertThat(whileHolding("update thr_mtn_item set content = '고친 글' where id = '" + line + "'", () -> {
			memories.purge(tenant, id, UUID.randomUUID(), manager, "CONFIRMED");
			return "지움";
		})).isEqualTo("지움");
		assertThat(jdbc.queryForObject("select content from thr_mtn_item where id = ?", String.class, line)).isNull();
	}

	/**
	 * 완전 삭제가 줄을 비우지 않는 앞 버전으로 되돌렸다가 다시 올릴 때 돌리는 SQL. 줄이 만든 기억이 지워진 것만 비운다. 함께 쓰기로만 이은 줄은 지운 문장이
	 * 남아 있지 않아 견줄 수 없으므로 찾아만 준다.
	 */
	@Test void theCleanupAfterRollingBackClearsOnlyLinesThatMadeThePurgedMemory() {
		UUID old = said(manager, "용역비는 2,000만 원부터 승인한다", "fin");
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3), line("d2", DECIDED, "출장비", 8), line("d3", DECIDED, "5,000만 원", 9));
		UUID purged = sent(manager, saved, 0, FACT, "fin").id();
		sent(manager, saved, 1, "출장비는 월말에 정산한다", "fin");
		share(manager, saved, 2, old, "law");
		jdbc.update("update knw_mem set status = 'CANCELLED', fact = null, salt = null where id in (?, ?)", purged, old);
		jdbc.update("""
				update thr_mtn_item i set tpc = null, content = null, rsn = null, opt_json = null, own = null, deleted_at = now()
				where i.deleted_at is null and exists (
				  select 1 from knw_mem m join knw_adt a on a.tnn_id = m.tnn_id and a.trg_kind = 'MEMORY' and a.trg_id = m.id and a.evt_kind = 'CREATED'
				  where m.id = any(i.mem_id) and m.tnn_id = i.tnn_id and m.fact is null
				    and a.aft_json ->> 'lineId' = i.id::text and a.aft_json ->> 'sharedWith' is null)""");
		assertThat(contents(saved)).containsExactly(null, "출장비", "5,000만 원");
		assertThat(jdbc.queryForList("""
				select i.id, i.mtn_id, i.content from thr_mtn_item i
				where i.deleted_at is null and exists (select 1 from knw_mem m where m.id = any(i.mem_id) and m.fact is null)""")).extracting(row -> row.get("id"))
				.contains(saved.lines().get(2).id()).doesNotContain(saved.lines().get(0).id(), saved.lines().get(1).id());
	}

	// 다시 보내기와 겹친 요청

	/** 응답을 잃고 같은 몸으로 다시 보내면 한 번만 저장된다. 그사이 줄을 고쳤어도 같은 요청이다. */
	@Test void aResentRequestSavesOnce() {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3), line("d2", DECIDED, "출장비", 8));
		UUID line = saved.lines().get(0).id();
		SendRequest request = request(FACT, "fin", "law");
		MeetingView.Memory first = sent(manager, saved, 0, request);
		assertThat(sent(manager, saved, 0, request)).isEqualTo(first);
		jdbc.update("update thr_mtn_item set vld_from = '2027-01-01' where id = ?", line);
		assertThat(sent(manager, saved, 0, request)).isEqualTo(first);
		assertThat(memories()).isEqualTo(1);
		assertThat(jdbc.queryForObject("select cardinality(mem_id) from thr_mtn_item where id = ?", Integer.class, line)).isEqualTo(1);

		for (SendRequest changed : List.of(new SendRequest(request.requestId(), "다른 문장", request.agents(), null, null, false),
				new SendRequest(request.requestId(), FACT, List.of("fin"), null, null, false)))
			assertThatThrownBy(() -> service.send(room, saved.id(), line, manager, changed)).isInstanceOf(KnowledgeRequestConflictException.class);
		assertThatThrownBy(() -> service.send(room, saved.id(), saved.lines().get(1).id(), manager, request)).isInstanceOf(KnowledgeRequestConflictException.class);
	}

	@Test void aResentShareIsDoneOnce() {
		UUID old = said(manager, FACT, "fin");
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3), line("d2", DECIDED, "출장비", 8));
		SendRequest direct = new SendRequest(UUID.randomUUID(), FACT, List.of("law"), null, old, false);
		assertThat(sent(manager, saved, 0, direct)).isEqualTo(sent(manager, saved, 0, direct));
		SendRequest waiting = new SendRequest(UUID.randomUUID(), FACT, List.of("sol"), null, old, false);
		assertThat(sent(member, saved, 1, waiting)).isEqualTo(sent(member, saved, 1, waiting));
		assertThat(memories()).isEqualTo(2);
	}

	@Test void theSameRequestTwiceAtOnceSavesOnce() throws Exception {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		SendRequest request = request(FACT, "fin");
		assertThat(together(() -> sent(manager, saved, 0, request), () -> sent(manager, saved, 0, request))).hasSize(2).allSatisfy(result ->
				assertThat(result).isInstanceOf(MeetingView.Memory.class));
		assertThat(memories()).isEqualTo(1);
	}

	/** 두 사람이 다른 문장으로 함께 보내도, 같은 문장으로 함께 보내도 하나만 남고 뒤 사람은 거절된다. 승인을 기다리는 것이어도 그렇다. */
	@ParameterizedTest
	@CsvSource({ "true,하나,둘", "false,하나,둘", "true,하나,하나", "false,하나,하나" })
	void twoPeopleSendingOneLineLeaveOneMemory(boolean direct, String one, String two) throws Exception {
		CurrentActor other = join(actor());
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		UUID line = saved.lines().get(0).id();
		when(manage.hasDirectManage(eq(other.subject()), any())).thenReturn(direct);
		List<Object> results = together(() -> service.send(room, saved.id(), line, direct ? manager : member, request(one, "fin")),
				() -> service.send(room, saved.id(), line, other, request(two, "fin")));
		assertThat(results).filteredOn(MeetingService.Sent.class::isInstance).hasSize(1);
		assertThat(results).filteredOn(ThreadDocumentException.class::isInstance).hasSize(1).first()
				.extracting(error -> ((ThreadDocumentException) error).getCode()).isEqualTo("MEETING_STATE_CONFLICT");
		assertThat(memories()).isEqualTo(1);
		assertThat(memoryOf(saved, 0, member).state()).isEqualTo(direct ? MemoryState.CONFIRMED : MemoryState.WAITING);
	}

	/** 보내는 사이 기록이나 줄이 지워지거나, 안 정한 것이 되거나, 시작일이나 등급이 바뀌면 기억이 남지 않는다. */
	@ParameterizedTest
	@ValueSource(strings = { "update thr_mtn_item set tpc = null, content = null, rsn = null, opt_json = null, own = null, deleted_at = now() where id = '%1$s'",
			"update thr_mtn_item set kind = 'OPEN' where id = '%1$s'", "update thr_mtn_item set vld_from = '2027-01-01' where id = '%1$s'",
			"update thr_mtn_item set content = '기밀 글' where id = '%1$s'; update thr_mtn set grd_json = '%2$s' where id = '%3$s'" })
	void aLineChangedWhileSendingLeavesNoMemory(String change) throws Exception {
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		UUID line = saved.lines().get(0).id();
		String secret = SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.SECRET)).toJson(json);
		Object result = whileHolding(change.formatted(line, secret, saved.id()), () -> service.send(room, saved.id(), line, manager, request(FACT, "fin")));
		assertThat(result).isInstanceOfSatisfying(ThreadDocumentException.class, error -> assertThat(error.getCode()).isEqualTo("MEETING_STATE_CONFLICT"));
		assertThat(memories()).isZero();
	}

	/** 바꾸거나 함께 쓰려던 기억이 보내는 사이 끝나면 저장하지 않는다. */
	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void aMemoryEndedWhileSendingIsNotReplacedOrShared(boolean replacing) throws Exception {
		UUID old = said(manager, "용역비는 2,000만 원부터 승인한다", "fin");
		MeetingView saved = keep(member, answer, line("d1", DECIDED, "3,000만 원", 3));
		SendRequest request = new SendRequest(UUID.randomUUID(), FACT, List.of("law"), replacing ? old : null, replacing ? null : old, false);
		Object result = whileHolding("update knw_mem set status = 'CANCELLED' where id = '" + old + "'",
				() -> service.send(room, saved.id(), saved.lines().get(0).id(), manager, request));
		assertThat(result).isInstanceOfSatisfying(ThreadDocumentException.class, error -> assertThat(error.getCode()).isEqualTo("MEMORY_STATE_CONFLICT"));
		assertThat(memories()).isEqualTo(1);
		assertThat(memoryOf(saved, 0, member)).isNull();
	}

	private void undoReplacing(UUID memory) {
		reverts.revert(key(), manager, jdbc.queryForObject("select max(seq) from knw_adt where trg_kind = 'MEMORY' and trg_id = ? and evt_kind = 'REPLACED'", Long.class,
				memory), UUID.randomUUID(), null);
	}

	private List<String> contents(MeetingView meeting) {
		return jdbc.queryForList("select content from thr_mtn_item where mtn_id = ? order by item_seq", String.class, meeting.id());
	}

	private static SendRequest request(String fact, String... agents) {
		return new SendRequest(UUID.randomUUID(), fact, List.of(agents), null, null, false);
	}

	private MeetingView.Memory sent(CurrentActor actor, MeetingView meeting, int line, String fact, String... agents) {
		return sent(actor, meeting, line, request(fact, agents));
	}

	private MeetingView.Memory share(CurrentActor actor, MeetingView meeting, int line, UUID target, String... agents) {
		return sent(actor, meeting, line, new SendRequest(UUID.randomUUID(), FACT, List.of(agents), null, target, false));
	}

	/** 보낸 뒤 그 줄의 기억. */
	private MeetingView.Memory sent(CurrentActor actor, MeetingView meeting, int line, SendRequest request) {
		UUID id = meeting.lines().get(line).id();
		MeetingService.Sent sent = service.send(room, meeting.id(), id, actor, request);
		assertThat(sent.similar()).isEmpty();
		return sent.meeting().lines().stream().filter(each -> each.id().equals(id)).findFirst().orElseThrow().memory();
	}

	private MeetingView.Memory memoryOf(MeetingView meeting, int line, CurrentActor viewer) {
		return service.get(room, meeting.id(), viewer).lines().get(line).memory();
	}

	private void ended(MeetingView meeting, UUID id, MemoryState state, String text) {
		assertThat(memoryOf(meeting, 0, manager)).extracting(MeetingView.Memory::id, MeetingView.Memory::state, MeetingView.Memory::text, MeetingView.Memory::cancellable,
				MeetingView.Memory::replaceable, MeetingView.Memory::resendable).containsExactly(id, state, text, false, false, true);
	}

	/** 다른 답변에서 말로 저장한 기억. */
	private UUID said(CurrentActor actor, String fact, String agent) {
		return said(actor, fact, UUID.randomUUID(), null, agent);
	}

	private UUID said(CurrentActor actor, String fact, UUID replaces, String agent) {
		return said(actor, fact, UUID.randomUUID(), replaces, agent);
	}

	private UUID said(CurrentActor actor, String fact, UUID from, UUID replaces, String agent) {
		return memories.save(new ThreadMemoryService.Save(room, actor, UUID.randomUUID(), UUID.randomUUID(), from, Agent.FIN, List.of(agent), fact, null,
				replaces == null ? null : replaces.toString(), false, id -> true, () -> false, SeenGrade.NONE, null)).saved().id();
	}

	private void indexed(UUID id) {
		jdbc.update("update knw_mem set idx_status = 'DONE', emb_mdl = 'model' where id = ?", id);
	}

	private void approve(UUID id, String fact, UUID node) {
		memories.confirm(tenant, id, UUID.randomUUID(), manager, new ThreadMemoryService.Approval(fact, node, false, null));
	}

	private Map<String, Object> memory(UUID id) {
		return jdbc.queryForMap("select * from knw_mem where id = ?", id);
	}

	private int memories() {
		return jdbc.queryForObject("select count(*) from knw_mem where tnn_id = ?", Integer.class, tenant);
	}

	private String audit(UUID id, String action) {
		return jdbc.queryForObject("select aft_json::text from knw_adt where trg_id = ? and evt_kind = ?", String.class, id, action);
	}

	private List<UUID> shownUnder(UUID answer) {
		return memories.byAnswer(List.of(answer), member.subject()).getOrDefault(answer, List.of()).stream().map(MemoryView::id).toList();
	}

	private KnowledgeMemoriesView.Source source(UUID id) {
		return reads.source(key(), id, manager);
	}

	private String key() {
		return jdbc.queryForObject("select tnn_key from tnn where id = ?", String.class, tenant);
	}

	private UUID node() {
		WorkspaceNode root = nodes.findById(nodes.findById(team).orElseThrow().getParentId()).orElseThrow();
		return nodes.saveAndFlush(WorkspaceNode.child(tenant, root.getId(), root.getPath(), "n-" + UUID.randomUUID(), WorkspaceNodeKind.ORG, "영업팀",
				WorkspaceNodeStatus.ACTIVE)).getId();
	}

	/** 이 변경을 커밋하기 전에 call을 불러, 기다리게 한 뒤 커밋한다. */
	private Object whileHolding(String change, Callable<?> call) throws Exception {
		Future<?> running;
		try (Connection held = connect()) {
			execute(held, change);
			running = threads.submit(call);
			awaitLockWaits(1);
			held.commit();
		}
		return result(running);
	}

	// ------------------------------------------------------------------ 도우미

	private List<Runnable> calls(CurrentActor actor, MeetingView saved) {
		return List.of(() -> start(actor, answer), () -> service.get(room, saved.id(), actor), () -> service.list(room, actor), () -> service.retry(room, saved.id(), actor),
				() -> service.save(room, saved.id(), actor, edit(saved, written(TODO, "할 일"))), () -> service.delete(room, saved.id(), actor, saved.version()));
	}

	private MeetingView start(CurrentActor actor, UUID answer) {
		return service.start(room, answer, actor);
	}

	/** 초안의 줄을 그대로 남긴다. 직접 쓴 줄은 초안에 없는 것이다. */
	private MeetingView keep(CurrentActor actor, UUID answer, Object... lines) {
		UUID id = drafted(answer, Arrays.stream(lines).filter(DraftLine.class::isInstance).toArray(DraftLine[]::new));
		MeetingView draft = service.get(room, id, actor);
		return service.save(room, id, actor, new SaveRequest(draft.version(), draft.basis(), Arrays.stream(lines).map(line -> line instanceof DraftLine from
				? pick(from.key(), from.line().kind(), from.line().text()) : (LineRequest) line).toList(), List.of()));
	}

	private UUID drafted(UUID answer, DraftLine... lines) {
		UUID id = start(member, answer).id();
		jdbc.update("update thr_mtn set status = 'DRAFTED', ver = ver + 1, drf_json = ?::jsonb where id = ?",
				json.writeValueAsString(new MeetingService.Draft(1, 1, 0, false, List.of(lines))), id);
		return id;
	}

	private void failed(UUID id) {
		jdbc.update("update thr_mtn set status = 'FAILED', ver = ver + 1, drf_json = ?::jsonb where id = ?",
				json.writeValueAsString(new MeetingService.Draft(1, 2, 0, false, List.of(line("d1", DECIDED, "앞 조각의 줄", 3)))), id);
	}

	private static DraftLine line(String key, Kind kind, String text, long... messages) {
		return new DraftLine(key, new Text("안건", kind, text, null, List.of(), null, null, null, null), seqs(messages), at(messages[messages.length - 1]), null);
	}

	private static LineRequest pick(String key, Kind kind, String text) {
		return request(key, "안건", kind.name(), text, null, null, List.of());
	}

	private static LineRequest written(Kind kind, String text) {
		return pick(null, kind, text);
	}

	private static LineRequest request(String key, String topic, String kind, String text, String since, String due, List<String> agents) {
		return new LineRequest(null, null, key, null, null, topic, kind, text, null, null, since, null, due, agents);
	}

	private static LineRequest swap(UUID line, String key, String text) {
		return new LineRequest(null, line, key, null, null, "안건", "DECIDED", text, null, null, null, null, null, List.of());
	}

	private static LineRequest change(UUID id, Kind kind, String text, boolean closed) {
		return new LineRequest(id, null, null, null, closed, "안건", kind.name(), text, null, null, null, null, null, List.of());
	}

	private static SaveRequest edit(MeetingView meeting, LineRequest... lines) {
		return new SaveRequest(meeting.version(), null, List.of(lines), List.of());
	}

	private static TreeSet<Long> seqs(long... messages) {
		return LongStream.of(messages).boxed().collect(Collectors.toCollection(TreeSet::new));
	}

	private MsgItem.MeetingRef meetingOf(UUID answer) {
		return history.listMessagesForParticipant(room, null, true, member.subject()).filter(item -> item.id().equals(answer)).blockFirst().meeting();
	}

	/** from~to에 없는 말을 채우고, 그 구간을 읽은 회의록 답변을 남긴다. */
	private UUID minutes(int from, int to) {
		return minutes(from, to, SeenGrade.NONE);
	}

	private UUID minutes(int from, int to, SeenGrade seen) {
		Integer last = jdbc.queryForObject("select coalesce(max(seq), 0) from msg where thr_id = ?", Integer.class, room);
		if (last == 0) for (int seq = from; seq <= to; seq++) say(seq, "말 " + seq);
		int next = Math.max(last, to) + 1;
		return message(next + 1, "AGENT", say(next, "@SOL 회의록 써줘"), "COMPLETE", "회의록", "[[" + from + "," + to + "]]", seen, null);
	}

	private UUID say(long seq, String text) {
		return message(seq, "HUMAN", null, "COMPLETE", text, null, null, members.findByThrIdAndUserIdAndStatus(room, member.userId(),
				ThrMbrStatus.ACTIVE).orElseThrow().getId());
	}

	private UUID message(long seq, String kind, UUID request, String status, String content, String spans, SeenGrade seen, UUID author) {
		UUID id = UUID.randomUUID();
		OffsetDateTime at = at(seq).atOffset(ZoneOffset.UTC);
		jdbc.update("insert into msg(id, thr_id, seq, ath_kind, thr_mbr_id, rpl_msg_id, status, content, pyl_json, grd_json, created_at, completed_at)"
				+ " values (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?)", id, room, seq, kind, author, request, status, content,
				spans == null ? null : "{" + (answering == null ? "" : "\"model\":\"" + answering + "\",") + "\"minutes\":{\"spans\":" + spans + "}}", seen == null ? null : seen.toJson(json), at,
				status.equals("PENDING") ? null : at);
		return id;
	}

	private static Instant at(long seq) {
		return MORNING.plusSeconds((seq - 1) * 60);
	}

	private UUID room() {
		Thr value = Thr.collab(manager.userId(), "방");
		value.placeIn(tenant, team);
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
		jdbc.update("insert into app_user(id, keycloak_subj) values (?, ?)", id, "mtg-" + id);
		return new CurrentActor(id, "mtg-" + id, "사람");
	}

	/** 방을 잠가 두 요청을 문 앞에 세운 뒤 함께 놓아준다. */
	private List<Object> together(Callable<?> first, Callable<?> second) throws Exception {
		List<Future<?>> running;
		try (Connection held = connect()) {
			execute(held, "select 1 from thr where id = '" + room + "' for update");
			running = List.of(threads.submit(first), threads.submit(second));
			awaitLockWaits(2);
			held.commit();
		}
		List<Object> results = new ArrayList<>();
		for (Future<?> future : running) results.add(result(future));
		return results;
	}

	/** 저장이 줄을 기다리는 사이 그 줄의 글을 지운다. */
	private void whileClearing(UUID line, Callable<?> save) throws Exception {
		Future<?> saving;
		try (Connection held = connect()) {
			execute(held, "update thr_mtn_item set tpc = null, content = null, rsn = null, opt_json = null, own = null, deleted_at = now() where id = '" + line + "'");
			saving = threads.submit(save);
			awaitLockWaits(1);
			held.commit();
		}
		assertThat(result(saving)).isInstanceOfSatisfying(ThreadDocumentException.class, error -> assertThat(error.getCode()).isEqualTo("MEETING_STATE_CONFLICT"));
		assertThat(jdbc.queryForObject("select content from thr_mtn_item where id = ?", String.class, line)).isNull();
	}

	private static Object result(Future<?> future) throws Exception {
		try {
			return future.get(20, TimeUnit.SECONDS);
		} catch (ExecutionException error) {
			return error.getCause();
		}
	}

	private static void oneWins(List<Object> results) {
		assertThat(results).filteredOn(MeetingView.class::isInstance).hasSize(1);
		assertThat(results).filteredOn(ThreadDocumentException.class::isInstance).hasSize(1).first()
				.extracting(error -> ((ThreadDocumentException) error).getCode()).isEqualTo("MEETING_STATE_CONFLICT");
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
		assertThatThrownBy(call::run).isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode()).isEqualTo(expected));
	}

	private static void conflict(Runnable call) {
		refused("MEETING_STATE_CONFLICT", call);
	}

	private static void invalid(Runnable call) {
		refused("MEETING_LINE_INVALID", call);
	}

	private static void refused(String code, Runnable call) {
		assertThatThrownBy(call::run).isInstanceOfSatisfying(ThreadDocumentException.class, error -> assertThat(error.getCode()).isEqualTo(code));
	}
}
