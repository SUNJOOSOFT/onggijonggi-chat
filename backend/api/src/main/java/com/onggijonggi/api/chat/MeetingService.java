package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.chat.MeetingLines.Compared;
import com.onggijonggi.api.chat.MeetingLines.DraftLine;
import com.onggijonggi.api.chat.MeetingLines.Kind;
import com.onggijonggi.api.chat.MeetingLines.Link;
import com.onggijonggi.api.chat.MeetingLines.Rejected;
import com.onggijonggi.api.chat.MeetingLines.SavedLine;
import com.onggijonggi.api.chat.MeetingLines.Standing;
import com.onggijonggi.api.chat.MeetingLines.Text;
import com.onggijonggi.api.chat.ThreadConversationReader.Range;
import com.onggijonggi.api.chat.ThreadMemoryService.Choice;
import com.onggijonggi.api.chat.ThreadMemoryService.Save;
import com.onggijonggi.common.chat.domain.AthKind;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgStatus;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.domain.ThrKind;
import com.onggijonggi.common.chat.domain.ThrStatus;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import com.onggijonggi.common.chat.persistence.MsgRepository.ConversationExtent;
import com.onggijonggi.common.document.DocumentGrade;
import com.onggijonggi.common.document.Grade;
import jakarta.validation.constraints.NotNull;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : MeetingService.java
 * Description : 협업방의 회의 기록(thr_mtn, thr_mtn_item, #619). 회의록 답변 하나에 기록 하나를 두고, 초안을 사람이 확인해 남기고, 고치고, 지우고, 정한 줄을 기억으로 보낸다.
 *               방의 지금 참여자만 쓰고, 지우는 것은 남긴 사람과 그 조직의 관리 권한이 있는 사람만 한다.
 *               고객사 → 방 → 회의 기록(id 순) → 회의의 줄(id 순) 순서로 잠근다. 방의 기록을 모두 잠가 남기는 요청을 줄 세우고, 다른 기록이 그사이
 *               바뀌었는지는 잠근 뒤에 다시 읽어 본다. 초안을 만드는 것은 MeetingDrafter이고, 보낸 기억을 저장하고 줄에 적는 것은 ThreadMemoryService다.
 */
@Service
public class MeetingService {

	static final String DRAFTING = "DRAFTING";
	static final String DRAFTED = "DRAFTED";
	static final String FAILED = "FAILED";
	static final String SAVED = "SAVED";
	static final String DELETED = "DELETED";

	private static final int MAX_NAME = 60;
	private static final int MAX_TEXT = 300;
	private static final int MAX_REJECTED = 10;
	/** 초안이 만들 수 있는 가장 많은 줄. 이보다 적으면 초안을 그대로 남기지 못한다. */
	private static final int MAX_LINES = MeetingDrafter.MAX_PARTS * MeetingDraftPrompt.MAX_LINES;

	/** 줄의 글을 비운다. 보낸 기억을 완전 삭제할 때(ThreadMemoryService.purge)도 이렇게 한다. */
	static final String CLEARED = "tpc = null, content = null, rsn = null, opt_json = null, own = null, deleted_at = now()";
	private static final List<String> EXPERTS = Arrays.stream(Agent.values()).map(Agent::key).toList();
	private static final String SELECT = "select t.*, a.pyl_json, s.keycloak_subj as saver, u.keycloak_subj as updater, d.keycloak_subj as deleter"
			+ " from thr_mtn t join msg a on a.id = t.ans_msg_id left join app_user s on s.id = t.user_id"
			+ " left join app_user u on u.id = t.updated_by left join app_user d on d.id = t.deleted_by where t.thr_id = ?";

	private static final Logger log = LoggerFactory.getLogger(MeetingService.class);

	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final ThreadOutputService rooms;
	private final ThreadMemoryService memories;
	private final MsgRepository messages;
	private final DocumentGrades grades;
	private final ObjectMapper json;
	private final ZoneId zone;

	public MeetingService(JdbcTemplate jdbc, PlatformTransactionManager manager, ThreadOutputService rooms, ThreadMemoryService memories,
			MsgRepository messages, DocumentGrades grades, ObjectMapper json,
			@Value("${app.thread.ai.time-zone:Asia/Seoul}") String zone) {
		this.jdbc = jdbc;
		this.transactions = new TransactionTemplate(manager);
		this.rooms = rooms;
		this.memories = memories;
		this.messages = messages;
		this.grades = grades;
		this.json = json;
		this.zone = ZoneId.of(zone);
	}

	/**
	 * 화면이 보낸 줄. 초안의 줄이면 key, 남긴 줄이면 id, 바꿀 줄이면 lineId와 key가 있고, 모두 없으면 직접 쓴 줄이다. 날짜와 종류는 글로 받아
	 * 어긋나면 회의 기록의 오류로 답한다.
	 *
	 * @param linked false면 지난 줄에 잇지 않는다
	 * @param closed 사람이 닫았는가. 없으면 그대로 둔다
	 */
	public record LineRequest(UUID id, UUID lineId, String key, Boolean linked, Boolean closed, String topic, String kind, String text, String reason,
			List<Rejected> rejected, String since, String owner, String due, List<String> agents) { }

	public record SaveRequest(Integer version, Integer basis, List<LineRequest> lines, List<LineRequest> replacements) { }

	/**
	 * @param skipped 너무 길어 담지 못한 앞부분의 메시지 수
	 * @param dropped 쓸 수 있는 줄이 하나도 없는 조각이 있었다
	 */
	record Draft(int done, int total, int skipped, boolean dropped, List<DraftLine> lines) {
		static final Draft EMPTY = new Draft(0, 0, 0, false, List.of());
	}

	/**
	 * 줄을 기억으로 보내는 요청. 비슷한 기억이 있어 고른 뒤에는 replaces, share, keepBoth 가운데 하나만 있다.
	 *
	 * @param requestId 재전송 식별자
	 * @param agents 이 문장을 쓸 전문가. 모든 전문가면 common 하나다
	 * @param replaces 바꿀 기억
	 * @param share 함께 쓸 기억
	 */
	public record SendRequest(@NotNull UUID requestId, String fact, List<String> agents, UUID replaces, UUID share, Boolean keepBoth) { }

	/** @param meeting 보낸 줄(line)이 든 기록. 비슷한 기억이 있어 저장하지 않았으면 null이다 */
	record Sent(MeetingView meeting, UUID line, List<MeetingView.Similar> similar, boolean similarityChecked) { }

	record Meeting(UUID id, UUID answer, String status, SeqSpans spans, int messages, Instant firstAt, Instant lastAt, SeenGrade grade, int version,
			Draft draft, String unread, UUID saverId, String saver, Instant savedAt, String updater, Instant updatedAt, String deleter,
			Instant deletedAt) {

		boolean is(String status) {
			return this.status.equals(status);
		}
	}

	/**
	 * 이 방에서 볼 수 있는, 남긴 회의 기록.
	 *
	 * @param lines 그 기록들의 줄. 이어짐이 지운 줄을 지나가므로 지운 줄도 있다
	 * @param standing 지우지 않은 줄마다 지금 쓰이는지와 앞뒤의 이어짐
	 */
	record Visible(List<Meeting> meetings, List<SavedLine> lines, Map<UUID, Standing> standing) {

		/** 남긴 기록들이 본 대화. */
		SeqSpans covered() {
			return meetings.stream().filter(meeting -> meeting.is(SAVED)).map(Meeting::spans).reduce(SeqSpans.EMPTY, SeqSpans::plus);
		}

		List<SavedLine> of(UUID meeting) {
			return lines.stream().filter(line -> line.meeting().equals(meeting) && !line.deleted()).toList();
		}

		/** 이 방의 기록이 바뀔 때마다 느는 수. 지워도 줄지 않는다. */
		int basis() {
			return meetings.stream().mapToInt(Meeting::version).sum();
		}
	}

	/** 화면에 돌려줄 것을 한 트랜잭션에서 읽은 것. 등급은 트랜잭션 밖에서 푼다. */
	private record Loaded(List<Meeting> meetings, Visible visible, Map<UUID, MeetingView.Memory> memories, boolean savable, boolean active, boolean manager,
			UUID viewer) { }

	// ------------------------------------------------------------------ 초안 시작

	MeetingView start(UUID threadId, UUID answerId, CurrentActor actor) {
		return one(transactions.execute(tx -> {
			Thr room = openRoom(threadId, actor);
			Msg answer = messages.findById(answerId).filter(msg -> msg.getThrId().equals(threadId) && msg.getAthKind() == AthKind.AGENT)
					.orElseThrow(MeetingService::notFound);
			// 끝 프레임은 답변을 저장하기 전에 나간다. 답이 끝나자마자 누르면 아직 저장되는 중이다.
			if (answer.getStatus() == MsgStatus.PENDING) throw ThreadDocumentException.meetingAnswerPending();
			AnswerTrace.Minutes minutes = answer.getStatus() == MsgStatus.COMPLETE ? AnswerTrace.minutes(json, answer.getPylJson()) : null;
			if (minutes == null) throw ThreadDocumentException.meetingNotMinutes();
			insert(threadId, answer, spans(minutes.spans()));
			Meeting meeting = find(threadId, " and t.ans_msg_id = ? and t.status <> 'DELETED'", answerId);
			return load(room, actor, List.of(meeting));
		}));
	}

	private void insert(UUID threadId, Msg answer, SeqSpans spans) {
		UUID asked = answer.getRplMsgId() == null ? new UUID(0, 0) : answer.getRplMsgId();
		List<ConversationExtent> extents = spans.spans().stream().map(span -> messages.findConversationExtent(threadId, span.from(), span.to(), Range.EARLIEST,
				Range.LATEST, asked)).filter(extent -> extent.getTotal() > 0).toList();
		if (extents.isEmpty()) throw ThreadDocumentException.meetingNotMinutes();
		// 부탁한 메시지도 모델에 보이므로 그 첨부까지 센다. 근거로는 댈 수 없어 읽은 구간에서는 뺀다.
		Msg request = messages.findById(asked).orElse(null);
		SeqSpans own = request == null ? SeqSpans.EMPTY : SeqSpans.of(request.getSeq(), request.getSeq());
		List<UUID> files = new ArrayList<>();
		for (SeqSpans.Span span : spans.plus(own).spans()) {
			files.addAll(jdbc.queryForList("select f.id from msg_file f join msg m on m.id = f.msg_id where m.thr_id = ? and m.seq between ? and ?",
					UUID.class, threadId, span.from(), span.to()));
		}
		jdbc.update("""
				insert into thr_mtn(id, thr_id, ans_msg_id, status, seq_json, msg_cnt, frs_at, last_at, grd_json, drf_json)
				values (?, ?, ?, 'DRAFTING', ?::jsonb, ?, ?, ?, ?::jsonb, ?::jsonb) on conflict (ans_msg_id) where status <> 'DELETED' do nothing""",
				UUID.randomUUID(), threadId, answer.getId(),
				json.writeValueAsString(spans.minus(own).spans().stream().map(span -> List.of(span.from(), span.to())).toList()),
				extents.stream().mapToLong(ConversationExtent::getTotal).sum(), utc(extents.stream().map(ConversationExtent::getFirstAt).min(Instant::compareTo).orElseThrow()),
				utc(extents.stream().map(ConversationExtent::getLastAt).max(Instant::compareTo).orElseThrow()),
				SeenGrade.of(json, answer).plus(SeenGrade.unjudged(files)).toJson(json), json.writeValueAsString(Draft.EMPTY));
	}

	MeetingView retry(UUID threadId, UUID id, CurrentActor actor) {
		return one(transactions.execute(tx -> {
			Thr room = openRoom(threadId, actor);
			find(threadId, id);
			if (jdbc.update("update thr_mtn set status = 'DRAFTING', drf_json = ?::jsonb, ver = ver + 1 where id = ? and status = 'FAILED'",
					json.writeValueAsString(Draft.EMPTY), id) == 0) throw ThreadDocumentException.meetingConflict();
			return load(room, actor, List.of(find(threadId, id)));
		}));
	}

	// ------------------------------------------------------------------ 읽기

	MeetingView get(UUID threadId, UUID id, CurrentActor actor) {
		return one(transactions.execute(tx -> {
			Thr room = collabRoom(threadId, actor);
			return load(room, actor, List.of(find(threadId, id)));
		}));
	}

	/** 남긴 기록과 지운 기록을 최근 회의부터. 지난 줄을 바꾸기만 해서 자기 줄이 없는 기록은 뺀다. */
	List<MeetingView> list(UUID threadId, CurrentActor actor) {
		Loaded loaded = transactions.execute(tx -> {
			Thr room = collabRoom(threadId, actor);
			Visible visible = visible(threadId);
			return load(room, actor, visible.meetings().stream().filter(meeting -> meeting.is(DELETED) || !visible.of(meeting.id()).isEmpty())
					.sorted((a, b) -> b.lastAt().compareTo(a.lastAt())).toList(), visible);
		});
		return loaded.meetings().stream().map(meeting -> view(meeting, loaded)).toList();
	}

	/** 답변마다 지우지 않은 기록의 id와 상태. 읽지 못하면 비워 둔다 — 대화 이력까지 막지 않는다. */
	Map<UUID, MsgItem.MeetingRef> byAnswer(Collection<UUID> answers) {
		if (answers.isEmpty()) return Map.of();
		Map<UUID, MsgItem.MeetingRef> found = new HashMap<>();
		try {
			jdbc.query("select ans_msg_id, id, status from thr_mtn where ans_msg_id = any(?) and status <> 'DELETED'",
					rs -> { found.put(rs.getObject("ans_msg_id", UUID.class), new MsgItem.MeetingRef(rs.getObject("id", UUID.class), rs.getString("status"))); },
					(Object) answers.toArray(UUID[]::new));
			return found;
		} catch (DataAccessException error) {
			log.warn("답변의 회의 기록을 읽지 못했다: {}", error.getClass().getSimpleName());
			return Map.of();
		}
	}

	/** 이 방에서 볼 수 있는 회의 기록을 찾는 한 곳. 기록을 먼저 읽는다 — 그사이 줄이 바뀌면 basis가 옛 값이라 남길 때 걸린다. */
	Visible visible(UUID threadId) {
		List<Meeting> meetings = jdbc.query(SELECT + " and t.status in ('SAVED', 'DELETED')", this::meeting, threadId);
		List<SavedLine> lines = jdbc.query("select i.*, c.keycloak_subj as closer from thr_mtn_item i left join app_user c on c.id = i.end_user_id"
				+ " where i.thr_id = ? order by i.item_seq, i.id", this::line, threadId);
		return new Visible(meetings, lines, MeetingLines.standing(lines));
	}

	Meeting find(UUID threadId, UUID id) {
		return find(threadId, " and t.id = ?", id);
	}

	private Meeting find(UUID threadId, String condition, UUID id) {
		return jdbc.query(SELECT + condition, this::meeting, threadId, id).stream().findFirst().orElseThrow(MeetingService::notFound);
	}

	private Loaded load(Thr room, CurrentActor actor, List<Meeting> meetings) {
		return load(room, actor, meetings, visible(room.getId()));
	}

	private Loaded load(Thr room, CurrentActor actor, List<Meeting> meetings, Visible visible) {
		boolean savable = memories.savable(room.getWorkspaceNodeId());
		boolean active = room.getStatus() == ThrStatus.ACTIVE;
		return new Loaded(meetings, visible, memories.sentFrom(visible.standing().keySet(), actor, savable && active), savable, active,
				memories.manages(actor, room.getWorkspaceNodeId()), actor.userId());
	}

	private MeetingView one(Loaded loaded) {
		return view(loaded.meetings().get(0), loaded);
	}

	private MeetingView view(Meeting meeting, Loaded loaded) {
		Visible visible = loaded.visible();
		SeenGrade seen = grades.resolve(meeting.grade());
		String grade = !seen.waiting() || seen.known() == Grade.SECRET ? seen.effective().name() : DocumentGrade.PENDING;
		List<MeetingView.Draft> draft = !meeting.is(DRAFTED) ? List.of()
				: MeetingLines.compare(meeting.draft().lines(), visible.lines(), visible.covered(), meeting.lastAt()).stream()
						.map(line -> draftLine(line, loaded.memories())).toList();
		return new MeetingView(meeting.id(), meeting.answer(), meeting.status(), meeting.version(), visible.basis(),
				meeting.is(DRAFTING) ? new MeetingView.Progress(meeting.draft().done(), meeting.draft().total()) : null,
				meeting.is(DRAFTED) ? meeting.draft().skipped() : 0,
				new MeetingView.Range(meeting.firstAt(), meeting.lastAt(), meeting.messages(), meeting.unread()), grade, loaded.savable(),
				meeting.saver(), meeting.savedAt(), meeting.updater(), meeting.updatedAt(), meeting.deleter(), meeting.deletedAt(),
				loaded.active() && meeting.is(SAVED) && (loaded.manager() || loaded.viewer().equals(meeting.saverId())), draft,
				meeting.is(SAVED) ? visible.of(meeting.id()).stream().map(line -> savedLine(line, visible.standing().get(line.id()),
						loaded.memories().get(line.id()))).toList() : List.of());
	}

	private MeetingView.Draft draftLine(Compared line, Map<UUID, MeetingView.Memory> memories) {
		Link previous = line.previous();
		return new MeetingView.Draft(line.draft().key(), line.draft().line(), line.saved() == null ? "NEW" : "SAME", line.changed(),
				ref(line.saved(), memories), previous == null ? null : new MeetingView.Previous(ref(previous.line(), memories), previous.relation(),
						previous.overlap()), ref(line.near(), memories));
	}

	private MeetingView.Ref ref(SavedLine line, Map<UUID, MeetingView.Memory> memories) {
		return line == null ? null : new MeetingView.Ref(line.id(), line.meeting(), day(line.at()), line.line(), memories.get(line.id()));
	}

	private MeetingView.Line savedLine(SavedLine line, Standing standing, MeetingView.Memory memory) {
		Link previous = standing.previous();
		Link later = standing.later();
		return new MeetingView.Line(line.id(), line.line(), day(line.at()), line.messages().isEmpty(), standing.current(),
				previous == null ? null : new MeetingView.Before(previous.line().id(), day(previous.line().at()), previous.line().line().topic(),
						previous.line().kind(), previous.relation(), previous.overlap()),
				later == null ? null : new MeetingView.After(later.line().id(), day(later.line().at()), later.relation(), later.overlap()),
				line.closedAt() == null ? null : new MeetingView.Closed(line.closer(), line.closedAt()), memory);
	}

	// ------------------------------------------------------------------ 남기고 고치기

	MeetingView save(UUID threadId, UUID id, CurrentActor actor, SaveRequest request) {
		if (request.version() == null) throw ThreadDocumentException.meetingLineInvalid();
		List<Written> lines = written(request.lines());
		List<Written> replacements = written(request.replacements());
		if (lines.isEmpty() && replacements.isEmpty()) throw ThreadDocumentException.meetingLineInvalid();
		return one(transactions.execute(tx -> {
			Thr room = openRoom(threadId, actor);
			find(threadId, id);
			jdbc.queryForList("select id from thr_mtn where thr_id = ? and status <> 'DELETED' order by id for update", UUID.class, threadId);
			// 기다리는 사이 바뀐 것을 보려고, 잠근 뒤에 새 문장으로 읽는다.
			Meeting meeting = find(threadId, id);
			if (meeting.version() != request.version() || meeting.is(DRAFTING) || meeting.is(DELETED)) throw ThreadDocumentException.meetingConflict();
			if (meeting.is(SAVED)) edit(meeting, threadId, actor, lines, replacements);
			else keep(meeting, threadId, actor, request.basis(), lines, replacements);
			return load(room, actor, List.of(find(threadId, id)));
		}));
	}

	/** 초안을 기록으로 남긴다. */
	private void keep(Meeting meeting, UUID threadId, CurrentActor actor, Integer basis, List<Written> lines, List<Written> replacements) {
		if (basis == null || lines.stream().anyMatch(line -> line.id() != null || line.lineId() != null)) throw ThreadDocumentException.meetingLineInvalid();
		lockLines(threadId, replacements);
		Visible visible = visible(threadId);
		if (visible.basis() != basis) throw ThreadDocumentException.meetingConflict();
		Map<String, Compared> draft = (meeting.is(DRAFTED) ? MeetingLines.compare(meeting.draft().lines(), visible.lines(), visible.covered(), meeting.lastAt())
				: List.<Compared>of()).stream().collect(Collectors.toMap(line -> line.draft().key(), Function.identity()));
		Set<String> used = new HashSet<>();

		int seq = 0;
		for (Written line : lines) {
			if (line.key() == null) {
				insert(threadId, meeting, seq++, line.text(), Set.of(), meeting.lastAt(), null);
				continue;
			}
			Compared from = draft.get(line.key());
			if (from == null || from.saved() != null || !used.add(line.key())) throw ThreadDocumentException.meetingLineInvalid();
			insert(threadId, meeting, seq++, line.text(), from.draft().messages(), from.draft().at(),
					from.previous() == null || !line.linked() ? null : from.previous().line().id());
		}
		Set<UUID> changed = new HashSet<>();
		for (Written line : replacements) {
			Compared from = line.key() == null ? null : draft.get(line.key());
			if (from == null || from.saved() == null || !from.saved().id().equals(line.lineId()) || !used.add(line.key()))
				throw ThreadDocumentException.meetingLineInvalid();
			update(line.lineId(), line.text());
			jdbc.update("update thr_mtn_item set msg_seq = ?, last_at = ? where id = ?", numbers(from.draft().messages()),
					utc(from.draft().at()), line.lineId());
			changed.add(from.saved().meeting());
		}
		visible.meetings().stream().filter(each -> changed.contains(each.id())).forEach(each -> jdbc.update(
				"update thr_mtn set ver = ver + 1, updated_by = ?, updated_at = now(), grd_json = ?::jsonb where id = ?", actor.userId(),
				each.grade().plus(meeting.grade()).toJson(json), each.id()));
		jdbc.update("update thr_mtn set status = 'SAVED', drf_json = null, ver = ver + 1, user_id = ?, completed_at = now() where id = ?",
				actor.userId(), meeting.id());
	}

	/** 남긴 기록을 고친다. 보낸 것이 전부라 빠진 줄은 글을 지운다. */
	private void edit(Meeting meeting, UUID threadId, CurrentActor actor, List<Written> lines, List<Written> replacements) {
		if (!replacements.isEmpty() || lines.stream().anyMatch(line -> line.key() != null || line.lineId() != null))
			throw ThreadDocumentException.meetingLineInvalid();
		Set<UUID> left = new HashSet<>(jdbc.queryForList("select id from thr_mtn_item where mtn_id = ? and deleted_at is null order by id for update",
				UUID.class, meeting.id()));
		int seq = 0;
		for (Written line : lines) {
			if (line.id() == null) {
				insert(threadId, meeting, seq++, line.text(), Set.of(), meeting.lastAt(), null);
				continue;
			}
			// 다른 사람이 그사이 뺀 줄이다. 같은 줄을 두 번 보낸 것도 여기서 걸린다.
			if (!left.remove(line.id())) throw ThreadDocumentException.meetingConflict();
			update(line.id(), line.text());
			jdbc.update("update thr_mtn_item set item_seq = ? where id = ?", seq++, line.id());
			if (!line.linked()) jdbc.update("update thr_mtn_item set prv_id = null where id = ?", line.id());
			if (Boolean.TRUE.equals(line.closed()))
				jdbc.update("update thr_mtn_item set end_user_id = ?, end_at = now() where id = ? and end_at is null", actor.userId(), line.id());
			if (Boolean.FALSE.equals(line.closed())) jdbc.update("update thr_mtn_item set end_user_id = null, end_at = null where id = ?", line.id());
		}
		jdbc.update("update thr_mtn_item set " + CLEARED + " where id = any(?)", (Object) left.toArray(UUID[]::new));
		jdbc.update("update thr_mtn set ver = ver + 1, updated_by = ?, updated_at = now() where id = ?", actor.userId(), meeting.id());
	}

	/** 완전 삭제가 그사이 지운 줄에 글을 다시 쓰지 않게, 읽기 전에 잠근다. */
	private void lockLines(UUID threadId, List<Written> replacements) {
		List<UUID> ids = replacements.stream().map(Written::lineId).toList();
		if (ids.contains(null) || new HashSet<>(ids).size() < ids.size()) throw ThreadDocumentException.meetingLineInvalid();
		if (jdbc.queryForList("select id from thr_mtn_item where thr_id = ? and id = any(?) and deleted_at is null order by id for update", UUID.class,
				threadId, ids.toArray(UUID[]::new)).size() < ids.size()) throw ThreadDocumentException.meetingConflict();
	}

	private void insert(UUID threadId, Meeting meeting, int seq, Text line, Set<Long> messages, Instant at, UUID previous) {
		jdbc.update("""
				insert into thr_mtn_item(id, thr_id, mtn_id, item_seq, tpc, kind, content, rsn, opt_json, vld_from, own, due, agn, msg_seq, last_at, prv_id)
				values (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?)""",
				UUID.randomUUID(), threadId, meeting.id(), seq, line.topic(), line.kind().name(), line.text(), line.reason(), rejected(line), line.since(),
				line.owner(), line.due(), line.agents().toArray(String[]::new), numbers(messages), utc(at),
				line.kind() == Kind.TODO ? null : previous);
	}

	private void update(UUID id, Text line) {
		jdbc.update("""
				update thr_mtn_item set tpc = ?, kind = ?, content = ?, rsn = ?, opt_json = ?::jsonb, vld_from = ?, own = ?, due = ?, agn = ?,
					prv_id = case when ? then null else prv_id end where id = ?""",
				line.topic(), line.kind().name(), line.text(), line.reason(), rejected(line), line.since(), line.owner(), line.due(),
				line.agents().toArray(String[]::new), line.kind() == Kind.TODO, id);
	}

	private static Long[] numbers(Set<Long> messages) {
		return messages.stream().sorted().toArray(Long[]::new);
	}

	private String rejected(Text line) {
		return line.rejected().isEmpty() ? null : json.writeValueAsString(line.rejected());
	}

	/** 글은 지우고 누가 언제 남기고 지웠는지만 남긴다. */
	void delete(UUID threadId, UUID id, CurrentActor actor, int version) {
		transactions.executeWithoutResult(tx -> {
			Thr room = openRoom(threadId, actor);
			find(threadId, id);
			jdbc.queryForList("select id from thr_mtn where id = ? for update", UUID.class, id);
			Meeting meeting = find(threadId, id);
			if (!meeting.is(SAVED)) throw ThreadDocumentException.meetingConflict();
			if (!actor.userId().equals(meeting.saverId()) && !memories.manages(actor, room.getWorkspaceNodeId()))
				throw new ResponseStatusException(HttpStatus.FORBIDDEN);
			if (meeting.version() != version) throw ThreadDocumentException.meetingConflict();
			jdbc.queryForList("select id from thr_mtn_item where mtn_id = ? and deleted_at is null order by id for update", UUID.class, id);
			jdbc.update("update thr_mtn_item set " + CLEARED + " where mtn_id = ? and deleted_at is null", id);
			jdbc.update("update thr_mtn set status = 'DELETED', ver = ver + 1, deleted_by = ?, deleted_at = now() where id = ?", actor.userId(), id);
		});
	}

	// ------------------------------------------------------------------ 기억으로 보내기

	/**
	 * 정한 줄 하나를 사람이 다듬은 문장으로 기억에 남긴다. 말로 저장할 때와 같은 규칙으로 확정하거나 승인을 기다린다. 전문가는 대신 정하지 않는다. 줄이 그사이
	 * 바뀌었는지는 저장하는 트랜잭션에서 다시 본다(ThreadMemoryService).
	 */
	Sent send(UUID threadId, UUID id, UUID lineId, CurrentActor actor, SendRequest request) {
		boolean keep = Boolean.TRUE.equals(request.keepBoth());
		if (Stream.of(request.replaces() != null, request.share() != null, keep).filter(chosen -> chosen).count() > 1 || request.agents() == null
				|| request.agents().isEmpty() || !request.agents().equals(List.of(ThreadMemoryService.COMMON)) && !EXPERTS.containsAll(request.agents()))
			throw ThreadDocumentException.meetingLineInvalid();
		Choice choice = keep ? Choice.KEEP : request.replaces() != null ? Choice.REPLACE : request.share() != null ? Choice.SHARE : null;
		UUID target = request.share() == null ? request.replaces() : request.share();
		List<String> marks = ThreadMemoryService.marks(new HashSet<>(request.agents()));
		Save command = transactions.execute(tx -> {
			Thr room = openRoom(threadId, actor);
			Meeting meeting = find(threadId, id);
			SavedLine line = visible(threadId).lines().stream().filter(each -> each.id().equals(lineId) && each.meeting().equals(id)).findFirst()
					.orElseThrow(MeetingService::notFound);
			if (line.deleted()) throw ThreadDocumentException.meetingConflict();
			if (line.kind() != Kind.DECIDED) throw ThreadDocumentException.meetingLineInvalid();
			if (!memories.savable(room.getWorkspaceNodeId())) throw ThreadDocumentException.memoryNodeNotAttachable();
			return new Save(threadId, actor, request.requestId(), origin(threadId, meeting, line), meeting.answer(), null, marks, request.fact(),
					line.line().since(), target == null ? null : target.toString(), keep, asked -> true, () -> false, meeting.grade(), lineId);
		});
		ThreadMemoryService.Outcome outcome = memories.send(command, choice);
		if (!outcome.similar().isEmpty()) return new Sent(null, null, outcome.similar().stream().map(memory -> new MeetingView.Similar(memory.id(), memory.fact(),
				memory.savedOn(), memory.startsOn(), memory.agents(), ThreadMemoryService.together(memory.agents(), marks), memory.waiting())).toList(),
				outcome.similarityChecked());
		return new Sent(get(threadId, id, actor), lineId, List.of(), outcome.similarityChecked());
	}

	/** 승인하는 사람에게 앞뒤를 보일 메시지. 정한 자리일 가능성이 큰 마지막 근거이고, 직접 쓴 줄이면 회의록을 부탁한 메시지다. */
	private UUID origin(UUID threadId, Meeting meeting, SavedLine line) {
		UUID asked = messages.findById(meeting.answer()).map(Msg::getRplMsgId).orElse(null);
		return jdbc.queryForList("select id from msg where thr_id = ? and seq = ?", UUID.class, threadId,
				line.messages().stream().max(Long::compare).orElse(null)).stream().findFirst().orElse(asked == null ? meeting.answer() : asked);
	}

	// ------------------------------------------------------------------ 보낸 글 검사

	/** 화면이 보낸 줄을 다듬은 것. */
	private record Written(UUID id, UUID lineId, String key, boolean linked, Boolean closed, Text text) { }

	private static List<Written> written(List<LineRequest> lines) {
		if (lines == null) return List.of();
		if (lines.size() > MAX_LINES || lines.stream().anyMatch(Objects::isNull)) throw ThreadDocumentException.meetingLineInvalid();
		return lines.stream().map(line -> new Written(line.id(), line.lineId(), line.key(), !Boolean.FALSE.equals(line.linked()), line.closed(), text(line)))
				.toList();
	}

	private static Text text(LineRequest line) {
		Kind kind = Arrays.stream(Kind.values()).filter(each -> each.name().equals(line.kind())).findFirst()
				.orElseThrow(ThreadDocumentException::meetingLineInvalid);
		List<Rejected> rejected = line.rejected() == null ? List.of() : line.rejected();
		// 고르지 않은 채로 남기면 "맡을 전문가 없음"과 가를 수 없다.
		if (rejected.size() > MAX_REJECTED || rejected.stream().anyMatch(Objects::isNull) || line.agents() == null || !EXPERTS.containsAll(line.agents()))
			throw ThreadDocumentException.meetingLineInvalid();
		LocalDate since = date(line.since());
		LocalDate due = date(line.due());
		String owner = text(line.owner(), MAX_NAME, false);
		return new Text(text(line.topic(), MAX_NAME, true), kind, text(line.text(), MAX_TEXT, true), text(line.reason(), MAX_TEXT, false),
				rejected.stream().map(each -> new Rejected(text(each.text(), MAX_TEXT, true), text(each.reason(), MAX_TEXT, false))).toList(),
				kind == Kind.DECIDED ? since : null, kind == Kind.TODO ? owner : null, kind == Kind.TODO ? due : null,
				EXPERTS.stream().filter(line.agents()::contains).toList());
	}

	private static String text(String written, int max, boolean required) {
		String text = ThreadMemoryService.collapse(written);
		if (text.isEmpty() && !required) return null;
		if (text.isEmpty() || text.codePointCount(0, text.length()) > max || text.chars().anyMatch(Character::isISOControl))
			throw ThreadDocumentException.meetingLineInvalid();
		return text;
	}

	private static LocalDate date(String written) {
		if (written == null || written.isBlank()) return null;
		try {
			if (written.length() == 10) return LocalDate.parse(written);
		} catch (DateTimeException notDate) {
			// 아래에서 거절한다.
		}
		throw ThreadDocumentException.meetingLineInvalid();
	}

	// ------------------------------------------------------------------ 공통

	private Thr collabRoom(UUID threadId, CurrentActor actor) {
		Thr room = rooms.access(threadId, actor);
		if (room.getKind() != ThrKind.COLLAB) throw notFound();
		return room;
	}

	private Thr openRoom(UUID threadId, CurrentActor actor) {
		Thr room = collabRoom(threadId, actor);
		if (room.getStatus() != ThrStatus.ACTIVE) throw ThreadDocumentException.meetingRoomClosed();
		return room;
	}

	private Meeting meeting(ResultSet rs, int row) throws SQLException {
		AnswerTrace.Minutes minutes = AnswerTrace.minutes(json, rs.getString("pyl_json"));
		String draft = rs.getString("drf_json");
		return new Meeting(rs.getObject("id", UUID.class), rs.getObject("ans_msg_id", UUID.class), rs.getString("status"),
				spans(json.readValue(rs.getString("seq_json"), new TypeReference<List<List<Long>>>() { })), rs.getInt("msg_cnt"), instant(rs, "frs_at"),
				instant(rs, "last_at"), SeenGrade.fromJson(json, rs.getString("grd_json")), rs.getInt("ver"),
				draft == null ? null : json.readValue(draft, Draft.class), minutes == null ? null : minutes.unread(), rs.getObject("user_id", UUID.class),
				rs.getString("saver"), instant(rs, "completed_at"), rs.getString("updater"), instant(rs, "updated_at"), rs.getString("deleter"),
				instant(rs, "deleted_at"));
	}

	private SavedLine line(ResultSet rs, int row) throws SQLException {
		String rejected = rs.getString("opt_json");
		Text line = new Text(rs.getString("tpc"), Kind.valueOf(rs.getString("kind")), rs.getString("content"), rs.getString("rsn"),
				rejected == null ? List.of() : json.readValue(rejected, new TypeReference<List<Rejected>>() { }), rs.getObject("vld_from", LocalDate.class),
				rs.getString("own"), rs.getObject("due", LocalDate.class), List.of((String[]) rs.getArray("agn").getArray()));
		return new SavedLine(rs.getObject("id", UUID.class), rs.getObject("mtn_id", UUID.class), line,
				new TreeSet<>(List.of((Long[]) rs.getArray("msg_seq").getArray())), instant(rs, "last_at"), rs.getObject("prv_id", UUID.class),
				rs.getString("closer"), instant(rs, "end_at"), rs.getObject("deleted_at") != null);
	}

	private static SeqSpans spans(List<List<Long>> saved) {
		return saved.stream().map(span -> SeqSpans.of(span.get(0), span.get(1))).reduce(SeqSpans.EMPTY, SeqSpans::plus);
	}

	private LocalDate day(Instant at) {
		return LocalDate.ofInstant(at, zone);
	}

	private static Instant instant(ResultSet rs, String column) throws SQLException {
		OffsetDateTime at = rs.getObject(column, OffsetDateTime.class);
		return at == null ? null : at.toInstant();
	}

	private static OffsetDateTime utc(Instant at) {
		return at.atOffset(ZoneOffset.UTC);
	}

	private static ResponseStatusException notFound() {
		return new ResponseStatusException(HttpStatus.NOT_FOUND);
	}
}
