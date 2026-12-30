package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.onggijonggi.api.web.WebLeakGuard;
import com.onggijonggi.api.web.WebTools;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

/**
 * Class Name : TurnToolExecutionsTest.java
 * Description : TurnToolExecutions가 도구를 감싸도 정의가 그대로고, 실행을 턴 단위로 기록하며, 알림 쪽 고장이 도구 실행·다른
 *               리스너·도구의 원래 예외를 깨지 않는지, 로그에 인자·결과가 남지 않는지 검증한다(이슈 #390). 실제 도구 루프를 지나는
 *               경우는 LlmChatStreamServiceTest가 본다.
 */
class TurnToolExecutionsTest {

	private static final ToolDefinition DEFINITION = DefaultToolDefinition.builder()
			.name("echo").description("받은 걸 돌려준다").inputSchema("{\"type\":\"object\"}").build();

	private static final ToolCallback ECHO = new ToolCallback() {
		@Override
		public ToolDefinition getToolDefinition() {
			return DEFINITION;
		}

		@Override
		public String call(String toolInput) {
			return "echo:" + toolInput;
		}

		@Override
		public String call(String toolInput, ToolContext toolContext) {
			return "echo:" + toolInput + ":" + toolContext.getContext().get("k");
		}
	};

	@Test
	void keepsTheToolDefinitionAndPassesTheToolContext() {
		TurnToolExecutions executions = new TurnToolExecutions(UUID.randomUUID(), "trace", List.of());

		ToolCallback wrapped = executions.wrap(new ToolCallback[] { ECHO })[0];

		assertThat(wrapped.getToolDefinition()).isSameAs(DEFINITION);
		assertThat(wrapped.call("{}", new ToolContext(Map.of("k", "v")))).isEqualTo("echo:{}:v");
		assertThat(wrapped.call("{}")).isEqualTo("echo:{}");
		// 결과는 전문 대신 길이만 남는다.
		assertThat(executions.executions()).extracting(ToolExecution::outputLength)
				.containsExactly("echo:{}:v".length(), "echo:{}".length());
	}

	/** 실행 직전 자리(이슈 #435)가 막으면 도구를 부르지 않고 막은 문장을 돌려준다. 실행하지 않았으니 기록·알림도 없다. */
	@Test
	void aGateCanStopTheToolBeforeItRuns() {
		List<String> started = new ArrayList<>();
		TurnToolExecutions executions = new TurnToolExecutions(UUID.randomUUID(), "trace",
				List.of(new ToolExecutionListener() {
					@Override
					public void started(String toolName, String input) {
						started.add(toolName);
					}
				}), null, (toolName, input) -> input.equals("막아") ? "실행하지 않았습니다" : null);
		ToolCallback wrapped = executions.wrap(new ToolCallback[] { ECHO })[0];

		assertThat(wrapped.call("막아")).isEqualTo("실행하지 않았습니다");
		assertThat(started).isEmpty();
		assertThat(executions.executions()).isEmpty();

		assertThat(wrapped.call("통과")).isEqualTo("echo:통과");
		assertThat(started).containsExactly("echo");
	}

	@Test
	void aBrokenListenerDoesNotBreakTheTool() {
		TurnToolExecutions executions = new TurnToolExecutions(UUID.randomUUID(), "trace",
				List.of(new ToolExecutionListener() {
					@Override
					public void started(String toolName, String input) {
						throw new IllegalStateException("알림 고장");
					}

					@Override
					public void finished(ToolExecution execution) {
						throw new IllegalStateException("알림 고장");
					}
				}));

		assertThat(executions.wrap(new ToolCallback[] { ECHO })[0].call("x")).isEqualTo("echo:x");
		assertThat(executions.executions()).singleElement().satisfies(execution -> assertThat(execution.succeeded()).isTrue());
	}

	/** 앞 리스너가 던져도 뒤 리스너는 시작·끝을 모두 받고, 끝 알림 때는 기록이 이미 들어 있다. */
	@Test
	void laterListenersStillRunAndSeeTheRecordAlreadyStored() {
		List<String> notified = new ArrayList<>();
		AtomicReference<TurnToolExecutions> self = new AtomicReference<>();
		TurnToolExecutions executions = new TurnToolExecutions(UUID.randomUUID(), "trace", List.of(
				new ToolExecutionListener() {
					@Override
					public void started(String toolName, String input) {
						throw new IllegalStateException("앞 리스너 고장");
					}

					@Override
					public void finished(ToolExecution execution) {
						throw new IllegalStateException("앞 리스너 고장");
					}
				},
				new ToolExecutionListener() {
					@Override
					public void started(String toolName, String input) {
						notified.add("started");
					}

					@Override
					public void finished(ToolExecution execution) {
						notified.add("finished:recorded=" + self.get().executions().size());
					}
				}));
		self.set(executions);

		executions.wrap(new ToolCallback[] { ECHO })[0].call("x");

		assertThat(notified).containsExactly("started", "finished:recorded=1");
	}

