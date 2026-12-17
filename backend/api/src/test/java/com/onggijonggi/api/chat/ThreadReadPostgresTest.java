package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.authz.RbacBootstrapService;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.domain.ThrMbr;
import com.onggijonggi.common.chat.domain.ThrMbrRole;
import com.onggijonggi.common.chat.domain.ThrMbrStatus;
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
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Class Name : ThreadReadPostgresTest.java
 * Description : 실제 최신 Flyway·PostgreSQL에서 협업방의 안 읽은 메시지 수를 세는 규칙과 읽음 표시를 검증한다(#236).
 *               읽은 위치 컬럼은 엔티티에 없어 H2 테스트로는 볼 수 없다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class,
		FakeMemberAttributesConfig.class})
@Testcontainers(disabledWithoutDocker = true)
class ThreadReadPostgresTest {
	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("thread_read").withUsername("test").withPassword("test");

	@DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
		r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		r.add("spring.datasource.username", POSTGRES::getUsername);
		r.add("spring.datasource.password", POSTGRES::getPassword);
		r.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
		r.add("spring.flyway.enabled", () -> "true");
		r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
		r.add("app.rbac.workspace-setup-path", () -> Path.of("../../infra/config/workspace-setup.default.yml").toAbsolutePath().normalize().toString());
	}

	@Autowired ThreadReadService service;
	@Autowired JdbcTemplate jdbc;
	@Autowired ThrRepository threads;
	@Autowired ThrMbrRepository members;
	@Autowired MsgRepository messages;
	@Autowired RbacBootstrapService bootstrap;
	CurrentActor writer;
	CurrentActor reader;
	UUID room;
	UUID writerMember;
	UUID readerMember;

	@BeforeEach void setup() {
		bootstrap.runCurrentConfiguration();
		jdbc.update("delete from thr");
		writer = actor();
		reader = actor();
		room = place(Thr.collab(writer.userId(), "안 읽음 방"));
		writerMember = join(room, writer, ThrMbrRole.OWNER);
		readerMember = join(room, reader, ThrMbrRole.MEMBER);
	}

	@Test void countsOthersMessagesAndFinishedAnswersOnly() {
		human("첫 글");
		messages.saveAndFlush(Msg.completedAgent(UUID.randomUUID(), room, nextSeq(), "AI 답변"));
		messages.saveAndFlush(Msg.pendingAgent(UUID.randomUUID(), room, nextSeq()));
		messages.saveAndFlush(Msg.system(room, nextSeq(), "입장했습니다"));
		messages.saveAndFlush(Msg.human(UUID.randomUUID(), room, nextSeq(), readerMember, "내 글"));

		assertThat(unread(reader)).containsExactly(new UnreadCount(room, 2));
		// 글을 쓴 사람에게는 AI 답변과 다른 사람 글 하나씩이다.
		assertThat(unread(writer)).containsExactly(new UnreadCount(room, 2));
	}

	@Test void readingClearsTheCountAndOnlyLaterMessagesCountAgain() {
		long first = human("첫 글");
		long second = human("둘째 글");
		read(reader, first);
		assertThat(unread(reader)).containsExactly(new UnreadCount(room, 1));
		read(reader, second);
		assertThat(unread(reader)).isEmpty();
		human("셋째 글");
		assertThat(unread(reader)).containsExactly(new UnreadCount(room, 1));
	}

	@Test void aLateRequestWithASmallerSeqDoesNotMoveBackwards() {
		long first = human("첫 글");
		long second = human("둘째 글");
		read(reader, second);
		read(reader, first);
		assertThat(unread(reader)).isEmpty();
	}

	@Test void messagesBeforeJoiningAreNotUnread() {
		human("초대 전 글");
		CurrentActor late = actor();
		join(room, late, ThrMbrRole.MEMBER);
		assertThat(unread(late)).isEmpty();
		human("초대 뒤 글");
		assertThat(unread(late)).containsExactly(new UnreadCount(room, 1));
	}

	@Test void anAnswerFinishedAfterLeavingIsUnreadEvenWhenItsNumberWasTakenEarlier() {
		long question = human("질문");
		long answer = nextSeq();
		Msg pending = messages.saveAndFlush(Msg.pendingAgent(UUID.randomUUID(), room, answer));
		read(reader, question);
		assertThat(unread(reader)).isEmpty();
		jdbc.update("update msg set status='COMPLETE', content='답변', completed_at=now() where id=?", pending.getId());
		assertThat(unread(reader)).containsExactly(new UnreadCount(room, 1));
	}

	@Test void archivedRoomsDirectChatsAndEndedMembershipsAreLeftOut() {
		human("글");
		UUID direct = place(Thr.direct(UUID.randomUUID(), reader.userId(), "1:1"));
		join(direct, reader, ThrMbrRole.OWNER);
		messages.saveAndFlush(Msg.completedAgent(UUID.randomUUID(), direct, 100, "1:1 답변"));
		assertThat(unread(reader)).extracting(UnreadCount::threadId).containsExactly(room);

		ThrMbr left = members.findById(readerMember).orElseThrow();
		left.end(ThrMbrStatus.LEFT, "SELF_LEFT");
		members.saveAndFlush(left);
		assertThat(unread(reader)).isEmpty();

		messages.saveAndFlush(Msg.completedAgent(UUID.randomUUID(), room, nextSeq(), "AI 답변"));
		assertThat(unread(writer)).hasSize(1);
		Thr archived = threads.findById(room).orElseThrow();
		archived.archive();
		threads.saveAndFlush(archived);
		assertThat(unread(writer)).isEmpty();
	}

	@Test void onlyActiveMembersOfACollabRoomCanMarkRead() {
		notFound(() -> read(actor(), 1));
		notFound(() -> service.markRead(UUID.randomUUID(), 1, reader).block());
		UUID direct = place(Thr.direct(UUID.randomUUID(), reader.userId(), "1:1"));
		join(direct, reader, ThrMbrRole.OWNER);
		notFound(() -> service.markRead(direct, 1, reader).block());
	}

	private List<UnreadCount> unread(CurrentActor who) {
		return service.unread(who).block();
	}

	private void read(CurrentActor who, long seq) {
		service.markRead(room, seq, who).block();
	}

	private long human(String content) {
		long seq = nextSeq();
		messages.saveAndFlush(Msg.human(UUID.randomUUID(), room, seq, writerMember, content));
		return seq;
	}

	private UUID place(Thr thread) {
		thread.placeIn(jdbc.queryForObject("select id from tnn where tnn_key='ogjg'", UUID.class),
				jdbc.queryForObject("select id from wrk_node where node_key='common'", UUID.class));
		return threads.saveAndFlush(thread).getId();
	}

	private UUID join(UUID thread, CurrentActor who, ThrMbrRole role) {
		return members.saveAndFlush(new ThrMbr(thread, who.userId(), role, writer.userId())).getId();
	}

	private long nextSeq() {
		Thr thread = threads.findById(room).orElseThrow();
		long seq = thread.reserveSeqBlock(1);
		threads.saveAndFlush(thread);
		return seq;
	}

	private CurrentActor actor() {
		UUID id = UUID.randomUUID();
		String subject = "read-" + id;
		jdbc.update("insert into app_user(id,keycloak_subj) values (?,?)", id, subject);
		return new CurrentActor(id, subject, subject);
	}

	private void notFound(Runnable action) {
		assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
				error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
	}
}
