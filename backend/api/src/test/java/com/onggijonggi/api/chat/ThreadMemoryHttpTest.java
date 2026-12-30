package com.onggijonggi.api.chat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.onggijonggi.common.user.AppUser;
import com.onggijonggi.common.user.AppUserRepository;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.client.RestTestClient;
import reactor.core.publisher.Mono;

/**
 * Class Name : ThreadMemoryHttpTest.java
 * Description : 기억 취소·출처 API(#541)와 방 기억 목록·틀렸다고 알리기(#542)의 주소·본문·인증과 거절 코드를 확인한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
class ThreadMemoryHttpTest {

	@LocalServerPort
	private int port;
	@MockitoBean
	private ThreadMemoryService memories;
	@MockitoBean
	private RankedDisplayNames names;
	@Autowired
	private AppUserRepository users;

	private RestTestClient client;
	private final UUID thread = UUID.randomUUID();
	private final UUID memory = UUID.randomUUID();
	private final UUID node = UUID.randomUUID();
	private final UUID request = UUID.randomUUID();

	@BeforeEach
	void setUp() {
		client = RestTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
	}

	@Test
	void cancellingReachesTheServiceAsTheCaller() {
		cancel("{\"requestId\":\"" + request + "\",\"expectedStatus\":\"CANDIDATE\"}").expectStatus().isNoContent();
		verify(memories).cancel(eq(thread), eq(memory), eq(request), any(), eq("CANDIDATE"));
	}

	@Test
	void theRoomListAndCorrectionsReachTheServiceAsTheCaller() {
		when(memories.inRoom(eq(thread), any())).thenReturn(new RoomMemoriesView(true, List.of(new RoomMemoriesView.Usable(memory, node, List.of("fin"), "재무팀", "품의 기준",
				LocalDate.of(2026, 12, 28), null, null, "CONFIRMED", RoomMemoriesView.Action.OBJECT, null, true)),
				List.of(new RoomMemoriesView.Request(memory, List.of("law"), "재무팀", "품의 기준", "CANDIDATE", null, LocalDate.of(2026, 12, 28), null, false, true)), List.of()));
		get("memory-owner", "").expectStatus().isOk().expectBody().json("""
				{"savable":true,"memories":[{"id":"%s","nodeId":"%s","agents":["fin"],"agent":"fin","nodeName":"재무팀","fact":"품의 기준","savedOn":"2026-12-28","startsOn":null,"endsOn":null,
				"status":"CONFIRMED","action":"OBJECT","revives":null,"objected":true}],"requests":[{"id":"%s","agents":["law"],"agent":"law","nodeName":"재무팀","fact":"품의 기준","status":"CANDIDATE","reason":null,
				"savedOn":"2026-12-28","expiresOn":null,"replaces":false,"share":true}],"objections":[]}""".formatted(memory, node, memory), JsonCompareMode.STRICT);

		String id = "\"requestId\":\"" + request + "\"";
		post("correct", "{" + id + ",\"expectedStatus\":\"CONFIRMED\",\"expectedNodeId\":\"" + node + "\",\"fact\":\"새 기준\"}").expectStatus().isNoContent();
		post("correct", "{" + id + ",\"expectedStatus\":\"CONFIRMED\"}").expectStatus().isBadRequest();
		post("objections", "{" + id + ",\"reason\":\"틀림\"}").expectStatus().isNoContent();
		post("objections", "{" + id + "}").expectStatus().isBadRequest();
		verify(memories).correct(eq(thread), eq(memory), eq(request), any(), eq("CONFIRMED"), eq(node), eq("새 기준"));
		verify(memories).object(eq(thread), eq(memory), eq(request), any(), eq("틀림"), eq(null));
		send(HttpMethod.PUT, "/agents", "{" + id + ",\"expectedAgents\":[\"fin\"],\"agents\":[\"law\",\"fin\"]}").expectStatus().isNoContent();
		verify(memories).changeRoomAgents(eq(thread), eq(memory), eq(request), any(), eq(Set.of("fin")), eq(Set.of("fin", "law")));

		UUID answer = UUID.randomUUID();
		when(memories.choose(eq(thread), eq(answer), eq(2), eq(ThreadMemoryService.Choice.SHARE), eq(memory), any())).thenReturn(null);
		choose(answer, "{\"ordinal\":2,\"choice\":\"SHARE\",\"memoryId\":\"" + memory + "\"}").expectStatus().isOk().expectBody().json("{\"memory\":null}",
				JsonCompareMode.STRICT);
		when(memories.choose(eq(thread), eq(answer), eq(1), eq(ThreadMemoryService.Choice.KEEP), eq(null), any()))
				.thenReturn(new MemoryView(memory, List.of("law"), "재무팀", "품의 기준", "CANDIDATE", false, true, false));
		choose(answer, "{\"ordinal\":1,\"choice\":\"KEEP\"}").expectStatus().isOk().expectBody().jsonPath("$.memory.agents[0]").isEqualTo("law");

		doThrow(ThreadDocumentException.memoryObjectionOpen()).when(memories).object(any(), any(), any(), any(), any(), any());
		post("objections", "{" + id + ",\"reason\":\"틀림\"}").expectStatus().isEqualTo(HttpStatus.CONFLICT)
				.expectBody().jsonPath("$.error.code").isEqualTo("MEMORY_OBJECTION_OPEN");
	}

	@Test
	void refusalsKeepTheirCodeAndIncompleteOrAnonymousRequestsStopHere() {
		cancel("{}").expectStatus().isBadRequest();
		// 무엇을 보고 눌렀는지 모르는 요청은 받지 않는다.
		for (String action : List.of("cancel", "correct")) post(action, "{\"requestId\":\"" + request + "\"}").expectStatus().isBadRequest();
		for (String incomplete : List.of("\"agents\":[\"law\"]", "\"expectedAgents\":[\"fin\"]", "\"expectedAgents\":[null],\"agents\":[\"law\"]"))
			send(HttpMethod.PUT, "/agents", "{\"requestId\":\"" + request + "\"," + incomplete + "}").expectStatus().isBadRequest();
		for (String incomplete : List.of("{\"choice\":\"KEEP\"}", "{\"ordinal\":1}", "{\"ordinal\":1,\"choice\":\"LATER\"}"))
			choose(UUID.randomUUID(), incomplete).expectStatus().isBadRequest();
		client.post().uri("/api/threads/" + thread + "/memories/" + memory + "/cancel").exchange().expectStatus().isUnauthorized();
		verifyNoInteractions(memories);

		doThrow(ThreadDocumentException.memoryAnswerPending()).when(memories).choose(any(), any(), eq(1), any(), any(), any());
		choose(UUID.randomUUID(), "{\"ordinal\":1,\"choice\":\"KEEP\"}").expectStatus().isEqualTo(HttpStatus.CONFLICT)
				.expectBody().jsonPath("$.error.code").isEqualTo("MEMORY_ANSWER_PENDING");
		doThrow(ThreadDocumentException.memoryConflict()).when(memories).cancel(any(), any(), any(), any(), any());
		cancel("{\"requestId\":\"" + request + "\",\"expectedStatus\":\"CONFIRMED\"}").expectStatus().isEqualTo(HttpStatus.CONFLICT)
				.expectBody().jsonPath("$.error.code").isEqualTo("MEMORY_STATE_CONFLICT");
	}

	/** 볼 수 없는 방이면 상태만 나가고, 저장한 사람은 로그인 식별자가 아니라 이름으로 나간다. */
	@Test
	void theSourceShowsTheNameAndOnlyAVisibleRoom() {
		UUID origin = UUID.randomUUID();
		when(memories.origin(eq(thread), eq(memory), any())).thenReturn(
				new ThreadMemoryService.Origin("saver", MemorySource.RoomState.VISIBLE, origin, "예산 방"),
				new ThreadMemoryService.Origin("saver", MemorySource.RoomState.HIDDEN, null, null));
		when(names.displayName("saver")).thenReturn(Mono.just(Optional.of("황정민 대리")), Mono.just(Optional.empty()));

		source("memory-owner").expectStatus().isOk().expectBody().json("{\"requester\":\"황정민 대리\",\"roomState\":\"VISIBLE\",\"threadId\":\"" + origin
				+ "\",\"title\":\"예산 방\"}", JsonCompareMode.STRICT);
		source("memory-owner").expectStatus().isOk().expectBody().json("{\"requester\":null,\"roomState\":\"HIDDEN\",\"threadId\":null,\"title\":null}",
				JsonCompareMode.STRICT);
	}

	/** 토큰은 만료될 때까지 살아 있다. 비활성이 된 계정은 읽기도 바로 막혀야 한다. */
	@Test
	void aDeactivatedAccountCannotRead() {
		AppUser retired = new AppUser("memory-retired");
		retired.deactivate();
		users.save(retired);

		source("memory-retired").expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
		get("memory-retired", "").expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
		verifyNoInteractions(memories);
	}

	private RestTestClient.ResponseSpec source(String subject) {
		return get(subject, "/" + memory + "/source");
	}

	private RestTestClient.ResponseSpec get(String subject, String path) {
		return client.get().uri("/api/threads/" + thread + "/memories" + path)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + TestJwtSupport.signedJwt(subject, List.of("USER"))).exchange();
	}

	private RestTestClient.ResponseSpec cancel(String body) {
		return post("cancel", body);
	}

	private RestTestClient.ResponseSpec post(String action, String body) {
		return send(HttpMethod.POST, "/" + action, body);
	}

	private RestTestClient.ResponseSpec choose(UUID answer, String body) {
		return sendTo(HttpMethod.POST, "/messages/" + answer + "/memory-choice", body);
	}

	private RestTestClient.ResponseSpec send(HttpMethod method, String path, String body) {
		return sendTo(method, "/memories/" + memory + path, body);
	}

	private RestTestClient.ResponseSpec sendTo(HttpMethod method, String path, String body) {
		return client.method(method).uri("/api/threads/" + thread + path)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + TestJwtSupport.signedJwt("memory-owner", List.of("USER")))
				.contentType(MediaType.APPLICATION_JSON).body(body).exchange();
	}
}