	/** 도구가 실패하고 끝 알림 리스너까지 던져도, 올라가는 것은 도구의 원래 예외이고 기록은 한 번이다. */
	@Test
	void aFailingToolRethrowsItsOwnExceptionEvenIfTheFinishedListenerThrows() {
		IllegalStateException original = new IllegalStateException("도구 고장");
		TurnToolExecutions executions = new TurnToolExecutions(UUID.randomUUID(), "trace",
				List.of(new ToolExecutionListener() {
					@Override
					public void finished(ToolExecution execution) {
						throw new IllegalArgumentException("알림 고장");
					}
				}));

		assertThatThrownBy(() -> executions.wrap(new ToolCallback[] { tool(input -> {
			throw original;
		}) })[0].call("x")).isSameAs(original);
		assertThat(executions.executions()).singleElement()
				.satisfies(execution -> assertThat(execution.failure()).isEqualTo("IllegalStateException"));
	}

	/** 로그에는 도구 이름·걸린 시간·성공 여부만 남고, 인자·결과(사내 내용이 섞일 수 있음)는 남지 않는다. */
	@Test
	void logsNeitherTheArgumentsNorTheResult() {
		Logger logger = (Logger) LoggerFactory.getLogger(TurnToolExecutions.class);
		Level previous = logger.getLevel();
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		logger.setLevel(Level.DEBUG);
		try {
			TurnToolExecutions executions = new TurnToolExecutions(UUID.randomUUID(), "trace",
					List.of(new ToolExecutionListener() {
						@Override
						public void finished(ToolExecution execution) {
							throw new IllegalStateException("알림 고장");
						}
					}));
			executions.wrap(new ToolCallback[] { tool(input -> "비밀결과") })[0].call("{\"q\":\"비밀규정\"}");
			assertThatThrownBy(() -> executions.wrap(new ToolCallback[] { tool(input -> {
				throw new IllegalStateException("비밀사유 " + input);
			}) })[0].call("{\"q\":\"비밀규정\"}")).isInstanceOf(IllegalStateException.class);

			// 성공은 debug, 예외로 끝난 호출은 운영에서도 보이게 warn — 어느 쪽에도 인자·결과·예외 메시지는 없다.
			assertThat(appender.list)
					.anySatisfy(event -> {
						assertThat(event.getLevel()).isEqualTo(Level.DEBUG);
						assertThat(event.getFormattedMessage()).contains("tool=echo").contains("result=ok");
					})
					.anySatisfy(event -> {
						assertThat(event.getLevel()).isEqualTo(Level.WARN);
						assertThat(event.getFormattedMessage()).contains("result=failed:IllegalStateException");
					})
					.allSatisfy(event -> assertThat(event.getFormattedMessage())
							.doesNotContain("비밀규정").doesNotContain("비밀결과").doesNotContain("비밀사유"));
		} finally {
			logger.detachAppender(appender);
			logger.setLevel(previous);
		}
	}

	/** 도구가 Error를 던져도 기록과 끝 알림이 빠지지 않고, Error는 그대로 올라간다. */
	@Test
	void recordsAndFinishesEvenWhenTheToolThrowsAnError() {
		List<String> notified = new ArrayList<>();
		TurnToolExecutions executions = new TurnToolExecutions(UUID.randomUUID(), "trace",
				List.of(new ToolExecutionListener() {
					@Override
					public void started(String toolName, String input) {
						notified.add("started");
					}

					@Override
					public void finished(ToolExecution execution) {
						notified.add("finished:" + execution.failure());
					}
				}));
		ToolCallback broken = tool(input -> {
			throw new StackOverflowError();
		});

		assertThatThrownBy(() -> executions.wrap(new ToolCallback[] { broken })[0].call("x"))
				.isInstanceOf(StackOverflowError.class);
		assertThat(notified).containsExactly("started", "finished:StackOverflowError");
		assertThat(executions.executions()).singleElement().satisfies(execution -> assertThat(execution.succeeded()).isFalse());
	}

	@Test
	void eachTurnKeepsItsOwnExecutions() {
		TurnToolExecutions first = new TurnToolExecutions(UUID.randomUUID(), "a", List.of());
		TurnToolExecutions second = new TurnToolExecutions(UUID.randomUUID(), "b", List.of());

		first.wrap(new ToolCallback[] { ECHO })[0].call("1");
		second.wrap(new ToolCallback[] { ECHO })[0].call("2");

		assertThat(first.executions()).extracting(ToolExecution::input).containsExactly("1");
		assertThat(second.executions()).extracting(ToolExecution::input).containsExactly("2");
	}

