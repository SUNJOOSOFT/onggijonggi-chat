package com.onggijonggi.api.chat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.chat.MeetingLines.Kind;
import com.onggijonggi.api.chat.MeetingLines.Rejected;
import com.onggijonggi.api.chat.MeetingLines.Relation;
import com.onggijonggi.api.chat.MeetingLines.Text;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
 * Class Name : MeetingHttpTest.java
 * Description : 회의 기록 API(#619)의 주소·본문·인증과 거절 코드, 사람이 로그인 식별자가 아니라 이름으로 나가는지를 확인한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
class MeetingHttpTest {

	private static final Instant AT = Instant.parse("2026-12-29T01:00:00Z");
	private static final Text DECIDED = new Text("승인 기준", Kind.DECIDED, "3,000만 원", "건수가 많다", List.of(new Rejected("5,000만 원", null)), LocalDate.of(2027, 1, 1),
			null, null, List.of("fin"));
	private static final String DECIDED_JSON = """
			"topic":"승인 기준","kind":"DECIDED","text":"3,000만 원","reason":"건수가 많다","rejected":[{"text":"5,000만 원","reason":null}],"since":"2027-01-01",
			"owner":null,"due":null,"agents":["fin"]""";

	@LocalServerPort private int port;
	@MockitoBean private MeetingService meetings;
	@MockitoBean private MeetingDrafter drafter;
	@MockitoBean private RankedDisplayNames names;

	private RestTestClient client;
	private final UUID thread = UUID.randomUUID();
	private final UUID meeting = UUID.randomUUID();
	private final UUID answer = UUID.randomUUID();
	private final UUID line = UUID.randomUUID();

	@BeforeEach void setUp() {
		client = RestTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
		when(names.displayName("saver")).thenReturn(Mono.just(Optional.of("황정민 대리")));
		when(names.displayName("gone")).thenReturn(Mono.just(Optional.empty()));
	}

	private static final MeetingView.Memory WAITING = new MeetingView.Memory(UUID.fromString("00000000-0000-0000-0000-0000000000c4"), MeetingView.MemoryState.WAITING,
			"용역비는 3,000만 원부터 재무실장이 승인한다", List.of("fin"), LocalDate.of(2027, 1, 1), "CANDIDATE", false, true, false, false);
	private static final String WAITING_JSON = """
			"memory":{"id":"00000000-0000-0000-0000-0000000000c4","state":"WAITING","text":"용역비는 3,000만 원부터 재무실장이 승인한다","agents":["fin"],"startsOn":"2027-01-01",
			"status":"CANDIDATE","share":false,"cancellable":true,"replaceable":false,"resendable":false}""";

	@Test void aDraftGoesOutFlat() {
		UUID earlier = UUID.randomUUID();
		MeetingView.Ref past = new MeetingView.Ref(line, earlier, LocalDate.of(2026, 12, 22), DECIDED, WAITING);
		when(meetings.start(eq(thread), eq(answer), any())).thenReturn(view("DRAFTED", null,
				List.of(new MeetingView.Draft("d1", DECIDED, "NEW", false, null, new MeetingView.Previous(past, Relation.CHANGED, true), null)), List.of()));
		call(HttpMethod.POST, "", "{\"answerId\":\"" + answer + "\"}").expectStatus().isOk().expectBody().json("""
				{"id":"%s","answerId":"%s","status":"DRAFTED","version":1,"basis":4,"progress":null,"skipped":3,
				"range":{"firstAt":"2026-12-29T01:00:00Z","lastAt":"2026-12-29T01:00:00Z","messages":20,"unread":null},"grade":"NORMAL","memorySavable":true,
				"savedBy":null,"savedAt":null,"updatedBy":null,"updatedAt":null,"deletedBy":null,"deletedAt":null,"deletable":false,"lines":[],
				"draft":[{"key":"d1",%s,"match":"NEW","changed":false,"saved":null,"near":null,
				"previous":{"lineId":"%s","meetingId":"%s","date":"2026-12-22",%s,%s,"relation":"CHANGED","overlap":true}}]}""".formatted(meeting, answer,
				DECIDED_JSON, line, earlier, DECIDED_JSON, WAITING_JSON),
				JsonCompareMode.STRICT);
	}

	/** 창을 다시 열거나 서버가 다시 떠서 멈춘 초안은, 읽을 때 이어 만든다. 다 만든 것은 건드리지 않는다. */
	@Test void readingADraftingMeetingResumesIt() {
		when(meetings.get(eq(thread), eq(meeting), any())).thenReturn(view("DRAFTED", null, List.of(), List.of()), view("DRAFTING", null, List.of(), List.of()));
		call(HttpMethod.GET, "/" + meeting, null).expectStatus().isOk();
		verify(drafter, never()).resume(any());
		call(HttpMethod.GET, "/" + meeting, null).expectStatus().isOk();
		when(meetings.start(eq(thread), eq(answer), any())).thenReturn(view("DRAFTING", null, List.of(), List.of()));
		when(meetings.retry(eq(thread), eq(meeting), any())).thenReturn(view("DRAFTING", null, List.of(), List.of()));
		call(HttpMethod.POST, "", "{\"answerId\":\"" + answer + "\"}").expectStatus().isOk();
		call(HttpMethod.POST, "/" + meeting + "/draft", null).expectStatus().isOk();
		verify(drafter, times(3)).resume(meeting);
	}

	/** 이름을 읽기 전에 건다. 그사이 화면이 닫혀도 만든다. */
	@Test void aDraftIsStartedBeforeAnythingElse() {
		when(meetings.get(eq(thread), eq(meeting), any())).thenReturn(view("DRAFTING", "saver", List.of(), List.of()));
		when(names.displayName(any())).thenReturn(Mono.error(new IllegalStateException("끊김")));
		call(HttpMethod.GET, "/" + meeting, null).expectStatus().is5xxServerError();
		verify(drafter).resume(meeting);
	}

	@Test void peopleGoOutByName() {
		when(meetings.list(eq(thread), any())).thenReturn(List.of(view("SAVED", "saver", List.of(), List.of(new MeetingView.Line(line, DECIDED,
				LocalDate.of(2026, 12, 29), false, false, null, null, new MeetingView.Closed("gone", AT), null)))));
		call(HttpMethod.GET, "", null).expectStatus().isOk().expectBody().jsonPath("$.meetings[0].savedBy").isEqualTo("황정민 대리")
				.jsonPath("$.meetings[0].lines[0].closed.at").isEqualTo("2026-12-29T01:00:00Z").jsonPath("$.meetings[0].lines[0].closed.by").isEmpty();
	}

	/** 보낸 줄 하나만 돌려준다. 사람은 여기서도 이름으로 나간다. */
	@Test void sendingALineReturnsItWithItsMemory() {
		UUID similar = UUID.randomUUID();
		UUID request = UUID.randomUUID();
		MeetingView.Line sent = new MeetingView.Line(line, DECIDED, LocalDate.of(2026, 12, 29), false, true, null, null, new MeetingView.Closed("saver", AT), WAITING);
		MeetingView.Line another = new MeetingView.Line(UUID.randomUUID(), DECIDED, LocalDate.of(2026, 12, 29), false, true, null, null, null, null);
		when(meetings.send(eq(thread), eq(meeting), eq(line), any(), eq(new MeetingService.SendRequest(request, "용역비", List.of("fin", "law"), null, similar, false))))
				.thenReturn(new MeetingService.Sent(view("SAVED", "saver", List.of(), List.of(another, sent)), line, List.of(), false));
		when(meetings.send(eq(thread), eq(meeting), eq(line), any(), eq(new MeetingService.SendRequest(request, "용역비", List.of("fin", "law"), null, null, null))))
				.thenReturn(new MeetingService.Sent(null, null, List.of(new MeetingView.Similar(similar, "용역비는 2,000만 원부터", LocalDate.of(2026, 7, 2), null,
						List.of("fin"), List.of("fin", "law"), false)), true));

		call(HttpMethod.POST, "/" + meeting + "/lines/" + line + "/memory", """
				{"requestId":"%s","fact":"용역비","agents":["fin","law"],"replaces":null,"share":null}""".formatted(request)).expectStatus().isOk().expectBody().json("""
				{"line":null,"similarityChecked":true,"similar":[{"id":"%s","text":"용역비는 2,000만 원부터","savedOn":"2026-07-02","startsOn":null,"agents":["fin"],
				"together":["fin","law"],"waiting":false}]}""".formatted(similar), JsonCompareMode.STRICT);
		call(HttpMethod.POST, "/" + meeting + "/lines/" + line + "/memory", """
				{"requestId":"%s","fact":"용역비","agents":["fin","law"],"share":"%s","keepBoth":false}""".formatted(request, similar)).expectStatus().isOk().expectBody().json("""
				{"similarityChecked":false,"similar":[],"line":{"id":"%s",%s,"date":"2026-12-29","written":false,"current":true,"previous":null,"later":null,
				"closed":{"by":"황정민 대리","at":"2026-12-29T01:00:00Z"},%s}}""".formatted(line, DECIDED_JSON, WAITING_JSON), JsonCompareMode.STRICT);
	}

	@Test void savingAndDeletingReachTheService() {
		var request = new MeetingService.SaveRequest(1, 4, List.of(new MeetingService.LineRequest(null, null, "d1", false, null, "승인 기준", "DECIDED", "3,000만 원",
				null, List.of(new Rejected("5,000만 원", null)), "2027-01-01", null, null, List.of("fin"))), null);
		when(meetings.save(eq(thread), eq(meeting), any(), eq(request))).thenReturn(view("SAVED", "saver", List.of(), List.of()));
		call(HttpMethod.PUT, "/" + meeting, """
				{"version":1,"basis":4,"lines":[{"key":"d1","linked":false,"topic":"승인 기준","kind":"DECIDED","text":"3,000만 원","rejected":[{"text":"5,000만 원"}],
				"since":"2027-01-01","agents":["fin"]}]}""").expectStatus().isOk();
		call(HttpMethod.DELETE, "/" + meeting + "?version=5", null).expectStatus().isNoContent();
		verify(meetings).delete(eq(thread), eq(meeting), any(), eq(5));
	}

	@Test void refusalsKeepTheirCodeAndIncompleteOrAnonymousRequestsStopHere() {
		call(HttpMethod.POST, "", "{}").expectStatus().isBadRequest();
		call(HttpMethod.DELETE, "/" + meeting, null).expectStatus().isBadRequest();
		call(HttpMethod.POST, "/" + meeting + "/lines/" + line + "/memory", "{\"fact\":\"글\",\"agents\":[\"fin\"]}").expectStatus().isBadRequest();
		client.get().uri("/api/threads/" + thread + "/meetings").exchange().expectStatus().isUnauthorized();
		verifyNoInteractions(meetings);

		when(meetings.save(any(), any(), any(), any())).thenThrow(ThreadDocumentException.meetingConflict(), ThreadDocumentException.meetingLineInvalid());
		call(HttpMethod.PUT, "/" + meeting, "{}").expectStatus().isEqualTo(HttpStatus.CONFLICT).expectBody().jsonPath("$.error.code").isEqualTo("MEETING_STATE_CONFLICT");
		call(HttpMethod.PUT, "/" + meeting, "{}").expectStatus().isBadRequest().expectBody().jsonPath("$.error.code").isEqualTo("MEETING_LINE_INVALID");
	}

	private MeetingView view(String status, String saver, List<MeetingView.Draft> draft, List<MeetingView.Line> lines) {
		return new MeetingView(meeting, answer, status, 1, 4, null, 3, new MeetingView.Range(AT, AT, 20, null), "NORMAL", true, saver, saver == null ? null : AT, null,
				null, null, null, false, draft, lines);
	}

	private RestTestClient.ResponseSpec call(HttpMethod method, String path, String body) {
		var request = client.method(method).uri("/api/threads/" + thread + "/meetings" + path)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + TestJwtSupport.signedJwt("meeting-user", List.of("USER")));
		return body == null ? request.exchange() : request.contentType(MediaType.APPLICATION_JSON).body(body).exchange();
	}
}
