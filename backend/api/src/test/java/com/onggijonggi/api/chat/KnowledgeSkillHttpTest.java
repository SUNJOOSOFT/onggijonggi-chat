package com.onggijonggi.api.chat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.document.KnowledgeGrade;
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
 * Class Name : KnowledgeSkillHttpTest.java
 * Description : 조직 스킬 관리 API(이슈 #540)의 인가(플랫폼 관리자만), 요청 읽기, 응답 모양, 오류 코드를 실제 서버 기동 상태에서 확인한다.
 *               casbin 프로필 없이 뜬다. 상태 규칙은 KnowledgeSkillPostgresTest가 본다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class})
class KnowledgeSkillHttpTest {

	private static final String BASE = "/api/platform/knowledge/tenants/acme/skills";

	@LocalServerPort
	private int port;
	@Autowired
	private AppUserRepository users;
	@MockitoBean
	private KnowledgeSkillService skills;
	@MockitoBean
	private AdminNames names;

	private RestTestClient client;
	private final UUID skill = UUID.randomUUID();
	private final UUID node = UUID.randomUUID();
	private final UUID request = UUID.randomUUID();
	private final Instant now = Instant.parse("2026-12-28T01:00:00Z");

	@BeforeEach
	void setUp() {
		client = RestTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
	}

	@Test
	void everyPathIsForPlatformAdministratorsOnly() {
		Map<String, HttpMethod> paths = new LinkedHashMap<>();
		paths.put("?nodeId=" + node, HttpMethod.GET);
		paths.put("", HttpMethod.POST);
		paths.put("/" + skill + "/content", HttpMethod.PUT);
		paths.put("/" + skill + "/restore", HttpMethod.POST);
		paths.put("/" + skill + "/agents", HttpMethod.PUT);
		paths.put("/" + skill + "/node", HttpMethod.PUT);
		paths.put("/" + skill + "/enabled", HttpMethod.PUT);
		paths.put("/" + skill + "?requestId=" + request, HttpMethod.DELETE);
		paths.put("/" + skill + "/versions", HttpMethod.GET);
		paths.put("/" + skill + "/history", HttpMethod.GET);
		paths.put("/review", HttpMethod.GET);
		paths.put("/" + skill + "/draft", HttpMethod.GET);
		paths.put("/" + skill + "/approve", HttpMethod.POST);
		paths.put("/" + skill + "/reject", HttpMethod.POST);
		paths.put("/" + skill + "/grade", HttpMethod.PUT);
		paths.forEach((path, method) -> {
			client.method(method).uri(BASE + path).header(HttpHeaders.AUTHORIZATION, bearer("USER")).exchange()
					.expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
			client.method(method).uri(BASE + path).exchange().expectStatus().isEqualTo(HttpStatus.UNAUTHORIZED);
		});
		verifyNoInteractions(skills);
	}

	/** 회사에서 빠진 관리자의 토큰은 만료될 때까지 남아 있다. */
	@Test
	void aDeactivatedAdministratorCannotEvenRead() {
		String subject = "knowledge-gone-" + UUID.randomUUID();
		AppUser gone = new AppUser(subject);
		gone.deactivate();
		users.saveAndFlush(gone);
		for (String path : List.of("?nodeId=" + node, "/" + skill + "/versions", "/" + skill + "/history", "/review", "/" + skill + "/draft"))
			client.get().uri(BASE + path)
					.header(HttpHeaders.AUTHORIZATION, "Bearer " + TestJwtSupport.signedJwt(subject, List.of("PLATFORM_ADMIN")))
					.exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
		verifyNoInteractions(skills);
	}

