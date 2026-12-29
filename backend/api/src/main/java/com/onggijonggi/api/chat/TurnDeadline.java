package com.onggijonggi.api.chat;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;

/**
 * Class Name : TurnDeadline.java
 * Description : 한 AI 턴의 총 시간 제한(app.thread.ai.turn-timeout). 사람을 기다리는 동안은 멈춘다(이슈 #435) —
 *               도구 실행 전 확인을 기다리는 시간까지 세면, 확인을 늦게 누른 사람의 턴이 확인 직후 시간 초과로 끝난다.
 *               멈춘 동안 흐른 시간은 빼고, 남은 시간만큼 다시 잰다. 겹쳐 멈추면 모두 풀려야 다시 잰다.
 *               시간은 주어진 스케줄러의 시계로 잰다 — 테스트의 가상 시간 스케줄러에서도 그대로 돈다.
 */
final class TurnDeadline {

	private final Scheduler scheduler;
	private final Sinks.Empty<Void> expired = Sinks.empty();

	private boolean started;
	private int pauses;
	/** 지금 잴 차례에 남은 시간(나노초). 재기 시작할 때마다 이 값에서 흐른 만큼 뺀다. */
	private long remainingNanos;
	private long runningSinceNanos;
	private Disposable timer;

	TurnDeadline(Duration limit, Scheduler scheduler) {
		this.scheduler = scheduler;
		this.remainingNanos = limit.toNanos();
	}

	/** 시간이 다 되면 끝나는 신호. 한 번만 온다. */
	Mono<Void> expired() {
		return expired.asMono();
	}

	/** 재기 시작한다. 두 번째부터는 아무것도 하지 않는다. */
	synchronized void start() {
		if (started) return;
		started = true;
		if (pauses == 0) run();
	}

	/** 잠시 멈춘다. 멈춘 동안 흐른 시간은 제한에 들어가지 않는다. */
	synchronized void pause() {
		if (pauses++ > 0 || !started || timer == null) return;
		timer.dispose();
		timer = null;
		remainingNanos -= scheduler.now(TimeUnit.NANOSECONDS) - runningSinceNanos;
	}

	/** 멈춘 것을 하나 푼다. 모두 풀리면 남은 시간으로 다시 잰다. */
	synchronized void resume() {
		if (pauses == 0) return;
		if (--pauses == 0 && started) run();
	}

	private void run() {
		runningSinceNanos = scheduler.now(TimeUnit.NANOSECONDS);
		timer = scheduler.schedule(expired::tryEmitEmpty, Math.max(0, remainingNanos), TimeUnit.NANOSECONDS);
	}
}
