package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.UserIdentityService;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.domain.ThrMbr;
import com.onggijonggi.common.chat.domain.ThrMbrRole;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import com.onggijonggi.common.chat.persistence.ThrRepository;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.client.RestTestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.InstanceOfAssertFactories.MAP;

/**
 * Class Name : ThreadControllerTest.java
 * Description : DIRECT·COLLAB 공용 이력 조회 `GET /api/threads/{threadId}/messages`를
 *               검증한다(이슈 #219). DIRECT 쪽 시나리오는 `CollabThreadControllerTest`의
 *               `rejectsTheCollabHistoryAliasForAnActiveDirectOwner`와 같은 방식으로 thr·
 *               thr_mbr을 직접 심는다 — HTTP 채팅 흐름 전체를 거칠 필요가 없다. 채팅이 만든
 *               DIRECT 이력을 이 엔드포인트로 읽는 통합 시나리오는
 *               `ChatControllerTest.readsDirectHistoryFromTheCommonThreadEndpoint`가 계속 맡는다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, CollabRoomFixture.class,
		FakeKeycloakAdminConfig.class})
class ThreadControllerTest {

	@LocalServerPort
	private int port;

	@Autowired
	private CollabRoomFixture.CollabRooms rooms;

	@Autowired
	private MsgRepository msgRepository;

	@Autowired
	private ThrMbrRepository thrMbrRepository;

	@Autowired
	private ThrRepository thrRepository;

	@Autowired
	private UserIdentityService userIdentityService;

	private RestTestClient restTestClient;

	@BeforeEach
	void setUp() {
		restTestClient = RestTestClient.bindToServer()
				.baseUrl("http://localhost:" + port)
				.build();
	}

	@Test
	void rejectsNegativeAfterSeq() {
		UUID ownerId = userIdentityService.resolveOrProvision("thread-history-negative").block();
		UUID threadId = UUID.randomUUID();
		thrRepository.save(Thr.direct(threadId, ownerId, "1:1 대화"));
		thrMbrRepository.save(new ThrMbr(threadId, ownerId, ThrMbrRole.OWNER, ownerId));

		restTestClient.get()
				.uri("/api/threads/{threadId}/messages?afterSeq=-1", threadId)
				.header(HttpHeaders.AUTHORIZATION,
						"Bearer " + TestJwtSupport.signedJwt("thread-history-negative", List.of("USER")))
				.exchange()
				.expectStatus().isBadRequest();
	}

	@Test
	void returnsDirectThreadHistoryForItsOwner() {
		UUID ownerId = userIdentityService.resolveOrProvision("thread-history-owner").block();
		UUID threadId = UUID.randomUUID();
		thrRepository.save(Thr.direct(threadId, ownerId, "1:1 대화"));
		ThrMbr owner = thrMbrRepository.save(new ThrMbr(threadId, ownerId, ThrMbrRole.OWNER, ownerId));
		msgRepository.save(Msg.human(UUID.randomUUID(), threadId, 0, owner.getId(), "안녕 AI야", "client-1"));
		msgRepository.save(Msg.pendingAgent(UUID.randomUUID(), threadId, 1));
		msgRepository.save(Msg.human(UUID.randomUUID(), threadId, 2, owner.getId(), "id를 남기기 전의 말"));

		restTestClient.get()
				.uri("/api/threads/{threadId}/messages", threadId)
				.header(HttpHeaders.AUTHORIZATION,
						"Bearer " + TestJwtSupport.signedJwt("thread-history-owner", List.of("USER")))
				.exchange()
				.expectStatus().isOk()
				.expectBody()
				.jsonPath("$[0].athKind").isEqualTo("HUMAN")
				.jsonPath("$[0].content").isEqualTo("안녕 AI야")
				// 보낸 화면이 붙인 id(이슈 #564). 없는 메시지에도 칸은 있어야 화면이 옛 서버의 응답과 가른다.
				.jsonPath("$[0].clientMsgId").isEqualTo("client-1")
				.jsonPath("$[1]").value(row -> assertThat(row).asInstanceOf(MAP).containsEntry("clientMsgId", null))
				.jsonPath("$[2]").value(row -> assertThat(row).asInstanceOf(MAP).containsEntry("clientMsgId", null));
	}

	@Test
	void returnsCollabThreadHistoryToo() {
		UUID threadId = rooms.openRoom("thread-history-collab-owner");

		restTestClient.get()
				.uri("/api/threads/{threadId}/messages", threadId)
				.header(HttpHeaders.AUTHORIZATION,
						"Bearer " + TestJwtSupport.signedJwt("thread-history-collab-owner", List.of("USER")))
				.exchange()
				.expectStatus().isOk();
	}

	/** 이슈 #486 — 내가 멘션 없이 올렸고 응한 답변이 없는 메시지에만 askable이 켜진다. */
	@Test
	void marksOnlyMyUnmentionedUnansweredMessagesAskable() {
		UUID threadId = rooms.openRoom("thread-history-askable-owner");
		ThrMbr owner = thrMbrRepository.findByThrIdAndStatus(threadId, com.onggijonggi.common.chat.domain.ThrMbrStatus.ACTIVE)
				.get(0);
		UUID askable = UUID.randomUUID();
		UUID mentioned = UUID.randomUUID();
		UUID answered = UUID.randomUUID();
		msgRepository.save(Msg.human(askable, threadId, 0, owner.getId(), "그냥 한 말"));
		msgRepository.save(Msg.human(mentioned, threadId, 1, owner.getId(), "@AI 물어본 말"));
		msgRepository.save(Msg.human(answered, threadId, 2, owner.getId(), "이미 물은 말"));
		UUID answerToAsked = UUID.randomUUID();
		msgRepository.save(Msg.pendingAgent(answerToAsked, threadId, 3, answered));
		UUID answerToMentioned = UUID.randomUUID();
		msgRepository.save(Msg.pendingAgent(answerToMentioned, threadId, 4, mentioned));

		restTestClient.get()
				.uri("/api/threads/{threadId}/messages", threadId)
				.header(HttpHeaders.AUTHORIZATION,
						"Bearer " + TestJwtSupport.signedJwt("thread-history-askable-owner", List.of("USER")))
				.exchange()
				.expectStatus().isOk()
				.expectBody()
				.jsonPath("$[?(@.content=='그냥 한 말')].askable").isEqualTo(true)
				.jsonPath("$[?(@.content=='@AI 물어본 말')].askable").isEqualTo(false)
				.jsonPath("$[?(@.content=='이미 물은 말')].askable").isEqualTo(false)
				// 답변은 응한 사람 메시지를 알려 준다 — 나중에 물은 메시지든 멘션을 붙여 보낸 메시지든 같다.
				.jsonPath("$[?(@.seq==3)].askedMsgId").isEqualTo(answered.toString())
				.jsonPath("$[?(@.seq==4)].askedMsgId").isEqualTo(mentioned.toString());
	}

	@Test
	void rejectsMessageHistoryForNonParticipants() {
		UUID ownerId = userIdentityService.resolveOrProvision("thread-history-private-owner").block();
		UUID threadId = UUID.randomUUID();
		thrRepository.save(Thr.direct(threadId, ownerId, "1:1 대화"));
		thrMbrRepository.save(new ThrMbr(threadId, ownerId, ThrMbrRole.OWNER, ownerId));

		restTestClient.get()
				.uri("/api/threads/{threadId}/messages", threadId)
				.header(HttpHeaders.AUTHORIZATION,
						"Bearer " + TestJwtSupport.signedJwt("thread-history-outsider", List.of("USER")))
				.exchange()
				.expectStatus().isNotFound();
	}


	/** seq 0~4 사람 메시지 다섯 건이 든 1:1 방을 만들고 주인의 subject로 읽을 수 있게 한다(이슈 #480). */
	private UUID directThreadWithFiveMessages(String subject) {
		UUID ownerId = userIdentityService.resolveOrProvision(subject).block();
		UUID threadId = UUID.randomUUID();
		thrRepository.save(Thr.direct(threadId, ownerId, "1:1 대화"));
		ThrMbr owner = thrMbrRepository.save(new ThrMbr(threadId, ownerId, ThrMbrRole.OWNER, ownerId));
		for (int seq = 0; seq < 5; seq++) {
			msgRepository.save(Msg.human(UUID.randomUUID(), threadId, seq, owner.getId(), "메시지 " + seq));
		}
		return threadId;
	}

	private RestTestClient.ResponseSpec history(UUID threadId, String subject, String query) {
		return restTestClient.get()
				.uri("/api/threads/{threadId}/messages" + query, threadId)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + TestJwtSupport.signedJwt(subject, List.of("USER")))
				.exchange();
	}

	@Test
	void returnsTheLatestPageInChronologicalOrder() {
		UUID threadId = directThreadWithFiveMessages("thread-page-latest");

		history(threadId, "thread-page-latest", "?limit=2")
				.expectStatus().isOk()
				.expectBody()
				.jsonPath("$.length()").isEqualTo(2)
				.jsonPath("$[0].seq").isEqualTo(3)
				.jsonPath("$[1].seq").isEqualTo(4);
	}

	@Test
	void returnsThePageBeforeTheGivenSeq() {
		UUID threadId = directThreadWithFiveMessages("thread-page-before");

		history(threadId, "thread-page-before", "?beforeSeq=3&limit=2")
				.expectStatus().isOk()
				.expectBody()
				.jsonPath("$.length()").isEqualTo(2)
				.jsonPath("$[0].seq").isEqualTo(1)
				.jsonPath("$[1].seq").isEqualTo(2);

		// limit를 생략하면 기본 건수이고, 남은 것이 그보다 적으면 있는 만큼만 온다.
		history(threadId, "thread-page-before", "?beforeSeq=1")
				.expectStatus().isOk()
				.expectBody()
				.jsonPath("$.length()").isEqualTo(1)
				.jsonPath("$[0].seq").isEqualTo(0);
	}

	@Test
	void returnsEverythingWhenNoPagingParameterIsGiven() {
		UUID threadId = directThreadWithFiveMessages("thread-page-none");

		history(threadId, "thread-page-none", "")
				.expectStatus().isOk()
				.expectBody()
				.jsonPath("$.length()").isEqualTo(5)
				.jsonPath("$[0].seq").isEqualTo(0)
				.jsonPath("$[4].seq").isEqualTo(4);
	}

	@Test
	void rejectsInvalidPagingParameters() {
		UUID threadId = directThreadWithFiveMessages("thread-page-invalid");

		for (String query : List.of("?limit=0", "?limit=201", "?beforeSeq=-1", "?afterSeq=1&limit=2",
				"?afterSeq=1&beforeSeq=3")) {
			history(threadId, "thread-page-invalid", query).expectStatus().isBadRequest();
		}
	}

}
