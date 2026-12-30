package com.onggijonggi.api.chat;

import static com.onggijonggi.api.chat.MeetingLines.Kind.DECIDED;
import static com.onggijonggi.api.chat.MeetingLines.Kind.OPEN;
import static com.onggijonggi.api.chat.MeetingLines.Kind.TODO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.reset;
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
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import com.onggijonggi.common.chat.persistence.ThrRepository;
import com.onggijonggi.common.document.Grade;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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
 *               남기기, 등급, 겹친 요청. 초안은 만드는 일 없이 바로 적어 둔다.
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
	@Autowired ThreadMessageQueryService history;
	@Autowired TenantRepository tenants;
	@Autowired WorkspaceNodeRepository nodes;
	@Autowired ThrRepository rooms;
	@Autowired ThrMbrRepository members;
	@Autowired JdbcTemplate jdbc;
	@Autowired ObjectMapper json;
	@MockitoBean DirectManageAuthorizer manage;
	@MockitoBean WorkspaceAuthorizer view;

	private final ExecutorService threads = Executors.newFixedThreadPool(4);
	private UUID tenant;
	private UUID team;
	private UUID room;
	private CurrentActor manager;
	private CurrentActor member;
	private UUID answer;

	@BeforeEach void setUp() {
		reset(manage, view);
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
		assertThat(jdbc.queryForObject("select seq_json::text from thr_mtn where id = ?", String.class, started.id())).as("부탁한 메시지까지").isEqualTo("[[1, 24]]");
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
				json.writeValueAsString(new MeetingService.Draft(1, 1, 0, List.of(lines))), id);
		return id;
	}

	private void failed(UUID id) {
		jdbc.update("update thr_mtn set status = 'FAILED', ver = ver + 1, drf_json = ?::jsonb where id = ?",
				json.writeValueAsString(new MeetingService.Draft(1, 2, 0, List.of(line("d1", DECIDED, "앞 조각의 줄", 3)))), id);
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
				spans == null ? null : "{\"minutes\":{\"spans\":" + spans + "}}", seen == null ? null : seen.toJson(json), at,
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
