package com.onggijonggi.api.chat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.document.KnowledgeGrade;
import com.onggijonggi.common.user.AppUser;
import com.onggijonggi.common.user.AppUserRepository;
import java.nio.charset.StandardCharsets;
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
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.client.RestTestClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * Class Name : KnowledgeDocumentHttpTest.java
 * Description : 서류철 관리 API(#536)의 인가(플랫폼 관리자만), 요청 읽기(파일과 함께 온 JSON 조각 포함), 오류 코드를 실제 서버 기동 상태에서
 *               확인한다. casbin 프로필 없이 뜬다. 상태 규칙은 KnowledgeDocumentPostgresTest가 본다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class})
class KnowledgeDocumentHttpTest {

	private static final String BASE = "/api/platform/knowledge/tenants/acme/documents";

	@LocalServerPort
	private int port;
	@MockitoBean
	private KnowledgeDocumentService documents;
	@Autowired
	private AppUserRepository users;
	@MockitoBean
	private AdminNames names;

	private RestTestClient client;
	private final UUID document = UUID.randomUUID();
	private final UUID version = UUID.randomUUID();
	private final UUID node = UUID.randomUUID();
	private final UUID request = UUID.randomUUID();

	@BeforeEach
	void setUp() {
		client = RestTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
	}

	@Test
	void everyPathIsForPlatformAdministratorsOnly() {
		Map<String, HttpMethod> paths = new LinkedHashMap<>();
		paths.put("?nodeId=" + node, HttpMethod.GET);
		paths.put("", HttpMethod.POST);
		paths.put("/" + document + "/versions", HttpMethod.POST);
		paths.put("/" + document + "/versions/" + version + "/reprocess", HttpMethod.POST);
		paths.put("/" + document + "/agents", HttpMethod.PUT);
		paths.put("/" + document + "/grade", HttpMethod.PUT);
		paths.put("/" + document + "/node", HttpMethod.PUT);
		paths.put("/" + document + "?requestId=" + request, HttpMethod.DELETE);
		paths.put("/" + document + "/versions?read", HttpMethod.GET);
		paths.put("/" + document + "/history", HttpMethod.GET);
		paths.forEach((path, method) -> {
			client.method(method).uri(BASE + path).header(HttpHeaders.AUTHORIZATION, bearer("USER")).exchange()
					.expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
			client.method(method).uri(BASE + path).exchange().expectStatus().isEqualTo(HttpStatus.UNAUTHORIZED);
		});
		verifyNoInteractions(documents);
	}

	/** 토큰은 만료될 때까지 관리자 역할을 들고 있다. 계정이 비활성이 되면 읽기도 다시 처리하기도 바로 막혀야 한다. */
	@Test
	void aDeactivatedAdministratorCanNeitherReadNorChange() {
		AppUser retired = new AppUser("knowledge-retired");
		retired.deactivate();
		users.save(retired);
		String token = "Bearer " + TestJwtSupport.signedJwt("knowledge-retired", List.of("PLATFORM_ADMIN"));

		for (String path : List.of(BASE + "?nodeId=" + node, BASE + "/" + document + "/versions", BASE + "/" + document + "/history",
				"/api/platform/knowledge/tenants/acme/nodes")) {
			client.get().uri(path).header(HttpHeaders.AUTHORIZATION, token).exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
		}
		client.post().uri(BASE + "/" + document + "/versions/" + version + "/reprocess").header(HttpHeaders.AUTHORIZATION, token)
				.exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
		client.put().uri(BASE + "/" + document + "/grade").header(HttpHeaders.AUTHORIZATION, token).contentType(MediaType.APPLICATION_JSON)
				.body(gradeChange("SECRET")).exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
		verifyNoInteractions(documents);
	}

