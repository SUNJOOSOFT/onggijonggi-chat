package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.authz.RbacBootstrapService;
import com.onggijonggi.api.authz.WorkspaceAuthorizer;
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
 * Description : 실제 최신 Flyway·PostgreSQL에서 AI 문맥 조회가 답하지 못하고 끝난 요청(응한 답변이 모두 실패·거절·취소)을
 *               빼는지 검증한다(이슈 #482). 답변과 요청의 연결(rpl_msg_id)과 답변 상태를 실제 저장 경로로 만든다.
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

	@Test void requestsThatEndedUnansweredAreLeftOutOfTheContext() {
		Msg failed = human("어제 파일 확인해줘");
		ended(failed, MsgStatus.FAILED);
		Msg cancelled = human("중단한 요청");
		UUID partial = agent(cancelled);
		service.cancelBlocking(partial, "중단 전까지의 답", null);
		Msg retried = human("실패 뒤 다시 물은 요청");
		ended(retried, MsgStatus.FAILED);
		Msg answered = human("답을 받은 요청");
		UUID answer = agent(answered);
		service.completeBlocking(answer, "답", null, null);
		human("AI에게 묻지 않은 대화");
		UUID second = agent(retried);
		service.completeBlocking(second, "다시 물은 답", null, null);
		Msg current = human("테스트 메시지");
		agent(current);

		var context = service.recentCompleteContextBlocking(room, 20);

		// 실패·중단으로 끝난 요청만 빠진다. 다시 물어 답을 받은 요청, 답변, 묻지 않은 대화, 지금 답하는 요청은 남는다.
		assertThat(context).extracting(Msg::getContent)
				.containsExactly("실패 뒤 다시 물은 요청", "답을 받은 요청", "답", "AI에게 묻지 않은 대화", "다시 물은 답", "테스트 메시지");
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
