package com.onggijonggi.api.chat;

import com.onggijonggi.api.chat.ThreadConversationReader.Entry;
import com.onggijonggi.api.chat.ThreadSummarizer.BadOutput;
import com.onggijonggi.api.chat.ThreadSummary.Item;
import com.onggijonggi.api.chat.ThreadSummarySource.Batch;
import com.onggijonggi.api.chat.ThreadSummaryStore.Due;
import com.openai.errors.OpenAIServiceException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Class Name : ThreadSummaryBatchService.java
 * Description : 협업방 대화를 배경에서 요약한다(이슈 #532). 한 번 깨면 한 방의 한 묶음만 하고, 답변 흐름과는 표로만 만난다. 모델을 부르는
 *               동안 잠금도 트랜잭션도 쥐지 않는다 — 결과를 넣을 때 읽었던 자리가 그대로인지 보는 것만으로 두 번 반영되지 않는다.
 *               로그에는 방 id·번호 구간·실패 이유만 남기고 대화와 요약 내용은 남기지 않는다.
 */
@Service
@EnableConfigurationProperties(ThreadSummaryProperties.class)
class ThreadSummaryBatchService {

	private static final Logger log = LoggerFactory.getLogger(ThreadSummaryBatchService.class);

	/** 방에 적는 실패 이유. 이 셋은 묶음을 줄여 다시 해 본다. */
	private static final String OUTPUT = "OUTPUT";
	private static final String REJECTED = "REJECTED";
	private static final String TIMEOUT = "TIMEOUT";
	/** 발언자 이름을 하나도 찾지 못했다. 계정 서버가 잠깐 멈춘 사이의 "알 수 없는 참여자"가 요약에 굳지 않게 미룬다. */
	private static final String NAMES = "NAMES";
	private static final int NAMES_TRIES = 3;

	/** 저장이 늦은 메시지를 지나치지 않게, 이만큼 지난 메시지만 요약한다. */
	private static final Duration SETTLE = Duration.ofMinutes(1);
	/** 실패할 때마다 묶음을 절반으로 줄이는 횟수와 가장 작은 크기. */
	private static final int MAX_HALVINGS = 3;
	private static final int MIN_BATCH_CHARS = 1000;
	private static final int TOPICS = 20;

	private static final Duration FIRST_DELAY = Duration.ofMinutes(1);
	private static final Duration MAX_ROOM_DELAY = Duration.ofHours(1);
	private static final Duration MAX_PAUSE = Duration.ofMinutes(15);

	private final ThreadSummaryStore store;
	private final ThreadSummarySource source;
	private final ThreadSummarizer summarizer;
	private final ThreadSummaryProperties properties;
	private final CurrentTimeTool currentTimeTool;
	private final Duration openFor;
	private final Clock clock;

	/** 모델 서버에 닿지 못하면 방마다 다시 부르지 않고 작업 전체를 쉰다. */
	private volatile Duration pause = Duration.ZERO;
	private volatile Instant pausedUntil = Instant.MIN;

	/** 이 서버가 뜬 뒤 요약에 성공한 적이 있다. 모델 설정이 틀려 모두 실패할 때 대화를 건너뛰지 않게 한다. */
	private volatile boolean succeeded;

	@Autowired
	ThreadSummaryBatchService(ThreadSummaryStore store, ThreadSummarySource source, ThreadSummarizer summarizer,
			ThreadSummaryProperties properties, CurrentTimeTool currentTimeTool,
			@Value("${app.thread.ai.turn-timeout:120s}") Duration turnTimeout) {
		this(store, source, summarizer, properties, currentTimeTool, turnTimeout, Clock.systemUTC());
	}

	ThreadSummaryBatchService(ThreadSummaryStore store, ThreadSummarySource source, ThreadSummarizer summarizer,
			ThreadSummaryProperties properties, CurrentTimeTool currentTimeTool, Duration turnTimeout, Clock clock) {
		this.store = store;
		this.source = source;
		this.summarizer = summarizer;
		this.properties = properties;
		this.currentTimeTool = currentTimeTool;
		// 턴 제한이 지나도 답하는 중으로 남은 답변은 죽은 것이라 기다리지 않는다.
		this.openFor = turnTimeout.plus(SETTLE);
		this.clock = clock;
	}

	@Scheduled(initialDelayString = "1m", fixedDelayString = "${app.thread.summary.interval:30s}")
	void run() {
		Instant now = clock.instant();
		if (!properties.enabled() || now.isBefore(pausedUntil)) return;
		Optional<Due> due;
		try {
			due = store.nextDue(properties.every(), now, now.minus(SETTLE), now.minus(openFor));
		} catch (RuntimeException error) {
			log.error("요약할 방 조회 실패", error);
			return;
		}
		if (due.isEmpty()) return;
		try {
			summarize(due.get(), now);
		} catch (RuntimeException error) {
			log.error("대화 요약 실패 threadId={}", due.get().threadId(), error);
			pauseAll(due.get(), now);
		}
	}

	private void summarize(Due due, Instant now) {
		SpeakerLabels labels = new SpeakerLabels(currentTimeTool.zoneOf(null), now);
		Batch batch = source.read(due.threadId(), due.lastSeq(), due.settledSeq(), batchChars(due), properties.batchChars(), labels);
		// 고른 뒤 방이 지워졌다.
		if (batch.lastSeq() < 0) return;
		List<Entry> evidence = batch.evidence();
		if (evidence.isEmpty()) {
			save(due, batch, List.of());
			return;
		}
		// 다른 이유로 실패하던 방은 미루지 않는다 — 이름을 끝내 못 찾는 방에서 두 이유가 번갈아 나오면 실패 수가 쌓이지 않는다.
		if (batch.nameless() && (due.error() == null || (NAMES.equals(due.error()) && due.attempts() < NAMES_TRIES))) {
			fail(due, NAMES, now);
			return;
		}
		List<Item> items;
		try {
			String output = summarizer.summarize(ThreadSummaryPrompt.system(properties.categories()),
					ThreadSummaryPrompt.user(now.atZone(labels.zone()).toLocalDate(), store.recentTopics(due.threadId(), TOPICS), batch));
			items = new ArrayList<>(ThreadSummaryPrompt.parse(output, evidence, properties.categories()));
		} catch (RuntimeException error) {
			failed(due, batch, error, now);
			return;
		}
		succeeded = true;
		pause = Duration.ZERO;
		evidence.stream().filter(Entry::partial)
				.forEach(entry -> items.add(Item.skipped("메시지가 길어 뒷부분은 요약하지 못했다.", entry.seq(), entry.seq())));
		save(due, batch, items);
	}

	/** 묶음에 담을 글자 수. 실패할 때마다 줄이고 성공하면 돌아온다. */
	private int batchChars(Due due) {
		boolean shrink = due.error() != null && !NAMES.equals(due.error());
		int smaller = properties.batchChars() >> (shrink ? Math.min(due.attempts(), MAX_HALVINGS) : 0);
		return Math.min(properties.batchChars(), Math.max(MIN_BATCH_CHARS, smaller));
	}

	private void save(Due due, Batch batch, List<Item> items) {
		boolean saved = store.append(due.threadId(), due.lastSeq(), batch.lastSeq(), items);
		log.info("대화 요약 {} threadId={} seq={}~{} items={}", saved ? "완료" : "버림(그 사이 요약됐거나 방이 지워짐)", due.threadId(),
				due.lastSeq() + 1, batch.lastSeq(), items.size());
	}

	private void failed(Due due, Batch batch, RuntimeException error, Instant now) {
		String reason = reasonOf(error);
		if (reason == null) {
			log.warn("대화 요약 모델에 닿지 못했다 threadId={} {}", due.threadId(), describe(error));
			pauseAll(due, now);
			return;
		}
		pause = Duration.ZERO;
		log.warn("대화 요약 실패 threadId={} seq={}~{} reason={} {}", due.threadId(), due.lastSeq() + 1, batch.lastSeq(), reason, describe(error));
		boolean smallestTwice = reason.equals(due.error()) && due.attempts() > MAX_HALVINGS;
		if (succeeded && smallestTwice && !TIMEOUT.equals(reason)) {
			// 한 메시지 때문에 그 방의 요약이 영영 멈추지 않게, 못 했다고 적고 넘어간다.
			List<Entry> evidence = batch.evidence();
			save(due, batch, List.of(Item.skipped("이 구간은 요약하지 못했다.", evidence.get(0).seq(), evidence.get(evidence.size() - 1).seq())));
			return;
		}
		fail(due, reason, now);
	}

	private void fail(Due due, String reason, Instant now) {
		int before = reason.equals(due.error()) ? due.attempts() : 0;
		store.failed(due.threadId(), due.lastSeq(), reason, now.plus(doubled(before, MAX_ROOM_DELAY)));
	}

	private static Duration doubled(int times, Duration max) {
		Duration delay = FIRST_DELAY.multipliedBy(1L << Math.min(times, 10));
		return delay.compareTo(max) > 0 ? max : delay;
	}

	/** 이 방 탓이 아니므로 실패로 세지 않는다. 다시 시작할 때 다른 방부터 하도록 이 방의 차례만 조금 더 미룬다. */
	private void pauseAll(Due due, Instant now) {
		Duration next = pause.isZero() ? FIRST_DELAY : pause.multipliedBy(2);
		pause = next.compareTo(MAX_PAUSE) > 0 ? MAX_PAUSE : next;
		pausedUntil = now.plus(pause);
		try {
			store.postpone(due.threadId(), pausedUntil.plus(FIRST_DELAY));
		} catch (RuntimeException error) {
			log.warn("요약 차례 미루기 실패 threadId={}", due.threadId(), error);
		}
	}

	/** 묶음을 줄이면 나아질 수 있는 실패의 이유. 연결 실패·인증·한도·서버 오류처럼 묶음과 상관없는 것은 null이다. */
	static String reasonOf(Throwable error) {
		for (Throwable cause = error; cause != null; cause = cause.getCause()) {
			if (cause instanceof BadOutput) return OUTPUT;
			if (cause instanceof OpenAIServiceException rejected) {
				if (rejected.statusCode() == 408) return TIMEOUT;
				return Set.of(400, 413, 422).contains(rejected.statusCode()) ? REJECTED : null;
			}
			if (cause instanceof InterruptedIOException) return connecting(cause) ? null : TIMEOUT;
		}
		return null;
	}

	/** 응답이 늦은 것이 아니라 연결부터 되지 않았다. 둘 다 같은 예외라 글로 가른다. */
	private static boolean connecting(Throwable timeout) {
		return timeout instanceof SocketTimeoutException && timeout.getMessage() != null
				&& timeout.getMessage().toLowerCase(Locale.ROOT).contains("connect");
	}

	/** 로그에 남길 이유. 게이트웨이의 거절 문구에는 보낸 대화가 섞일 수 있어 종류와 상태만 적는다. */
	private static String describe(Throwable error) {
		if (error instanceof BadOutput) return error.getMessage();
		for (Throwable cause = error; cause != null; cause = cause.getCause()) {
			if (cause instanceof OpenAIServiceException rejected) return "HTTP " + rejected.statusCode();
		}
		return error.getClass().getSimpleName();
	}
}
