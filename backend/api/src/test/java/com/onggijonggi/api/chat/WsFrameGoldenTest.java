package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.onggijonggi.common.document.Grade;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Class Name : WsFrameGoldenTest.java
 * Description : WS 프레임 계약의 골든 파일(contracts/ws-frames)을 서버 쪽에서 지킨다(이슈 #160).
 *
 *               같은 계약이 서버 WsFrame·InboundFrame, 프론트 frames.ts, 목업 세 곳에 손으로 복제돼
 *               있는데 테스트가 각자 자기 쪽만 보면 필드 이름이 어긋나도 모두 초록불이다 — #129가
 *               participant.changed를 서버에만 더했을 때 실제로 그랬다. 그래서 서버가 만든 프레임
 *               예시를 파일로 두고, 서버(이 테스트)와 프론트(frames.golden.test.ts)가 같은 파일을
 *               검증한다. 한쪽이 필드를 바꾸면 반대쪽 테스트가 깨진다.
 *
 *               이 테스트가 보는 것:
 *               - 서버가 아는 타입(@JsonSubTypes)과 골든 파일 목록이 정확히 같다 — 타입을 더하고
 *                 파일을 안 만들면 여기서 깨지고, 파일이 생기면 프론트 테스트가 미러링을 요구한다.
 *               - 서버가 예시 값을 직렬화한 결과가 파일과 같다(나가는 방향).
 *               - 파일을 역직렬화하면 같은 값이 된다(들어오는 방향).
 *
 *               계약을 의도해서 바꿨으면 UPDATE_GOLDEN=true로 이 테스트를 돌려 파일을 다시 쓴 뒤 한 번
 *               더 돌려 확인하고, 프론트 frames.ts·parse-frame.ts를 맞춘다. 타입을 없앴으면 그 파일은
 *               손으로 지운다.
 */
class WsFrameGoldenTest {

	private static final boolean UPDATE = "true".equals(System.getenv("UPDATE_GOLDEN"));

	private static final UUID THREAD_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");

	private static final UUID MSG_ID = UUID.fromString("22222222-2222-4222-8222-222222222222");

	/** UUID 형식일 필요가 없는 불투명 문자열이다(이슈 #224) — 기존 골든 파일과 바이트 호환을
	 * 위해 값 자체는 그대로 두고 타입만 String으로 둔다. */
	private static final String CLIENT_MSG_ID = "33333333-3333-4333-8333-333333333333";

	private static final UUID TURN_ID = UUID.fromString("44444444-4444-4444-8444-444444444444");

	private static final UUID FILE_ID = UUID.fromString("55555555-5555-4555-8555-555555555555");
	private static final java.time.Instant CREATED_AT = java.time.Instant.parse("2026-10-16T05:41:07Z");
	private static final UUID APPROVAL_ID = UUID.fromString("66666666-6666-4666-8666-666666666666");
	private static final UUID ORIGIN_MSG_ID = UUID.fromString("77777777-7777-4777-8777-777777777777");
	private static final UUID CONFIRMATION_ID = UUID.fromString("88888888-8888-4888-8888-888888888888");

	private final ObjectMapper objectMapper = new JsonMapper();

	/** 서버 → 클라이언트 프레임의 예시. 값은 nullable 필드도 채워 둔다 — 프론트가 문자열 자리를 검증하게. */
	private static Map<String, WsFrame> outboundSamples() {
		PresenceParticipant participant = new PresenceParticipant("kc-1", "주성민");
		Map<String, WsFrame> samples = new LinkedHashMap<>();
		samples.put("chat.answer", new ChatAnswerFrame(THREAD_ID, MSG_ID, TURN_ID, "gemini-3.6-flash", 7L, "안녕",
				List.of(new Citation("doc-001", "제목", "발췌", 0.91, "chunk-001", "page=1", "SECRET"),
						Citation.web("https://example.com/a", "웹 제목", "웹 요약", "검색어", true),
						Citation.conversation("10/16 14:03 황정민 대리", "대화 발췌", ORIGIN_MSG_ID),
						Citation.knowledge(UUID.fromString("99999999-9999-4999-8999-999999999999"), "예산 편성 규정", "서류철 발췌", 0.82,
								"99999999-9999-4999-8999-999999999999:4:0", "page=4", "재무팀", 3, Grade.INTERNAL),
						Citation.memory(new MemoryRecall.Memory(FILE_ID, "품의 기준은 500만 원이다", "fin", "재무팀", LocalDate.of(2026, 7, 2), null, 0.74, Grade.SECRET))),
				false,
				// offset·mine은 이슈 #413 — 이 조각이 답변의 12번째 글자부터이고, 받는 사람이 요청자다. content(전체 내용)는
				// 끝 프레임·들어올 때 프레임에만 실려 조각에서는 null이다. 요청자 subject는 직렬화하지 않아 샘플에서 비운다.
				ChatAnswerStatus.STREAMING, GroundingNotice.NO_EVIDENCE, Agent.FIN, 12, null, true, null, MSG_ID, CREATED_AT,
				// 실제로는 끝 프레임과 방에 들어올 때 받는 프레임에만 실린다(이슈 #541).
				List.of(new MemoryView(FILE_ID, "fin", "재무팀", "품의 기준은 500만 원이다", "CONFIRMED", true, true)), false,
				new SkillDraftView(FILE_ID, "acme", "품의 확인", true), false));
		samples.put("chat.message", new ChatMessageFrame(THREAD_ID, MSG_ID, CLIENT_MSG_ID, TURN_ID, 3L,
				participant.subject(), participant.displayName(), "@AI 요약해줘",
				List.of(new MsgFileView(FILE_ID, "보고서.pdf")), true, CREATED_AT, new HandoffRef(ORIGIN_MSG_ID, Agent.FIN)));
		samples.put("presence.join", new PresenceJoinFrame(THREAD_ID, participant.subject(),
				participant.displayName()));
		samples.put("presence.leave", new PresenceLeaveFrame(THREAD_ID, participant.subject(),
				participant.displayName()));
		samples.put("presence.snapshot", new PresenceSnapshotFrame(THREAD_ID, List.of(participant)));
		samples.put("system.notice", new SystemNoticeFrame(THREAD_ID, "warning", "RISKY_CONTENT",
				"검토가 필요한 내용이 감지되었습니다.", "trace-1"));
		samples.put("error",
				// 받을 사람(recipientSubject, 이슈 #557)은 직렬화하지 않아 샘플에서 비운다.
				new ErrorFrame(THREAD_ID, "MESSAGE_NOT_SENT", "메시지를 보내지 못했습니다.", "trace-1", CLIENT_MSG_ID, null));
		samples.put("participant.changed", new ParticipantChangedFrame(THREAD_ID, ParticipantChangeAction.INVITED,
				"kc-2", "이한결", MSG_ID, 43L, CREATED_AT));
		samples.put("chat.queued", new ChatQueuedFrame(THREAD_ID, TURN_ID, ChatQueuedStatus.QUEUED, Agent.LAW,
				MSG_ID));
		samples.put("pong", new PongFrame());
		samples.put("chat.typing", new ChatTypingFrame(THREAD_ID, participant.subject(), participant.displayName(),
				true));
		samples.put("room.subscribed", new RoomSubscribedFrame(THREAD_ID));
		samples.put("approval.changed", new ApprovalChangedFrame(THREAD_ID, APPROVAL_ID,
				ApprovalNotice.Event.REQUESTED, participant.subject(), participant.displayName(), "kc-2", "이한결",
				MSG_ID, 44L, ORIGIN_MSG_ID, null, CREATED_AT));
		samples.put("chat.activity", new ChatActivityFrame(THREAD_ID, MSG_ID, TURN_ID, "WEB_SEARCH", "서울 날씨", true,
				Agent.FIN, 45L));
		// 이슈 #435 — 요청자 subject는 직렬화하지 않아 샘플에서 비운다.
		samples.put("tool.confirmation", new ToolConfirmationFrame(THREAD_ID, MSG_ID, TURN_ID, CONFIRMATION_ID,
				"DOCUMENT_CREATE", "회의록", ToolConfirmationFrame.Status.PENDING,
				java.time.Instant.parse("2026-10-16T05:43:07Z"), 120_000L, Agent.FIN, true, null));
		return samples;
	}

	/** 클라이언트 → 서버 프레임의 예시. 선택 필드도 채워 둔다 — 프론트가 필드 이름을 검증하게. */
	private static Map<String, InboundFrame> inboundSamples() {
		Map<String, InboundFrame> samples = new LinkedHashMap<>();
		samples.put("chat.message", new InboundChatMessage(THREAD_ID, "@AI 요약해줘", "gemini-3.6-flash", CLIENT_MSG_ID,
				TURN_ID, List.of(FILE_ID), "Asia/Seoul", ORIGIN_MSG_ID));
		samples.put("chat.ask", new InboundChatAsk(THREAD_ID, MSG_ID, "gemini-3.6-flash", TURN_ID, "Asia/Seoul"));
		samples.put("chat.cancel", new InboundChatCancel(THREAD_ID, TURN_ID));
		samples.put("room.subscribe", new InboundRoomSubscribe(THREAD_ID));
		samples.put("room.unsubscribe", new InboundRoomUnsubscribe(THREAD_ID));
		samples.put("ping", new InboundPing());
		samples.put("chat.typing", new InboundChatTyping(THREAD_ID, true));
		return samples;
	}

	@Test
	void outboundGoldenFilesCoverEveryServerFrameType() throws IOException {
		// 갱신 모드에서는 아래 테스트가 파일을 쓰기 전에 이 검사가 먼저 돌 수 있다 — 쓰고 난 뒤 한 번 더 돌린다.
		assumeFalse(UPDATE);
		assertThat(outboundSamples().keySet()).containsExactlyInAnyOrderElementsOf(typeNames(WsFrame.class));
		assertThat(goldenTypes("outbound")).containsExactlyInAnyOrderElementsOf(typeNames(WsFrame.class));
	}

	@Test
	void inboundGoldenFilesCoverEveryClientFrameType() throws IOException {
		assumeFalse(UPDATE);
		assertThat(inboundSamples().keySet()).containsExactlyInAnyOrderElementsOf(typeNames(InboundFrame.class));
		assertThat(goldenTypes("inbound")).containsExactlyInAnyOrderElementsOf(typeNames(InboundFrame.class));
	}

	@Test
	void outboundFramesSerializeExactlyAsTheGoldenFiles() throws IOException {
		for (Map.Entry<String, WsFrame> sample : outboundSamples().entrySet()) {
			String actual = objectMapper.writeValueAsString(sample.getValue());
			Path golden = goldenFile("outbound", sample.getKey());
			if (UPDATE) {
				write(golden, actual);
			}
			assertThat(objectMapper.readTree(actual))
					.as("outbound/%s.json", sample.getKey())
					.isEqualTo(objectMapper.readTree(Files.readString(golden)));
			assertThat(objectMapper.readValue(Files.readString(golden), WsFrame.class))
					.as("outbound/%s.json 역직렬화", sample.getKey())
					.isEqualTo(sample.getValue());
		}
	}

	@Test
	void inboundGoldenFilesDeserializeIntoTheExpectedFrames() throws IOException {
		for (Map.Entry<String, InboundFrame> sample : inboundSamples().entrySet()) {
			String actual = objectMapper.writerFor(InboundFrame.class).writeValueAsString(sample.getValue());
			Path golden = goldenFile("inbound", sample.getKey());
			if (UPDATE) {
				write(golden, actual);
			}
			assertThat(objectMapper.readValue(Files.readString(golden), InboundFrame.class))
					.as("inbound/%s.json", sample.getKey())
					.isEqualTo(sample.getValue());
			assertThat(objectMapper.readTree(actual))
					.as("inbound/%s.json 필드 구성", sample.getKey())
					.isEqualTo(objectMapper.readTree(Files.readString(golden)));
		}
	}

	private static Set<String> typeNames(Class<?> envelope) {
		return Arrays.stream(envelope.getAnnotation(JsonSubTypes.class).value())
				.map(JsonSubTypes.Type::name)
				.collect(Collectors.toSet());
	}

	private static Set<String> goldenTypes(String direction) throws IOException {
		try (Stream<Path> files = Files.list(goldenRoot().resolve(direction))) {
			return files.map(path -> path.getFileName().toString())
					.filter(name -> name.endsWith(".json"))
					.map(name -> name.substring(0, name.length() - ".json".length()))
					.collect(Collectors.toSet());
		}
	}

	private static Path goldenFile(String direction, String type) {
		return goldenRoot().resolve(direction).resolve(type + ".json");
	}

	/** Gradle은 모듈 디렉터리(backend/api)에서 테스트를 돌린다. 저장소 루트까지 올라가며 찾는다. */
	private static Path goldenRoot() {
		for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
			Path candidate = dir.resolve("contracts").resolve("ws-frames");
			if (Files.isDirectory(candidate)) {
				return candidate;
			}
		}
		throw new IllegalStateException("contracts/ws-frames 디렉터리를 찾지 못했습니다");
	}

	private void write(Path golden, String json) throws IOException {
		Files.createDirectories(golden.getParent());
		String pretty = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(objectMapper.readTree(json));
		Files.writeString(golden, pretty.replace("\r\n", "\n") + "\n", StandardCharsets.UTF_8);
	}

}
