package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.onggijonggi.common.authz.Tenant;
import com.onggijonggi.common.authz.TenantRepository;
import com.onggijonggi.common.authz.TenantStatus;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.env.StandardEnvironment;

/**
 * Class Name : AgentInstructionImporterTest.java
 * Description : 회사 지침 파일(#534)의 해석과 로그를 확인한다. 파일이 어떻게 틀려도 서버 시작을 막지 않고, 로그에 지침 본문이 남지
 *               않아야 한다. Gradle은 테스트를 backend/api에서 돌리므로 저장소 루트는 두 단계 위다.
 */
class AgentInstructionImporterTest {

	/** 틀린 파일마다 본문에 넣는 글. 로그 어디에도 나오면 안 된다. */
	private static final String SECRET = "내년에 합병한다";

	private static final Path REPOSITORY_FILE = Path.of("..", "..", "infra", "config", "agent-instructions.yml");

	@TempDir
	Path folder;

	private final Tenant tenant = new Tenant("ogjg", "기본", TenantStatus.ACTIVE);
	private final TenantRepository tenants = mock(TenantRepository.class);
	private final AgentInstructionStore store = mock(AgentInstructionStore.class);
	private final Logger logger = (Logger) LoggerFactory.getLogger(AgentInstructionImporter.class);
	private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

	@BeforeEach
	void setUp() {
		when(tenants.findByKey("ogjg")).thenReturn(Optional.of(tenant));
		logs.start();
		logger.addAppender(logs);
	}

	@AfterEach
	void tearDown() {
		logger.detachAppender(logs);
	}

	@Test
	void theFilledSlotsAreImportedAndTheLogShowsOnlyTheirLengths() throws IOException {
		when(store.importBlocking(any(), any())).thenReturn(true);
		// sol은 값을 비워 두었고 law는 적지 않았다.
		start(write("""
				tnn_key: ogjg
				instructions:
				  common: |
				    품의는 기안이다.
				    짧게 쓴다.
				  sol:
				  fin: "🙂원"
				"""));

		verify(store).importBlocking(tenant.getId(), Map.of("common", "품의는 기안이다.\n짧게 쓴다.", "fin", "🙂원"));
		assertThat(messages(Level.INFO)).containsExactly("회사 지침을 들여왔다(칸=글자 수): {common=16, fin=2}");
	}

	@Test
	void anExistingHistoryIsToldInTheLog() throws IOException {
		Path file = write("tnn_key: ogjg\ninstructions: {common: 공통}\n");
		start(file);
		assertThat(messages(Level.INFO)).containsExactly("이미 지침 이력이 있어 회사 지침 파일을 들여오지 않았다: " + file);
	}

	/** 순서대로: 본문 줄이 깨진 따옴표, 들여쓰기가 모자라 이름이 된 본문(맨 위와 칸 자리), 글자가 아닌 값, 이어 읽힌 tnn_key, 목록. */
	@ParameterizedTest
	@ValueSource(strings = {
			"tnn_key: ogjg\ninstructions:\n  common: \"공통\" " + SECRET + "\n",
			"tnn_key: ogjg\ninstructions:\n  common: 공통\n" + SECRET + ": 비밀\n",
			"tnn_key: ogjg\ninstructions:\n  common: 공통\n  " + SECRET + ": 비밀\n",
			"tnn_key: ogjg\ninstructions:\n  common: 공통\n  fin:\n    " + SECRET + ": 비밀\n",
			"tnn_key: ogjg\n  " + SECRET + "\ninstructions:\n  common: 공통\n",
			"tnn_key: ogjg\ninstructions:\n  - " + SECRET + "\n",
			"instructions:\n  common: " + SECRET + "\n",
			"tnn_key: ogjg\ninstructions:\n  common: 2026\n"})
	void aWrongFileIsRejectedWithoutPuttingItsTextInTheLog(String text) throws IOException {
		start(write(text));
		assertRejectedQuietly();
	}

	@Test
	void theSyntaxErrorLogTellsWhereToLook() throws IOException {
		start(write("tnn_key: ogjg\ninstructions:\n  common: \"공통\" " + SECRET + "\n"));
		assertThat(messages(Level.ERROR)).singleElement().asString().contains("3번째 줄");
	}

