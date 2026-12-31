package com.onggijonggi.api.chat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.user.AppUser;
import com.onggijonggi.common.user.AppUserRepository;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * Class Name : KnowledgeMemoryHttpTest.java
 * Description : 기억 관리 API(이슈 #542)의 인가(플랫폼 관리자만), 요청 읽기, 응답 모양, 오류 코드를 실제 서버 기동 상태에서 확인한다.
 *               casbin 프로필 없이 뜬다. 상태 규칙과 조회 범위는 KnowledgeMemoryPostgresTest가 본다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class})
class KnowledgeMemoryHttpTest {

	private static final String BASE = "/api/platform/knowledge/tenants/acme/memories";

	@LocalServerPort
	private int port;
	@Autowired
	private AppUserRepository users;
	@MockitoBean
	private KnowledgeMemoryService reads;
	@MockitoBean
	private ThreadMemoryService memories;
	@MockitoBean
	private AdminNames names;

	private RestTestClient client;
	private final UUID tenant = UUID.randomUUID();
	private final UUID memory = UUID.randomUUID();
	private final UUID node = UUID.randomUUID();
	private final UUID saver = UUID.randomUUID();
	private final UUID objection = UUID.randomUUID();
	private final UUID request = UUID.randomUUID();
	private final Instant now = Instant.parse("2026-12-28T01:00:00Z");
	private final String id = "\"requestId\":\"" + request + "\"";

	@BeforeEach
	void setUp() {
		client = RestTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
		when(reads.tenant("acme")).thenReturn(tenant);
		when(names.ofUsers(any())).thenReturn(Mono.just(Map.of(saver, "황정민 대리")));
	}

	@Test
	void everyPathIsForPlatformAdministratorsOnly() {
		Map<String, HttpMethod> paths = new LinkedHashMap<>();
		for (String path : reading()) paths.put(path, HttpMethod.GET);
		for (String path : List.of("approve", "reject", "replace", "cancel", "purge")) paths.put("/" + memory + "/" + path, HttpMethod.POST);
		paths.put("/" + memory + "/node", HttpMethod.PUT);
		paths.put("/objections/" + objection + "/reject", HttpMethod.POST);
		paths.forEach((path, method) -> {
			client.method(method).uri(BASE + path).header(HttpHeaders.AUTHORIZATION, bearer("USER")).exchange()
					.expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
			client.method(method).uri(BASE + path).exchange().expectStatus().isEqualTo(HttpStatus.UNAUTHORIZED);
		});
		verifyNoInteractions(reads, memories);
	}

	/** 회사에서 빠진 관리자의 토큰은 만료될 때까지 남아 있다. */
	@Test
	void aDeactivatedAdministratorCannotEvenRead() {
		String subject = "knowledge-gone-" + UUID.randomUUID();
		AppUser gone = new AppUser(subject);
		gone.deactivate();
		users.saveAndFlush(gone);
		for (String path : reading())
			client.get().uri(BASE + path)
					.header(HttpHeaders.AUTHORIZATION, "Bearer " + TestJwtSupport.signedJwt(subject, List.of("PLATFORM_ADMIN")))
					.exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
		verifyNoInteractions(reads, memories);
	}

	@Test
	void theListsCarryTheSaversNames() {
		String item = """
				{"id":"%s","nodeId":"%s","nodeName":"재무팀","nodeActive":true,"agents":["fin"],"agent":"fin","fact":"품의 기준은 500만 원이다","status":"CANDIDATE",
				"usable":false,"reason":null,"userId":"%s","userName":"황정민 대리","createdAt":"2026-12-28T01:00:00Z","approvedAt":null,"startsAt":"2026-12-28T01:00:00Z",
				"endsAt":null,"expiresAt":"2026-12-28T01:00:00Z","expiring":true,"replaces":true,"previousFact":"옛 기준","previousNodeId":null,"together":["fin","law"],"share":false,"revives":false,"uses":2,
				"lastUsedAt":null,"grade":"SECRET"}""".formatted(memory, node, saver);
		when(reads.confirmed("acme", node)).thenReturn(List.of(item()));
		when(reads.stale("acme")).thenReturn(List.of(item()));
		when(reads.ended("acme", memory)).thenReturn(List.of(item()));
		when(reads.counts("acme")).thenReturn(new KnowledgeMemoriesView.Counts(2, Map.of(node, 1)));
		when(reads.waiting("acme")).thenReturn(new KnowledgeMemoriesView.Waiting(List.of(item()),
				List.of(new KnowledgeMemoriesView.Objection(objection, item(), "틀림", null, saver, null, now))));

		for (String path : List.of("?nodeId=" + node, "/stale", "/ended?before=" + memory))
			get(path).expectBody().json("[" + item + "]", JsonCompareMode.STRICT);
		get("/counts").expectBody().json("{\"waiting\":2,\"nodes\":{\"" + node + "\":1}}", JsonCompareMode.STRICT);
		get("/waiting").expectBody().json("{\"candidates\":[" + item + "],\"objections\":[{\"id\":\"" + objection + "\",\"memory\":" + item
				+ ",\"reason\":\"틀림\",\"proposed\":null,\"userId\":\"" + saver
				+ "\",\"userName\":\"황정민 대리\",\"createdAt\":\"2026-12-28T01:00:00Z\"}]}", JsonCompareMode.STRICT);
	}

