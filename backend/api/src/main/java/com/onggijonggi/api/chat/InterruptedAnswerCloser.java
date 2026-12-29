package com.onggijonggi.api.chat;

import java.lang.management.ManagementFactory;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Class Name : InterruptedAnswerCloser.java
 * Description : 서버가 강제로 꺼져 PENDING으로 남은 1:1·협업방 답변을 다음에 뜰 때 FAILED로 닫는다(이슈 #573). 정상 종료는
 *               ThreadMessageDispatcher.closeAll이 닫는다. 남겨 두면 화면이 "답변 중"에서 풀리지 않고, 다음 질문의 문맥에도
 *               답하는 중인 요청으로 들어간다.
 *
 *               서버를 한 대만 띄우는 것이 전제다(infra/k8s/base/bff.yaml의 replicas 1·Recreate). 두 대가 겹치면 다른 서버가
 *               지금 만들고 있는 답변까지 닫는다. 같은 DB로 하나 더 띄우면(로컬 bootRun 포함) 그 서버가 끝내 뜨지 못해도 이미 닫힌
 *               뒤다. ETL 서버도 싣는 common에 두지 않는 것도 같은 까닭이다.
 */
@Component
public class InterruptedAnswerCloser implements SmartLifecycle {

	private static final Logger log = LoggerFactory.getLogger(InterruptedAnswerCloser.class);

	/** 끊긴 서버의 트랜잭션이 행을 잠근 채 남아 있으면 끝없이 기다린다. 그러면 서버가 뜨지 못하므로 여기까지만 기다린다. */
	private static final int TIMEOUT_SECONDS = 30;

	private static final String LEFTOVER = "ath_kind = 'AGENT' and status = 'PENDING' and created_at < ?";

	/** 잠기지 않은 답변부터 닫는다. 한 문장으로 모두 닫으면, 잠긴 행 하나를 기다리다 그만둘 때 나머지도 닫히지 않는다. */
	private static final List<String> LEFTOVERS = List.of(
			"id in (select id from msg where " + LEFTOVER + " for update skip locked)", LEFTOVER);

	private final JdbcTemplate jdbc;
	private final Instant serverStartedAt;
	private final int timeoutSeconds;
	private volatile boolean running;

	/**
	* 기준은 start()가 불린 시각이 아니라 JVM이 시작한 시각이다. start()는 컨텍스트를 멈췄다 다시 시작하면 또 불리는데, 그때의
	* 시각을 쓰면 이 서버가 만들고 있는 답변을 닫는다. JVM이 시작한 시각은 바뀌지 않고, 이 서버의 답변은 모두 그 뒤에 생긴다.
	*/
	@Autowired
	public InterruptedAnswerCloser(JdbcTemplate jdbc) {
		this(jdbc, Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime()), TIMEOUT_SECONDS);
	}

	InterruptedAnswerCloser(JdbcTemplate jdbc, Instant serverStartedAt, int timeoutSeconds) {
		this.jdbc = jdbc;
		this.serverStartedAt = serverStartedAt;
		this.timeoutSeconds = timeoutSeconds;
	}

	@Override
	public void start() {
		try {
			for (String leftover : LEFTOVERS) {
				int closed = close(leftover);
				if (closed > 0) {
					log.info("서버가 꺼져 끝나지 못한 답변을 실패로 닫았다 count={}", closed);
				}
			}
		} catch (RuntimeException e) {
			// 닫지 못해도 서버는 뜬다. 남은 답변은 다음에 뜰 때 다시 닫는다.
			log.error("서버가 꺼져 끝나지 못한 답변을 닫지 못했다", e);
		}
		running = true;
	}

	/** 두 시각 모두 앱 시계다 — created_at과 다른 실패 저장의 completed_at(Msg)이 앱 시계로 적힌다. */
	private int close(String leftover) {
		return jdbc.update("update msg set status = 'FAILED', completed_at = ? where " + leftover,
				statement -> {
					statement.setQueryTimeout(timeoutSeconds);
					statement.setTimestamp(1, Timestamp.from(Instant.now()));
					statement.setTimestamp(2, Timestamp.from(serverStartedAt));
				});
	}

	@Override
	public void stop() {
		running = false;
	}

	@Override
	public boolean isRunning() {
		return running;
	}

	/** 웹 서버가 연결을 받기 전이고 CutoverMarkerGuard(0)의 다음이다 — 가드가 기동을 막으면 데이터를 바꾸지 않는다. */
	@Override
	public int getPhase() {
		return 1;
	}
}
