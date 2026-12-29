package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.onggijonggi.api.authz.CutoverMarkerGuard;
import com.onggijonggi.api.authz.RbacProperties;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Class Name : InterruptedAnswerCloserTest.java
 * Description : 남은 답변을 닫는 때를 확인한다 — 절체 가드 다음이고 웹 서버보다 먼저다. 가드가 기동을 막으면 데이터를 바꾸지 않고,
 *               닫지 못해도 서버는 뜬다. 무엇을 닫는지는 InterruptedAnswerCloserPostgresTest가 확인한다.
 */
class InterruptedAnswerCloserTest {

	private final JdbcTemplate jdbc = database();
	/** 웹 서버가 연결을 받기 시작할 때 남은 답변의 상태. null이면 웹 서버까지 가지 못했다. */
	private final AtomicReference<String> seenByWebServer = new AtomicReference<>();

	@Test
	void closesBeforeTheWebServerAcceptsConnections() {
		leaveAnswer();
		try (AnnotationConfigApplicationContext context = context()) {
			context.refresh();
			assertThat(seenByWebServer).hasValue("FAILED");
		}
	}

	@Test
	void changesNothingWhenTheCutoverGuardRefusesToStart() {
		leaveAnswer();
		jdbc.execute("create table ctv (id smallint primary key)");
		jdbc.update("insert into ctv (id) values (1)");
		try (AnnotationConfigApplicationContext context = context()) {
			assertThatThrownBy(context::refresh).hasRootCauseInstanceOf(IllegalStateException.class);
		}
		assertThat(status()).isEqualTo("PENDING");
		assertThat(seenByWebServer).hasValue(null);
	}

	/** msg 표가 없어 닫기가 오류로 끝난다. */
	@Test
	void theServerStartsEvenIfClosingFails() {
		try (AnnotationConfigApplicationContext context = context()) {
			context.refresh();
			assertThat(context.getBean(InterruptedAnswerCloser.class).isRunning()).isTrue();
			assertThat(seenByWebServer).hasValue("no table");
		}
	}

	private AnnotationConfigApplicationContext context() {
		AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
		// 등록 순서가 아니라 phase가 순서를 정하는지 보려고 거꾸로 등록한다.
		context.registerBean("webServerPhase", SmartLifecycle.class, () -> new SmartLifecycle() {
			@Override public void start() { seenByWebServer.set(status()); }
			@Override public void stop() { }
			@Override public boolean isRunning() { return seenByWebServer.get() != null; }
			@Override public int getPhase() { return WebServerApplicationContext.START_STOP_LIFECYCLE_PHASE; }
		});
		context.registerBean(InterruptedAnswerCloser.class, () -> new InterruptedAnswerCloser(jdbc));
		context.registerBean(CutoverMarkerGuard.class, () -> new CutoverMarkerGuard(jdbc, new RbacProperties()));
		return context;
	}

	private void leaveAnswer() {
		jdbc.execute("""
				create table msg (id int primary key, ath_kind varchar(16), status varchar(16), created_at timestamp with time zone,
				completed_at timestamp with time zone)""");
		jdbc.update("insert into msg values (1, 'AGENT', 'PENDING', timestamp with time zone '2026-01-01 00:00:00+00', null)");
	}

	private String status() {
		boolean exists = jdbc.queryForObject("select count(*) from information_schema.tables where table_name = 'MSG'",
				Integer.class) > 0;
		return exists ? jdbc.queryForObject("select status from msg", String.class) : "no table";
	}

	private static JdbcTemplate database() {
		DriverManagerDataSource source = new DriverManagerDataSource();
		source.setDriverClassName("org.h2.Driver");
		source.setUrl("jdbc:h2:mem:interrupted_answer_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
		return new JdbcTemplate(source);
	}
}
