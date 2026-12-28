package com.onggijonggi.api.chat;

import static com.onggijonggi.common.document.Grade.INTERNAL;
import static com.onggijonggi.common.document.Grade.NORMAL;
import static com.onggijonggi.common.document.Grade.SECRET;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.authz.DirectManageAuthorizer;
import com.onggijonggi.api.authz.RbacBootstrapService;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.domain.ThrMbr;
import com.onggijonggi.common.chat.domain.ThrMbrRole;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import com.onggijonggi.common.chat.persistence.ThrRepository;
import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.knowledge.KnowledgeRequestConflictException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : ThreadDocumentGradePostgresTest.java
 * Description : 방 문서 등급(#544)의 읽기·변경 권한·기록·경합을 최신 Flyway·PostgreSQL에서 확인한다. 태깅은 켜진 배포로 두고(부르지 않는다),
 *               권한 판정(casbin)은 꺼진 채로 둔다 — manage 부여자는 DirectManageAuthorizer에만 흉내 낸다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
@Testcontainers(disabledWithoutDocker = true)
class ThreadDocumentGradePostgresTest {

	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("thread_doc_grades").withUsername("test").withPassword("test");

	@DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
		registry.add("spring.flyway.enabled", () -> "true");
		registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
		registry.add("app.rbac.workspace-setup-path", () -> Path.of("../../infra/config/workspace-setup.default.yml").toAbsolutePath().normalize().toString());
		registry.add("app.document.grade.tagging-url", () -> "http://unused");
		registry.add("app.document.grade.tagging-model", () -> "m");
	}

	@Autowired ThreadDocumentService service;
	@Autowired DocumentGrades grades;
	@Autowired ThreadOutputService outputs;
	@Autowired MsgPersistenceService persistence;
	@Autowired MsgRepository messages;
	@Autowired ObjectMapper json;
	@Autowired JdbcTemplate jdbc;
	@Autowired ThrRepository threads;
	@Autowired ThrMbrRepository members;
	@Autowired RbacBootstrapService bootstrap;
	@MockitoBean ThreadSourceStorage storage;
	@MockitoSpyBean DirectManageAuthorizer managers;

	private final ExecutorService workers = Executors.newFixedThreadPool(2);
	private CurrentActor owner;
	private CurrentActor uploader;
	private CurrentActor member;
	private CurrentActor manager;
	private UUID room;
	private UUID tenant;
	private UUID node;
	private UUID document;

	@BeforeEach void setup() {
		bootstrap.runCurrentConfiguration();
		tenant = jdbc.queryForObject("select id from tnn where tnn_key='ogjg'", UUID.class);
		node = jdbc.queryForObject("select id from wrk_node where node_key='common'", UUID.class);
		owner = actor(); uploader = actor(); member = actor(); manager = actor();
		Thr value = Thr.collab(owner.userId(), "등급 방");
		value.placeIn(tenant, node);
		room = threads.saveAndFlush(value).getId();
		join(room, owner, ThrMbrRole.OWNER);
		for (CurrentActor person : List.of(uploader, member, manager)) join(room, person, ThrMbrRole.MEMBER);
		doNothing().when(managers).require(eq(manager.subject()), any());
		document = upload(room, uploader);
	}

	@AfterEach void tearDown() {
		workers.shutdownNow();
	}

	// ------------------------------------------------------------------ 읽기

	@Test void theListShowsTheFinalGradeAndTheJudgementWithItsReason() {
		assertThat(view(member)).satisfies(doc -> {
			assertThat(doc.grade()).isEqualTo("PENDING");
			assertThat(doc.judgedGrade()).isEqualTo("PENDING");
			assertThat(doc.gradeReason()).isNull();
		});
		judge(INTERNAL, "업무 자료다");
		change(owner, SECRET, "INTERNAL", "INTERNAL", null);

		assertThat(view(member)).satisfies(doc -> {
			assertThat(doc.grade()).isEqualTo("SECRET");
			assertThat(doc.judgedGrade()).as("이유는 최종 등급이 아니라 AI 판정을 설명한다").isEqualTo("INTERNAL");
			assertThat(doc.gradeReason()).isEqualTo("업무 자료다");
			assertThat(doc.gradeTargets()).isEmpty();
		});
		assertThat(view(owner).gradeTargets()).containsExactly(INTERNAL);
		assertThat(view(manager).gradeTargets()).containsExactly(NORMAL, INTERNAL);
		assertThat(service.list(room, member, true).documents().get(0).gradeTargets()).as("회사 관리자").containsExactly(NORMAL, INTERNAL);
		assertThat(service.list(room, member, false).gradeNames()).containsEntry(SECRET, "기밀");
	}

	@Test void onlyTheCurrentRunsJudgementCountsButTheHumanGradeCarriesOver() {
		judge(NORMAL, null);
		change(owner, INTERNAL, "NORMAL", "NORMAL", null);
		jdbc.update("insert into thr_doc_run(id, doc_id, tnn_id, thr_id, run_seq, status) values (gen_random_uuid(), ?, ?, ?, 2, 'DONE')",
				document, tenant, room);
		assertThat(view(owner).grade()).as("새 회차는 아직 판정 전이다").isEqualTo("PENDING");
		judge(2, NORMAL, null);
		assertThat(view(owner).grade()).isEqualTo("INTERNAL");
	}

	/** 태깅이 꺼진 배포에서는 기본 등급을 쓰되, 켜져 있을 때 받은 판정은 그대로 쓴다. */
	@Test void aDeploymentWithoutTaggingUsesTheFallbackGrade() {
		assertThat(settled(off(null))).isEqualTo(INTERNAL);
		assertThat(settled(off(SECRET))).isEqualTo(SECRET);
		assertThat(settled(new DocumentGrades(jdbc, new GradeProperties("http://llm", " ", null, null)))).as("모델이 비어도 꺼진 것이다").isEqualTo(INTERNAL);
		assertThat(settled(grades)).as("태깅이 켜져 있으면 판정 전이다").isNull();
		judge(NORMAL, null);
		assertThat(settled(off(SECRET))).isEqualTo(NORMAL);
	}

	/** AI가 고쳐 등록한 문서는 물려받은 등급과 기본 등급 가운데 높은 것이다. 태깅이 켜졌으면 AI 판정을 기다려 그것을 쓴다. */
	@Test void aRevisedCopyKeepsTheInheritedGradeWhereNothingJudgesIt() {
		document = UUID.randomUUID();
		service.uploadRevision(room, document, uploader, "guide_v1.docx", "원문".getBytes(StandardCharsets.UTF_8), SECRET);
		assertThat(settled(off(null))).isEqualTo(SECRET);
		assertThat(settled(grades)).as("태깅이 켜져 있으면 판정 전이다").isNull();

		jdbc.update("update thr_doc set ans_grd = 'NORMAL' where id = ?", document);
		assertThat(settled(off(null))).as("기본 등급보다 낮아지지 않는다").isEqualTo(INTERNAL);

		jdbc.update("update thr_doc set ans_grd = 'SECRET', status = 'DELETED', deleted_at = now() where id = ?", document);
		assertThat(settled(off(null))).as("판정 없이 지운 것").isEqualTo(SECRET);
	}

	/** 등급은 방 안의 검색과 프롬프트를 바꾸지 않는다. */
	@Test void unjudgedFailedAndSecretDocumentsAreStillSearchableWithTheirTags() {
		UUID failed = upload(room, owner), secret = upload(room, owner), ungraded = upload(room, owner);
		for (UUID id : List.of(document, failed, secret, ungraded)) service.change(room, id, owner, "PINNED", UUID.randomUUID());
		jdbc.update("insert into thr_doc_tag(id, doc_id, tnn_id, thr_id, run_seq, status, tag_cnf) values (gen_random_uuid(), ?, ?, ?, 1, 'FAILED', 'v')",
				failed, tenant, room);
		judge(secret, 1, SECRET, "급여표");
		judge(ungraded, 1, null, null);

		assertThat(service.searchScope(room, member).targets()).extracting(ThreadDocumentScope.Target::document)
				.containsExactlyInAnyOrder(document, failed, secret, ungraded);
		SearchableDocument tagged = new SearchableDocument("guide.txt", "기타", List.of("급여"), "급여 규정");
		assertThat(service.searchableDocuments(room, member)).containsExactlyInAnyOrder(SearchableDocument.untagged("guide.txt"),
				SearchableDocument.untagged("guide.txt"), tagged, tagged);
	}

	// ------------------------------------------------------------------ 권한

	@Test void theUploaderAndTheOwnerRaiseButOthersCannot() {
		judge(NORMAL, null);
		status(() -> change(member, SECRET, "NORMAL", "NORMAL", "이유"), HttpStatus.FORBIDDEN);
		status(() -> change(actor(), SECRET, "NORMAL", "NORMAL", "이유"), HttpStatus.NOT_FOUND);
		change(uploader, INTERNAL, "NORMAL", "NORMAL", null);
		change(owner, SECRET, "INTERNAL", "NORMAL", null);
		assertThat(view(member).grade()).isEqualTo("SECRET");
	}

	@Test void whoeverRaisedItReturnsItToTheJudgedGradeButNoLower() {
		judge(INTERNAL, null);
		change(uploader, SECRET, "INTERNAL", "INTERNAL", null);
		status(() -> change(owner, INTERNAL, "SECRET", "INTERNAL", "남이 올린 것"), HttpStatus.FORBIDDEN);
		status(() -> change(uploader, NORMAL, "SECRET", "INTERNAL", "판정보다 낮게"), HttpStatus.FORBIDDEN);
		change(uploader, INTERNAL, "SECRET", "INTERNAL", "잘못 올렸다");

		judge(NORMAL, null);
		assertThat(view(member).grade()).as("사람이 정한 값은 AI 판정과 같았어도 남는다").isEqualTo("INTERNAL");
	}

	/** 한 번 더 올렸다가 "자기가 정한 등급"으로 되돌려 남이 올린 등급을 지우지 못한다. */
	@Test void returningStopsAtTheGradeSomeoneElseSetNoMatterWhoOrHowOften() {
		for (var pair : List.of(List.of(owner, uploader), List.of(uploader, owner))) {
			CurrentActor first = pair.get(0), second = pair.get(1);
			document = upload(room, uploader);
			judge(NORMAL, null);
			change(first, INTERNAL, "NORMAL", "NORMAL", null);
			for (int round = 0; round < 2; round++) {
				change(second, SECRET, "INTERNAL", "NORMAL", null);
				assertThat(view(second).gradeTargets()).containsExactly(INTERNAL);
				status(() -> change(second, NORMAL, "SECRET", "NORMAL", "더 낮게"), HttpStatus.FORBIDDEN);
				change(second, INTERNAL, "SECRET", "NORMAL", "잘못 올렸다");
				assertThat(view(second).gradeTargets()).as("한 번 더 되돌리기").containsExactly(SECRET);
				status(() -> change(second, NORMAL, "INTERNAL", "NORMAL", "한 번 더"), HttpStatus.FORBIDDEN);
			}
		}
	}

	@Test void raisingTwiceAloneStillReturnsToTheJudgedGrade() {
		judge(NORMAL, null);
		change(uploader, INTERNAL, "NORMAL", "NORMAL", null);
		change(uploader, SECRET, "INTERNAL", "NORMAL", null);
		change(uploader, NORMAL, "SECRET", "NORMAL", "잘못 올렸다");
		assertThat(view(member).grade()).isEqualTo("NORMAL");
	}

	@Test void aManagerLowersPastTheGradeSomeoneElseSetAndClearsIt() {
		judge(NORMAL, null);
		change(owner, INTERNAL, "NORMAL", "NORMAL", null);
		change(uploader, SECRET, "INTERNAL", "NORMAL", null);
		change(manager, INTERNAL, "SECRET", "NORMAL", "대외비면 된다");
		assertThat(previous()).as("낮춘 등급보다 높지 않으면 남는다").isEqualTo("INTERNAL");
		change(manager, NORMAL, "INTERNAL", "NORMAL", "공개됐다");
		assertThat(previous()).isNull();
		change(uploader, SECRET, "NORMAL", "NORMAL", null);
		change(uploader, NORMAL, "SECRET", "NORMAL", "잘못 올렸다");
		assertThat(view(member).grade()).isEqualTo("NORMAL");
	}

	/** 권한 판정이 꺼진 배포에서 WorkspaceAuthorizer.canManage는 늘 참이다. 그것으로 판정하면 방장도 낮출 수 있게 된다. */
	@Test void loweringBelowTheJudgementNeedsADirectManagerOrThePlatformAdmin() {
		judge(SECRET, "급여표가 있다");
		status(() -> change(owner, INTERNAL, "SECRET", "SECRET", "낮춘다"), HttpStatus.FORBIDDEN);
		status(() -> change(uploader, INTERNAL, "SECRET", "SECRET", "낮춘다"), HttpStatus.FORBIDDEN);
		change(manager, INTERNAL, "SECRET", "SECRET", "공개된 표다");
		assertThat(view(member).grade()).isEqualTo("INTERNAL");
		service.changeGrade(room, document, member, true, request(UUID.randomUUID(), NORMAL, "INTERNAL", "SECRET", "보도 자료다"));
		assertThat(view(member).grade()).isEqualTo("NORMAL");
		status(() -> service.changeGrade(room, document, actor(), true, request(UUID.randomUUID(), INTERNAL, "NORMAL", "SECRET", null)),
				HttpStatus.NOT_FOUND);
	}

	@Test void aHigherRejudgementUndoesTheLowering() {
		judge(INTERNAL, null);
		change(manager, NORMAL, "INTERNAL", "INTERNAL", "공개됐다");
		judge(INTERNAL, null);
		assertThat(view(member).grade()).isEqualTo("NORMAL");
		judge(SECRET, null);
		assertThat(view(member).grade()).isEqualTo("SECRET");
	}

	@Test void beforeTheJudgementAnOwnerOnlySaysSecretAndAManagersLoweringLastsUntilIt() {
		status(() -> change(owner, INTERNAL, "PENDING", "PENDING", "이유"), HttpStatus.FORBIDDEN);
		change(manager, NORMAL, "PENDING", "PENDING", "공개 자료다");
		assertThat(view(member).grade()).isEqualTo("NORMAL");
		judge(SECRET, null);
		assertThat(view(member).grade()).as("보지 않은 판정을 미리 승인한 것이 아니다").isEqualTo("SECRET");

		UUID other = upload(room, uploader);
		service.changeGrade(room, other, owner, false, request(UUID.randomUUID(), SECRET, "PENDING", "PENDING", null));
		assertThat(jdbc.queryForObject("select evt_kind from knw_adt where trg_id = ?", String.class, other)).isEqualTo("RAISED");
	}

	@Test void theOwnerOfADirectRoomChangesFreelyAndTheRecordNamesNoNode() {
		Thr direct = Thr.direct(UUID.randomUUID(), owner.userId(), "혼자 쓰는 방");
		direct.placeIn(tenant, node);
		UUID mine = threads.saveAndFlush(direct).getId();
		join(mine, owner, ThrMbrRole.OWNER);
		UUID id = upload(mine, owner);
		judge(id, 1, SECRET, null);

		service.changeGrade(mine, id, owner, false, request(UUID.randomUUID(), NORMAL, "SECRET", "SECRET", "내 메모다"));

		assertThat(service.list(mine, owner, false).documents().get(0).grade()).isEqualTo("NORMAL");
		assertThat(jdbc.queryForObject("select wrk_node_id from knw_adt where trg_id = ?", UUID.class, id)).isNull();
	}

	@Test void lockedRoomsAndUnregisteredDocumentsOfferNothing() {
		jdbc.update("update thr set status='LOCKED', locked_at=now() where id=?", room);
		assertThat(view(owner).gradeTargets()).isEmpty();
		assertThat(view(manager).gradeTargets()).isEmpty();
		status(() -> change(owner, SECRET, "PENDING", "PENDING", null), HttpStatus.CONFLICT);
		jdbc.update("update thr set status='ACTIVE', locked_at=null where id=?", room);

		jdbc.update("delete from thr_doc_evt where doc_id=?", document);
		assertThat(view(owner).gradeTargets()).isEmpty();
		status(() -> change(owner, SECRET, "PENDING", "PENDING", null), HttpStatus.CONFLICT);
	}

	@Test void aLoweringNeedsAReasonAndMalformedRequestsAreRefused() {
		judge(INTERNAL, null);
		status(() -> change(manager, NORMAL, "INTERNAL", "INTERNAL", null), HttpStatus.BAD_REQUEST);
		status(() -> change(manager, NORMAL, "INTERNAL", "INTERNAL", "  "), HttpStatus.BAD_REQUEST);
		status(() -> change(manager, NORMAL, "INTERNAL", "INTERNAL", "가".repeat(501)), HttpStatus.BAD_REQUEST);
		status(() -> change(manager, NORMAL, "INTERNAL", "INTERNAL", "앞\0뒤"), HttpStatus.BAD_REQUEST);
		status(() -> change(manager, NORMAL, "TOP", "INTERNAL", "이유"), HttpStatus.BAD_REQUEST);
		status(() -> change(manager, NORMAL, "INTERNAL", "", "이유"), HttpStatus.BAD_REQUEST);
		change(manager, NORMAL, "INTERNAL", "INTERNAL", "가".repeat(500));
	}

	// ------------------------------------------------------------------ 기록

	@Test void aChangeLeavesOneEventAndOneCommonRecordButAJudgementLeavesNone() {
		judge(INTERNAL, "업무 자료");
		judge(SECRET, "급여표");
		assertThat(records()).isZero();

		change(manager, INTERNAL, "SECRET", "SECRET", " 공개된 표다 ");

		assertThat(jdbc.queryForMap("select evt_kind, act_user_id, rsn, wrk_node_id, bfr_json::text as bfr, aft_json::text as aft from knw_adt where trg_id=?",
				document)).containsEntry("evt_kind", "LOWERED").containsEntry("act_user_id", manager.userId()).containsEntry("rsn", "공개된 표다")
				.containsEntry("wrk_node_id", node).containsEntry("bfr", "{\"grade\":\"SECRET\",\"of\":\"THREAD_DOCUMENT\"}").containsEntry("aft", "{\"grade\":\"INTERNAL\",\"of\":\"THREAD_DOCUMENT\"}");
		assertThat(events()).isEqualTo(1);
	}

	@Test void aRefusedRecordRollsTheGradeBack() {
		jdbc.execute("alter table knw_adt add constraint test_refuse check (evt_kind <> 'RAISED') not valid");
		try {
			assertThatThrownBy(() -> change(owner, SECRET, "PENDING", "PENDING", null)).isInstanceOf(DataIntegrityViolationException.class);
		} finally { jdbc.execute("alter table knw_adt drop constraint test_refuse"); }
		assertThat(view(owner).grade()).isEqualTo("PENDING");
		assertThat(events()).isZero();
	}

	// ------------------------------------------------------------------ 재전송과 경합

	@Test void aResentChangeSucceedsEvenAfterTheRoomIsLockedOrTheDocumentIsDeleted() {
		var sent = request(UUID.randomUUID(), SECRET, "PENDING", "PENDING", null);
		service.changeGrade(room, document, owner, false, sent);
		judge(INTERNAL, null);
		service.changeGrade(room, document, owner, false, sent);
		service.change(room, document, owner, "DELETED", UUID.randomUUID());
		jdbc.update("update thr set status='LOCKED', locked_at=now() where id=?", room);
		service.changeGrade(room, document, owner, false, sent);
		assertThat(records()).isEqualTo(1);
		assertThat(events()).isEqualTo(1);
	}

	@Test void aRequestKeyUsedForSomethingElseIsAConflict() {
		UUID key = UUID.randomUUID(), pinned = UUID.randomUUID();
		service.changeGrade(room, document, owner, false, request(key, SECRET, "PENDING", "PENDING", "이유"));
		assertThatThrownBy(() -> service.changeGrade(room, document, owner, false, request(key, SECRET, "PENDING", "PENDING", "다른 이유")))
				.isInstanceOf(KnowledgeRequestConflictException.class);
		judge(INTERNAL, null);
		service.change(room, document, owner, "PINNED", pinned);
		status(() -> service.changeGrade(room, document, owner, false, request(pinned, INTERNAL, "SECRET", "INTERNAL", "이유")), HttpStatus.CONFLICT);
		assertThat(view(owner).grade()).as("되돌려졌다").isEqualTo("SECRET");
		status(() -> service.change(room, document, owner, "UNPINNED", key), HttpStatus.CONFLICT);
	}

	/** 최종 등급은 그대로인데 AI 판정만 달라졌다. 그대로 받으면 보지 않은 기밀 판정을 확인한 것으로 남는다. */
	@Test void aJudgementTheManagerDidNotSeeIsAConflictEvenIfTheFinalGradeIsTheSame() {
		judge(INTERNAL, null);
		change(owner, SECRET, "INTERNAL", "INTERNAL", null);
		judge(SECRET, null);
		status(() -> change(manager, NORMAL, "SECRET", "INTERNAL", "대외비 판정을 보고"), HttpStatus.CONFLICT);
		assertThat(view(owner).grade()).isEqualTo("SECRET");
	}

	/** ETL이 판정을 저장하는 중이면(문서 행 FOR SHARE) 기다렸다가 새 판정을 읽는다. */
	@Test void aChangeWaitsForAJudgementBeingSaved() throws Exception {
		judge(INTERNAL, null);
		try (Connection etl = connection()) {
			etl.setAutoCommit(false);
			execute(etl, "select id from thr_doc where id=? for share");
			execute(etl, "update thr_doc_tag set grd='SECRET' where doc_id=?");
			Future<?> lowering = workers.submit(() -> change(manager, NORMAL, "INTERNAL", "INTERNAL", "공개됐다"));
			awaitLockWait();
			etl.commit();
			assertConflict(lowering);
		}
		assertThat(view(owner).grade()).isEqualTo("SECRET");
	}

	@Test void twoPeopleChangingAtOnceLetOneThroughAndTheSameRequestTwiceIsRecordedOnce() throws Exception {
		judge(NORMAL, null);
		var both = together(() -> change(owner, SECRET, "NORMAL", "NORMAL", null), () -> change(uploader, INTERNAL, "NORMAL", "NORMAL", null));
		assertThat(both.stream().filter(ThreadDocumentGradePostgresTest::succeeded).count()).isEqualTo(1);
		assertThat(records()).isEqualTo(1);

		document = upload(room, uploader);
		var same = request(UUID.randomUUID(), SECRET, "PENDING", "PENDING", null);
		var twice = together(() -> service.changeGrade(room, document, owner, false, same),
				() -> service.changeGrade(room, document, owner, false, same));
		assertThat(twice).allMatch(ThreadDocumentGradePostgresTest::succeeded);
		assertThat(records()).isEqualTo(1);
	}

	// ------------------------------------------------------------------ 삭제

	/** 지우면 태그가 정리된다. 남긴 등급이 없으면 일반 문서를 쓴 답변의 등급이 달라진다. */
	@Test void aDeletedDocumentKeepsItsFinalGradeAfterTheTagsAreSwept() {
		judge(INTERNAL, null);
		change(manager, NORMAL, "INTERNAL", "INTERNAL", "공개됐다");
		service.change(room, document, owner, "DELETED", UUID.randomUUID());
		jdbc.update("delete from thr_doc_tag where doc_id=?", document);
		assertThat(settled(grades)).isEqualTo(NORMAL);
		status(() -> change(owner, SECRET, "NORMAL", "INTERNAL", null), HttpStatus.NOT_FOUND);
	}

	@Test void aDocumentDeletedWithoutAJudgementCountsAsTheFallbackGrade() {
		service.change(room, document, owner, "DELETED", UUID.randomUUID());
		assertThat(jdbc.queryForObject("select last_grd from thr_doc where id=?", String.class, document)).isNull();
		assertThat(settled(grades)).isEqualTo(INTERNAL);
	}

	@Test void theDatabaseRefusesImpossibleCombinations() {
		for (String set : List.of("hmn_grd='SECRET'", "hmn_grd='TOP', hmn_grd_user_id=user_id", "chc_grd='SECRET'",
				"hmn_grd='SECRET', hmn_grd_user_id=user_id, chc_grd='SECRET'", "hmn_grd='SECRET', hmn_grd_user_id=user_id, chc_grd='PENDING'",
				"prv_grd='NORMAL'", "hmn_grd='NORMAL', hmn_grd_user_id=user_id, prv_grd='INTERNAL'", "last_grd='NORMAL'"))
			assertThatThrownBy(() -> jdbc.update("update thr_doc set " + set + " where id=?", document)).as(set)
					.isInstanceOf(DataIntegrityViolationException.class);
	}

	// ------------------------------------------------------------------ 답변과 출력이 물려받는 등급

	/** 저장하고 다시 읽은 답변에서 등급을 이어받는다. 판정 전이던 문서는 다시 읽을 때의 등급으로 풀린다. */
	@Test void aStoredAnswerHandsItsGradeOnAndResolvesLater() {
		SeenGrade seen = grades.resolve(SeenGrade.unjudged(List.of(document, UUID.randomUUID())));
		assertThat(seen.docs()).as("방 문서가 아닌 id는 빠진다").containsOnlyKeys(document);
		UUID completed = answer(1);
		persistence.completeBlocking(completed, "답", null, null, seen.toJson(json));
		UUID stopped = answer(2);
		persistence.cancelBlocking(stopped, "부분", null, seen.toJson(json));
		assertThat(jdbc.queryForObject("select grd_json->>'grade' from msg where id=?", String.class, completed)).isEqualTo("SECRET");
		assertThat(jdbc.queryForObject("select jsonb_exists(grd_json->'docs', ?) from msg where id=?", Boolean.class,
				document.toString(), stopped)).isTrue();

		SeenGrade carried = SeenGrade.of(json, messages.findById(completed).orElseThrow());
		assertThat(carried.unjudged()).containsExactly(document);
		judge(NORMAL, null);
		assertThat(grades.resolve(carried).effective()).isEqualTo(NORMAL);
	}

	/** 만든 문서의 등급은 남길 때의 것이다. 판정 전이던 문서가 있으면 목록을 읽을 때 푼다. */
	@Test void anOutputKeepsTheGradeItWasMadeWith() {
		UUID judged = upload(room, uploader);
		judge(judged, 1, INTERNAL, null);
		UUID key = UUID.randomUUID();
		output("대기.md", key, SeenGrade.unjudged(List.of(document, judged)));
		output("대기.md", key, SeenGrade.NONE);
		output("정해짐.md", UUID.randomUUID(), SeenGrade.unjudged(List.of(judged)));
		output("이미 기밀.md", UUID.randomUUID(), new SeenGrade(NORMAL, Map.of(judged, SECRET)).plus(SeenGrade.unjudged(List.of(document))));
		output("모름.md", UUID.randomUUID(), SeenGrade.NONE);
		output("옛것.md", UUID.randomUUID(), SeenGrade.NONE);
		jdbc.update("update thr_out set grd_json = null where file_name = '옛것.md'");

		assertThat(outputGrades()).containsOnly(entry("대기.md", "PENDING"), entry("정해짐.md", "INTERNAL"),
				entry("이미 기밀.md", "SECRET"), entry("모름.md", "NORMAL"), entry("옛것.md", null));

		judge(NORMAL, null);
		judge(judged, 1, SECRET, null);
		assertThat(outputGrades()).containsEntry("대기.md", "INTERNAL").containsEntry("정해짐.md", "INTERNAL");
	}

	/** 본 기억의 등급을 모른 채 만든 옛 문서도 그 기억의 등급으로 푼다. */
	@Test void anOutputMadeWithAMemoryOfUnknownGradeIsResolvedFromTheMemory() {
		UUID memory = UUID.randomUUID();
		jdbc.update("insert into knw_mem(id, tnn_id, wrk_node_id, agn, fact, salt, status, thr_id, msg_id, ans_msg_id, user_id, vld_from, exp_at, grd, grd_json)"
				+ " values (?, ?, ?, '{common}', '문장', 's', 'CANDIDATE', ?, ?, ?, ?, now(), now() + interval '1 day', 'INTERNAL', '{\"grade\":\"INTERNAL\",\"docs\":{}}')",
				memory, tenant, node, room, UUID.randomUUID(), UUID.randomUUID(), owner.userId());
		output("기억.md", UUID.randomUUID(), SeenGrade.memories(Collections.singletonMap(memory, null)));
		jdbc.update("update thr_out set grd_json = ?::jsonb where file_name = '기억.md'",
				SeenGrade.memories(Collections.singletonMap(memory, null)).toJson(json));
		assertThat(outputGrades()).containsOnly(entry("기억.md", "INTERNAL"));
	}

	/** 등급을 읽지 못해도 등록과 목록은 된다. 파일은 남았는데 만들지 못했다고 답하면 안 된다. */
	@Test void anOutputIsRegisteredEvenWhenGradesCannotBeRead() {
		judge(NORMAL, null);
		// 데이터소스가 없어 조회마다 예외가 난다.
		ReflectionTestUtils.setField(outputs, "grades", new DocumentGrades(new JdbcTemplate(), null));
		try {
			output("보고.md", UUID.randomUUID(), SeenGrade.unjudged(List.of(document)));
			assertThat(outputGrades()).containsOnly(entry("보고.md", "PENDING"));
		} finally {
			ReflectionTestUtils.setField(outputs, "grades", grades);
		}
		assertThat(outputGrades()).containsOnly(entry("보고.md", "NORMAL"));
	}

	private Map<String, String> outputGrades() {
		Map<String, String> found = new java.util.HashMap<>();
		outputs.list(room, member).forEach(view -> found.put(view.fileName(), view.grade()));
		return found;
	}

	private void output(String name, UUID key, SeenGrade seen) {
		outputs.register(room, key, owner.userId(), name, "MD", 5, "documents/t/" + name, seen);
	}

	private UUID answer(long seq) {
		return messages.saveAndFlush(Msg.pendingAgent(UUID.randomUUID(), room, seq)).getId();
	}

	// ------------------------------------------------------------------ 도우미

	private void change(CurrentActor who, Grade grade, String expected, String expectedJudged, String reason) {
		service.changeGrade(room, document, who, false, request(UUID.randomUUID(), grade, expected, expectedJudged, reason));
	}

	private static ThreadDocumentService.GradeChange request(UUID key, Grade grade, String expected, String expectedJudged, String reason) {
		return new ThreadDocumentService.GradeChange(key, grade, expected, expectedJudged, reason);
	}

	private void judge(Grade grade, String reason) { judge(1, grade, reason); }
	private void judge(int runSeq, Grade grade, String reason) { judge(document, runSeq, grade, reason); }

	/** ETL이 판정을 저장한 상태. */
	private void judge(UUID id, int runSeq, Grade grade, String reason) {
		jdbc.update("""
				insert into thr_doc_tag(id, doc_id, tnn_id, thr_id, run_seq, status, ctg, kyw, smm, tag_cnf, grd, grd_rsn)
				values (gen_random_uuid(), ?, ?, ?, ?, 'DONE', '기타', '{급여}', '급여 규정', 'v', ?, ?)
				on conflict (doc_id, run_seq) do update set grd = excluded.grd, grd_rsn = excluded.grd_rsn""",
				id, tenant, room, runSeq, grade == null ? null : grade.name(), reason);
	}

	private ThreadDocumentView view(CurrentActor who) {
		return service.list(room, who, false).documents().stream().filter(doc -> doc.id().equals(document)).findFirst().orElseThrow();
	}

	private Grade settled(DocumentGrades reader) { return reader.find(List.of(document)).get(document).grade().settled(); }
	private DocumentGrades off(Grade fallback) { return new DocumentGrades(jdbc, new GradeProperties("", "", fallback, null)); }
	private String previous() { return jdbc.queryForObject("select prv_grd from thr_doc where id=?", String.class, document); }
	private int records() { return jdbc.queryForObject("select count(*) from knw_adt where trg_id=?", Integer.class, document); }
	private int events() { return jdbc.queryForObject("select count(*) from thr_doc_evt where doc_id=? and evt_kind='GRADED'", Integer.class, document); }

	private UUID upload(UUID thread, CurrentActor who) {
		UUID id = UUID.randomUUID();
		service.upload(thread, id, who, "guide.txt", "원문".getBytes(StandardCharsets.UTF_8));
		service.processing(id, "PENDING", "PROCESSING");
		service.processing(id, "PROCESSING", "READY");
		jdbc.update("update thr_doc_run set status='DONE', emb_mdl='bge-m3', emb_dim=1024 where doc_id=?", id);
		return id;
	}

	private void join(UUID thread, CurrentActor who, ThrMbrRole role) {
		members.saveAndFlush(new ThrMbr(thread, who.userId(), role, owner.userId()));
	}

	private CurrentActor actor() {
		UUID id = UUID.randomUUID();
		jdbc.update("insert into app_user(id, keycloak_subj) values (?, ?)", id, "grade-" + id);
		return new CurrentActor(id, "grade-" + id, "이름");
	}

	private static void status(Runnable action, HttpStatus expected) {
		assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
				error -> assertThat(error.getStatusCode()).isEqualTo(expected));
	}

	/** 문서 행을 쥔 채 둘 다 기다리게 한 뒤 놓는다. */
	private List<Future<?>> together(Runnable first, Runnable second) throws Exception {
		try (Connection holder = connection()) {
			holder.setAutoCommit(false);
			execute(holder, "select id from thr_doc where id=? for update");
			List<Future<?>> sent = List.of(workers.submit(first), workers.submit(second));
			awaitLockWait();
			holder.commit();
			return sent;
		}
	}

	private static boolean succeeded(Future<?> sent) {
		try {
			sent.get(10, TimeUnit.SECONDS);
			return true;
		} catch (ExecutionException refused) {
			assertThat(refused.getCause()).isInstanceOfSatisfying(ResponseStatusException.class,
					error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
			return false;
		} catch (Exception error) {
			throw new AssertionError(error);
		}
	}

	private static void assertConflict(Future<?> sent) { assertThat(succeeded(sent)).isFalse(); }

	private void execute(Connection connection, String sql) throws Exception {
		try (var statement = connection.prepareStatement(sql)) {
			statement.setObject(1, document);
			statement.execute();
		}
	}

	private static Connection connection() throws Exception {
		return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
	}

	private void awaitLockWait() throws Exception {
		for (int i = 0; i < 100; i++) {
			if (jdbc.queryForObject("select count(*) from pg_stat_activity where wait_event_type='Lock' and datname=current_database()",
					Integer.class) > 0) return;
			Thread.sleep(100);
		}
		throw new AssertionError("다른 요청이 행 잠금을 기다리지 않았다");
	}
}