	/** 큰따옴표 안의 \0은 YAML 문법에 맞아 해석을 통과한다. 거르지 않으면 DB에 넣다가 실패해 로그로는 까닭을 알 수 없다. */
	@Test
	void aNulCharacterRejectsTheWholeFileAndTheLogSaysWhy() throws IOException {
		start(write("tnn_key: ogjg\ninstructions:\n  common: 공통\n  law: \"" + SECRET + "\\0\"\n"));
		assertRejectedQuietly();
		assertThat(messages(Level.ERROR)).singleElement().asString().contains("NUL", "law");
	}

	@Test
	void aTextOverTheLimitRejectsTheWholeFile() throws IOException {
		start(write("tnn_key: ogjg\ninstructions:\n  common: 공통\n  law: " + SECRET + "가".repeat(2000) + "\n"));
		assertRejectedQuietly();
		assertThat(messages(Level.ERROR)).singleElement().asString().contains("law 2008자");
	}

	/** 한글 윈도우의 옛 인코딩으로 저장한 파일이다. */
	@Test
	void aFileThatIsNotUtf8IsRejected() throws IOException {
		Path file = folder.resolve("agent-instructions.yml");
		Files.write(file, ("tnn_key: ogjg\ninstructions:\n  common: " + SECRET + "\n").getBytes(Charset.forName("MS949")));
		start(file);
		assertRejectedQuietly();
	}

	@Test
	void anUnknownTenantIsRejected() throws IOException {
		start(write("tnn_key: other\ninstructions:\n  common: " + SECRET + "\n"));
		assertRejectedQuietly();
	}

	@Test
	void aMissingFileOrAFailingStoreDoesNotStopTheServer() throws IOException {
		start(folder.resolve("none.yml"));
		assertThat(messages(Level.WARN)).hasSize(1);
		verifyNoInteractions(store);

		when(store.importBlocking(any(), any())).thenThrow(new IllegalStateException("DB 끊김"));
		start(write("tnn_key: ogjg\ninstructions: {common: 공통}\n"));
		assertThat(messages(Level.ERROR)).hasSize(1);
	}

	@Test
	void nothingHappensBeforeTheServerIsReadyOrWithoutAPath() throws IOException {
		Path file = write("tnn_key: ogjg\ninstructions: {common: 공통}\n");
		new AgentInstructionImporter(file.toString(), tenants, store)
				.onReadiness(new AvailabilityChangeEvent<>(this, ReadinessState.REFUSING_TRAFFIC));
		new AgentInstructionImporter("", tenants, store)
				.onReadiness(new AvailabilityChangeEvent<>(this, ReadinessState.ACCEPTING_TRAFFIC));
		verifyNoInteractions(tenants, store);
		assertThat(logs.list).isEmpty();
	}

	/** 저장소의 파일은 해석되고 비어 있어, 기본 배포는 아무것도 들여오지 않는다. */
	@Test
	void theRepositoryFileIsValidAndEmpty() {
		assertThat(Files.isRegularFile(REPOSITORY_FILE)).as("%s", REPOSITORY_FILE.toAbsolutePath()).isTrue();
		start(REPOSITORY_FILE);
		verifyNoInteractions(tenants, store);
		assertThat(logs.list).isEmpty();
	}

	@Test
	void onlyTheProductionProfileReadsTheMountedFile() {
		assertThat(configuredPath("prod")).isEqualTo("/config/agent-instructions.yml");
		assertThat(configuredPath("prod", "casbin")).isEqualTo("/config/agent-instructions.yml");
		assertThat(configuredPath()).isEmpty();
	}

	private void start(Path file) {
		new AgentInstructionImporter(file.toString(), tenants, store)
				.onReadiness(new AvailabilityChangeEvent<>(this, ReadinessState.ACCEPTING_TRAFFIC));
	}

	private void assertRejectedQuietly() {
		verifyNoInteractions(store);
		assertThat(logs.list).singleElement().satisfies(event -> {
			assertThat(event.getLevel()).isEqualTo(Level.ERROR);
			assertThat(event.getFormattedMessage()).contains("올바르지 않아").doesNotContain(SECRET);
			assertThat(event.getThrowableProxy()).isNull();
		});
	}

	private List<String> messages(Level level) {
		return logs.list.stream().filter(event -> event.getLevel() == level).map(ILoggingEvent::getFormattedMessage).toList();
	}

	private Path write(String text) throws IOException {
		return Files.writeString(folder.resolve("agent-instructions.yml"), text);
	}

	private static String configuredPath(String... profiles) {
		StandardEnvironment environment = new StandardEnvironment();
		environment.setActiveProfiles(profiles);
		ConfigDataEnvironmentPostProcessor.applyTo(environment);
		return environment.getProperty("app.thread.ai.instructions-path");
	}
}