	/** 정의는 DEFINITION이고 실행은 body인 도구. */
	/**
	 * 웹 도구가 사내 문서 내용을 밖으로 보내려 하면 도구도 시작·끝 알림도 거치지 않고 사유만 돌려준다(이슈 #445).
	 * 알림이 가면 진행 표시가 인자에서 검색어를 꺼내 방 참여자 화면에 띄우므로, 막은 검색어는 알림에도 기록에도 남지 않아야 한다.
	 */
	@Test
	void aBlockedWebCallSkipsTheToolTheListenersAndTheRecordedInput() {
		String clause = "임직원은 연간 15일의 유급휴가를 사용할 수 있으며 미사용 휴가는 다음 해 3월까지 소멸한다";
		WebLeakGuard guard = new WebLeakGuard();
		guard.addEvidence(clause);
		List<String> notified = new ArrayList<>();
		List<String> called = new ArrayList<>();
		TurnToolExecutions executions = new TurnToolExecutions(UUID.randomUUID(), "trace", List.of(new ToolExecutionListener() {
			@Override
			public void started(String toolName, String input) {
				notified.add("started:" + input);
			}

			@Override
			public void finished(ToolExecution execution) {
				notified.add("finished:" + execution.input());
			}
		}), guard);
		ToolCallback search = executions.wrap(new ToolCallback[] { webTool(WebTools.SEARCH_NAME, input -> {
			called.add(input);
			return "검색 결과";
		}) })[0];
		ListAppender<ILoggingEvent> logs = new ListAppender<>();
		logs.start();
		Logger logger = (Logger) LoggerFactory.getLogger(TurnToolExecutions.class);
		logger.addAppender(logs);
		try {
			String blocked = search.call("{\"query\":\"" + clause + "\"}");
			String passed = search.call("{\"query\":\"근로기준법 연차 유급휴가\"}");

			assertThat(blocked).contains("웹으로 보내지 않았다").doesNotContain("유급휴가");
			assertThat(passed).isEqualTo("검색 결과");
			// 막힌 호출은 도구에도, 시작·끝 알림에도 가지 않는다. 통과한 호출만 거친다.
			assertThat(called).containsExactly("{\"query\":\"근로기준법 연차 유급휴가\"}");
			assertThat(notified).containsExactly("started:{\"query\":\"근로기준법 연차 유급휴가\"}",
					"finished:{\"query\":\"근로기준법 연차 유급휴가\"}");
			// 기록에는 막힌 호출의 인자가 없다.
			assertThat(executions.executions()).extracting(ToolExecution::failure, ToolExecution::input)
					.containsExactly(org.assertj.core.groups.Tuple.tuple("WebLeakBlocked", null),
							org.assertj.core.groups.Tuple.tuple(null, "{\"query\":\"근로기준법 연차 유급휴가\"}"));
			// 로그에는 규칙 이름만 남고 검색어·근거는 남지 않는다.
			assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
					.anySatisfy(message -> assertThat(message).contains("rule=document-overlap").doesNotContain("유급휴가"));
		} finally {
			logger.detachAppender(logs);
		}
	}

	@Test
	void guardOnlyLooksAtWebToolsAndSkipsWhenThereIsNone() {
		WebLeakGuard guard = new WebLeakGuard();
		guard.addEvidence("임직원은 연간 15일의 유급휴가를 사용할 수 있으며 미사용 휴가는 다음 해 3월까지 소멸한다");
		TurnToolExecutions guarded = new TurnToolExecutions(UUID.randomUUID(), "trace", List.of(), guard);
		TurnToolExecutions unguarded = new TurnToolExecutions(UUID.randomUUID(), "trace", List.of());
		String input = "{\"query\":\"임직원은 연간 15일의 유급휴가를 사용할 수 있으며 미사용 휴가는 다음 해 3월까지 소멸한다\"}";

		// 웹 도구가 아니면 같은 글이어도 검사하지 않는다. 검사기가 없으면 어떤 도구도 막지 않는다.
		assertThat(guarded.wrap(new ToolCallback[] { ECHO })[0].call(input)).isEqualTo("echo:" + input);
		assertThat(unguarded.wrap(new ToolCallback[] { webTool(WebTools.SEARCH_NAME, in -> "ok") })[0].call(input)).isEqualTo("ok");
	}

	private static ToolCallback webTool(String name, Function<String, String> body) {
		ToolDefinition definition = DefaultToolDefinition.builder().name(name).description("웹").inputSchema("{\"type\":\"object\"}").build();
		return new ToolCallback() {
			@Override
			public ToolDefinition getToolDefinition() {
				return definition;
			}

			@Override
			public String call(String toolInput) {
				return body.apply(toolInput);
			}
		};
	}

	private static ToolCallback tool(Function<String, String> body) {
		return new ToolCallback() {
			@Override
			public ToolDefinition getToolDefinition() {
				return DEFINITION;
			}

			@Override
			public String call(String toolInput) {
				return body.apply(toolInput);
			}
		};
	}
}
