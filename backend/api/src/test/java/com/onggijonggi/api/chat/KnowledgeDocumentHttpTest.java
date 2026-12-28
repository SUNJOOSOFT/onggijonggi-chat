package com.onggijonggi.api.chat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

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
import org.springframework.test.web.servlet.client.RestTestClient;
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
	void aDeactivatedAdministratorCanNeitherReadNorReprocess() {
		AppUser retired = new AppUser("knowledge-retired");
		retired.deactivate();
		users.save(retired);
		String token = "Bearer " + TestJwtSupport.signedJwt("knowledge-retired", List.of("PLATFORM_ADMIN"));

		for (String path : List.of("?nodeId=" + node, "/" + document + "/versions", "/" + document + "/history")) {
			client.get().uri(BASE + path).header(HttpHeaders.AUTHORIZATION, token).exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
		}
		client.post().uri(BASE + "/" + document + "/versions/" + version + "/reprocess").header(HttpHeaders.AUTHORIZATION, token)
				.exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
		verifyNoInteractions(documents);
	}

	@Test
	void uploadsReadTheJsonPartNextToTheFile() {
		byte[] content = "본문".getBytes(StandardCharsets.UTF_8);
		when(documents.register(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(view());
		when(documents.replace(any(), any(), any(), any(), any(), any())).thenReturn(view());

		upload("", "{\"requestId\":\"" + request + "\",\"nodeId\":\"" + node + "\",\"title\":\"예산 규정\",\"agents\":[\"fin\",\"common\"]}", content)
				.expectStatus().isCreated()
				.expectBody().jsonPath("$.id").isEqualTo(document.toString())
				.jsonPath("$.current").isEmpty()
				.jsonPath("$.latest.status").isEqualTo("PROCESSING")
				.jsonPath("$.agents[0]").isEqualTo("common");
		verify(documents).register(eq("acme"), any(), eq(request), eq(node), eq("예산 규정"), eq(Set.of("fin", "common")), eq("규정.txt"), eq(content));

		upload("/" + document + "/versions", "{\"requestId\":\"" + request + "\"}", content).expectStatus().isCreated();
		verify(documents).replace(eq("acme"), eq(document), any(), eq(request), eq("규정.txt"), eq(content));
	}

	@Test
	void otherRequestsReachTheirOwnOperation() {
		when(documents.list("acme", node)).thenReturn(List.of(view()));
		when(documents.versions("acme", document)).thenReturn(List.of(view().latest()));
		when(documents.changeAgents(any(), any(), any(), any(), any())).thenReturn(view());
		when(documents.move(any(), any(), any(), any(), any())).thenReturn(view());
		var json = JsonMapper.builder().build();
		when(documents.history("acme", document)).thenReturn(List.of(new KnowledgeDocumentView.Event(17, "NODE_MOVED", UUID.randomUUID(),
				json.readTree("{\"nodeId\":\"옛 노드\"}"), null, Instant.now())));

		get("?nodeId=" + node).expectStatus().isOk().expectBody().jsonPath("$[0].id").isEqualTo(document.toString())
				.jsonPath("$[0].category").isEqualTo("재무·회계");
		get("/" + document + "/versions").expectStatus().isOk().expectBody().jsonPath("$[0].seq").isEqualTo(1);
		get("/" + document + "/history").expectStatus().isOk().expectBody()
				.jsonPath("$[0].before.nodeId").isEqualTo("옛 노드").jsonPath("$[0].after").isEmpty();
		put("/agents", "{\"requestId\":\"" + request + "\",\"agents\":[\"sol\"]}").expectStatus().isOk();
		put("/node", "{\"requestId\":\"" + request + "\",\"nodeId\":\"" + node + "\"}").expectStatus().isOk();
		client.post().uri(BASE + "/" + document + "/versions/" + version + "/reprocess").header(HttpHeaders.AUTHORIZATION, bearer("PLATFORM_ADMIN"))
				.exchange().expectStatus().isNoContent();
		client.delete().uri(BASE + "/" + document + "?requestId=" + request).header(HttpHeaders.AUTHORIZATION, bearer("PLATFORM_ADMIN"))
				.exchange().expectStatus().isNoContent();

		verify(documents).changeAgents(eq("acme"), eq(document), any(), eq(request), eq(Set.of("sol")));
		verify(documents).move(eq("acme"), eq(document), any(), eq(request), eq(node));
		verify(documents).reprocess("acme", document, version);
		verify(documents).delete(eq("acme"), eq(document), any(), eq(request));
	}

	@Test
	void incompleteOrOversizedRequestsNeverReachTheService() {
		put("/agents", "{\"agents\":[\"sol\"]}").expectStatus().isBadRequest();
		put("/node", "{\"requestId\":\"" + request + "\"}").expectStatus().isBadRequest();
		upload("", "{\"requestId\":\"" + request + "\",\"title\":\"제목\",\"agents\":[\"sol\"]}", new byte[]{1}).expectStatus().isBadRequest();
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

	private RestTestClient.ResponseSpec upload(String path, String meta, byte[] content) {
		MultipartBodyBuilder body = new MultipartBodyBuilder();
		body.part("meta", meta, MediaType.APPLICATION_JSON);
		body.part("file", new ByteArrayResource(content) {
			@Override public String getFilename() { return "규정.txt"; }
		});
		return client.post().uri(BASE + path).header(HttpHeaders.AUTHORIZATION, bearer("PLATFORM_ADMIN"))
				.contentType(MediaType.MULTIPART_FORM_DATA).body(body.build()).exchange();
	}

	private KnowledgeDocumentView view() {
		return new KnowledgeDocumentView(document, node, "예산 규정", List.of("common", "fin"), "재무·회계", null,
				new KnowledgeDocumentView.Version(version, 1, "규정.txt", 6, "PROCESSING", null, UUID.randomUUID(), Instant.now()),
				UUID.randomUUID(), Instant.now(), Instant.now());
	}

	private static String bearer(String role) {
		return "Bearer " + TestJwtSupport.signedJwt("knowledge-" + role, List.of(role));
	}
}
