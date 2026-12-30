package com.onggijonggi.api.chat;

import com.onggijonggi.api.chat.MeetingDraftPrompt.Before;
import com.onggijonggi.api.chat.MeetingDraftPrompt.Found;
import com.onggijonggi.api.chat.MeetingDraftPrompt.Parsed;
import com.onggijonggi.api.chat.MeetingDraftPrompt.Shown;
import com.onggijonggi.api.chat.MeetingLines.DraftLine;
import com.onggijonggi.api.chat.MeetingLines.Kind;
import com.onggijonggi.api.chat.MeetingLines.SavedLine;
import com.onggijonggi.api.chat.MeetingService.Draft;
import com.onggijonggi.api.chat.MeetingService.Meeting;
import com.onggijonggi.api.chat.MeetingService.Visible;
import com.onggijonggi.api.chat.ThreadConversationReader.Entry;
import com.onggijonggi.api.chat.ThreadConversationReader.Range;
import com.onggijonggi.api.chat.ThreadSummarizer.BadOutput;
import com.onggijonggi.common.chat.domain.AthKind;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import com.onggijonggi.common.document.Grade;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : MeetingDrafter.java
 * Description : 회의 기록의 초안을 만든다(#619). 회의록이 읽은 원문을 조각으로 나누어 모델에 보이고, 조각이 끝날 때마다 적어 둔다. 화면을 닫아도
 *               계속하고, 서버가 다시 뜨면 적어 둔 다음 조각부터 잇는다. 서버를 한 대만 띄우는 것이 전제다(InterruptedAnswerCloser와 같다). 두 대가
 *               겹쳐도 att_cnt가 달라 나중에 시작한 것만 적힌다.
 */
@Component
class MeetingDrafter {

	/** 서버 전체에서 함께 만드는 초안의 수. 답변과 같은 모델을 나눠 쓴다. */
	private static final int AT_ONCE = 2;
	private static final int WAITING = 400;

	/** 한 조각의 메시지 수와 글자 수. 크게 나누면 회의록을 통째로 옮겨 적거나 출력 한도에서 잘린다. */
	static final int PART_MESSAGES = 25;
	static final int PART_CHARS = 6_000;

	/** 조각 수의 상한. 넘으면 최근 쪽을 쓰고, 담지 못한 앞부분의 메시지 수를 초안에 적는다. */
	static final int MAX_PARTS = 20;

	/** 모델에 보이는 지난 줄의 수. */
	private static final int BEFORE_LINES = 40;

	private static final Logger log = LoggerFactory.getLogger(MeetingDrafter.class);

	private final JdbcTemplate jdbc;
	private final MeetingService meetings;
	private final MsgRepository messages;
	private final ThreadConversationReader reader;
	private final DocumentGrades grades;
	private final MeetingDraftModel model;
	private final ObjectMapper json;
	private final ZoneId zone;
	private final String defaultModel;
	/** 줄 하나를 함께 꺼내 쓴다. boundedElastic은 맡길 때 스레드를 정해, 다른 자리가 비어도 옮겨 가지 못한다. */
	private final Scheduler workers = Schedulers.fromExecutorService(new ThreadPoolExecutor(AT_ONCE, AT_ONCE, 0, TimeUnit.SECONDS,
			new LinkedBlockingQueue<>(WAITING), work -> {
				Thread thread = new Thread(work, "meeting-draft");
				thread.setDaemon(true);
				return thread;
			}));
	private final Set<UUID> running = ConcurrentHashMap.newKeySet();

	MeetingDrafter(JdbcTemplate jdbc, MeetingService meetings, MsgRepository messages, ThreadConversationReader reader, DocumentGrades grades,
			MeetingDraftModel model, ObjectMapper json, CurrentTimeTool time,
			@Value("${app.thread.ai.model:${spring.ai.openai.chat.options.model}}") String defaultModel) {
		this.jdbc = jdbc;
		this.meetings = meetings;
		this.messages = messages;
		this.reader = reader;
		this.grades = grades;
		this.model = model;
		this.json = json;
		this.zone = time.zoneOf(null);
		this.defaultModel = defaultModel;
	}

	/** 만들고 있지 않으면 시작한다. 차례가 꽉 찼으면 그대로 두고, 화면이 다시 물을 때 또 건다. */
	void resume(UUID id) {
		if (!running.add(id)) return;
		try {
			workers.schedule(() -> {
				try {
					draft(id);
				} finally {
					running.remove(id);
				}
			});
		} catch (RejectedExecutionException full) {
			running.remove(id);
		}
	}

	/** 서버가 꺼져 멈춘 초안을 잇는다. 읽지 못해도 서버는 떠야 한다. */
	@EventListener(ApplicationReadyEvent.class)
	void resumeAll() {
		try {
			jdbc.queryForList("select id from thr_mtn where status = 'DRAFTING' order by created_at", UUID.class).forEach(this::resume);
		} catch (RuntimeException error) {
			log.warn("멈춘 회의 기록 초안을 찾지 못했다: {}", error.getClass().getSimpleName());
		}
	}

	@PreDestroy
	void stop() {
		workers.dispose();
	}

	private record Attempt(UUID thread, int number) { }

	/** 한 조각씩 읽어 초안을 만든다. */
	void draft(UUID id) {
		Attempt attempt = null;
		try {
			attempt = jdbc.query("update thr_mtn set att_cnt = att_cnt + 1 where id = ? and status = 'DRAFTING' returning thr_id, att_cnt",
					(rs, row) -> new Attempt(rs.getObject("thr_id", UUID.class), rs.getInt("att_cnt")), id).stream().findFirst().orElse(null);
			if (attempt != null) write(meetings.find(attempt.thread(), id), attempt);
		} catch (RuntimeException error) {
			// 서버가 꺼지는 중이면 다시 뜬 뒤에 잇는다.
			if (!workers.isDisposed()) fail(id, attempt, error);
		}
	}

	/** 적지 못하면 만드는 중으로 남고, 화면이 다시 묻거나 서버가 다시 뜰 때 잇는다. */
	private void fail(UUID id, Attempt attempt, RuntimeException error) {
		String reason = ThreadSummaryBatchService.reasonOf(error);
		log.warn("회의 기록 초안을 만들지 못했다: id={} reason={}", id, reason == null ? error.getClass().getSimpleName() : reason);
		if (attempt == null) return;
		try {
			jdbc.update("update thr_mtn set status = 'FAILED', ver = ver + 1 where id = ? and status = 'DRAFTING' and att_cnt = ?", id, attempt.number());
		} catch (RuntimeException unwritten) {
			log.warn("회의 기록 초안의 실패를 적지 못했다: id={} {}", id, unwritten.getClass().getSimpleName());
		}
	}

	private void write(Meeting meeting, Attempt attempt) {
		Msg answer = messages.findById(meeting.answer()).orElseThrow();
		SpeakerLabels labels = new SpeakerLabels(zone, Instant.now());
		Msg asked = answer.getRplMsgId() == null ? null : messages.findById(answer.getRplMsgId()).orElse(null);
		Entry request = asked == null ? null : reader.entries(List.of(asked), labels).get(asked.getId());
		List<List<Shown>> parts = parts(conversation(attempt.thread(), meeting.spans(), asked, labels));
		int dropped = Math.max(0, parts.size() - MAX_PARTS);
		int skipped = (int) parts.subList(0, dropped).stream().flatMap(List::stream).map(shown -> shown.entry().seq()).distinct().count();
		parts = parts.subList(dropped, parts.size());

		boolean going = meeting.draft().total() == parts.size() && meeting.draft().skipped() == skipped;
		Draft draft = going ? meeting.draft() : new Draft(0, parts.size(), skipped, false, List.of());
		// 첫 조각을 읽는 동안에도 몇 조각인지 보이게 먼저 적는다.
		if (!going && !record(meeting, attempt, draft, false)) return;
		List<Before> earlier = before(attempt.thread(), meeting);
		String minutes = ModelOutputFilter.forPrompt(answer.getContent());
		String answered = AnswerTrace.model(json, answer.getPylJson());
		String name = answered == null ? defaultModel : answered;
		for (int at = draft.done(); at < parts.size(); at++) {
			boolean last = at == parts.size() - 1;
			Map<Long, Instant> times = parts.get(at).stream().filter(Shown::evidence).map(Shown::entry)
					.collect(Collectors.toMap(Entry::seq, Entry::at, (one, same) -> one));
			List<Before> before = new ArrayList<>(earlier);
			draft.lines().stream().filter(line -> line.line().kind() != Kind.TODO).forEach(line -> before.add(new Before(null, line.key(), day(line.at()), line.line())));
			// 사람이 말한 것이 없으면 근거로 댈 것도 없다.
			Parsed parsed = times.isEmpty() ? new Parsed(List.of(), false) : MeetingDraftPrompt.parse(model.write(name, MeetingDraftPrompt.DRAFT,
					MeetingDraftPrompt.user(day(Instant.now()), request, before, parts.get(at), minutes == null ? "" : minutes)), times.keySet(), before);
			draft = new Draft(at + 1, parts.size(), skipped, draft.dropped() || parsed.dropped(), merged(draft.lines(), linked(name, parsed.lines()), times));
			// 한 조각에 쓸 줄이 없는 것은 넘기고, 끝까지 하나도 없을 때만 실패로 본다.
			if (last && draft.dropped() && draft.lines().isEmpty()) throw new BadOutput("쓸 수 있는 줄이 없다");
			if (!record(meeting, attempt, draft, last)) return;
		}
	}

	/** 방이 지워졌거나 뒤에 다시 시작한 것이 있으면 적지 않고 false다. */
	private boolean record(Meeting meeting, Attempt attempt, Draft draft, boolean last) {
		return jdbc.update("update thr_mtn set drf_json = ?::jsonb" + (last ? ", status = 'DRAFTED', ver = ver + 1" : "")
				+ " where id = ? and status = 'DRAFTING' and att_cnt = ?", json.writeValueAsString(draft), meeting.id(), attempt.number()) > 0;
	}

	/**
	 * 앞의 줄에 이은 것을 한 번 더 확인해, 다른 이야기면 잇지 않는다. 확인하지 못했으면 남긴 줄에는 이은 채로 두고(사람이 화면에서 풀 수 있다), 같은 초안의
	 * 앞 조각 줄에는 잇지 않는다(이으면 앞의 글이 없어진다).
	 */
	private List<Found> linked(String name, List<Found> found) {
		List<Found> checked = new ArrayList<>(found);
		List<Integer> linked = IntStream.range(0, found.size()).filter(at -> found.get(at).before() != null).boxed().toList();
		for (int from = 0; from < linked.size(); from += MeetingDraftPrompt.MAX_PAIRS) {
			List<Integer> asked = linked.subList(from, Math.min(linked.size(), from + MeetingDraftPrompt.MAX_PAIRS));
			Map<Long, Boolean> continued = Map.of();
			try {
				continued = MeetingDraftPrompt.continued(model.write(name, MeetingDraftPrompt.LINK, MeetingDraftPrompt.pairs(asked.stream().map(found::get).toList())));
			} catch (RuntimeException error) {
				// 서버가 꺼지는 중이면 이 조각을 적지 않고, 다시 뜬 뒤에 처음부터 읽는다.
				if (workers.isDisposed()) throw error;
				log.warn("이은 줄을 확인하지 못했다: {}", error.getClass().getSimpleName());
			}
			for (int at = 0; at < asked.size(); at++) {
				Found each = found.get(asked.get(at));
				if (!continued.getOrDefault(at + 1L, each.before().saved() != null)) checked.set(asked.get(at), new Found(each.line(), each.messages(), null));
			}
		}
		return checked;
	}

	// ------------------------------------------------------------------ 보여 줄 것

	/** 구간의 메시지. 앞서 쓴 회의록은 같은 이야기의 되풀이라 빼고, 다른 AI 답변은 번호 없이 참고로만 보인다. */
	private List<Shown> conversation(UUID thread, SeqSpans spans, Msg asked, SpeakerLabels labels) {
		UUID except = asked == null ? new UUID(0, 0) : asked.getId();
		List<Shown> shown = new ArrayList<>();
		for (SeqSpans.Span span : spans.spans()) {
			long from = span.from();
			List<Msg> found;
			do {
				found = messages.findConversation(thread, from, span.to(), Range.EARLIEST, Range.LATEST, except,
						PageRequest.of(0, ThreadConversationReader.MAX_ROWS, Sort.by("seq")));
				Map<UUID, Entry> entries = reader.entries(found, labels);
				Set<UUID> minutes = minutes(found);
				for (Msg msg : found) {
					Entry entry = entries.get(msg.getId());
					if (entry == null || minutes.contains(msg.getId())) continue;
					if (msg.getAthKind() == AthKind.HUMAN) split(entry).forEach(each -> shown.add(new Shown(each, true)));
					else shown.add(new Shown(entry.body().length() > PART_CHARS ? ThreadConversationReader.shortened(entry, PART_CHARS) : entry, false));
				}
				if (!found.isEmpty()) from = found.get(found.size() - 1).getSeq() + 1;
			} while (found.size() == ThreadConversationReader.MAX_ROWS);
		}
		return shown;
	}

	/** 사람이 쓴 긴 메시지는 같은 번호로 나누어 끝까지 보인다. 되도록 빈칸에서 나눈다. */
	private static List<Entry> split(Entry entry) {
		List<Entry> split = new ArrayList<>();
		String rest = entry.body();
		while (rest.length() > PART_CHARS) {
			int end = PART_CHARS;
			while (end > PART_CHARS / 2 && !Character.isWhitespace(rest.charAt(end - 1))) end--;
			if (end == PART_CHARS / 2) end = Character.isHighSurrogate(rest.charAt(PART_CHARS - 1)) ? PART_CHARS - 1 : PART_CHARS;
			split.add(new Entry(entry.seq(), entry.msgId(), entry.at(), entry.label(), rest.substring(0, end), true, entry.seen()));
			rest = rest.substring(end);
		}
		split.add(new Entry(entry.seq(), entry.msgId(), entry.at(), entry.label(), rest, !split.isEmpty(), entry.seen()));
		return split;
	}

	/** 앞서 쓴 회의록 답변. 범위를 남기기 전의 것은 대화를 읽고 썼거나 회의록을 부탁받은 것으로 가린다(ThreadSummarySource와 같다). */
	private Set<UUID> minutes(List<Msg> found) {
		List<Msg> answers = found.stream().filter(msg -> msg.getAthKind() == AthKind.AGENT).toList();
		Set<UUID> asked = answers.stream().map(Msg::getRplMsgId).filter(Objects::nonNull).collect(Collectors.toSet());
		Map<UUID, Msg> requests = asked.isEmpty() ? Map.of()
				: messages.findAllById(asked).stream().collect(Collectors.toMap(Msg::getId, Function.identity()));
		return answers.stream().filter(answer -> {
			Msg request = answer.getRplMsgId() == null ? null : requests.get(answer.getRplMsgId());
			return AnswerTrace.minutes(json, answer.getPylJson()) != null || request != null && request.getContent().contains("회의록")
					|| Citation.fromSrcJson(json, answer.getSrcJson()).stream().anyMatch(citation -> Citation.CONVERSATION.equals(citation.kind()));
		}).map(Msg::getId).collect(Collectors.toSet());
	}

	/** 고르게 나눈다. 마지막 조각이 한두 개면 모델이 회의록을 옮겨 적는다. 이름표는 다시 읽을 때 길이가 달라질 수 있어 본문만 센다. */
	private static List<List<Shown>> parts(List<Shown> conversation) {
		List<List<Shown>> parts = new ArrayList<>(List.of(new ArrayList<>()));
		int count = Math.max(1, (conversation.size() + PART_MESSAGES - 1) / PART_MESSAGES);
		int most = (conversation.size() + count - 1) / count;
		int used = 0;
		for (Shown each : conversation) {
			List<Shown> part = parts.get(parts.size() - 1);
			int size = each.entry().body().length();
			if (!part.isEmpty() && (part.size() == most || used + size > PART_CHARS)) {
				part = new ArrayList<>();
				parts.add(part);
				used = 0;
			}
			part.add(each);
			used += size;
		}
		return parts;
	}

	/** 이 회의까지 나온 것 가운데 지금 쓰이는, 정한 것과 안 정한 것. */
	private List<Before> before(UUID thread, Meeting meeting) {
		Visible visible = meetings.visible(thread);
		Grade mine = meeting.grade().known();
		Set<UUID> readable = visible.meetings().stream().filter(past -> grades.resolve(past.grade()).effective().compareTo(mine) <= 0).map(Meeting::id)
				.collect(Collectors.toSet());
		List<SavedLine> lines = visible.lines().stream()
				.filter(line -> !line.deleted() && line.kind() != Kind.TODO && !line.at().isAfter(meeting.lastAt())
						&& readable.contains(line.meeting()) && visible.standing().get(line.id()).current())
				.sorted(Comparator.comparing(SavedLine::at)).toList();
		return lines.subList(Math.max(0, lines.size() - BEFORE_LINES), lines.size()).stream()
				.map(line -> new Before(line.id(), null, day(line.at()), line.line())).toList();
	}

	// ------------------------------------------------------------------ 앞 조각과 합치기

	/** 앞 조각의 줄을 다시 이야기했으면 그 자리에서 새 줄로 바꾼다. 그 밖에는 뒤에 더한다. */
	private static List<DraftLine> merged(List<DraftLine> lines, List<Found> found, Map<Long, Instant> times) {
		List<DraftLine> merged = new ArrayList<>(lines);
		int next = lines.stream().mapToInt(line -> Integer.parseInt(line.key().substring(1))).max().orElse(0) + 1;
		Set<String> replaced = new HashSet<>();
		for (Found each : found) {
			Instant at = each.messages().stream().map(times::get).max(Comparator.naturalOrder()).orElseThrow();
			String key = each.before() == null ? null : each.before().key();
			int index = key == null ? -1 : merged.stream().map(DraftLine::key).toList().indexOf(key);
			// 정한 것을 다시 이야기하기만 했으면 정한 것은 그대로 맞다. 두 줄이 같은 줄을 대면 앞의 것만 바꾼다.
			if (index >= 0 && !(merged.get(index).line().kind() == Kind.DECIDED && each.line().kind() == Kind.OPEN) && replaced.add(key)) {
				DraftLine past = merged.get(index);
				Set<Long> messages = new TreeSet<>(past.messages());
				messages.addAll(each.messages());
				merged.set(index, new DraftLine(key, MeetingLines.inherited(each.line(), past.line(), MeetingDraftPrompt.MAX_REJECTED), messages,
						at.isAfter(past.at()) ? at : past.at(), past.before()));
			} else {
				merged.add(new DraftLine("d" + next++, each.line(), each.messages(), at, each.before() == null ? null : each.before().saved()));
			}
		}
		return merged;
	}

	private LocalDate day(Instant at) {
		return LocalDate.ofInstant(at, zone);
	}
}
