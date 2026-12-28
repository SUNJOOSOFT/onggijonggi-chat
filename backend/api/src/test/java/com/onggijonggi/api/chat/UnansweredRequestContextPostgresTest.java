package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.authz.RbacBootstrapService;
import com.onggijonggi.api.authz.WorkspaceAuthorizer;
import com.onggijonggi.common.chat.domain.AthKind;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgStatus;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.domain.ThrMbr;
import com.onggijonggi.common.chat.domain.ThrMbrRole;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import com.onggijonggi.common.chat.persistence.ThrRepository;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Class Name : UnansweredRequestContextPostgresTest.java
 * Description : 실제 최신 Flyway·PostgreSQL에서 AI가 답하지 못하고 끝난 요청(응한 답변이 모두 실패·거절·취소)을
 *               골라내는지 검증한다(이슈 #482). 답변과 요청의 연결(rpl_msg_id)과 답변 상태를 실제 저장 경로로 만든다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
@Testcontainers(disabledWithoutDocker = true)
class UnansweredRequestContextPostgresTest {
	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("thread_ctx").withUsername("test").withPassword("test");

	@DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
		r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		r.add("spring.datasource.username", POSTGRES::getUsername);
		r.add("spring.datasource.password", POSTGRES::getPassword);
		r.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
		r.add("spring.flyway.enabled", () -> "true");
		r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
		r.add("app.rbac.workspace-setup-path", () -> Path.of("../../infra/config/workspace-setup.default.yml").toAbsolutePath().normalize().toString());
	}

	@Autowired MsgPersistenceService service;
	@Autowired JdbcTemplate jdbc;
	@Autowired ThrRepository threads;
	@Autowired ThrMbrRepository members;
	@Autowired MsgRepository messages;
	@Autowired RbacBootstrapService bootstrap;
	@MockitoBean ThreadSourceStorage storage;
	@MockitoBean WorkspaceAuthorizer authorizer;
	UUID room;
	UUID member;
	UUID user;

	@BeforeEach void setup() {
		when(authorizer.canViewBlocking(anyString(), any())).thenReturn(true);
		bootstrap.runCurrentConfiguration();
		jdbc.update("delete from thr");
		UUID tenant = jdbc.queryForObject("select id from tnn where tnn_key='ogjg'", UUID.class);
		UUID node = jdbc.queryForObject("select id from wrk_node where node_key='common'", UUID.class);
		user = UUID.randomUUID();
		jdbc.update("insert into app_user(id,keycloak_subj) values (?,?)", user, "ctx-" + user);
		Thr value = Thr.collab(user, "문맥 방");
		value.placeIn(tenant, node);
		threads.saveAndFlush(value);
		room = value.getId();
		member = members.saveAndFlush(new ThrMbr(room, user, ThrMbrRole.OWNER, user)).getId();
	}

	@Test void findsOnlyRequestsWhoseAnswersEndedUnanswered() {
		Msg failed = human("어제 파일 확인해줘");
		ended(failed, MsgStatus.FAILED);
		Msg cancelled = human("중단한 요청");
		service.cancelBlocking(agent(cancelled), "중단 전까지의 답", null, null);
		// 전문가 여럿을 부른 요청(이슈 #548)은 하나라도 답했으면 답을 받은 것이다.
		Msg partlyAnswered = human("@SOL @FIN 한쪽만 답한 요청");
		ended(partlyAnswered, MsgStatus.FAILED);
		service.completeBlocking(agent(partlyAnswered), "답", null, null, null);
		Msg answered = human("답을 받은 요청");
		service.completeBlocking(agent(answered), "답", null, null, null);
		Msg chat = human("AI에게 묻지 않은 대화");
		Msg current = human("테스트 메시지");
		agent(current);

		var context = service.recentCompleteContextBlocking(room, 20);
		var humans = context.stream().filter(msg -> msg.getAthKind() == AthKind.HUMAN).map(Msg::getId).toList();

		// 실패·중단으로 끝난 요청만 고른다. 답을 받은 요청, 묻지 않은 대화, 지금 답하는 요청은 고르지 않는다.
		assertThat(service.unansweredRequestIdsBlocking(room, humans))
				.containsExactlyInAnyOrder(failed.getId(), cancelled.getId());
		assertThat(humans).contains(chat.getId(), current.getId(), partlyAnswered.getId());
		// 다른 방의 행은 보지 않는다.
		assertThat(service.unansweredRequestIdsBlocking(UUID.randomUUID(), humans)).isEmpty();
	}

	/**
	* 답변이 시작되기 전에 끝난 협업방 요청(이슈 #505) — 답변 행이 없어도 기록으로 골라낸다. 기록은 "AI에게 묻기"(#486)를
	* 막지 않고(응한 답변이 없으니 다시 물을 수 있다), 다시 물어 답을 받으면 다음 턴 문맥에 다시 들어간다.
	*/
	@Test void findsRequestsThatEndedBeforeTheAnswerStartedAndLetsThemBeAskedAgain() {
		Msg denied = messages.saveAndFlush(Msg.human(UUID.randomUUID(), room, nextSeq(), member, "@AI 대기열이 찬 요청"));
		service.markRequestEndedBlocking(room, denied.getId(), MsgStatus.DENIED);
		Msg cancelled = human("@AI 대기 중 취소한 요청");
		service.markRequestEndedBlocking(room, cancelled.getId(), MsgStatus.CANCELLED);
		UUID stored = UUID.randomUUID();
		service.persistHumanMessageBlocking(stored, nextSeq(), room, user, "@AI 방이 닫히는 중 요청", List.of(), null, null);
		service.markRequestEndedBlocking(room, stored, MsgStatus.FAILED);
		Msg chat = human("AI에게 묻지 않은 대화");
		List<UUID> humans = List.of(denied.getId(), cancelled.getId(), stored, chat.getId());

		assertThat(service.unansweredRequestIdsBlocking(room, humans))
				.containsExactlyInAnyOrder(denied.getId(), cancelled.getId(), stored);
		assertThat(jdbc.queryForObject("select status from msg_ans_end where msg_id = ?", String.class, stored))
				.isEqualTo("FAILED");
		// 기록은 테넌트를 방에서 받는다.
		assertThat(jdbc.queryForObject("select count(*) from msg_ans_end e join thr t on t.id = e.thr_id "
				+ "where e.tnn_id = t.tnn_id", Integer.class)).isEqualTo(3);
		// 응한 답변이 없으니 "AI에게 묻기"로 다시 물을 수 있다(#486의 기준은 답변 행이다).
		assertThat(messages.findAnsweredMsgIds(humans)).isEmpty();

		// 다시 물어 답을 받으면 문맥에 다시 들어간다. 다시 물은 것이 또 시작 전에 끝나면 마지막 결과로 바뀐다.
		service.completeBlocking(agent(denied), "답", null, null, null);
		service.markRequestEndedBlocking(room, cancelled.getId(), MsgStatus.DENIED);
		assertThat(service.unansweredRequestIdsBlocking(room, humans)).containsExactlyInAnyOrder(cancelled.getId(), stored);
		assertThat(jdbc.queryForObject("select status from msg_ans_end where msg_id = ?", String.class,
				cancelled.getId())).isEqualTo("DENIED");

		// 저장되지 않은 메시지·다른 방·AI 답변에는 적지 않는다.
		UUID missing = UUID.randomUUID();
		service.markRequestEndedBlocking(room, missing, MsgStatus.FAILED);
		service.markRequestEndedBlocking(UUID.randomUUID(), chat.getId(), MsgStatus.FAILED);
		UUID answer = agent(chat);
		service.markRequestEndedBlocking(room, answer, MsgStatus.FAILED);
		assertThat(jdbc.queryForObject("select count(*) from msg_ans_end", Integer.class)).isEqualTo(3);

		// 방을 지우면 기록도 함께 지워진다.
		jdbc.update("delete from thr where id = ?", room);
		assertThat(jdbc.queryForObject("select count(*) from msg_ans_end", Integer.class)).isZero();
	}

	private Msg human(String content) {
		return messages.saveAndFlush(Msg.human(UUID.randomUUID(), room, nextSeq(), member, content));
	}

	private UUID agent(Msg request) {
		return service.createPendingAgentMessageBlocking(UUID.randomUUID(), nextSeq(), room, request.getId()).getId();
	}

	private void ended(Msg request, MsgStatus status) {
		service.failBlocking(agent(request), status, null);
	}

	private long nextSeq() {
		Thr thread = threads.findById(room).orElseThrow();
		long first = thread.reserveSeqBlock(1);
		threads.saveAndFlush(thread);
		return first;
	}
}
