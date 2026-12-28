package com.onggijonggi.api.chat;

import static com.onggijonggi.api.chat.Eventually.eventually;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.authz.RbacBootstrapService;
import com.onggijonggi.api.authz.WorkspaceAuthorizer;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.domain.ThrKind;
import com.onggijonggi.common.chat.domain.ThrMbr;
import com.onggijonggi.common.chat.domain.ThrMbrRole;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import com.onggijonggi.common.chat.persistence.ThrRepository;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : MsgHandoffPostgresTest.java
 * Description : 실제 최신 Flyway·PostgreSQL에서 넘겨주기(이슈 #547)가 끝까지 이어지는지 검증한다 — 확인한 앞 답과 원 질문이 문맥 창 밖으로
 *               밀려나도 다음 전문가에게 가고, 누른 사람의 메시지에 참조가 남아 이력에 돌아온다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
@Testcontainers(disabledWithoutDocker = true)
class MsgHandoffPostgresTest {
	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("msg_handoff").withUsername("test").withPassword("test");

	@DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
		r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		r.add("spring.datasource.username", POSTGRES::getUsername);
		r.add("spring.datasource.password", POSTGRES::getPassword);
		r.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
		r.add("spring.flyway.enabled", () -> "true");
		r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
		r.add("app.rbac.enforce", () -> "true");
		r.add("app.rbac.workspace-setup-path", () -> Path.of("../../infra/config/workspace-setup.default.yml").toAbsolutePath().normalize().toString());
	}

	@Autowired MsgHandoffService handoffs;
	@Autowired ThreadMessageDispatcher dispatcher;
	@Autowired MsgPersistenceService service;
	@Autowired ThreadMessageQueryService history;
	@Autowired ThreadConversationReader reader;
	@Autowired JdbcTemplate jdbc;
	@Autowired ThrRepository threads;
	@Autowired ThrMbrRepository members;
	@Autowired RbacBootstrapService bootstrap;
	@MockitoBean LlmChatStreamService llm;
	@MockitoBean ThreadSourceStorage storage;
	@MockitoBean WorkspaceAuthorizer authorizer;
	UUID asker;
	UUID clicker;
	UUID room;
	long nextSeq;

	@BeforeEach void setup() {
		when(authorizer.canViewBlocking(anyString(), any())).thenReturn(true);
		when(authorizer.canView(anyString(), any())).thenReturn(Mono.just(true));
		when(llm.streamChat(any())).thenReturn(Flux.just("법률 답"));
		bootstrap.runCurrentConfiguration();
		jdbc.update("delete from thr");
		asker = user("asker");
		clicker = user("clicker");
		room = newRoom();
		nextSeq = service.allocateSeqBlockBlocking(room, 100);
	}

	/** 버튼을 눌러 보낸 메시지를 확인한 뒤 다른 말이 창(20개)보다 많이 끼어들어도, 다음 전문가는 원 질문과 앞 답을 받는다. */
	@Test void theQuestionAndAnswerReachTheNextAgentAfterTheWindowMovedOn() {
		UUID question = say(asker, "@FIN 장비 사도 돼?");
		UUID answer = answerOf(question, "재무로는 괜찮습니다");
		Handoff handoff = handoffs.resolveBlocking(room, answer);
		for (int i = 1; i <= 25; i++) say(asker, "끼어든 말 " + i);

		dispatcher.dispatch(new ChatMessageCommand(room, ThrKind.COLLAB, clicker, "clicker", "누른 사람",
				"@LAW 위 FIN 답변을 법률 관점에서 검토해 주세요", List.of(), null, null, "client-1", UUID.randomUUID(), UUID.randomUUID(),
				"trace", null, null, null, handoff));

		ArgumentCaptor<ChatStreamRequest> sent = ArgumentCaptor.forClass(ChatStreamRequest.class);
		verify(llm, timeout(10_000)).streamChat(sent.capture());
		List<String> said = sent.getValue().messages().stream().filter(message -> message.role().equals("user"))
				.map(message -> message.content().replaceFirst("^\\[[^\\]]+][ \n]", "")).toList();
		assertThat(said).hasSize(23).startsWith("@FIN 장비 사도 돼?", "재무로는 괜찮습니다", "끼어든 말 6")
				.endsWith("끼어든 말 25", "@LAW 위 FIN 답변을 법률 관점에서 검토해 주세요");
		assertThat(sent.getValue().messages()).anyMatch(message -> message.content().contains("그 앞의 메시지 5개는 아직 읽지 않았다"));

		eventually(() -> assertThat(history()).filteredOn(item -> "client-1".equals(item.clientMsgId())).singleElement()
				.satisfies(item -> {
					assertThat(item.authorSubject()).isEqualTo("clicker");
					assertThat(item.handoff()).isEqualTo(new HandoffRef(answer, Agent.FIN));
				}));
		assertThat(history()).filteredOn(item -> !"client-1".equals(item.clientMsgId())).extracting(MsgItem::handoff).containsOnlyNulls();
		// 참조가 적힌 사람 메시지도 대화 읽기(#531)에서 빠지지 않는다.
		assertThat(reader.read(room, ThreadConversationReader.Range.seqs(0, 1000), null, true,
				new SpeakerLabels(ZoneId.of("Asia/Seoul"), Instant.now())).entries())
				.extracting(ThreadConversationReader.Entry::body).contains("@LAW 위 FIN 답변을 법률 관점에서 검토해 주세요");
	}

	@Test void anAnswerFromAnotherRoomCannotBeTakenOver() {
		UUID answer = answerOf(say(asker, "@FIN 장비 사도 돼?"), "재무로는 괜찮습니다");

		assertThat(handoffs.resolveBlocking(room, answer)).isNotNull();
		assertThat(handoffs.resolveBlocking(newRoom(), answer)).isNull();
	}

	private List<MsgItem> history() {
		return history.listMessagesForParticipant(room, null, true).collectList().block();
	}

	private UUID say(UUID who, String content) {
		UUID id = UUID.randomUUID();
		service.persistHumanMessageBlocking(id, nextSeq++, room, who, content, List.of(), null, null);
		return id;
	}

	private UUID answerOf(UUID question, String content) {
		UUID id = UUID.randomUUID();
		service.createPendingAgentMessageBlocking(id, nextSeq++, room, question);
		service.completeBlocking(id, content, null, new AnswerTrace(Agent.FIN, null, null, null).toPylJson(new ObjectMapper()), null);
		return id;
	}

	private UUID user(String subject) {
		jdbc.update("insert into app_user(id,keycloak_subj) values (?,?) on conflict (keycloak_subj) do nothing", UUID.randomUUID(), subject);
		return jdbc.queryForObject("select id from app_user where keycloak_subj=?", UUID.class, subject);
	}

	private UUID newRoom() {
		Thr value = Thr.collab(asker, "넘겨주기 방");
		value.placeIn(jdbc.queryForObject("select id from tnn where tnn_key='ogjg'", UUID.class),
				jdbc.queryForObject("select id from wrk_node where node_key='common'", UUID.class));
		threads.saveAndFlush(value);
		members.saveAndFlush(new ThrMbr(value.getId(), asker, ThrMbrRole.OWNER, asker));
		members.saveAndFlush(new ThrMbr(value.getId(), clicker, ThrMbrRole.MEMBER, asker));
		return value.getId();
	}
}
