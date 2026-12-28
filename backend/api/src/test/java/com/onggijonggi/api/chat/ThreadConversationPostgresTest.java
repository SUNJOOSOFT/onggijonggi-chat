package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.authz.RbacBootstrapService;
import com.onggijonggi.api.authz.WorkspaceAuthorizer;
import com.onggijonggi.api.chat.ThreadConversationReader.Range;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgStatus;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.domain.ThrMbr;
import com.onggijonggi.common.chat.domain.ThrMbrRole;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import com.onggijonggi.common.chat.persistence.ThrRepository;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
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
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : ThreadConversationPostgresTest.java
 * Description : 실제 최신 Flyway·PostgreSQL에서 대화 구간 읽기(이슈 #531)가 이 방의 끝난 사람·AI 메시지만 순서대로 돌려주는지 검증한다 —
 *               다른 방, 입퇴장·승인 줄, 실패·중지된 답변은 빠지고, 답을 받지 못한 요청은 남는다. 방에 들어올 수 없는 사람은 읽지 못한다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
@Testcontainers(disabledWithoutDocker = true)
class ThreadConversationPostgresTest {
	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("thread_conv").withUsername("test").withPassword("test");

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

	private static final Instant NINE = Instant.parse("2026-12-24T00:00:00Z");

	@Autowired ThreadConversationReader reader;
	@Autowired MsgPersistenceService service;
	@Autowired MsgFileService files;
	@Autowired JdbcTemplate jdbc;
	@Autowired ThrRepository threads;
	@Autowired ThrMbrRepository members;
	@Autowired MsgRepository messages;
	@Autowired RbacBootstrapService bootstrap;
	@Autowired ThreadMessageDispatcher dispatcher;
	@MockitoBean ThreadSourceStorage storage;
	@MockitoBean WorkspaceAuthorizer authorizer;
	UUID tenant;
	UUID node;
	UUID user;
	UUID room;
	UUID member;

	@BeforeEach void setup() {
		when(authorizer.canViewBlocking(anyString(), any())).thenReturn(true);
		when(authorizer.canView(anyString(), any())).thenReturn(Mono.just(true));
		bootstrap.runCurrentConfiguration();
		jdbc.update("delete from thr");
		tenant = jdbc.queryForObject("select id from tnn where tnn_key='ogjg'", UUID.class);
		node = jdbc.queryForObject("select id from wrk_node where node_key='common'", UUID.class);
		user = UUID.randomUUID();
		jdbc.update("insert into app_user(id,keycloak_subj) values (?,?)", user, "conv-" + user);
		room = newRoom("읽는 방");
		member = members.findByThrIdAndStatus(room, com.onggijonggi.common.chat.domain.ThrMbrStatus.ACTIVE).get(0).getId();
	}

	@Test void readsOnlyThisRoomsFinishedMessagesInOrder() {
		Msg asked = human(3, 0, "@AI 답을 받지 못한 요청");
		agent(4, 1, asked, null, MsgStatus.FAILED);
		Msg plain = human(5, 2, "그냥 한 말");
		notice(6, 3);
		messages.saveAndFlush(at(Msg.system(room, 7, "위험 발화 안내"), 4));
		Msg cancelled = human(20, 5, "@AI 중지한 요청");
		agent(21, 6, cancelled, null, MsgStatus.CANCELLED);
		Msg answered = human(22, 7, "@FIN 예산은?");
		UUID answer = agent(23, 8, answered, "3억입니다", MsgStatus.COMPLETE);
		Msg waiting = human(24, 9, "@AI 지금 답하는 중");
		service.createPendingAgentMessageBlocking(UUID.randomUUID(), 25, room, waiting.getId());
		UUID other = newRoom("다른 방");
		messages.saveAndFlush(at(Msg.human(UUID.randomUUID(), other, 5, members.findByThrIdAndStatus(other,
				com.onggijonggi.common.chat.domain.ThrMbrStatus.ACTIVE).get(0).getId(), "다른 방의 비밀"), 2));

		var slice = reader.read(room, Range.seqs(0, 100), waiting.getId(), false, labels());

		assertThat(slice.rest()).isNull();
		assertThat(slice.entries()).extracting(ThreadConversationReader.Entry::msgId)
				.containsExactly(asked.getId(), plain.getId(), cancelled.getId(), answered.getId(), answer);
		assertThat(slice.entries()).extracting(ThreadConversationReader.Entry::label).last().isEqualTo("12/24 09:08 @FIN의 답변");
		assertThat(slice.entries().toString()).doesNotContain("비밀").doesNotContain("위험 발화");
		var extent = reader.extent(room, Range.seqs(0, 100), waiting.getId());
		assertThat(extent).isEqualTo(new ThreadConversationReader.Extent(5, 3, 23, at(0), at(8)));
		assertThat(reader.extent(room, Range.seqs(6, 7), null)).isNull();
		// 뺄 메시지를 정하지 않으면 아무것도 빼지 않는다.
		assertThat(reader.extent(room, Range.seqs(0, 100), null).total()).isEqualTo(6);
	}

	@Test void boundsAreExactAndBothDirectionsMeetWithoutGaps() {
		for (int i = 0; i < 700; i++) human(1 + i * 3L, i, "말 " + i);

		// 번호는 양끝을, 시각은 시작만 포함한다.
		assertThat(seqs(reader.read(room, Range.seqs(4, 10), null, false, labels()))).containsExactly(4L, 7L, 10L);
		assertThat(seqs(reader.read(room, new Range(0, 5000, at(1), at(3)), null, false, labels()))).containsExactly(4L, 7L);
		assertThat(reader.read(room, new Range(0, 5000, at(1), at(3)), null, false, labels()).rest()).isNull();
		assertThat(reader.extent(room, new Range(0, 5000, at(1), at(3)), null))
				.isEqualTo(new ThreadConversationReader.Extent(2, 4, 7, at(1), at(2)));

		// 앞에서부터 이어 읽어도, 뒤에서부터 거슬러 읽어도 빠지거나 겹치지 않는다. 한 번에 읽는 개수 상한(300)에도 걸린다.
		List<Long> forward = new ArrayList<>();
		Range range = Range.seqs(0, 5000);
		int pages = 0;
		while (range != null) {
			var slice = reader.read(room, range, null, false, labels());
			forward.addAll(seqs(slice));
			range = slice.rest() == null ? null : Range.seqs(slice.rest().firstSeq(), 5000);
			pages++;
		}
		List<Long> backward = new ArrayList<>();
		range = Range.seqs(0, 5000);
		while (range != null) {
			var slice = reader.read(room, range, null, true, labels());
			backward.addAll(0, seqs(slice));
			range = slice.rest() == null ? null : Range.seqs(0, slice.rest().lastSeq());
		}
		assertThat(pages).isGreaterThanOrEqualTo(3);
		assertThat(forward).hasSize(700).isSorted().doesNotHaveDuplicates().isEqualTo(backward);
	}

	/** 디스패처에는 읽기를 받지 않는 테스트용 생성자가 있어, 운영에서 빠져도 컴파일과 기동은 된다. */
	@Test void theRunningAppHandsTheReaderToItsTurns() {
		assertThat(ReflectionTestUtils.getField(dispatcher, "conversationReader")).isSameAs(reader);
	}

	@Test void attachmentsAreNamedAndTheirTextStaysOut() {
		var file = files.uploadBlocking(user, "견적서.txt", "견적 본문 삼억".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		UUID id = UUID.randomUUID();
		service.persistHumanMessageBlocking(id, 3, room, user, "봐주세요", List.of(file.getId()), null, null);

		assertThat(reader.read(room, Range.seqs(0, 10), null, false, labels()).entries()).singleElement()
				.satisfies(entry -> assertThat(entry.body()).isEqualTo("봐주세요\n(첨부 파일: 견적서.txt)"));
	}

	/** AI를 부를 때와 같은 접근 조건 — 참여자가 아니거나, 나갔거나, 워크스페이스를 볼 수 없으면 읽지 못한다. */
	@Test void onlyPeopleWhoCanUseTheRoomMayRead() {
		CurrentActor actor = new CurrentActor(user, "conv-" + user, "황정민");
		UUID stranger = UUID.randomUUID();
		jdbc.update("insert into app_user(id,keycloak_subj) values (?,?)", stranger, "conv-" + stranger);

		assertThat(reader.mayRead(room, actor)).isTrue();
		assertThat(reader.mayRead(room, new CurrentActor(stranger, "conv-" + stranger, "남"))).isFalse();
		assertThat(reader.mayRead(UUID.randomUUID(), actor)).isFalse();
		when(authorizer.canView(anyString(), any())).thenReturn(Mono.just(false));
		assertThat(reader.mayRead(room, actor)).isFalse();
	}

	private static List<Long> seqs(ThreadConversationReader.Slice slice) {
		return slice.entries().stream().map(ThreadConversationReader.Entry::seq).toList();
	}

	private static SpeakerLabels labels() {
		return new SpeakerLabels(ZoneId.of("Asia/Seoul"), NINE);
	}

	private UUID newRoom(String title) {
		Thr value = Thr.collab(user, title);
		value.placeIn(tenant, node);
		threads.saveAndFlush(value);
		members.saveAndFlush(new ThrMbr(value.getId(), user, ThrMbrRole.OWNER, user));
		return value.getId();
	}

	private Msg human(long seq, int minute, String content) {
		return messages.saveAndFlush(at(Msg.human(UUID.randomUUID(), room, seq, member, content), minute));
	}

	/** 저장 경로 그대로 PENDING에서 끝난 상태로 바꾼다. */
	private UUID agent(long seq, int minute, Msg request, String content, MsgStatus status) {
		UUID id = messages.saveAndFlush(at(Msg.pendingAgent(UUID.randomUUID(), room, seq, request.getId()), minute)).getId();
		String fin = new AnswerTrace(Agent.FIN, null, null, null).toPylJson(new ObjectMapper());
		if (status == MsgStatus.COMPLETE) service.completeBlocking(id, content, null, fin, null);
		else if (status == MsgStatus.CANCELLED) service.cancelBlocking(id, "중지 전까지의 답", fin, null);
		else service.failBlocking(id, status, fin);
		return id;
	}

	private void notice(long seq, int minute) {
		messages.saveAndFlush(at(Msg.system(room, seq, "", "{\"kind\":\"MEMBERSHIP\"}"), minute));
	}

	private static Instant at(int minute) {
		return NINE.plusSeconds(minute * 60L);
	}

	private static Msg at(Msg msg, int minute) {
		ReflectionTestUtils.setField(msg, "createdAt", at(minute));
		return msg;
	}
}