	/** 원문은 글과 이름만 나간다. 방의 id나 제목이 실리면 관리자가 모르던 방이 드러난다. */
	@Test
	void theSourceCarriesNothingAboutTheRoom() {
		when(reads.source(eq("acme"), eq(memory), any())).thenReturn(new KnowledgeMemoriesView.Source(false, List.of(
				new KnowledgeMemoriesView.Message(saver, null, null, "기억해 줘", now, true),
				new KnowledgeMemoriesView.Message(null, null, "fin", "기억했습니다", now, false)), KnowledgeMemoriesView.Meeting.DISCUSSED));
		get("/" + memory + "/source").expectBody().json("""
				{"deleted":false,"meeting":"DISCUSSED","messages":[
				{"userId":"%s","userName":"황정민 대리","agent":null,"content":"기억해 줘","createdAt":"2026-12-28T01:00:00Z","origin":true},
				{"userId":null,"userName":null,"agent":"fin","content":"기억했습니다","createdAt":"2026-12-28T01:00:00Z","origin":false}]}"""
				.formatted(saver), JsonCompareMode.STRICT);
	}

	@Test
	void whatIsComparedAndWhereItWasUsedAreReadSeparately() {
		when(reads.similar("acme", memory)).thenReturn(new KnowledgeMemoriesView.SimilarMemories(false, List.of()));
		when(reads.documents("acme", memory)).thenReturn(Mono.just(new KnowledgeMemoriesView.RelatedDocuments(true, List.of())));
		when(reads.uses(eq("acme"), eq(memory), any())).thenReturn(new KnowledgeMemoriesView.Uses(1,
				List.of(new KnowledgeMemoriesView.Use(now, "fin", MemorySource.RoomState.HIDDEN, null, null))));
		when(reads.history("acme", memory)).thenReturn(new KnowledgeMemoriesView.History(
				List.of(new KnowledgeMemoriesView.Version(memory, List.of("fin"), null, "REPLACED", false, now, now, null)),
				List.of(new KnowledgeDocumentView.Event(17, "DELETED", saver, null, null, null, null, null, now))));

		get("/" + memory + "/similar").expectBody().json("{\"checked\":false,\"memories\":[]}", JsonCompareMode.STRICT);
		get("/" + memory + "/documents").expectBody().json("{\"checked\":true,\"documents\":[]}", JsonCompareMode.STRICT);
		get("/" + memory + "/uses").expectBody().json("""
				{"total":1,"answers":[{"usedAt":"2026-12-28T01:00:00Z","agent":"fin","roomState":"HIDDEN","threadId":null,"title":null}]}""",
				JsonCompareMode.STRICT);
		get("/" + memory + "/history").expectBody().jsonPath("$.lineage[0].status").isEqualTo("REPLACED")
				.jsonPath("$.events[0].actorName").isEqualTo("황정민 대리");
	}

	/** 근거는 관리자가 볼 수 있는지 가려야 해서, 누가 읽는지 함께 넘긴다. */
	@Test
	void theGroundsAreReadForTheAdministratorAsking() {
		when(reads.grounds(eq("acme"), eq(memory), notNull())).thenReturn(new KnowledgeMemoriesView.Grounds(
				List.of(new KnowledgeMemoriesView.GroundDocument(KnowledgeMemoriesView.GroundKind.KNOWLEDGE_DOCUMENT, "취업규칙", "PENDING", "NORMAL")),
				List.of(new KnowledgeMemoriesView.GroundGroup(KnowledgeMemoriesView.GroundKind.HIDDEN_DOCUMENT, 2, "SECRET", "NORMAL")), true));
		get("/" + memory + "/grounds").expectBody().json("""
				{"documents":[{"kind":"KNOWLEDGE_DOCUMENT","title":"취업규칙","saved":"PENDING","now":"NORMAL"}],
				"others":[{"kind":"HIDDEN_DOCUMENT","count":2,"grade":"SECRET","now":"NORMAL"}],"raised":true}""", JsonCompareMode.STRICT);
	}

