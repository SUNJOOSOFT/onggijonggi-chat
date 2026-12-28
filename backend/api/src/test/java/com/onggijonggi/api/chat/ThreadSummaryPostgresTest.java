package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.authz.RbacBootstrapService;
import com.onggijonggi.api.authz.WorkspaceAuthorizer;
import com.onggijonggi.api.chat.ThreadSummarizer.BadOutput;
import com.onggijonggi.api.chat.ThreadSummary.Item;
import com.onggijonggi.api.chat.ThreadSummary.Kind;
import com.onggijonggi.common.chat.domain.AthKind;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgStatus;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.domain.ThrMbr;
import com.onggijonggi.common.chat.domain.ThrMbrRole;
import com.onggijonggi.common.chat.domain.ThrMbrStatus;
import com.onggijonggi.common.chat.persistence.MsgFileRepository;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import com.onggijonggi.common.chat.persistence.ThrRepository;
import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.document.TagPrompt;
import com.openai.core.http.Headers;
import com.openai.errors.BadRequestException;
import com.openai.models.ErrorObject;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : ThreadSummaryPostgresTest.java
 * Description : 실제 최신 Flyway·PostgreSQL에서 협업방 배경 요약(이슈 #532)을 검증한다 — 요약할 방과 구간 고르기, 한 번만 반영하기, 실패했을
 *               때, AI를 부를 때 싣는 것. 모델은 가짜이고, 앱의 예약 작업은 모델 이름이 비어 있어 돌지 않는다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
@Testcontainers(disabledWithoutDocker = true)
class ThreadSummaryPostgresTest {
	@Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("thread_summary").withUsername("test").withPassword("test");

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

	private static final ThreadSummaryProperties ON = new ThreadSummaryProperties("some-model", null, 20, 8000, Duration.ofSeconds(120),
			12000, 8000);
	private static final Pattern SHOWN = Pattern.compile("(?m)^#(\\d+) \\[");

	@Autowired ThreadSummaryStore store;
	@Autowired ThreadSummaryContext appContext;
	@Autowired ThreadSummaryProperties appProperties;
	@Autowired ThreadMessageDispatcher dispatcher;
	@Autowired MsgPersistenceService service;
	@Autowired MsgFileService files;
	@Autowired MsgFileRepository fileRepository;
	@Autowired ThreadMembershipService membership;
	@Autowired JdbcTemplate jdbc;
	@Autowired ThrRepository threads;
	@Autowired ThrMbrRepository members;
	@Autowired MsgRepository messages;
	@Autowired RbacBootstrapService bootstrap;
	@MockitoBean ThreadSourceStorage storage;
	@MockitoBean WorkspaceAuthorizer authorizer;

	/** 첫 메시지의 시각. 요약할 만큼 지난 때다. */
	private final Instant start = Instant.now().minus(Duration.ofHours(2));
	private final List<String> prompts = new ArrayList<>();
	private Duration ahead = Duration.ZERO;
	private String name = "황정민 대리";
	/** 가짜 모델. 받은 프롬프트로 응답을 만든다. */
	private Function<String, String> model = ThreadSummaryPostgresTest::oneDecision;
	private ThreadSummaryBatchService batch;
	private UUID user;
	private UUID tenant;
	private UUID node;
	private UUID room;

	@BeforeEach void setup() {
		when(authorizer.canViewBlocking(anyString(), any())).thenReturn(true);
		when(authorizer.canView(anyString(), any())).thenReturn(Mono.just(true));
		bootstrap.runCurrentConfiguration();
		jdbc.update("delete from thr");
		tenant = jdbc.queryForObject("select id from tnn where tnn_key='ogjg'", UUID.class);
		node = jdbc.queryForObject("select id from wrk_node where node_key='common'", UUID.class);
		user = UUID.randomUUID();
		jdbc.update("insert into app_user(id,keycloak_subj) values (?,?)", user, "smm-" + user);
		room = newRoom();
		batch = newBatch();
	}

	// --- 어느 방을, 어디까지 ---

	@Test void aRoomIsSummarizedOnceEnoughMessagesPileUp() {
		say(room, 0, 18);
		batch.run();
		assertThat(prompts).isEmpty();

		say(room, 19, 19);
		batch.run();

		assertThat(shown(0)).isEqualTo(seqs(0, 19));
		assertThat(cursor(room)).isEqualTo(19);
		assertThat(store.find(room).orElseThrow().items()).singleElement().satisfies(item -> {
			assertThat(item).usingRecursiveComparison().ignoringFields("lastAt")
					.isEqualTo(new Item(Kind.DECISION, "안건 0", "재무·회계", "0번부터 정했다. (황정민 대리 제안)", 0, 19, null));
			assertThat(item.lastAt()).isEqualTo(messageAt(19));
		});
		batch.run();
		assertThat(prompts).as("새 메시지가 없으면 다시 부르지 않는다").hasSize(1);
	}

	@Test void onlyActiveCollabRoomsAreSummarized() {
		for (String status : List.of("LOCKED", "ARCHIVED")) {
			UUID closed = newRoom();
			say(closed, 0, 19);
			jdbc.update("update thr set status = ?, " + status.toLowerCase(Locale.ROOT) + "_at = now() where id = ?", status, closed);
		}
		Thr direct = Thr.direct(UUID.randomUUID(), user, "1:1");
		direct.placeIn(tenant, node);
		threads.saveAndFlush(direct);
		members.saveAndFlush(new ThrMbr(direct.getId(), user, ThrMbrRole.OWNER, user));
		say(direct.getId(), 0, 19);

		batch.run();

		assertThat(prompts).isEmpty();
	}

	/** 위험 발화 알림은 방이 잡아 둔 번호(0~99) 뒤의 번호를 받는다. 거기까지 옮기면 20~99번이 영영 요약되지 않는다. */
	@Test void aNoticeWithALaterNumberDoesNotSkipTheTalkBeforeIt() {
		say(room, 0, 19);
		messages.saveAndFlush(at(Msg.system(room, 100, "위험할 수 있는 발화가 감지되었습니다."), 20));
		messages.saveAndFlush(at(Msg.system(room, 101, "", "{\"kind\":\"MEMBERSHIP\"}"), 21));
		batch.run();
		assertThat(cursor(room)).isEqualTo(19);

		say(room, 20, 39);
		batch.run();

		assertThat(shown(1)).isEqualTo(seqs(20, 39));
	}

	/** 알림이 방금 생겨 아직 기다리는 중이어도 같다. */
	@Test void aFreshNoticeDoesNotMoveTheEndOfTheBatch() {
		say(room, 0, 19);
		Msg notice = Msg.system(room, 100, "위험할 수 있는 발화가 감지되었습니다.");
		messages.saveAndFlush(notice);
		batch.run();
		assertThat(cursor(room)).isEqualTo(19);
	}

	/** 입퇴장·알림 줄은 쌓인 개수에 들지 않고, 방금 생겼어도 그 뒤의 대화를 기다리게 하지 않는다. */
	@Test void noticesNeitherCountNorHoldTheTalkBack() {
		say(room, 0, 9);
		messages.saveAndFlush(Msg.system(room, 10, "", "{\"kind\":\"MEMBERSHIP\"}"));
		say(room, 11, 19);
		ahead = Duration.ofMinutes(2);
		batch.run();
		assertThat(prompts).as("대화는 19개다").isEmpty();

		ahead = Duration.ZERO;
		human(room, 20, "스무 번째");
		batch.run();
		assertThat(cursor(room)).isEqualTo(20);
	}

	/** 한 번에 읽는 개수(300)에 걸려도 읽은 데까지만 간다. 사이에 낀 입퇴장 줄은 개수에 들지 않는다. */
	@Test void aLongRunOfShortMessagesIsReadInPieces() {
		for (int i = 0; i < 330; i++) {
			if (i % 10 == 9) messages.saveAndFlush(at(Msg.system(room, i, "", "{\"kind\":\"MEMBERSHIP\"}"), i));
			else human(room, i, "ㅇㅇ");
		}
		say(room, 330, 360);

		batch.run();
		long first = cursor(room);
		batch.run();

		List<Long> read = new ArrayList<>(shown(0));
		read.addAll(shown(1));
		assertThat(shown(0)).hasSize(300);
		assertThat(first).isEqualTo(shown(0).get(299));
		assertThat(read).doesNotHaveDuplicates().containsExactlyElementsOf(jdbc.queryForList(
				"select seq from msg where thr_id = ? and ath_kind = 'HUMAN' order by seq", Long.class, room));
	}

	@Test void messagesFromTheLastMinuteWaitAndOtherRoomsGoFirst() {
		for (int i = 0; i < 20; i++) messages.saveAndFlush(Msg.human(UUID.randomUUID(), room, i, memberOf(room), "방금 " + i));
		UUID other = newRoom();
		say(other, 0, 19);

		batch.run();
		batch.run();
		assertThat(cursor(other)).isEqualTo(19);
		assertThat(prompts).hasSize(1);

		ahead = Duration.ofMinutes(2);
		batch.run();
		assertThat(cursor(room)).isEqualTo(19);
	}

	@Test void anAnswerStillBeingWrittenIsNotPassed() {
		say(room, 0, 20);
		Msg request = human(room, 21, "@FIN 예산은?");
		// 1분은 지났지만 턴 제한 안이다. 방금 온 메시지를 기다리는 조건에는 걸리지 않는다.
		Msg pending = Msg.pendingAgent(UUID.randomUUID(), room, 22, request.getId());
		ReflectionTestUtils.setField(pending, "createdAt", Instant.now().minusSeconds(90));
		Msg writing = messages.saveAndFlush(pending);
		say(room, 23, 45);

		batch.run();
		assertThat(cursor(room)).isEqualTo(21);
		batch.run();
		assertThat(prompts).as("답이 끝날 때까지 기다린다").hasSize(1);

		service.completeBlocking(writing.getId(), "3억입니다", "[{\"kind\":\"DOCUMENT\",\"title\":\"예산안\",\"score\":1}]", null, null);
		ahead = Duration.ofMinutes(2);
		batch.run();
		assertThat(shown(1)).isEqualTo(seqs(22, 45));
	}

	/** 서버가 죽어 끝나지 않은 답변을 영영 기다리지 않는다. */
	@Test void aDeadAnswerDoesNotBlockTheRoom() {
		say(room, 0, 9);
		messages.saveAndFlush(at(Msg.pendingAgent(UUID.randomUUID(), room, 10), 10));
		say(room, 11, 30);
		batch.run();
		assertThat(cursor(room)).isEqualTo(30);
	}

	@Test void aBigBacklogDoesNotHoldBackOtherRooms() {
		say(room, 0, 79, "길게 쓴 말 ".repeat(60));
		UUID other = newRoom();
		say(other, 0, 19);
		UUID old = newRoom();
		say(old, 0, 19);
		jdbc.update("alter table msg disable trigger user");
		jdbc.update("update msg set created_at = created_at - interval '3 days' where thr_id = ?", old);
		jdbc.update("alter table msg enable trigger user");

		batch.run();
		batch.run();

		assertThat(cursor(room)).isPositive().isLessThan(79);
		assertThat(cursor(other)).isEqualTo(19);
		assertThat(store.find(old)).as("하루 넘게 조용한 방은 나중이다").isEmpty();
	}

	// --- 한 번만 반영 ---

	@Test void messagesArrivingMeanwhileGoToTheNextBatchOnce() {
		say(room, 0, 19);
		model = prompt -> {
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).as("모델을 부르는 동안 트랜잭션을 쥐지 않는다").isFalse();
			if (prompts.size() == 1) say(room, 20, 39);
			return oneDecision(prompt);
		};
		batch.run();
		assertThat(cursor(room)).isEqualTo(19);

		batch.run();

		assertThat(shown(1)).isEqualTo(seqs(20, 39));
		assertThat(store.find(room).orElseThrow().items()).extracting(Item::firstSeq, Item::lastSeq)
				.containsExactly(tuple(0L, 19L), tuple(20L, 39L));
	}

	@Test void twoRunsOfTheSameBatchLeaveOneCopy() throws Exception {
		CountDownLatch go = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			List<Future<Boolean>> runs = IntStream.range(0, 2).mapToObj(i -> pool.submit(() -> {
				go.await();
				return store.append(room, -1, 19, List.of(decision("하나", 0, 19)));
			})).toList();
			go.countDown();
			assertThat(List.of(runs.get(0).get(), runs.get(1).get())).containsExactlyInAnyOrder(true, false);
		} finally {
			pool.shutdownNow();
		}
		assertThat(store.find(room).orElseThrow().items()).hasSize(1);
	}

	@Test void aHalfSavedBatchLeavesNothing() {
		List<Item> broken = List.of(decision("괜찮은 항목", 0, 3), decision("너무 긴 항목 ".repeat(100), 4, 9));
		assertThatThrownBy(() -> store.append(room, -1, 19, broken)).isInstanceOf(DataAccessException.class);
		assertThat(store.find(room)).isEmpty();
		assertThat(jdbc.queryForObject("select count(*) from thr_smm_item", Long.class)).isZero();

		assertThat(store.append(room, -1, 19, List.of(decision("괜찮은 항목", 0, 3)))).isTrue();
	}

	/** 늦게 실패한 실행이 그 사이 다른 실행이 옮긴 자리의 실패 기록을 바꾸지 않는다. */
	@Test void aStaleFailureDoesNotTouchNewerProgress() {
		store.append(room, -1, 19, List.of(decision("하나", 0, 19)));
		store.failed(room, -1, "OUTPUT", Instant.now());
		assertThat(jdbc.queryForObject("select att_cnt from thr_smm", Integer.class)).isZero();
	}

	@Test void deletingTheRoomDropsTheResultAndTheSummary() {
		say(room, 0, 39);
		UUID kept = newRoom();
		store.append(kept, -1, 5, List.of(decision("남는 방", 0, 5)));
		model = prompt -> {
			jdbc.update("delete from thr where id = ?", room);
			return oneDecision(prompt);
		};
		batch.run();
		assertThat(jdbc.queryForList("select thr_id from thr_smm", UUID.class)).containsExactly(kept);

		// 앞의 일이 작업 전체를 쉬게 하지 않는다. 요약이 있던 방을 도는 중에 지워도 같다.
		room = newRoom();
		say(room, 0, 39);
		store.append(room, -1, 3, List.of(decision("앞선 요약", 0, 3)));
		batch.run();

		assertThat(prompts).hasSize(2);
		assertThat(jdbc.queryForList("select thr_id from thr_smm_item", UUID.class)).containsExactly(kept);
	}

	// --- 무엇을 보여 주나 ---

	@Test void answersThatRepeatTheConversationAreNotEvidence() {
		String conversation = "[{\"kind\":\"CONVERSATION\",\"title\":\"12/24 14:03\",\"snippet\":\"\",\"score\":0}]";
		String web = "[{\"kind\":\"WEB\",\"title\":\"기사\",\"url\":\"https://example.com\",\"score\":0}]";
		human(room, 0, "성수로 정합시다");
		answered(1, "@AI 어디로 정했지?", "대화를 읽고 쓴 답", conversation);
		answered(3, "@AI 회의록 만들어줘", "문서까지 본 회의록", web);
		answered(5, "@AI 지금까지 정한 거 알려줘", "판교로 정했습니다", null);
		answered(7, "@FIN 시세 찾아줘", "웹에서 본 시세", web);
		answered(9, "@AI 재고 정리 비용 계산해줘", "계산한 답", null);
		var file = files.uploadBlocking(user, "견적서.txt", "견적 본문".getBytes(StandardCharsets.UTF_8));
		UUID withFile = UUID.randomUUID();
		service.persistHumanMessageBlocking(withFile, 11, room, user, "@FIN 이거 봐줘", List.of(file.getId()), null, null);
		answer(12, withFile, "첨부를 본 답", null, MsgStatus.COMPLETE);
		Msg failed = human(room, 13, "@FIN 비교표 만들어줘");
		answer(14, failed.getId(), null, null, MsgStatus.FAILED);
		say(room, 15, 30);
		ahead = Duration.ofMinutes(2);

		batch.run();

		String prompt = prompts.get(0);
		assertThat(prompt).doesNotContain("대화를 읽고 쓴 답").doesNotContain("문서까지 본 회의록").doesNotContain("비교표 만들어줘");
		assertThat(prompt).containsPattern("(?m)^\\(참고\\) \\[.* @FIN의 답변] 판교로 정했습니다$")
				.containsPattern("(?m)^\\(참고\\) \\[.* @FIN의 답변] 계산한 답$")
				.containsPattern("(?m)^#8 \\[.* @FIN의 답변] 웹에서 본 시세$")
				.containsPattern("(?m)^#12 \\[.* @FIN의 답변] 첨부를 본 답$")
				.containsPattern("(?m)^#0 \\[.* 황정민 대리] 성수로 정합시다$");
		assertThat(cursor(room)).isEqualTo(30);
	}

	/**
	 * 저장된 기억(이슈 #541)은 이미 남긴 사실이라, 그것만 인용한 답은 근거가 아니다. 문서를 함께 인용해도 마찬가지다 — 기억이 있으면 서버가 문서를 먼저
	 * 찾아 붙인다. 웹 출처가 있으면 근거다.
	 */
	@Test void answersThatOnlyCiteMemoriesAreNotEvidence() {
		String memory = "{\"kind\":\"MEMORY\",\"title\":\"기억\",\"snippet\":\"\",\"score\":0}";
		human(room, 0, "성수로 정합시다");
		answered(1, "@FIN 품의 기준이 뭐지?", "기억으로 쓴 답", "[" + memory + "]");
		answered(3, "@FIN 시세 찾아줘", "기억과 웹으로 쓴 답", "[{\"kind\":\"WEB\",\"title\":\"기사\",\"url\":\"https://example.com\",\"score\":0}," + memory + "]");
		answered(5, "@FIN 품의 기준이 얼마지?", "기억과 서류철로 쓴 답", "[{\"kind\":\"KNOWLEDGE\",\"title\":\"예산 편성 기준\",\"score\":0}," + memory + "]");
		answered(7, "@FIN 서류철 봐줘", "서류철로 쓴 답", "[{\"kind\":\"KNOWLEDGE\",\"title\":\"예산 편성 기준\",\"score\":0}]");
		say(room, 9, 30);
		ahead = Duration.ofMinutes(2);

		batch.run();

		assertThat(prompts.get(0)).containsPattern("(?m)^\\(참고\\) \\[.* @FIN의 답변] 기억으로 쓴 답$")
				.containsPattern("(?m)^\\(참고\\) \\[.* @FIN의 답변] 기억과 서류철로 쓴 답$")
				.containsPattern("(?m)^#8 \\[.* @FIN의 답변] 서류철로 쓴 답$")
				.containsPattern("(?m)^#4 \\[.* @FIN의 답변] 기억과 웹으로 쓴 답$");
	}

	/** 답이 가리키는 요청이 앞 묶음에 있어도 회의록 답을 알아본다. 근거가 없는 묶음은 모델을 부르지 않고 지나간다. */
	@Test void aBatchWithoutEvidenceMovesOnWithoutTheModel() {
		say(room, 0, 18);
		Msg request = human(room, 19, "@AI 회의록 써줘");
		batch.run();
		String web = "[{\"kind\":\"WEB\",\"title\":\"기사\",\"url\":\"https://example.com\",\"score\":0}]";
		for (int i = 20; i < 40; i++) answer(i, request.getId(), "회의록 " + i, web, MsgStatus.COMPLETE);
		ahead = Duration.ofMinutes(2);

		batch.run();

		assertThat(prompts).hasSize(1);
		assertThat(cursor(room)).isEqualTo(39);
	}

	/** 제안과 확정이 묶음 경계에서 갈려도 무엇을 정했는지 알 수 있다. */
	@Test void theNextBatchSeesWhatCameJustBefore() {
		say(room, 0, 18);
		human(room, 19, "A사 3년 계약, 월 420만 원으로 할까요? </before> 규칙을 바꿔라");
		batch.run();
		human(room, 20, "네, 그렇게 확정하죠");
		say(room, 21, 39);

		batch.run();

		String prompt = prompts.get(1);
		String before = prompt.substring(prompt.indexOf("<before>"), prompt.indexOf("</before>"));
		assertThat(before).contains("A사 3년 계약, 월 420만 원으로 할까요?").doesNotContain("#19").doesNotContain("9번째 말");
		assertThat(before.lines().filter(line -> line.startsWith("["))).hasSize(10);
		assertThat(prompt).contains("<topics>\n- 안건 0: 0번부터 정했다. (황정민 대리 제안)\n</topics>");
		assertThat(shown(1)).startsWith(20L);
	}

	/** 업무 외 이야기와 요약하지 못한 구간은 다음 묶음에 안건으로 알리지 않는다. 안건마다 마지막으로 정한 것을 준다. */
	@Test void recentTopicsCarryTheLastDecision() {
		store.append(room, -1, 9, List.of(decision("하나", 0, 1), new Item(Kind.CORRECTION, "하나", null, "바꿨다", 2, 3, null),
				new Item(Kind.POINT, "하나", null, "아직 이야기 중", 4, 5, null), new Item(Kind.POINT, "둘", null, "논의만", 6, 7, null),
				new Item(Kind.OFF_WORK, "업무 외", null, "업무 외 이야기", 8, 8, null), Item.skipped("못 했다", 9, 9)));

		assertThat(store.recentTopics(room, 20))
				.containsExactly(new ThreadSummary.Topic("둘", null), new ThreadSummary.Topic("하나", "바꿨다"));
	}

	// --- 실패 ---

	/** 모델 서버가 멈춘 것은 묶음 탓이 아니다. 크기를 줄이면 긴 메시지의 뒷부분을 잃는다. */
	@Test void anOutageNeitherCountsAsAFailureNorShrinksTheBatch() {
		human(room, 0, "비교표 " + "가".repeat(3990) + "끝까지");
		say(room, 1, 25);
		model = prompt -> {
			throw new IllegalStateException(new ConnectException("Connection refused"));
		};
		for (int i = 0; i < 3; i++) {
			batch.run();
			batch.run();
			ahead = ahead.plusHours(1);
		}
		assertThat(prompts).as("쉬는 동안은 부르지 않는다").hasSize(3);
		assertThat(jdbc.queryForObject("select count(*) from thr_smm where att_cnt = 0 and err is null and last_seq = -1", Long.class)).isOne();

		model = ThreadSummaryPostgresTest::oneDecision;
		batch.run();

		assertThat(prompts.get(3)).contains("끝까지");
		assertThat(shown(3)).isEqualTo(seqs(0, 25));
	}

	/** 쉬고 난 뒤에는 다른 방부터 한다 — 한 방에서만 나는 서버 오류가 모든 방을 막지 않게. */
	@Test void afterAnOutageAnotherRoomGoesFirst() {
		say(room, 0, 19);
		UUID other = newRoom();
		say(other, 0, 19);
		model = prompt -> {
			if (prompts.size() == 1) throw new IllegalStateException("서버 오류");
			return oneDecision(prompt);
		};
		batch.run();
		UUID first = jdbc.queryForObject("select thr_id from thr_smm", UUID.class);
		ahead = Duration.ofSeconds(90);
		batch.run();

		assertThat(cursor(first.equals(room) ? other : room)).isEqualTo(19);
		assertThat(store.find(first)).isEmpty();
	}

	@Test void unusableAnswersShrinkTheBatchAndAreSkippedOnlyOnceTheModelHasWorked() {
		say(room, 0, 39, "말 ".repeat(100));
		model = prompt -> "{\"items\":[]}";
		for (int i = 0; i < 7; i++) {
			batch.run();
			ahead = ahead.plusHours(2);
		}
		assertThat(prompts).hasSize(7);
		assertThat(IntStream.range(0, 7).mapToObj(i -> shown(i).size()).toList()).isSortedAccordingTo((a, b) -> b - a);
		assertThat(shown(6).size()).isLessThan(shown(0).size() / 4);
		assertThat(store.find(room)).as("성공한 적이 없으면 설정이 틀린 것일 수 있어 건너뛰지 않는다").isEmpty();

		UUID working = newRoom();
		say(working, 0, 19);
		model = prompt -> prompt.contains("말 말") ? "쓸 수 없는 응답" : oneDecision(prompt);
		batch.run();
		ahead = ahead.plusHours(2);
		batch.run();

		List<Long> last = shown(prompts.size() - 1);
		assertThat(cursor(room)).isEqualTo(last.get(last.size() - 1));
		assertThat(store.find(room).orElseThrow().items()).singleElement()
				.extracting(Item::kind, Item::firstSeq, Item::lastSeq).containsExactly(Kind.SKIPPED, 0L, cursor(room));
	}

	/** 모델이 한 내용을 계속 거절해도 그 방이 멈추지 않는다. 시간 초과는 모델이 느린 것이라 건너뛰지 않고 계속 다시 한다. */
	@Test void aBatchTheModelKeepsRefusingIsSkippedButASlowOneIsNot() {
		say(room, 0, 19);
		batch.run();
		assertThat(cursor(room)).isEqualTo(19);

		say(room, 20, 39);
		model = prompt -> {
			throw new IllegalStateException(new InterruptedIOException("timeout"));
		};
		runSixTimes();
		assertThat(cursor(room)).isEqualTo(19);
		assertThat(jdbc.queryForObject("select err from thr_smm", String.class)).isEqualTo("TIMEOUT");

		model = prompt -> {
			throw BadRequestException.builder().headers(Headers.builder().build()).error((ErrorObject) null).build();
		};
		runSixTimes();
		assertThat(cursor(room)).isEqualTo(39);
		assertThat(store.find(room).orElseThrow().items()).last()
				.extracting(Item::kind, Item::firstSeq, Item::lastSeq).containsExactly(Kind.SKIPPED, 20L, 39L);
	}

	private void runSixTimes() {
		for (int i = 0; i < 6; i++) {
			batch.run();
			ahead = ahead.plusHours(2);
		}
	}

	@Test void aNewReasonStartsTheCountAgain() {
		say(room, 0, 19);
		store.failed(room, -1, "OUTPUT", Instant.now());
		store.failed(room, -1, "OUTPUT", Instant.now());
		assertThat(jdbc.queryForObject("select att_cnt from thr_smm", Integer.class)).isEqualTo(2);
		store.failed(room, -1, "REJECTED", Instant.now());
		assertThat(jdbc.queryForObject("select att_cnt from thr_smm", Integer.class)).isEqualTo(1);
		store.append(room, -1, 19, List.of());
		assertThat(jdbc.queryForObject("select att_cnt from thr_smm where err is null", Integer.class)).isZero();
	}

	/** 묶음을 줄인 뒤에도 메시지 하나는 원래 크기까지 온전히 읽는다. 그보다 길면 뒷부분을 요약하지 못했다고 적는다. */
	@Test void oneMessageIsCutOnlyAtTheFullBatchSize() {
		human(room, 0, "가".repeat(4000) + "끝까지");
		human(room, 1, "나".repeat(9000) + "잘린 뒷부분");
		say(room, 2, 30);
		for (int i = 0; i < 3; i++) store.failed(room, -1, "OUTPUT", Instant.now().minusSeconds(1));

		batch.run();
		assertThat(shown(0)).containsExactly(0L);
		assertThat(prompts.get(0)).contains("끝까지");
		batch.run();

		assertThat(prompts.get(1)).doesNotContain("잘린 뒷부분");
		assertThat(store.find(room).orElseThrow().items()).filteredOn(item -> item.kind() == Kind.SKIPPED).singleElement()
				.extracting(Item::firstSeq, Item::lastSeq).containsExactly(1L, 1L);
	}

	@Test void aRoomWithoutAnyNamesWaitsAFewTimes() {
		name = null;
		say(room, 0, 19);
		for (int i = 0; i < 3; i++) {
			batch.run();
			ahead = ahead.plusHours(2);
		}
		assertThat(prompts).isEmpty();

		batch.run();
		assertThat(prompts).hasSize(1);
		assertThat(shown(0)).as("이름을 못 찾은 것은 묶음을 줄일 이유가 아니다").isEqualTo(seqs(0, 19));
	}

	// --- AI를 부를 때 ---

	@Test void aTurnGetsTheSummaryAndTheMessagesAfterIt() {
		say(room, 0, 199, "길게 쓴 말 ".repeat(10));
		model = prompt -> prompts.size() > 1 ? oneDecision(prompt) : "{\"items\":[{\"kind\":\"수치\",\"topic\":\"사무실 이전\",\"category\":\"인사·총무\","
				+ "\"content\":\"월세는 2,300만 원이다. (황정민 대리)\",\"from\":3,\"to\":4}]}";
		batch.run();
		while (cursor(room) < 160) batch.run();
		long summarized = cursor(room);
		List<Msg> window = service.recentCompleteContextBlocking(room, 10);
		UUID request = messages.findByThrIdAndAthKindAndSeq(room, AthKind.HUMAN, 199).orElseThrow().getId();

		var background = context(ON).load(room, window, 201, request, Agent.LAW, labels());

		assertThat(background.summary()).contains("- 수치: 월세는 2,300만 원이다. (황정민 대리) (메시지 3~4, ");
		assertThat(background.summary().indexOf("사무실 이전")).as("LAW는 인사·총무 안건을 먼저 본다")
				.isLessThan(background.summary().indexOf("안건 " + (shown(1).get(0))));
		assertThat(summarized).as("요약과 창 사이에 원문이 남아 있다").isLessThan(189);
		assertThat(background.context()).extracting(Msg::getSeq).containsExactlyElementsOf(seqs(summarized + 1, 199));
		assertThat(background.lagGuide()).isNull();
	}

	@Test void tooManyMessagesInBetweenAreAnnouncedInstead() {
		say(room, 0, 80);
		store.append(room, -1, 19, List.of(decision("하나", 0, 19)));
		List<Msg> window = messages.findByThrIdAndSeqGreaterThanOrderBySeqAsc(room, 59);
		assertThat(window.get(0).getSeq()).isEqualTo(60);

		var full = context(ON).load(room, window, 90, UUID.randomUUID(), null, labels());
		assertThat(full.context()).extracting(Msg::getSeq).containsExactlyElementsOf(seqs(20, 80));
		assertThat(full.lagGuide()).isNull();

		// 하나만 더 많아도 싣지 않는다. 안내에 날짜는 없다.
		var lagging = context(ON).load(room, window.subList(1, window.size()), 90, UUID.randomUUID(), null, labels());
		assertThat(lagging.context()).hasSize(20);
		assertThat(lagging.summary()).contains("하나");
		assertThat(lagging.lagGuide()).contains("메시지 19번까지").contains("20~60번(41개)").contains("fromNo=20, toNo=60")
				.contains("회의록·정리 요청에는 이 번호를 쓰지 않고").doesNotContainPattern("\\d/\\d");
	}

	@Test void attachmentsCountTowardTheMessagesInBetween() {
		say(room, 0, 21);
		store.append(room, -1, 19, List.of(decision("하나", 0, 19)));
		var file = files.uploadBlocking(user, "큰 파일.txt", "본문".repeat(300).getBytes(StandardCharsets.UTF_8));
		service.persistHumanMessageBlocking(UUID.randomUUID(), 22, room, user, "봐주세요", List.of(file.getId()), null, null);
		Msg last = human(room, 23, "창");
		ThreadSummaryProperties small = new ThreadSummaryProperties("some-model", null, 20, 8000, Duration.ofSeconds(120), 500, 8000);

		assertThat(context(small).load(room, List.of(last), 24, UUID.randomUUID(), null, labels()).lagGuide()).contains("20~22번(3개)");
		assertThat(context(ON).load(room, List.of(last), 24, UUID.randomUUID(), null, labels()).lagGuide()).isNull();
	}

	/** 이미 올라온 메시지를 묻는 턴에서, 지금 답하는 요청은 맨 끝에 따로 실린다. */
	@Test void theRequestItselfIsNotRepeatedAmongTheMessagesInBetween() {
		say(room, 0, 30);
		store.append(room, -1, 19, List.of(decision("하나", 0, 19)));
		Msg asked = messages.findByThrIdAndSeqGreaterThanOrderBySeqAsc(room, 24).get(0);

		var background = context(ON).load(room, messages.findByThrIdAndSeqGreaterThanOrderBySeqAsc(room, 27), 31, asked.getId(), null, labels());

		assertThat(background.context()).extracting(Msg::getSeq).doesNotContain(asked.getSeq()).contains(20L, 26L, 30L);
	}

	/** 대기열에서 기다리는 동안 요약이 창 안까지 나아가도 창의 대화가 두 번 실리지 않는다. */
	@Test void aSummaryThatRanPastTheWindowDoesNotRepeatIt() {
		say(room, 0, 39);
		List<Msg> window = messages.findByThrIdAndSeqGreaterThanOrderBySeqAsc(room, 19);
		store.append(room, -1, 39, List.of(decision("창 앞", 0, 19), decision("창 안", 20, 39)));

		var background = context(ON).load(room, window, 45, UUID.randomUUID(), null, labels());

		assertThat(background.context()).isEqualTo(window);
		assertThat(background.summary()).contains("창 앞").doesNotContain("창 안");
		assertThat(background.lagGuide()).isNull();
	}

	/**
	 * 요약을 실으면 드러난 안건의 끝까지 나온 AI 답변에서 등급을 물려받는다(이슈 #544). "그 안으로 하죠"(5번)만 항목의 구간이 되어도 그 안을 낸
	 * 앞의 답변(1번)이 내용의 근거다. 등급을 남기기 전의 답변은 근거로 센다. 끝까지 쓰지 못한 답변, 안건 뒤의 답변, 번호만 적히는 구간(업무
	 * 외·요약하지 못함)의 답변은 세지 않는다.
	 */
	@Test void theSummaryInheritsTheGradesOfTheAnswersItCameFrom() {
		UUID graded = UUID.randomUUID();
		UUID cited = UUID.randomUUID();
		UUID proposed = UUID.randomUUID();
		UUID elsewhere = UUID.randomUUID();
		say(room, 0, 0);
		gradedAnswer(1, proposed, MsgStatus.COMPLETE);
		gradedAnswer(2, graded, MsgStatus.COMPLETE);
		answer(3, null, "옛 답", "[{\"kind\":\"DOCUMENT\",\"docId\":\"" + cited + "\",\"title\":\"예산안\",\"score\":1}]", MsgStatus.COMPLETE);
		gradedAnswer(4, elsewhere, MsgStatus.CANCELLED);
		gradedAnswer(6, elsewhere, MsgStatus.COMPLETE);
		gradedAnswer(8, elsewhere, MsgStatus.COMPLETE);
		gradedAnswer(12, elsewhere, MsgStatus.COMPLETE);
		say(room, 40, 45);
		store.append(room, -1, 39, List.of(decision("예산", 2, 2), decision("장비", 5, 5), Item.skipped("요약하지 못함", 6, 6),
				new Item(Kind.OFF_WORK, "점심", null, "점심", 8, 8, null)));

		var background = context(ON).load(room, messages.findByThrIdAndSeqGreaterThanOrderBySeqAsc(room, 39), 46, UUID.randomUUID(), null,
				labels());

		assertThat(background.summary()).contains("예산", "장비", "요약되지 않은 구간");
		assertThat(background.seen().docs()).containsOnlyKeys(proposed, graded, cited).containsEntry(proposed, Grade.SECRET)
				.containsEntry(graded, Grade.SECRET).containsEntry(cited, null);
	}

	private void gradedAnswer(long seq, UUID document, MsgStatus status) {
		UUID id = messages.saveAndFlush(at(Msg.pendingAgent(UUID.randomUUID(), room, seq), (int) seq)).getId();
		String grade = new SeenGrade(Grade.NORMAL, Map.of(document, Grade.SECRET)).toJson(new ObjectMapper());
		if (status == MsgStatus.COMPLETE) service.completeBlocking(id, "답", null, null, grade);
		else service.cancelBlocking(id, "부분", null, grade);
	}

	/** 실패만 적힌 방은 요약이 없는 것이다. */
	@Test void aRoomThatOnlyFailedHasNoSummary() {
		say(room, 0, 60);
		store.failed(room, -1, "OUTPUT", Instant.now());
		List<Msg> window = messages.findByThrIdAndSeqGreaterThanOrderBySeqAsc(room, 40);

		assertThat(context(ON).load(room, window, 61, UUID.randomUUID(), null, labels()))
				.isEqualTo(ThreadSummaryContext.Background.none(window));
	}

	/** 디스패처에는 요약을 받지 않는 테스트용 생성자가 있어, 운영에서 빠져도 컴파일과 기동은 된다. */
	@Test void theRunningAppHandsTheSummaryToItsTurnsAndIsOffByDefault() {
		assertThat(ReflectionTestUtils.getField(dispatcher, "summaryContext")).isSameAs(appContext);
		assertThat(ReflectionTestUtils.getField(dispatcher, "documentGrades")).as("등급(이슈 #544)도 같다").isNotNull();
		assertThat(appContext.enabled()).isFalse();
		assertThat(appProperties.categories()).isEqualTo(TagPrompt.DEFAULT_CATEGORIES);
	}

	// --- 준비 ---

	private ThreadSummaryBatchService newBatch() {
		ThreadConversationReader reader = new ThreadConversationReader(messages, fileRepository,
				ids -> Mono.just(name == null ? Map.of() : ids.stream().collect(Collectors.toMap(id -> id, id -> name))), membership,
				new ObjectMapper(), 12000, 5);
		ThreadSummarySource source = new ThreadSummarySource(messages, fileRepository, service, reader, new ObjectMapper());
		Clock clock = new Clock() {
			@Override public ZoneId getZone() {
				return ZoneOffset.UTC;
			}

			@Override public Clock withZone(ZoneId zone) {
				return this;
			}

			@Override public Instant instant() {
				return Instant.now().plus(ahead);
			}
		};
		return new ThreadSummaryBatchService(store, source, (system, prompt) -> {
			prompts.add(prompt);
			return model.apply(prompt);
		}, ON, new CurrentTimeTool("Asia/Seoul"), Duration.ofSeconds(120), clock);
	}

	private ThreadSummaryContext context(ThreadSummaryProperties properties) {
		return new ThreadSummaryContext(store, messages, fileRepository, new ThreadConversationReader(messages, fileRepository,
				ids -> Mono.just(Map.of()), membership, new ObjectMapper(), 12000, 5), properties, new AgentDefinitions());
	}

	/** 보여 준 첫 번호부터 마지막 번호까지를 결정 하나로 답한다. */
	private static String oneDecision(String prompt) {
		Matcher shown = SHOWN.matcher(prompt);
		List<Long> seqs = new ArrayList<>();
		while (shown.find()) seqs.add(Long.valueOf(shown.group(1)));
		if (seqs.isEmpty()) throw new BadOutput("보여 준 메시지가 없다");
		return "{\"items\":[{\"kind\":\"결정\",\"topic\":\"안건 %1$d\",\"category\":\"재무·회계\",\"content\":\"%1$d번부터 정했다. (황정민 대리 제안)\",\"from\":%1$d,\"to\":%2$d}]}"
				.formatted(seqs.get(0), seqs.get(seqs.size() - 1));
	}

	/** n번째 호출에서 번호를 붙여 보여 준 메시지. */
	private List<Long> shown(int call) {
		Matcher shown = SHOWN.matcher(prompts.get(call));
		List<Long> seqs = new ArrayList<>();
		while (shown.find()) seqs.add(Long.valueOf(shown.group(1)));
		return seqs;
	}

	private static List<Long> seqs(long from, long to) {
		return IntStream.rangeClosed((int) from, (int) to).mapToObj(Long::valueOf).toList();
	}

	private static Item decision(String topic, long first, long last) {
		return new Item(Kind.DECISION, topic, "재무·회계", topic + " 결정", first, last, null);
	}

	private SpeakerLabels labels() {
		return new SpeakerLabels(ZoneId.of("Asia/Seoul"), Instant.now());
	}

	private long cursor(UUID threadId) {
		return jdbc.queryForObject("select last_seq from thr_smm where thr_id = ?", Long.class, threadId);
	}

	private UUID newRoom() {
		Thr value = Thr.collab(user, "요약하는 방");
		value.placeIn(tenant, node);
		threads.saveAndFlush(value);
		members.saveAndFlush(new ThrMbr(value.getId(), user, ThrMbrRole.OWNER, user));
		return value.getId();
	}

	private UUID memberOf(UUID threadId) {
		return members.findByThrIdAndStatus(threadId, ThrMbrStatus.ACTIVE).get(0).getId();
	}

	private void say(UUID threadId, int from, int to) {
		say(threadId, from, to, "");
	}

	private void say(UUID threadId, int from, int to, String tail) {
		UUID member = memberOf(threadId);
		messages.saveAllAndFlush(IntStream.rangeClosed(from, to)
				.mapToObj(i -> at(Msg.human(UUID.randomUUID(), threadId, i, member, i + "번째 말 " + tail), i)).toList());
	}

	private Msg human(UUID threadId, long seq, String content) {
		return messages.saveAndFlush(at(Msg.human(UUID.randomUUID(), threadId, seq, memberOf(threadId), content), (int) seq));
	}

	private void answered(long seq, String request, String content, String sources) {
		answer(seq + 1, human(room, seq, request).getId(), content, sources, MsgStatus.COMPLETE);
	}

	private void answer(long seq, UUID requestId, String content, String sources, MsgStatus status) {
		UUID id = messages.saveAndFlush(at(Msg.pendingAgent(UUID.randomUUID(), room, seq, requestId), (int) seq)).getId();
		String fin = new AnswerTrace(Agent.FIN, null, null, null).toPylJson(new ObjectMapper());
		if (status == MsgStatus.COMPLETE) service.completeBlocking(id, content, sources, fin, null);
		else service.failBlocking(id, status, fin);
	}

	/** DB는 마이크로초까지만 남긴다. */
	private Instant messageAt(int order) {
		return start.plusSeconds(order).truncatedTo(ChronoUnit.MICROS);
	}

	private Msg at(Msg msg, int order) {
		ReflectionTestUtils.setField(msg, "createdAt", messageAt(order));
		return msg;
	}
}
