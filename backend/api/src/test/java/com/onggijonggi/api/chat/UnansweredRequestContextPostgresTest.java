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

	@BeforeEach void setup() {
		when(authorizer.canViewBlocking(anyString(), any())).thenReturn(true);
		bootstrap.runCurrentConfiguration();
		jdbc.update("delete from thr");
		UUID tenant = jdbc.queryForObject("select id from tnn where tnn_key='ogjg'", UUID.class);
		UUID node = jdbc.queryForObject("select id from wrk_node where node_key='common'", UUID.class);
		UUID user = UUID.randomUUID();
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
		service.cancelBlocking(agent(cancelled), "중단 전까지의 답", null);
		Msg answered = human("답을 받은 요청");
		service.completeBlocking(agent(answered), "답", null, null);
		Msg chat = human("AI에게 묻지 않은 대화");
		Msg current = human("테스트 메시지");
		agent(current);

		var context = service.recentCompleteContextBlocking(room, 20);
		var humans = context.stream().filter(msg -> msg.getAthKind() == AthKind.HUMAN).map(Msg::getId).toList();

		// 실패·중단으로 끝난 요청만 고른다. 답을 받은 요청, 묻지 않은 대화, 지금 답하는 요청은 고르지 않는다.
		assertThat(service.unansweredRequestIdsBlocking(room, humans))
				.containsExactlyInAnyOrder(failed.getId(), cancelled.getId());
		assertThat(humans).contains(chat.getId(), current.getId());
		// 다른 방의 행은 보지 않는다.
		assertThat(service.unansweredRequestIdsBlocking(UUID.randomUUID(), humans)).isEmpty();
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