	@Test
	void requestsReachTheirOwnOperation() {
		String one = "/" + memory;
		String seen = ",\"expectedNodeId\":\"" + node + "\"";
		send(HttpMethod.POST, one + "/approve", "{" + id + ",\"withoutReplacing\":false}").expectStatus().isNoContent();
		send(HttpMethod.POST, one + "/approve", "{" + id + ",\"fact\":\"고침\",\"nodeId\":\"" + node + "\",\"withoutReplacing\":true,\"expectedAgents\":[\"fin\"]}")
				.expectStatus().isNoContent();
		send(HttpMethod.POST, one + "/reject", "{" + id + ",\"reason\":\"이유\"}").expectStatus().isNoContent();
		send(HttpMethod.POST, one + "/replace", "{" + id + seen + ",\"fact\":\"새 글\",\"objectionId\":\"" + objection + "\"}").expectStatus().isNoContent();
		send(HttpMethod.POST, one + "/cancel", "{" + id + seen + "}").expectStatus().isNoContent();
		send(HttpMethod.POST, one + "/purge", "{" + id + ",\"expectedStatus\":\"CONFIRMED\"}").expectStatus().isNoContent();
		send(HttpMethod.PUT, one + "/node", "{" + id + ",\"nodeId\":\"" + node + "\",\"expectedNodeId\":\"" + saver + "\"}").expectStatus().isNoContent();
		send(HttpMethod.PUT, one + "/agents", "{" + id + ",\"expectedAgents\":[\"fin\"],\"agents\":[\"fin\",\"law\"]}").expectStatus().isNoContent();
		send(HttpMethod.POST, "/objections/" + objection + "/reject", "{" + id + ",\"reason\":\"아님\"}").expectStatus().isNoContent();

		verify(memories).confirm(eq(tenant), eq(memory), eq(request), any(), eq(ThreadMemoryService.Approval.AS_IS));
		verify(memories).confirm(eq(tenant), eq(memory), eq(request), any(), eq(new ThreadMemoryService.Approval("고침", node, true, Set.of("fin"))));
		verify(memories).reject(eq(tenant), eq(memory), eq(request), any(), eq("이유"));
		verify(memories).rewrite(eq(tenant), eq(memory), eq(request), any(), eq(node), eq("새 글"), eq(objection));
		verify(memories).withdraw(eq(tenant), eq(memory), eq(request), any(), eq(node), eq(null));
		verify(memories).purge(eq(tenant), eq(memory), eq(request), any(), eq("CONFIRMED"));
		verify(memories).move(eq(tenant), eq(memory), eq(request), any(), eq(saver), eq(node));
		verify(memories).changeAgents(eq(tenant), eq(memory), eq(request), any(), eq(Set.of("fin")), eq(Set.of("fin", "law")));
		verify(memories).rejectObjection(eq(tenant), eq(objection), eq(request), any(), eq("아님"));
	}

	@Test
	void incompleteRequestsNeverReachTheServiceAndRefusalsKeepTheirCode() {
		for (String path : List.of("reject", "replace", "cancel", "purge"))
			send(HttpMethod.POST, "/" + memory + "/" + path, "{" + id + ",\"fact\":\"새 글\"}").expectStatus().isBadRequest();
		send(HttpMethod.POST, "/" + memory + "/approve", "{\"withoutReplacing\":false}").expectStatus().isBadRequest();
		send(HttpMethod.PUT, "/" + memory + "/node", "{" + id + ",\"nodeId\":\"" + node + "\"}").expectStatus().isBadRequest();
		send(HttpMethod.PUT, "/" + memory + "/agents", "{" + id + ",\"agents\":[\"law\"]}").expectStatus().isBadRequest();
		verifyNoInteractions(memories);

		for (var refusal : Map.of("MEMORY_REPLACEMENT_GONE", ThreadDocumentException.memoryReplacementGone(), "MEMORY_NODE_NOT_ATTACHABLE",
				ThreadDocumentException.memoryNodeNotAttachable()).entrySet()) {
			doThrow(refusal.getValue()).when(memories).confirm(any(), any(), any(), any(), any());
			send(HttpMethod.POST, "/" + memory + "/approve", "{" + id + ",\"withoutReplacing\":false}").expectStatus().isEqualTo(HttpStatus.CONFLICT)
					.expectBody().jsonPath("$.error.code").isEqualTo(refusal.getKey());
		}
	}

	private List<String> reading() {
		String one = "/" + memory;
		return List.of("?nodeId=" + node, "/counts", "/waiting", "/stale", "/ended", one + "/source", one + "/similar", one + "/documents", one + "/uses",
				one + "/history", one + "/grounds");
	}

	private KnowledgeMemoriesView.Item item() {
		return new KnowledgeMemoriesView.Item(memory, node, "재무팀", true, List.of("fin"), "품의 기준은 500만 원이다", "CANDIDATE", false, null, saver, null, now, null, now,
				null, now, true, true, "옛 기준", null, List.of("fin", "law"), false, false, 2, null, Grade.SECRET);
	}

	private RestTestClient.ResponseSpec get(String path) {
		return send(HttpMethod.GET, path, null).expectStatus().isOk();
	}

	private RestTestClient.ResponseSpec send(HttpMethod method, String path, String body) {
		var spec = client.method(method).uri(BASE + path).header(HttpHeaders.AUTHORIZATION, bearer("PLATFORM_ADMIN"));
		return body == null ? spec.exchange() : spec.contentType(MediaType.APPLICATION_JSON).body(body).exchange();
	}

	private static String bearer(String role) {
		return "Bearer " + TestJwtSupport.signedJwt("knowledge-" + role, List.of(role));
	}
}
