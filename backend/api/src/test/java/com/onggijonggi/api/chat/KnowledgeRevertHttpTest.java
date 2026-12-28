package com.onggijonggi.api.chat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.onggijonggi.common.user.AppUser;
import com.onggijonggi.common.user.AppUserRepository;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.client.RestTestClient;

/**
 * Class Name : KnowledgeRevertHttpTest.java
 * Description : 되돌리기 API(#546)의 역할, 계정 상태, 입력 검증, 거절 응답을 실제 서버 기동 상태에서 확인한다. 되돌리는 규칙은
 *               KnowledgeRevertPostgresTest가 본다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class})
class KnowledgeRevertHttpTest {

	private static final UUID REQUEST = UUID.randomUUID();
	private static final String BODY = "{\"requestId\":\"" + REQUEST + "\",\"reason\":\"잘못 고침\"}";

	@LocalServerPort
	private int port;
	@MockitoBean
	private KnowledgeRevertService reverts;
	@Autowired
	private AppUserRepository users;

	private RestTestClient client;

	@BeforeEach
	void setUp() {
		client = RestTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
	}

	/** 감사자는 보고 확인만 한다. 단추를 숨기는 것과 별개로 서버가 막는다. */
	@Test
	void onlyAnAdministratorReverts() {
		post("revert-auditor", "KNOWLEDGE_AUDITOR", BODY).expectStatus().isForbidden();
		post("revert-user", "USER", BODY).expectStatus().isForbidden();
		verifyNoInteractions(reverts);

		post("revert-admin", "PLATFORM_ADMIN", BODY).expectStatus().isNoContent();
		verify(reverts).revert(eq("acme"), any(), eq(3L), eq(REQUEST), eq("잘못 고침"));
	}

	@Test
	void aDeactivatedAdministratorRevertsNothing() {
		AppUser retired = new AppUser("revert-retired");
		retired.deactivate();
		users.save(retired);

		post("revert-retired", "PLATFORM_ADMIN", BODY).expectStatus().isForbidden();
		verifyNoInteractions(reverts);
	}

	/** 이유가 꼭 있어야 하는지는 종류에 달려 있어 서비스가 정한다. */
	@Test
	void theRequestNeedsAnIdButTheServiceDecidesAboutTheReason() {
		post("revert-admin", "PLATFORM_ADMIN", "{\"reason\":\"이유\"}").expectStatus().isBadRequest();
		verifyNoInteractions(reverts);

		post("revert-admin", "PLATFORM_ADMIN", "{\"requestId\":\"" + REQUEST + "\"}").expectStatus().isNoContent();
		verify(reverts).revert(eq("acme"), any(), eq(3L), eq(REQUEST), isNull());
	}

	@Test
	void theRefusalCarriesItsCodeAndMessage() {
		doThrow(KnowledgeRevertException.changed()).when(reverts).revert(any(), any(), anyLong(), any(), any());

		post("revert-admin", "PLATFORM_ADMIN", BODY).expectStatus().isEqualTo(HttpStatus.CONFLICT).expectBody()
				.jsonPath("$.error.code").isEqualTo("KNOWLEDGE_REVERT_CHANGED")
				.jsonPath("$.error.message").isEqualTo("그 뒤에 다시 바뀌었습니다. 관리 화면에서 확인해 주세요.");
	}

	private RestTestClient.ResponseSpec post(String subject, String role, String body) {
		return client.post().uri("/api/platform/knowledge/tenants/acme/changes/3/revert")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + TestJwtSupport.signedJwt(subject, List.of(role)))
				.contentType(MediaType.APPLICATION_JSON).body(body).exchange();
	}
}