	@Test
	void theListCarriesTheLimitsAndEverySkill() {
		when(skills.list("acme", node)).thenReturn(new KnowledgeSkillsView(64, 60, 1024, 6000, List.of(view())));

		send(HttpMethod.GET, "?nodeId=" + node, null).expectStatus().isOk().expectBody().json("""
				{"nameMaxLength":64,"labelMaxLength":60,"descriptionMaxLength":1024,"bodyMaxLength":6000,"skills":[{"id":"%s","nodeId":"%s",
				"name":"budget","agents":["common","fin"],"status":"ACTIVE","shadowed":false,"version":2,"label":"예산","description":"예산을 물으면 쓴다",
				"body":"표를 본다.","grading":{"grade":"PENDING","picked":"NORMAL","judged":"PENDING","reason":null,"error":null,"nextAt":null,
				"blocked":"JUDGING"},"updatedAt":"2026-12-28T01:00:00Z"}]}""".formatted(skill, node), JsonCompareMode.STRICT);
	}

	@Test
	void requestsReachTheirOwnOperation() {
		when(skills.create(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(view());
		when(skills.save(any(), any(), any(), any(), anyInt(), any(), any(), any())).thenReturn(new KnowledgeSkillsView.Saved(3, view()));
		when(skills.restore(any(), any(), any(), any(), anyInt(), anyInt())).thenReturn(new KnowledgeSkillsView.Saved(4, view()));
		when(skills.changeAgents(any(), any(), any(), any(), any())).thenReturn(view());
		when(skills.move(any(), any(), any(), any(), any(), any())).thenReturn(view());
		when(skills.setEnabled(any(), any(), any(), any(), eq(false))).thenReturn(view());
		String id = "\"requestId\":\"" + request + "\"";
		String text = "\"label\":\"예산\",\"description\":\"설명\",\"body\":\"본문\"";

		send(HttpMethod.POST, "", "{" + id + ",\"nodeId\":\"" + node + "\",\"agents\":[\"fin\"],\"grade\":\"NORMAL\"," + text + "}").expectStatus().isCreated()
				.expectBody().jsonPath("$.id").isEqualTo(skill.toString());
		send(HttpMethod.PUT, "/" + skill + "/content", "{" + id + ",\"expectedVersion\":2," + text + "}").expectStatus().isOk()
				.expectBody().jsonPath("$.version").isEqualTo(3).jsonPath("$.skill.grading.blocked").isEqualTo("JUDGING");
		send(HttpMethod.POST, "/" + skill + "/restore", "{" + id + ",\"expectedVersion\":3,\"version\":1}").expectStatus().isOk()
				.expectBody().jsonPath("$.version").isEqualTo(4).jsonPath("$.skill.grading.blocked").isEqualTo("JUDGING");
		send(HttpMethod.PUT, "/" + skill + "/agents", "{" + id + ",\"agents\":[\"sol\"]}").expectStatus().isOk();
		send(HttpMethod.PUT, "/" + skill + "/node", "{" + id + ",\"nodeId\":\"" + node + "\"}").expectStatus().isOk();
		send(HttpMethod.PUT, "/" + skill + "/node", "{" + id + ",\"nodeId\":\"" + node + "\",\"expectedStatus\":\"DRAFT\"}").expectStatus().isOk();
		send(HttpMethod.PUT, "/" + skill + "/enabled", "{" + id + ",\"enabled\":false}").expectStatus().isOk();
		send(HttpMethod.DELETE, "/" + skill + "?requestId=" + request, null).expectStatus().isNoContent();

		verify(skills).create(eq("acme"), any(), eq(request), eq(node), eq(null), eq(Set.of("fin")), eq(Grade.NORMAL), eq("예산"), eq("설명"), eq("본문"));
		verify(skills).save(eq("acme"), eq(skill), any(), eq(request), eq(2), eq("예산"), eq("설명"), eq("본문"));
		verify(skills).restore(eq("acme"), eq(skill), any(), eq(request), eq(3), eq(1));
		verify(skills).changeAgents(eq("acme"), eq(skill), any(), eq(request), eq(Set.of("sol")));
		verify(skills).move(eq("acme"), eq(skill), any(), eq(request), eq(node), eq(null));
		verify(skills).move(eq("acme"), eq(skill), any(), eq(request), eq(node), eq("DRAFT"));
		verify(skills).setEnabled(eq("acme"), eq(skill), any(), eq(request), eq(false));
		verify(skills).delete(eq("acme"), eq(skill), any(), eq(request));
	}

	/** 승인과 등급 변경은 등급 없이, 반려는 이유 없이 받지 않는다. */
	@Test
	void draftsAreReviewedThroughTheirOwnPaths() {
		UUID asker = UUID.randomUUID();
		when(names.ofUsers(List.of(asker))).thenReturn(Mono.just(Map.of(asker, "황정민 대리")));
		when(skills.review("acme")).thenReturn(new KnowledgeSkillsView.Review(
				List.of(new KnowledgeSkillsView.Draft(skill, node, "영업", true, "예산", now)),
				List.of(new KnowledgeSkillsView.Attention(skill, node, "예산", KnowledgeNodesView.Kind.NOT_PICKED))));
		when(skills.draft(eq("acme"), eq(skill), any())).thenReturn(new KnowledgeSkillsView.DraftDetail(view(), "영업", true, Grade.INTERNAL,
				new KnowledgeSkillsView.Room(KnowledgeSkillsView.RoomState.HIDDEN, null), asker, null, now));
		when(skills.approve(any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any())).thenReturn(view());
		when(skills.changeGrade(any(), any(), any(), any())).thenReturn(view());
		String id = "\"requestId\":\"" + request + "\"";
		String text = "\"label\":\"예산\",\"description\":\"설명\",\"body\":\"본문\"";

		send(HttpMethod.GET, "/review", null).expectStatus().isOk().expectBody().json("""
				{"drafts":[{"id":"%1$s","nodeId":"%2$s","nodeName":"영업","nodeActive":true,"label":"예산","createdAt":"2026-12-28T01:00:00Z"}],
				"attention":[{"skillId":"%1$s","nodeId":"%2$s","label":"예산","kind":"NOT_PICKED"}]}""".formatted(skill, node), JsonCompareMode.STRICT);
		send(HttpMethod.GET, "/" + skill + "/draft", null).expectStatus().isOk().expectBody().jsonPath("$.userName").isEqualTo("황정민 대리")
				.jsonPath("$.nodeName").isEqualTo("영업").jsonPath("$.nodeActive").isEqualTo(true).jsonPath("$.suggestedGrade").isEqualTo("INTERNAL").jsonPath("$.room.state").isEqualTo("HIDDEN");
		String seen = ",\"expectedNodeId\":\"" + node + "\",\"expectedVersion\":1";
		send(HttpMethod.POST, "/" + skill + "/approve", "{" + id + seen + ",\"grade\":\"INTERNAL\"," + text + "}").expectStatus().isOk();
		send(HttpMethod.POST, "/" + skill + "/reject", "{" + id + ",\"reason\":\"중복\"}").expectStatus().isNoContent();
		send(HttpMethod.PUT, "/" + skill + "/grade", "{" + id + ",\"grade\":\"NORMAL\",\"version\":2,\"expected\":\"SECRET\",\"expectedPicked\":\"INTERNAL\","
				+ "\"expectedJudged\":\"SECRET\",\"reason\":\"공개\"}").expectStatus().isOk();

		verify(skills).approve(eq("acme"), eq(skill), any(), eq(request), eq(node), eq(1), eq(Grade.INTERNAL), eq("예산"), eq("설명"), eq("본문"));
		verify(skills).reject(eq("acme"), eq(skill), any(), eq(request), eq("중복"));
		verify(skills).changeGrade(eq("acme"), eq(skill), any(),
				eq(new KnowledgeGradeChange(request, Grade.NORMAL, "2", "SECRET", Grade.INTERNAL, "SECRET", "공개")));

		send(HttpMethod.POST, "/" + skill + "/approve", "{" + id + seen + "," + text + "}").expectStatus().isBadRequest();
		send(HttpMethod.POST, "/" + skill + "/approve", "{" + id + ",\"expectedVersion\":1,\"grade\":\"INTERNAL\"," + text + "}")
				.expectStatus().isBadRequest();
		send(HttpMethod.POST, "/" + skill + "/reject", "{" + id + "}").expectStatus().isBadRequest();
		send(HttpMethod.POST, "", "{" + id + ",\"nodeId\":\"" + node + "\",\"agents\":[\"fin\"]," + text + "}").expectStatus().isBadRequest();
	}

	@Test
	void versionsAndHistoryCarryTheAdministratorsNames() {
		UUID writer = UUID.randomUUID();
		when(names.ofUsers(List.of(writer))).thenReturn(Mono.just(Map.of(writer, "황정민 대리")));
		when(skills.versions("acme", skill))
				.thenReturn(List.of(new KnowledgeSkillsView.Version(2, "예산", "설명", "본문", 1, writer, null, now)));
		when(skills.history("acme", skill)).thenReturn(List.of(new KnowledgeDocumentView.Event(17, "DISABLED", writer, null, null, null, null, null, now)));

		send(HttpMethod.GET, "/" + skill + "/versions", null).expectStatus().isOk().expectBody().jsonPath("$[0].userName").isEqualTo("황정민 대리")
				.jsonPath("$[0].body").isEqualTo("본문").jsonPath("$[0].restoredFrom").isEqualTo(1);
		send(HttpMethod.GET, "/" + skill + "/history", null).expectStatus().isOk().expectBody().jsonPath("$[0].actorName").isEqualTo("황정민 대리")
				.jsonPath("$[0].action").isEqualTo("DISABLED");
	}

	@Test
	void incompleteRequestsNeverReachTheServiceAndRefusalsKeepTheirCode() {
		String id = "\"requestId\":\"" + request + "\"";
		send(HttpMethod.PUT, "/" + skill + "/enabled", "{" + id + "}").expectStatus().isBadRequest();
		send(HttpMethod.PUT, "/" + skill + "/content", "{" + id + ",\"label\":\"예산\",\"description\":\"설명\",\"body\":\"본문\"}")
				.expectStatus().isBadRequest();
		send(HttpMethod.PUT, "/" + skill + "/node", "{\"nodeId\":\"" + node + "\"}").expectStatus().isBadRequest();
		verifyNoInteractions(skills);

		when(skills.restore(any(), any(), any(), any(), anyInt(), anyInt())).thenThrow(KnowledgeSkillException.versionConflict());
		send(HttpMethod.POST, "/" + skill + "/restore", "{" + id + ",\"expectedVersion\":3,\"version\":1}").expectStatus()
				.isEqualTo(HttpStatus.CONFLICT).expectBody().jsonPath("$.error.code").isEqualTo("SKILL_VERSION_CONFLICT");
	}

	private RestTestClient.ResponseSpec send(HttpMethod method, String path, String body) {
		var spec = client.method(method).uri(BASE + path).header(HttpHeaders.AUTHORIZATION, bearer("PLATFORM_ADMIN"));
		return body == null ? spec.exchange() : spec.contentType(MediaType.APPLICATION_JSON).body(body).exchange();
	}

	private KnowledgeSkillsView.Skill view() {
		return new KnowledgeSkillsView.Skill(skill, node, "budget", List.of("common", "fin"), "ACTIVE", false, 2, "예산", "예산을 물으면 쓴다",
				"표를 본다.", new KnowledgeDocumentView.Grading("PENDING", Grade.NORMAL, "PENDING", null, null, null, KnowledgeGrade.Block.JUDGING), now);
	}

	private static String bearer(String role) {
		return "Bearer " + TestJwtSupport.signedJwt("knowledge-" + role, List.of(role));
	}
}