	@Test
	void uploadsReadTheJsonPartNextToTheFile() {
		byte[] content = "본문".getBytes(StandardCharsets.UTF_8);
		when(documents.register(any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(view());
		when(documents.replace(any(), any(), any(), any(), any(), any())).thenReturn(view());

		upload("", "{\"requestId\":\"" + request + "\",\"nodeId\":\"" + node + "\",\"title\":\"예산 규정\",\"agents\":[\"fin\",\"common\"],\"grade\":\"INTERNAL\"}", content)
				.expectStatus().isCreated()
				.expectBody().jsonPath("$.id").isEqualTo(document.toString())
				.jsonPath("$.current").isEmpty()
				.jsonPath("$.latest.status").isEqualTo("PROCESSING")
				.jsonPath("$.agents[0]").isEqualTo("common");
		verify(documents).register(eq("acme"), any(), eq(request), eq(node), eq("예산 규정"), eq(Set.of("fin", "common")), eq(Grade.INTERNAL),
				eq("규정.txt"), eq(content));

		upload("/" + document + "/versions", "{\"requestId\":\"" + request + "\"}", content).expectStatus().isCreated();
		verify(documents).replace(eq("acme"), eq(document), any(), eq(request), eq("규정.txt"), eq(content));

		// 브라우저의 FormData는 JSON 조각(Blob)에도 파일 이름을 붙인다.
		UUID again = UUID.randomUUID();
		upload("/" + document + "/versions", new ByteArrayResource(("{\"requestId\":\"" + again + "\"}").getBytes(StandardCharsets.UTF_8)) {
			@Override public String getFilename() { return "blob"; }
		}, content).expectStatus().isCreated();
		verify(documents).replace(eq("acme"), eq(document), any(), eq(again), eq("규정.txt"), eq(content));
	}

	@Test
	void otherRequestsReachTheirOwnOperation() {
		when(documents.list("acme", node)).thenReturn(List.of(view()));
		KnowledgeDocumentView.Version latest = view().latest();
		UUID mover = UUID.randomUUID();
		when(documents.versions("acme", document)).thenReturn(List.of(latest));
		when(names.ofUsers(List.of(latest.userId()))).thenReturn(Mono.just(Map.of(latest.userId(), "황정민 대리")));
		when(names.ofUsers(List.of(mover))).thenReturn(Mono.just(Map.of()));
		when(documents.changeAgents(any(), any(), any(), any(), any())).thenReturn(view());
		when(documents.move(any(), any(), any(), any(), any())).thenReturn(view());
		var json = JsonMapper.builder().build();
		when(documents.history("acme", document)).thenReturn(List.of(new KnowledgeDocumentView.Event(18, "RAISED", null, null, "ETL", null,
				null, null, Instant.now()), new KnowledgeDocumentView.Event(17, "NODE_MOVED", mover, null, null, null,
				json.readTree("{\"nodeId\":\"옛 노드\"}"), null, Instant.now())));
		when(documents.changeGrade(any(), any(), any(), any())).thenReturn(view());

		get("?nodeId=" + node).expectStatus().isOk().expectBody().jsonPath("$[0].id").isEqualTo(document.toString())
				.jsonPath("$[0].category").isEqualTo("재무·회계").jsonPath("$[0].grading.grade").isEqualTo("PENDING")
				.jsonPath("$[0].grading.picked").isEqualTo("INTERNAL").jsonPath("$[0].grading.blocked").isEqualTo("JUDGING");
		get("/" + document + "/versions").expectStatus().isOk().expectBody().jsonPath("$[0].seq").isEqualTo(1)
				.jsonPath("$[0].userName").isEqualTo("황정민 대리");
		get("/" + document + "/history").expectStatus().isOk().expectBody()
				.jsonPath("$[0].source").isEqualTo("ETL").jsonPath("$[0].actorName").isEmpty()
				.jsonPath("$[1].actorName").isEmpty().jsonPath("$[1].before.nodeId").isEqualTo("옛 노드").jsonPath("$[1].after").isEmpty();
		put("/agents", "{\"requestId\":\"" + request + "\",\"agents\":[\"sol\"]}").expectStatus().isOk();
		put("/grade", gradeChange("NORMAL")).expectStatus().isOk();
		put("/node", "{\"requestId\":\"" + request + "\",\"nodeId\":\"" + node + "\"}").expectStatus().isOk();
		client.post().uri(BASE + "/" + document + "/versions/" + version + "/reprocess").header(HttpHeaders.AUTHORIZATION, bearer("PLATFORM_ADMIN"))
				.exchange().expectStatus().isNoContent();
		client.delete().uri(BASE + "/" + document + "?requestId=" + request).header(HttpHeaders.AUTHORIZATION, bearer("PLATFORM_ADMIN"))
				.exchange().expectStatus().isNoContent();

		verify(documents).changeAgents(eq("acme"), eq(document), any(), eq(request), eq(Set.of("sol")));
		verify(documents).move(eq("acme"), eq(document), any(), eq(request), eq(node));
		verify(documents).changeGrade(eq("acme"), eq(document), any(), eq(new KnowledgeDocumentService.GradeChange(request, Grade.NORMAL, version,
				"SECRET", Grade.INTERNAL, "SECRET", "공개된 자료")));
		verify(documents).reprocess("acme", document, version);
		verify(documents).delete(eq("acme"), eq(document), any(), eq(request));
	}

	@Test
	void theNodeTreeIsForPlatformAdministratorsOnlyAndNeedsNoCasbinProfile() {
		String path = "/api/platform/knowledge/tenants/acme/nodes";
		UUID common = UUID.randomUUID();
		when(documents.nodes("acme")).thenReturn(new KnowledgeNodesView(10485760, Map.of(Grade.SECRET, "극비"),
				List.of(new KnowledgeNodesView.Node(common, null, "공통", true, 0, 0), new KnowledgeNodesView.Node(node, common, "영업", false, 3, 1)),
				List.of(new KnowledgeNodesView.Attention(document, node, "예산 규정", KnowledgeNodesView.Kind.RAISED))));

		client.get().uri(path).exchange().expectStatus().isEqualTo(HttpStatus.UNAUTHORIZED);
		client.get().uri(path).header(HttpHeaders.AUTHORIZATION, bearer("USER")).exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
		verifyNoInteractions(documents);

		client.get().uri(path).header(HttpHeaders.AUTHORIZATION, bearer("PLATFORM_ADMIN")).exchange().expectStatus().isOk()
				.expectBody().json("{\"maxFileBytes\":10485760,\"gradeNames\":{\"SECRET\":\"극비\"},\"nodes\":[{\"id\":\"" + common
						+ "\",\"parentId\":null,\"name\":\"공통\",\"common\":true,\"documentCount\":0,\"skillCount\":0},{\"id\":\"" + node + "\",\"parentId\":\"" + common
						+ "\",\"name\":\"영업\",\"common\":false,\"documentCount\":3,\"skillCount\":1}],\"attention\":[{\"documentId\":\"" + document
						+ "\",\"nodeId\":\"" + node + "\",\"title\":\"예산 규정\",\"kind\":\"RAISED\"}]}", JsonCompareMode.STRICT);
	}

	@Test
	void incompleteOrOversizedRequestsNeverReachTheService() {
		put("/agents", "{\"agents\":[\"sol\"]}").expectStatus().isBadRequest();
		put("/node", "{\"requestId\":\"" + request + "\"}").expectStatus().isBadRequest();
		upload("", "{\"requestId\":\"" + request + "\",\"title\":\"제목\",\"agents\":[\"sol\"],\"grade\":\"NORMAL\"}", new byte[]{1}).expectStatus().isBadRequest();
		for (String grade : List.of("", ",\"grade\":null", ",\"grade\":\"TOP\""))
			upload("", "{\"requestId\":\"" + request + "\",\"nodeId\":\"" + node + "\",\"title\":\"제목\",\"agents\":[\"sol\"]" + grade + "}", new byte[]{1})
					.expectStatus().isBadRequest();
		put("/grade", "{\"requestId\":\"" + request + "\",\"expected\":\"PENDING\"}").expectStatus().isBadRequest();
		put("/grade", "{\"requestId\":\"" + request + "\",\"grade\":\"NORMAL\"}").expectStatus().isBadRequest();
		upload("/" + document + "/versions", "{\"requestId\":\"" + request + "\"}", new byte[10 * 1024 * 1024 + 1])
				.expectStatus().isEqualTo(HttpStatus.CONTENT_TOO_LARGE)
				.expectBody().jsonPath("$.error.code").isEqualTo("FILE_TOO_LARGE");
		verifyNoInteractions(documents);
	}

	@Test
	void refusalsKeepTheirOwnCode() {
		when(documents.move(any(), any(), any(), any(), any())).thenThrow(ThreadDocumentException.duplicateFile());
		put("/node", "{\"requestId\":\"" + request + "\",\"nodeId\":\"" + node + "\"}")
				.expectStatus().isEqualTo(HttpStatus.CONFLICT)
				.expectBody().jsonPath("$.error.code").isEqualTo("KNOWLEDGE_DUPLICATE_FILE");
	}

	private RestTestClient.ResponseSpec get(String path) {
		return client.get().uri(BASE + path).header(HttpHeaders.AUTHORIZATION, bearer("PLATFORM_ADMIN")).exchange();
	}

	private RestTestClient.ResponseSpec put(String path, String body) {
		return client.put().uri(BASE + "/" + document + path).header(HttpHeaders.AUTHORIZATION, bearer("PLATFORM_ADMIN"))
				.contentType(MediaType.APPLICATION_JSON).body(body).exchange();
	}

	private RestTestClient.ResponseSpec upload(String path, Object meta, byte[] content) {
		MultipartBodyBuilder body = new MultipartBodyBuilder();
		body.part("meta", meta, MediaType.APPLICATION_JSON);
		body.part("file", new ByteArrayResource(content) {
			@Override public String getFilename() { return "규정.txt"; }
		});
		return client.post().uri(BASE + path).header(HttpHeaders.AUTHORIZATION, bearer("PLATFORM_ADMIN"))
				.contentType(MediaType.MULTIPART_FORM_DATA).body(body.build()).exchange();
	}

	private String gradeChange(String grade) {
		return "{\"requestId\":\"" + request + "\",\"grade\":\"" + grade + "\",\"versionId\":\"" + version
				+ "\",\"expected\":\"SECRET\",\"expectedPicked\":\"INTERNAL\",\"expectedJudged\":\"SECRET\",\"reason\":\"공개된 자료\"}";
	}

	private KnowledgeDocumentView view() {
		return new KnowledgeDocumentView(document, node, "예산 규정", List.of("common", "fin"), "재무·회계",
				new KnowledgeDocumentView.Grading("PENDING", Grade.INTERNAL, "PENDING", null, null, null, KnowledgeGrade.Block.JUDGING), null,
				new KnowledgeDocumentView.Version(version, 1, "규정.txt", 6, "PROCESSING", null, UUID.randomUUID(), null, Instant.now()),
				UUID.randomUUID(), Instant.now(), Instant.now());
	}

	private static String bearer(String role) {
		return "Bearer " + TestJwtSupport.signedJwt("knowledge-" + role, List.of(role));
	}
}
