package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.authz.DirectManageAuthorizer;
import com.onggijonggi.api.chat.KnowledgeAuditView.Revert;
import com.onggijonggi.api.rag.MemorySearcher;
import com.onggijonggi.api.rag.RagUnavailableException;
import com.onggijonggi.common.authz.WorkspaceNodeRepository;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.domain.ThrKind;
import com.onggijonggi.common.chat.domain.ThrStatus;
import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.knowledge.KnowledgeActor;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import com.onggijonggi.common.knowledge.KnowledgeChange;
import com.onggijonggi.common.knowledge.KnowledgeChangeReplayedException;
import com.onggijonggi.common.knowledge.KnowledgeRequest;
import com.onggijonggi.common.knowledge.KnowledgeRequestConflictException;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : ThreadMemoryService.java
 * Description : 협업방에서 남긴 기억(knw_mem, #541)의 저장·확정·반려·취소·고치기·옮기기·삭제·만료와 이의 요청(#542), 전문가 바꾸기(#617), 답변에 쓸
 *               기억 고르기. 기억의 상태는 여기서만 바꾼다. 정본은 DB이고 색인은 ETL이 따라간다.
 *               바꾸는 길은 모두 고객사 → (방) → 노드 → 기억 → 이의 요청 → 회의의 줄(#619) → 변경 기록 순서로 잠근다. 노드 행이 같은 노드의 저장·대체·취소를 줄 세운다.
 *               기억의 등급(#545)은 저장할 때 한 번 정하고 뒤에 바꾸지 않는다. 고친 기억은 옛 기억의 등급을 잇는다.
 *               변경 기록과 서버 로그에 문장과 이유를 남기지 않는다. 기록에는 salt를 섞은 해시만 남는다.
 *               관리 화면의 조회는 KnowledgeMemoryService다.
 */
@Service
public class ThreadMemoryService implements KnowledgeReverter {

	private static final Logger log = LoggerFactory.getLogger(ThreadMemoryService.class);
	private static final SecureRandom RANDOM = new SecureRandom();

	static final int MAX_FACT_CHARS = 300;
	static final String COMMON = "common";
	private static final int CANDIDATE_DAYS = 30;
	/** 확정한 기억이 색인에 들어갈 때까지 기다려 주는 시간. ETL은 30초마다 넣는다. */
	static final Duration INDEX_LAG = Duration.ofMinutes(2);
	/** 대체할지 물은 뒤 이 시간이 지나면 다시 묻는다. */
	private static final Duration ANSWER_WITHIN = Duration.ofDays(1);
	/** 기억을 찾는 데 쓰는 질문의 길이. 뒤는 버린다. */
	private static final int MAX_QUESTION_CHARS = 1000;
	/** 한 주기에 만료시키는 수. */
	private static final int EXPIRY_BATCH = 500;

	static final String LIVE = "(m.status = 'CONFIRMED' and (m.vld_unt is null or m.vld_unt > now()))";
	/** 이전 기억(p)이 LIVE인가. */
	static final String PREVIOUS_LIVE = LIVE.replace("m.", "p.");
	/** 끝난 기억이지만 유효 종료가 앞날이라, 뒤를 이은 것이 시작하기 전에는 아직 쓰는 것. */
	private static final String KEPT = "m.status = 'REPLACED' and m.fact is not null and m.vld_unt > greatest(now(), m.vld_from)";
	/** 대체한 기억으로 치는 상태. */
	private static final String SUCCEEDS = "status in ('CONFIRMED', 'REPLACED')";
	/** 뒤를 이은 기억이 이미 시작했는가. 되돌려 끝난 것은 세지 않는다. */
	private static final String STARTED = "vld_from <= now() and (vld_unt is null or vld_unt >= vld_from)";
	/**
	 * 답변에 쓰는 범위. 앞날부터 바뀌는 대체면 그날까지는 이전 기억이 맞으므로, 끝난 기억이라도 유효 종료 전이면 함께 쓴다. 이전 기억을 대체한 것이 다시
	 * 더 이른 날짜로 대체됐으면 유효 종료가 남아 있어도 이미 낡은 값이다. 그래서 뒤를 이은 기억 가운데 시작한 것이 있는지도 본다. 시작하기 전에
	 * 대체된 기억(유효 종료 = 시작)은 쓰일 날이 없다. 되돌려 끝난 기억(#546)은 유효 종료가 시작보다 앞서고(replace), 뒤를 이은 것으로 세지
	 * 않는다. 저장·취소·노드 끄기는 LIVE만 본다.
	 */
	static final String USABLE = """
			(%s or (%s and not exists (
				with recursive successor as (
					select id, vld_from, vld_unt from knw_mem where prv_id = m.id and %s
					union all
					select s.id, s.vld_from, s.vld_unt from knw_mem s join successor p on s.prv_id = p.id where s.%s
				) select 1 from successor where %s)))""".formatted(LIVE, KEPT, SUCCEEDS, SUCCEEDS, STARTED);
	static final String WAITING = "(m.status = 'CANDIDATE' and m.exp_at > now())";
	/**
	 * 승인된 함께 쓰기(#617). 이전 기억을 대체하지 않고 그 기억에 전문가를 더한 뒤 시작한 적 없이 끝낸 행이다(confirm). 완전 삭제하면 문장이 없고, 대체를
	 * 되돌려 끝난 기억도 끝난 모양이 같아 승인 기록으로 가린다.
	 */
	static final String SHARED = "(m.status = 'REPLACED' and m.vld_unt < m.vld_from and exists (select 1 from knw_adt a where a.tnn_id = m.tnn_id"
			+ " and a.trg_kind = 'MEMORY' and a.trg_id = m.id and a.evt_kind = 'CONFIRMED' and a.aft_json ->> 'sharedWith' is not null))";
	/**
	 * 다른 전문가의 기억을 함께 쓰게 해 달라는 요청(#617). 승인된 적이 없으면 이전 기억과 문장이 같고 시작일을 바꾸지 않는 것으로 가린다. 함께 쓰기의 시작일은
	 * 늘 이전 기억의 것이거나 요청한 때다(share). 문장이 같아도 시작일이 다르면 그것을 고치려는 대체다.
	 */
	static final String SHARE = "(" + SHARED + " or m.apv_at is null and exists (select 1 from knw_mem o where o.id = m.prv_id and o.fact = m.fact"
			+ " and m.vld_from = greatest(m.created_at, o.vld_from)))";
	/** 함께 쓰기로 한 기억이 지금도 쓰이고, 더한 전문가도 그대로 쓰는가. */
	private static final String SHARING = "exists (select 1 from knw_mem o where o.id = m.prv_id and " + LIVE.replace("m.", "o.")
			+ " and (o.agn @> m.agn or '" + COMMON + "' = any(o.agn)))";
	/** 이 표시의 전문가가 모두 쓰는가. 자바의 uses와 같다. */
	private static final String USED_BY = "(m.agn @> ?::text[] or '" + COMMON + "' = any(m.agn))";
	/** 회의 기록에서 보낸 기억(#619). 고치거나 옮겨도 만든 기록은 그대로라 그것으로 가린다. 관리자가 고쳐 새로 만든 기억은 아니다. */
	private static final String FROM_MEETING = "exists (select 1 from knw_adt a where a.tnn_id = m.tnn_id and a.trg_kind = 'MEMORY' and a.trg_id = m.id"
			+ " and a.evt_kind = 'CREATED' and a.aft_json ->> 'meeting' is not null)";
	/** 회의의 줄 i에서 보내며 만든 기억이나 요청의 기록. */
	private static final String MADE_BY_LINE = "a.tnn_id = i.tnn_id and a.trg_kind = 'MEMORY' and a.evt_kind = 'CREATED' and a.aft_json ->> 'lineId' = i.id::text";
	private static final String SELECT = "select m.*, " + LIVE + " as live, " + WAITING + " as waiting from knw_mem m where ";

	/** 방의 노드에서 ROOT까지에 붙은 기억. 상태는 가리지 않는다. 읽을 칸을 채워 쓰고 뒤에 조건을 잇는다. */
	private static final String IN_ROOM = "select %s from thr h join wrk_node room on room.id = h.wrk_node_id join wrk_node n on n.id = any(room.path)"
			+ " join knw_mem m on m.wrk_node_id = n.id and m.tnn_id = h.tnn_id where h.id = ?";
	/** 방 기억 목록에 보일 내 요청의 수. 최근 것부터다. */
	private static final int REQUESTS = 50;

	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final KnowledgeAuditWriter audits;
	private final ThreadOutputService rooms;
	private final WorkspaceNodeRepository nodes;
	private final DirectManageAuthorizer managers;
	private final MemorySearcher searcher;
	private final DocumentGrades grades;
	private final ObjectMapper json;
	private final ZoneId zone;
	private final Scheduler searches;
	private final Duration recallTimeout;
	/** 방마다 마지막으로 물은 것. expire()가 오래된 것을 치운다. */
	private final Map<UUID, Question> questions = new ConcurrentHashMap<>();

	public ThreadMemoryService(JdbcTemplate jdbc, PlatformTransactionManager manager, KnowledgeAuditWriter audits, ThreadOutputService rooms,
			WorkspaceNodeRepository nodes, DirectManageAuthorizer managers, MemorySearcher searcher, DocumentGrades grades, ObjectMapper json,
			@Qualifier("ragSearchScheduler") Scheduler searches, @Value("${app.memory.recall.timeout:1s}") Duration recallTimeout,
			@Value("${app.thread.ai.time-zone:Asia/Seoul}") String zone) {
		this.jdbc = jdbc;
		this.transactions = new TransactionTemplate(manager);
		this.audits = audits;
		this.rooms = rooms;
		this.nodes = nodes;
		this.managers = managers;
		this.searcher = searcher;
		this.grades = grades;
		this.json = json;
		this.zone = ZoneId.of(zone);
		this.searches = searches;
		this.recallTimeout = recallTimeout;
	}

	/**
	 * 저장 요청 하나.
	 * @param key 같은 문장을 다시 저장해도 하나만 남게 하는 요청 키
	 * @param originMsg 기억해 달라고 한 사람의 메시지
	 * @param called 부른 전문가. {@code @AI}로 불렀거나 회의 기록에서 보내면 null이다
	 * @param marks 이 문장을 쓸 전문가 표시. 공통이면 common 하나다
	 * @param validFrom 사용자가 말한 적용 시작일. 없으면 null
	 * @param replaces 사용자가 대체하라고 한 기억의 id나 문장. 없으면 null
	 * @param keepBoth 비슷한 기억이 있어도 따로 남기라고 했는가
	 * @param ended 턴이 끝났는가. 비슷한 기억을 찾는 데 오래 걸릴 수 있어, 저장하기 직전에 한 번 더 본다
	 * @param seen 저장을 부른 순간까지 그 답변이 본 것의 등급. 기억이 이것을 물려받는다(#545)
	 * @param line 기억으로 보내는 회의 기록의 줄(#619). 그러면 validFrom과 seen은 그 줄과 기록의 것이다. 말로 저장하면 null이다
	 */
	record Save(UUID thread, CurrentActor actor, UUID key, UUID originMsg, UUID answerMsg, Agent called, List<String> marks, String fact,
			LocalDate validFrom, String replaces, boolean keepBoth, Predicate<UUID> asked, BooleanSupplier ended, SeenGrade seen, UUID line) {

		/** 부른 전문가가 볼 수 있는 표시. 부른 전문가가 없으면 저장할 전문가다. 대체할 기억은 이 안에서만 찾는다. */
		String[] visibleMarks() {
			return Stream.concat(called == null ? marks.stream() : Stream.of(called.key()), Stream.of(COMMON)).distinct().toArray(String[]::new);
		}
	}

	/**
	 * 이미 있는 비슷한 기억. waiting이면 아직 승인을 기다리는 후보라 대체할 수 없다. grade가 null이면 등급이 생기기 전에 저장한 것이다. hidden이면 부른
	 * 전문가가 쓰지 않는 기억이라 문장과 id를 모델에 주지 않는다(#617). startsOn은 아직 시작하지 않은 기억의 시작일이고, 이미 시작했으면 null이다.
	 */
	record Similar(UUID id, String fact, LocalDate savedOn, LocalDate startsOn, boolean waiting, Grade grade, List<String> agents, boolean hidden) {
	}

	/** 비슷한 기억이 있을 때 사람이 고르는 것(#617). 있던 기억을 함께 쓴다, 두 전문가 모두 새 문장으로 바꾼다, 따로 남긴다. */
	public enum Choice {
		SHARE, REPLACE, KEEP
	}

	/** saved가 null이면 저장하지 않았고 similar에 이유가 있다. 둘 다 없으면 있던 기억을 바로 함께 쓰게 됐다(send). similarityChecked가 false면 비슷한 기억을 확인하지 못하고 저장했다. */
	record Outcome(MemoryView saved, List<Similar> similar, boolean similarityChecked) {
	}

	/** 저장할 수 없는 이유. 문구는 모델이 사용자에게 옮길 글이다. */
	static final class Refused extends RuntimeException {
		Refused(String message) {
			super(message);
		}
	}

	private record Memory(UUID id, UUID tenant, UUID node, List<String> agents, String fact, String salt, String status, UUID thread, UUID user,
			Instant createdAt, Instant validFrom, UUID previous, boolean edited, Grade grade, boolean live, boolean waiting) {

		String hash() {
			return hashOf(salt, fact);
		}

		/** 등급이 생기기 전에 저장했으면 기밀로 다룬다. */
		Grade treatedAs() {
			return grade == null ? Grade.SECRET : grade;
		}
	}

	/** 노드를 잠그는 사이 기억이 다른 노드로 옮겨졌다. 처음부터 다시 하면 새 노드를 잠근다. */
	private static final class NodeChanged extends RuntimeException {
	}

	private record Question(Map<UUID, String> memories, Instant at) {
	}

	private record Node(UUID id, String name, boolean common, boolean attachable) {
	}

	/** nearby는 뜻이 비슷한 기억의 id다. 찾지 못했으면 checked가 false다. */
	private record Nearby(List<UUID> ids, boolean checked) {
	}

	/** 이 방의 앞 답변이 대체할지 물은 기억(id → 문장). 바로 다음에 저장을 부르는 답변만 쓰므로 읽으면 지운다. 없으면 빈 Map이다. */
	Map<UUID, String> takeAsked(UUID thread) {
		Question question = questions.remove(thread);
		return question == null || question.at().isBefore(Instant.now().minus(ANSWER_WITHIN)) ? Map.of() : question.memories();
	}

	/** 이 방의 앞 답변이 대체할지 물었고 아직 답을 받지 않았는가. 지우지 않고 보기만 한다. */
	boolean asked(UUID thread) {
		Question question = questions.get(thread);
		return question != null && !question.memories().isEmpty() && !question.at().isBefore(Instant.now().minus(ANSWER_WITHIN));
	}

	/** 비슷한 기억을 보이고 물었다고 적는다. 서버가 다시 뜨면 잊고, 그러면 한 번 더 묻는다. */
	void ask(UUID thread, Map<UUID, String> memories) {
		questions.put(thread, new Question(Map.copyOf(memories), Instant.now()));
	}

	/** 기억을 저장하고 찾을 수 있는 배포인가. */
	boolean enabled() {
		return searcher.configured();
	}

	// ------------------------------------------------------------------ 저장

	Outcome save(Save command) {
		String fact = clean(command.fact());
		// 임베딩과 색인은 느릴 수 있어 잠금 밖에서 부른다. 찾은 기억이 그대로인지는 잠근 뒤 DB에서 다시 본다.
		Nearby nearby = command.keepBoth() ? new Nearby(List.of(), true) : nearby(command, fact);
		SeenGrade seen = grades.resolve(command.seen());
		return applied(() -> save(command, fact, nearby, seen, false));
	}

	/**
	 * 사람이 화면에서 저장한다. choice가 null이면 아직 고르지 않아, 비슷한 기억이 있으면 저장하지 않고 돌려준다. 함께 쓰거나 바꿀 기억은
	 * command.replaces의 id다.
	 */
	Outcome send(Save command, Choice choice) {
		String fact = text(command.fact());
		if (choice == Choice.SHARE) return new Outcome(share(command), List.of(), true);
		Nearby nearby = choice == null ? nearby(command, fact) : new Nearby(List.of(), true);
		SeenGrade seen = grades.resolve(command.seen());
		try {
			return applied(() -> save(command, fact, nearby, seen, choice != null));
		} catch (Refused closed) {
			throw ThreadDocumentException.memoryNodeNotAttachable();
		}
	}

	/** @param picked 비슷한 기억을 화면에서 보고 골랐는가 */
	private Outcome save(Save command, String fact, Nearby nearby, SeenGrade seen, boolean picked) {
		Thr thread = rooms.access(command.thread(), command.actor());
		Node node = lockNode(thread.getWorkspaceNodeId());
		KnowledgeRequest request = new KnowledgeRequest(thread.getTenantId(), command.key(), KnowledgeActor.user(command.actor().userId()),
				KnowledgeTargetKind.MEMORY, null, "CREATED", null, requestValues(command));
		var done = audits.replayed(request);
		if (done.isPresent()) {
			Memory before = find(done.get().targetId());
			// 문장은 요청 지문에 넣을 수 없어 여기서 비교한다(KnowledgeAuditWriter 머리말).
			if (!fact.equals(before.fact())) throw new KnowledgeRequestConflictException();
			return new Outcome(view(before, node.name(), true, sharing(before.id())), List.of(), true);
		}
		// 중지한 뒤에 저장하면 이미 나간 끝 프레임에 없어, 화면에 확인 문구도 [취소]도 보이지 않는다.
		if (command.ended().getAsBoolean()) throw new Refused("답변이 이미 끝났습니다.");
		if (node.common()) throw new Refused("이 방은 회사 공용 워크스페이스에 있어 기억을 남길 수 없습니다. 회사 전체에 해당하는 내용은 "
				+ "회사 관리자에게 전문가 지침이나 서류철에 넣어 달라고 요청해 주세요.");
		if (!node.attachable()) throw new Refused("이 방의 워크스페이스에는 기억을 남길 수 없습니다.");
		requireSendable(command, thread);

		Memory old = command.replaces() == null ? null : picked ? pickedTarget(command, node.id(), fact) : replaceTarget(command, node.id(), nearby.ids());
		// 답변에 쓰는 기억이 문맥에 있어 모델이 묻지 않고도 대체할 것을 댈 수 있다. 물은 적이 없으면 비슷한 기억처럼 돌려줘 먼저 묻게 한다.
		if (old != null && !command.asked().test(old.id())) return new Outcome(null, List.of(similar(old, command)), true);
		if (old == null && (command.replaces() != null || !command.keepBoth())) {
			List<Similar> similar = similar(node.id(), command, fact, nearby.ids(), seen.effective() != Grade.SECRET && manages(command.actor(), node.id()));
			if (!similar.isEmpty()) return new Outcome(null, similar, true);
			if (command.replaces() != null) throw new Refused("대체할 기억을 찾지 못했습니다. 이미 취소됐거나 대체됐을 수 있습니다.");
		}

		// 옛 문장을 고쳐 쓴 것이라 옛 기억의 등급도 함께 센다.
		SeenGrade sources = old == null ? seen : seen.plus(SeenGrade.memories(Map.of(old.id(), old.treatedAs())));
		Grade grade = sources.effective();
		// 기밀 근거에서 나온 문장이 방을 넘어 퍼지기 전에 회사 관리자가 본다.
		boolean confirmed = grade != Grade.SECRET && manages(command.actor(), node.id());
		// 고르는 사이 말로 저장했거나 다른 사람이 남겼으면 같은 문장이 둘 생긴다.
		if (picked && covered(node.id(), command.marks(), fact, confirmed, old)) throw ThreadDocumentException.memoryConflict();
		// 후보에는 부탁한 전문가만 둔다. 옛 기억을 쓰던 전문가는 승인하는 순간에 합친다(confirm).
		List<String> marks = confirmed && old != null ? together(old.agents(), command.marks()) : command.marks();
		UUID id = UUID.randomUUID();
		UUID approver = confirmed ? command.actor().userId() : null;
		jdbc.update("""
				insert into knw_mem(id, tnn_id, wrk_node_id, agn, fact, salt, status, thr_id, msg_id, ans_msg_id, user_id, call_agn,
					apv_user_id, apv_at, vld_from, prv_id, grd, grd_json, exp_at)
				values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, case when ? then now() end, coalesce(?::timestamptz, now()), ?, ?, ?::jsonb,
					case when ? then null else now() + make_interval(days => ?) end)""",
				id, thread.getTenantId(), node.id(), marks.toArray(String[]::new), fact, salt(),
				confirmed ? "CONFIRMED" : "CANDIDATE", command.thread(), command.originMsg(), command.answerMsg(), command.actor().userId(),
				command.called() == null ? null : command.called().key(), approver, confirmed,
				command.validFrom() == null ? null : command.validFrom().atStartOfDay(zone).toOffsetDateTime(),
				old == null ? null : old.id(), grade.name(), sources.toJson(json), confirmed, CANDIDATE_DAYS);
		Memory saved = find(id);
		List<Related> related = confirmed && old != null ? replace(old, saved, command.actor()) : List.of();

		link(command, id);
		record(request, created(saved, old, command.line()), related);
		return new Outcome(view(saved, node.name(), true, sharing(id)), List.of(), nearby.checked());
	}

	/** 같은 노드에 같은 문장의 기억이 이미 있거나 승인을 기다리고(waitingFor), 그것을 이 표시의 전문가가 모두 쓰는가. replaced는 이번에 대체할 기억이라 세지 않는다. */
	private boolean covered(UUID node, List<String> marks, String fact, boolean direct, Memory replaced) {
		String[] agents = marks.toArray(String[]::new);
		return !jdbc.queryForList("select 1 from knw_mem m where m.wrk_node_id = ? and m.fact = ? and m.id is distinct from ?::uuid and (" + LIVE + " and "
				+ USED_BY + " or " + waitingFor(direct) + ") limit 1", node, fact, replaced == null ? null : replaced.id(), agents, agents).isEmpty();
	}

	/**
	 * 이 표시의 전문가가 쓰게 될, 승인을 기다리는 후보. 바로 확정할 수 있는 저장(direct)이면 같은 표시를 가진 것만 센다 — 다른 사람이 공통으로 부탁해 둔 것
	 * 때문에 관리 권한이 있는 사람의 저장이 막히지 않게 한다.
	 */
	private static String waitingFor(boolean direct) {
		return WAITING + " and " + (direct ? "m.agn @> ?::text[]" : USED_BY);
	}

	private static boolean uses(List<String> agents, List<String> marks) {
		return agents.contains(COMMON) || agents.containsAll(marks);
	}

	/**
	 * 사용자가 화면에서 문장을 보고 고른 기억. 그래서 여기서만 부른 전문가가 쓰지 않는 기억도 대체한다. 회의의 줄은 문장을 두고 시작일만 고쳐도 대체한다.
	 * 지난 날은 지금부터와 같아서, 둘 다 이미 시작했거나 시작할 날이 같으면 바뀌는 것이 없다.
	 */
	private Memory pickedTarget(Save command, UUID node, String fact) {
		LocalDate since = command.validFrom() != null && command.validFrom().isAfter(day(Instant.now())) ? command.validFrom() : null;
		return jdbc.query(SELECT + "m.id = ? and m.wrk_node_id = ? and " + LIVE + " for update of m", ThreadMemoryService::memory, uuid(command.replaces()), node)
				.stream().filter(memory -> !memory.fact().equals(fact) || command.line() != null && !Objects.equals(since, startsOn(memory)))
				.findFirst().orElseThrow(ThreadDocumentException::memoryConflict);
	}

	// ------------------------------------------------------------------ 회의 기록에서 보내기

	/**
	 * 이 줄에서 보낸 기억이 이미 쓰이거나 승인을 기다리면, 그것을 바꾸거나 함께 쓰는 것이 아닌 한 거절한다. 노드를 잠근 뒤라 같은 줄을 먼저 보낸 요청이 보인다.
	 * 비슷한 기억을 찾기 전에 본다 — 방금 보낸 것을 비슷한 기억으로 되묻지 않게 한다.
	 */
	private void requireSendable(Save command, Thr room) {
		if (command.line() == null) return;
		if (room.getStatus() != ThrStatus.ACTIVE) throw ThreadDocumentException.meetingRoomClosed();
		Sent sent = sent(List.of(command.line())).get(command.line());
		if (sent != null && sent.inUse() && !sent.now().id().toString().equals(command.replaces())) throw ThreadDocumentException.meetingConflict();
	}

	/** 줄에 보낸 기억을 적는다. 보내는 사이 줄이 없어졌거나, 정한 것이 아니게 됐거나, 물려받을 시작일과 등급이 달라졌으면 모두 되돌린다. */
	private void link(Save command, UUID memory) {
		if (command.line() == null) return;
		jdbc.queryForList("select id from thr_mtn_item where id = ? for no key update", command.line());
		// 기다리는 사이 바뀐 것을 보려고, 잠근 뒤에 새 문장으로 읽는다.
		if (jdbc.query("select i.vld_from, t.grd_json from thr_mtn_item i join thr_mtn t on t.id = i.mtn_id where i.id = ? and i.deleted_at is null"
				+ " and i.kind = 'DECIDED'", (rs, row) -> Objects.equals(rs.getObject("vld_from", LocalDate.class), command.validFrom())
						&& SeenGrade.fromJson(json, rs.getString("grd_json")).equals(command.seen()), command.line()).stream().noneMatch(same -> same))
			throw ThreadDocumentException.meetingConflict();
		jdbc.update("update thr_mtn_item set mem_id = array_append(mem_id, ?::uuid) where id = ?", memory, command.line());
	}

	/**
	 * 회의의 줄에서 보낸 기억과 지금.
	 * @param id 보낸 기억
	 * @param own first를 이 줄에서 만들었는가. 있던 기억을 함께 쓰게 됐으면 아니다
	 * @param request 보낸 것이 함께 쓰기 요청인가
	 * @param first 뒤를 이은 것을 찾기 시작한 기억. 승인된 함께 쓰기면 함께 쓰는 그 기억이다
	 * @param now 지금 쓰이는 기억. 없거나, 함께 쓰기로 한 전문가가 거기서 빠졌으면(SHARING) 보낸 기억이다
	 * @param approved now가 승인된 적이 있는가
	 * @param here now가 이 방에서 볼 수 있는 조직에 있는가
	 * @param replaceable now가 이 방의 조직에 바로 붙어 있는가
	 */
	private record Sent(UUID line, UUID id, boolean own, boolean request, UUID first, Memory now, boolean approved, boolean here, boolean replaceable) {

		boolean inUse() {
			return now.live() || now.waiting();
		}

		boolean share() {
			return !own || request && now.id().equals(id);
		}

		MeetingView.MemoryState state() {
			if (now.waiting()) return MeetingView.MemoryState.WAITING;
			if (now.live()) return !here ? MeetingView.MemoryState.ELSEWHERE
					: !now.id().equals(first) || own && now.edited() ? MeetingView.MemoryState.CHANGED : MeetingView.MemoryState.CONFIRMED;
			return switch (now.status()) {
				case "CANDIDATE", "EXPIRED" -> MeetingView.MemoryState.EXPIRED;
				case "REJECTED" -> MeetingView.MemoryState.REJECTED;
				case "CANCELLED" -> approved ? MeetingView.MemoryState.CANCELLED : MeetingView.MemoryState.WITHDRAWN;
				default -> MeetingView.MemoryState.CANCELLED;
			};
		}
	}

	/**
	 * 줄마다 보낸 기억 하나. 상태를 바꾸는 길이 많아 줄에 적어 두지 않고 읽을 때 뒤를 이은 것까지 따라간다. 여러 번 보냈으면 쓰이거나 승인을 기다리는 마지막
	 * 것이다 — 바꾸려던 요청이 반려돼도 앞서 보낸 것은 그대로 쓰인다. 그런 것이 없으면 마지막에 보낸 것이다.
	 */
	private Map<UUID, Sent> sent(Collection<UUID> lines) {
		Map<UUID, Sent> found = new HashMap<>();
		jdbc.query("""
				with recursive sent as (
					select i.id as line, i.thr_id, s.ord, m.id, f.id as first, %2$s as request, case when f.id <> m.id then m.agn end as asked,
						exists (select 1 from knw_adt a where a.trg_id = f.id and %5$s) as own
					from thr_mtn_item i cross join unnest(i.mem_id) with ordinality s(mem, ord) join knw_mem m on m.id = s.mem and m.tnn_id = i.tnn_id
						cross join lateral (select case when %1$s then m.prv_id else m.id end as id) f
					where i.id = any(?) and i.deleted_at is null
				), chain as (
					select line, ord, first as id, 0 as depth from sent
					union all
					select c.line, c.ord, n.id, c.depth + 1 from knw_mem n join chain c on n.prv_id = c.id
					where n.status in ('CONFIRMED', 'REPLACED') and (n.vld_unt is null or n.vld_unt >= n.vld_from)
				) select s.line, s.id as sent_id, s.own, s.request, s.first, m.*, %3$s as live, %4$s as waiting, m.apv_at is not null as approved,
					m.wrk_node_id = any(r.path) as here, m.wrk_node_id = r.id as at_room
				from sent s join thr h on h.id = s.thr_id join wrk_node r on r.id = h.wrk_node_id join knw_mem m on m.id = coalesce((
					select c.id from chain c join knw_mem m on m.id = c.id where c.line = s.line and c.ord = s.ord and %3$s
						and (s.asked is null or m.agn @> s.asked or '%6$s' = any(m.agn)) order by c.depth desc limit 1), s.id)
				order by s.line, s.ord""".formatted(SHARED, SHARE, LIVE, WAITING, MADE_BY_LINE, COMMON),
				(rs, row) -> new Sent(rs.getObject("line", UUID.class), rs.getObject("sent_id", UUID.class), rs.getBoolean("own"), rs.getBoolean("request"),
						rs.getObject("first", UUID.class), memory(rs, row), rs.getBoolean("approved"), rs.getBoolean("here"), rs.getBoolean("at_room")),
				(Object) lines.toArray(UUID[]::new)).forEach(sent -> found.merge(sent.line(), sent, (before, next) -> next.inUse() || !before.inUse() ? next : before));
		return found;
	}

	/**
	 * 회의의 줄에서 보낸 기억의 지금 상태. 보낸 적이 없는 줄은 없다. 이 방에서 볼 수 없는 조직으로 옮겨진 기억은 옮겼다는 것만 알린다.
	 * @param open 이 방에서 기억을 보낼 수 있는가
	 */
	Map<UUID, MeetingView.Memory> sentFrom(Collection<UUID> lines, CurrentActor viewer, boolean open) {
		Map<UUID, Boolean> managed = new HashMap<>();
		Map<UUID, MeetingView.Memory> views = new HashMap<>();
		sent(lines).forEach((line, sent) -> {
			Memory now = sent.now();
			// 방에서 취소할 때(cancel)와 같은 조건이다. 함께 쓰는 남의 기억은 여기서 취소하지 않는다.
			boolean cancellable = sent.own() && sent.inUse() && sent.here() && now.id().equals(sent.first()) && !now.edited()
					&& (now.user().equals(viewer.userId()) || managed.computeIfAbsent(now.node(), node -> manages(viewer, node)));
			views.put(line, new MeetingView.Memory(sent.here() ? now.id() : sent.id(), sent.state(), sent.here() ? now.fact() : null,
					sent.here() ? now.agents() : List.of(), sent.here() ? startsOn(now) : null, now.status(), sent.share(), cancellable,
					open && now.live() && sent.replaceable(), open && !sent.inUse()));
		});
		return views;
	}

	/**
	 * 요청에 담겨 온 값만 넣는다. 대체할 기억을 문장으로 가리켰으면 문장 대신 그렇다는 것만 남긴다. 회의의 줄에서 보내면 시작일은 줄의 것이라 넣지 않는다 —
	 * 그사이 줄을 고쳤어도 다시 보낸 요청은 같은 요청이다.
	 */
	private static Map<String, Object> requestValues(Save command) {
		Map<String, Object> values = new HashMap<>();
		if (command.marks().size() == 1) values.put("agent", command.marks().get(0));
		else values.put("agents", Set.copyOf(command.marks()));
		values.put("answerId", command.answerMsg().toString());
		values.put("keepBoth", command.keepBoth());
		if (command.line() != null) values.put("lineId", command.line().toString());
		else if (command.validFrom() != null) values.put("validFrom", command.validFrom().toString());
		if (command.replaces() != null) {
			UUID id = uuid(command.replaces());
			values.put("replaces", id == null ? "fact" : id.toString());
		}
		return values;
	}

	/**
	 * 확정한 지 INDEX_LAG가 지났는데도 색인에 없는 기억이 있으면(색인이 끊겼거나 다시 채우는 중) 확인하지 못했다고 한다. 막 저장한 것은 색인이 곧
	 * 따라오고 같은 문장은 DB에서 걸리므로, 저장할 때마다 확인하지 못했다고 알리지 않게 뺀다. 색인은 가까운 몇 개만 주므로, 다른 전문가의 기억이
	 * 이 전문가의 것을 밀어내지 않게 나눠 찾는다.
	 */
	private Nearby nearby(Save command, String fact) {
		record Row(UUID id, boolean own, boolean indexed, boolean overdue) {
		}
		List<Row> live = jdbc.query("select m.id, m.agn && ?::text[] as own, (m.idx_status = 'DONE' and m.emb_mdl is not distinct from ?) as indexed,"
				+ " m.apv_at < now() - make_interval(secs => ?) as overdue from knw_mem m join thr t on t.wrk_node_id = m.wrk_node_id"
				+ " where t.id = ? and " + LIVE,
				(rs, row) -> new Row(rs.getObject("id", UUID.class), rs.getBoolean("own"), rs.getBoolean("indexed"), rs.getBoolean("overdue")),
				command.marks().toArray(String[]::new), searcher.model(), INDEX_LAG.toSeconds(), command.thread());
		Map<Boolean, List<UUID>> indexed = live.stream().filter(Row::indexed)
				.collect(Collectors.groupingBy(Row::own, Collectors.mapping(Row::id, Collectors.toList())));
		boolean complete = live.stream().noneMatch(row -> !row.indexed() && row.overdue());
		if (indexed.isEmpty()) return new Nearby(List.of(), complete);
		try {
			UUID tenant = jdbc.queryForObject("select tnn_id from thr where id = ?", UUID.class, command.thread());
			List<UUID> found = new ArrayList<>();
			for (List<UUID> ids : indexed.values()) found.addAll(searcher.similar(tenant, ids, fact));
			return new Nearby(found, complete);
		} catch (RagUnavailableException unavailable) {
			log.warn("비슷한 기억을 확인하지 못했다 threadId={}: {}", command.thread(), unavailable.getMessage());
			return new Nearby(List.of(), false);
		}
	}

	/**
	 * 같은 노드에서 뜻이 비슷한 확정 기억과, 색인이 늦어도 걸리게 문장이 똑같은 확정 기억. 누가 쓰는 기억인지는 가리지 않는다. 문장이 똑같은 대기 중 후보는
	 * 이 표시의 전문가가 쓰게 될 것만 본다(waitingFor). 이 문장을 이미 쓰거나 부탁했으면(covered) 다른 전문가의 기억을 두고 고르게 하지 않는다 — 따로 남기기도 바꾸기도 거절된다.
	 */
	private List<Similar> similar(UUID node, Save command, String fact, List<UUID> nearby, boolean direct) {
		List<Similar> found = jdbc.query(SELECT + "m.wrk_node_id = ? and (" + LIVE + " and (m.id = any(?) or m.fact = ?) or m.fact = ? and "
				+ waitingFor(direct) + ") order by m.created_at", ThreadMemoryService::memory, node, nearby.toArray(UUID[]::new), fact, fact,
				command.marks().toArray(String[]::new)).stream().map(memory -> similar(memory, command)).toList();
		return covered(node, command.marks(), fact, direct, null) ? found.stream().filter(memory -> !memory.hidden()).toList() : found;
	}

	private Similar similar(Memory memory, Save command) {
		return new Similar(memory.id(), memory.fact(), day(memory.createdAt()), startsOn(memory), memory.waiting(), memory.grade(), memory.agents(),
				Collections.disjoint(memory.agents(), List.of(command.visibleMarks())));
	}

	/** 아직 시작하지 않은 기억의 적용 시작일. 이미 시작했으면 null이다. */
	private LocalDate startsOn(Memory memory) {
		return memory.validFrom().isAfter(Instant.now()) ? day(memory.validFrom()) : null;
	}

	/**
	 * 사용자가 대체하라고 한 기억. id나 문장으로 찾고, 문장이 조금 다르면 새 문장과 비슷한 기억이 하나뿐일 때만 그것으로 본다. 그 문장의 기억이
	 * 그사이 끝났으면(다른 사람이 대체하거나 취소) 비슷한 것으로 넘겨짚지 않는다 — 사용자가 본 적 없는 기억이 끝난다. 정하지 못하면 null이다.
	 */
	private Memory replaceTarget(Save command, UUID node, List<UUID> nearby) {
		String scope = SELECT + "m.wrk_node_id = ? and m.agn && ?::text[] and " + LIVE;
		UUID id = uuid(command.replaces());
		if (id != null) return jdbc.query(scope + " and m.id = ? for update of m", ThreadMemoryService::memory, node, command.visibleMarks(), id)
				.stream().findFirst().orElse(null);
		List<Memory> same = jdbc.query(scope + " and m.fact = ? order by m.agn @> ?::text[] desc, m.created_at desc limit 1 for update of m",
				ThreadMemoryService::memory, node, command.visibleMarks(), collapse(command.replaces()), command.marks().toArray(String[]::new));
		if (!same.isEmpty()) return same.get(0);
		if (Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from knw_mem m where m.wrk_node_id = ? and m.agn && ?::text[] and m.fact = ?)",
				Boolean.class, node, command.visibleMarks(), collapse(command.replaces())))) return null;
		List<Memory> close = jdbc.query(scope + " and m.id = any(?) for update of m", ThreadMemoryService::memory, node, command.visibleMarks(),
				nearby.toArray(UUID[]::new));
		return close.size() == 1 ? close.get(0) : null;
	}

	// ------------------------------------------------------------------ 비슷한 기억을 두고 고르기

	/**
	 * 답변 아래에서 고른 것을 한다(#617). 저장을 부탁한 사람만, 그 답변이 보인 기억 가운데서만 고른다. 요청 키를 답변과 문장으로 만들어 두 번 눌러도 한
	 * 번만 되고, 다른 것을 다시 고르면 409다. 바로 함께 쓰게 됐으면 null이고, 아니면 새로 생긴 기억이나 요청이다.
	 */
	MemoryView choose(UUID threadId, UUID answer, int ordinal, Choice choice, UUID target, CurrentActor actor) {
		record Answer(String status, String trace, String grade, UUID origin, UUID asker) {
		}
		Answer found = transactions.execute(tx -> {
			collabRoom(threadId, actor);
			return jdbc.query("select a.status, a.pyl_json, a.grd_json, a.rpl_msg_id, b.user_id from msg a left join msg q on q.id = a.rpl_msg_id"
					+ " left join thr_mbr b on b.id = q.thr_mbr_id where a.id = ? and a.thr_id = ? and a.ath_kind = 'AGENT'",
					(rs, row) -> new Answer(rs.getString("status"), rs.getString("pyl_json"), rs.getString("grd_json"), rs.getObject("rpl_msg_id", UUID.class),
							rs.getObject("user_id", UUID.class)), answer, threadId).stream().findFirst().orElseThrow(ThreadMemoryService::notFound);
		});
		if (!actor.userId().equals(found.asker())) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
		// 트레이스도 답변과 함께 저장되므로 그 안을 보기 전에 확인한다.
		if (found.status().equals("PENDING")) throw ThreadDocumentException.memoryAnswerPending();
		MemoryChoice offered = AnswerTrace.memoryChoices(json, found.trace()).stream().filter(each -> each.ordinal() == ordinal).findFirst()
				.orElseThrow(ThreadMemoryService::notFound);
		if (choice == Choice.KEEP ? target != null : !offered.similar().contains(target)) throw notFound();

		MemoryView result = send(new Save(threadId, actor, choiceKey(answer, ordinal), found.origin(), answer, Agent.fromPylJson(json, found.trace()),
				offered.marks(), offered.fact(), offered.validFrom(), target == null ? null : target.toString(), choice == Choice.KEEP, id -> true, () -> false,
				answerGrade(found.grade()), null), choice).saved();
		// 화면은 빈 답을 바로 함께 쓰게 된 것으로 읽는다.
		if (result == null && choice != Choice.SHARE) throw ThreadDocumentException.memoryConflict();
		// 남겨 두면 다음 메시지를 이 물음의 답으로 읽는다. 방의 다른 물음은 그대로 둔다.
		questions.computeIfPresent(threadId, (room, question) -> {
			Map<UUID, String> left = new HashMap<>(question.memories());
			offered.similar().forEach(left::remove);
			return left.isEmpty() ? null : new Question(Map.copyOf(left), question.at());
		});
		return result;
	}

	private SeenGrade answerGrade(String stored) {
		return grades.resolve(stored == null ? new SeenGrade(Grade.SECRET, Map.of()) : SeenGrade.fromJson(json, stored));
	}

	private static UUID choiceKey(UUID answer, int ordinal) {
		return derived("choice:" + ordinal, answer);
	}

	/**
	 * command.replaces의 기억을 marks의 전문가도 함께 쓰게 한다. 노드의 관리자면 바로 더한다. 새 문장이 생기지 않으므로 기밀 기억도 그렇다. 아니면 그 기억의 문장과
	 * 더할 전문가만 담은 후보로 승인을 기다린다(confirm). 관리자가 바로 더하면 기다리던 같은 요청은 승인할 때 요청만 닫힌다.
	 */
	private MemoryView share(Save command) {
		List<String> marks = command.marks();
		CurrentActor actor = command.actor();
		UUID target = uuid(command.replaces());
		return applied(() -> {
			Thr room = collabRoom(command.thread(), actor);
			Memory old = lock(room.getTenantId(), target, null);
			boolean manages = manages(actor, old.node());
			// 그 기억을 지금 누가 쓰는지는 넣지 않는다. 그사이 바뀌면 다시 보낸 같은 요청이 다른 요청이 된다.
			Map<String, Object> asked = new HashMap<>(Map.of("answerId", command.answerMsg().toString(), "agents", Set.copyOf(marks), "choice",
					Choice.SHARE.name(), "replaces", target.toString()));
			if (command.line() != null) asked.put("lineId", command.line().toString());
			KnowledgeRequest request = new KnowledgeRequest(old.tenant(), command.key(), KnowledgeActor.user(actor.userId()), KnowledgeTargetKind.MEMORY,
					manages ? target : null, manages ? "AGENTS_CHANGED" : "CREATED", null, asked);
			var done = audits.replayed(request);
			if (done.isPresent()) return manages ? null : shareView(find(done.get().targetId()));
			requireSendable(command, room);
			if (!old.live() || !old.node().equals(room.getWorkspaceNodeId()) || uses(old.agents(), marks)) throw ThreadDocumentException.memoryConflict();
			requireAttachable(old.node());
			if (manages) {
				KnowledgeChange change = setAgents(old, together(old.agents(), marks), null);
				link(command, target);
				record(request, change, List.of());
				return null;
			}
			String[] more = marks.stream().filter(mark -> !old.agents().contains(mark)).toArray(String[]::new);
			if (!jdbc.queryForList("select 1 from knw_mem m where m.prv_id = ? and " + USED_BY + " and " + WAITING + " and " + SHARE + " limit 1", target, more)
					.isEmpty()) throw ThreadDocumentException.memoryShareWaiting();
			UUID id = UUID.randomUUID();
			jdbc.update("""
					insert into knw_mem(id, tnn_id, wrk_node_id, agn, fact, salt, status, thr_id, msg_id, ans_msg_id, user_id, call_agn, vld_from, prv_id,
						grd, grd_json, exp_at)
					select ?, tnn_id, wrk_node_id, ?, fact, ?, 'CANDIDATE', ?, ?, ?, ?, ?, greatest(now(), vld_from), id, grd, grd_json,
						now() + make_interval(days => ?)
					from knw_mem where id = ?""", id, more, salt(), command.thread(), command.originMsg(), command.answerMsg(),
					actor.userId(), command.called() == null ? null : command.called().key(), CANDIDATE_DAYS, target);
			Memory saved = find(id);
			KnowledgeChange change = created(saved, old, command.line());
			change.after().put("sharedWith", target.toString());
			link(command, id);
			record(request, change, List.of());
			return shareView(saved);
		});
	}

	private MemoryView shareView(Memory share) {
		return view(share, jdbc.queryForObject("select name from wrk_node where id = ?", String.class, share.node()), true, sharing(share.id()));
	}

	/**
	 * 답변마다 고를 것과 지금 상태. 고른 결과를 따로 저장하지 않으므로 고른 요청의 기록과 지금 기억으로 정한다. 저장했거나 요청했으면 그 기억이
	 * byAnswer에 보이므로 뺀다. 고를 까닭이 없어진 것(같은 문장을 이미 쓰거나 비슷한 기억이 모두 끝남)도 뺀다. 읽지 못하면 비워 둔다 — 대화 이력까지 막지 않는다.
	 */
	Map<UUID, List<MemoryChoiceView>> choices(Map<UUID, List<MemoryChoice>> offered, String subject) {
		record Row(UUID answer, UUID tenant, UUID node, String asker, String grade) {
		}
		record Chosen(String action, UUID memory) {
		}
		try {
			UUID[] similar = offered.values().stream().flatMap(List::stream).flatMap(choice -> choice.similar().stream()).distinct().toArray(UUID[]::new);
			Map<UUID, Memory> live = jdbc.query(SELECT + "m.id = any(?) and " + LIVE, ThreadMemoryService::memory, (Object) similar).stream()
					.collect(Collectors.toMap(Memory::id, Function.identity()));
			List<Row> rows = jdbc.query("select a.id, a.grd_json, h.tnn_id, h.wrk_node_id, u.keycloak_subj from msg a join thr h on h.id = a.thr_id"
					+ " left join msg q on q.id = a.rpl_msg_id left join thr_mbr b on b.id = q.thr_mbr_id left join app_user u on u.id = b.user_id"
					+ " where a.id = any(?)", (rs, row) -> new Row(rs.getObject("id", UUID.class), rs.getObject("tnn_id", UUID.class),
							rs.getObject("wrk_node_id", UUID.class), rs.getString("keycloak_subj"), rs.getString("grd_json")), (Object) offered.keySet().toArray(UUID[]::new));
			Map<UUID, List<MemoryChoiceView>> views = new HashMap<>();
			for (Row row : rows) for (MemoryChoice choice : offered.get(row.answer())) {
				Chosen chosen = jdbc.query("select evt_kind, trg_id from knw_adt where tnn_id = ? and req_key = ?",
						(rs, at) -> new Chosen(rs.getString("evt_kind"), rs.getObject("trg_id", UUID.class)), row.tenant(),
						choiceKey(row.answer(), choice.ordinal())).stream().findFirst().orElse(null);
				Memory shared = chosen != null && chosen.action().equals("AGENTS_CHANGED") ? live.get(chosen.memory()) : null;
				if (shared != null && uses(shared.agents(), choice.marks())) {
					views.computeIfAbsent(row.answer(), answer -> new ArrayList<>())
							.add(new MemoryChoiceView(choice.ordinal(), choice.fact(), choice.marks(), choice.validFrom(), List.of(), true, false));
					continue;
				}
				if (chosen != null) continue;
				// 누를 때(choose)와 같은 기준이다. 등급과 권한은 막는 것이 있을 때만 본다.
				if (covered(row.node(), choice.marks(), choice.fact(), false, null) && (row.asker() == null || answerGrade(row.grade()).effective() == Grade.SECRET
						|| !manages(row.asker(), row.node()) || covered(row.node(), choice.marks(), choice.fact(), true, null))) continue;
				List<MemoryChoiceView.Memory> memories = choice.similar().stream().map(live::get)
						.filter(memory -> memory != null && memory.node().equals(row.node()))
						.map(memory -> new MemoryChoiceView.Memory(memory.id(), memory.fact(), memory.agents(), day(memory.createdAt()),
								startsOn(memory), together(memory.agents(), choice.marks()))).toList();
				if (!memories.isEmpty()) views.computeIfAbsent(row.answer(), answer -> new ArrayList<>()).add(new MemoryChoiceView(choice.ordinal(),
						choice.fact(), choice.marks(), choice.validFrom(), memories, false, row.asker() != null && row.asker().equals(subject)));
			}
			return views;
		} catch (DataAccessException error) {
			log.warn("답변 아래에서 고를 기억을 읽지 못했다: {}", error.getClass().getSimpleName());
			return Map.of();
		}
	}

	// ------------------------------------------------------------------ 확정·반려·취소·만료

	/**
	 * 승인하면서 정한 것.
	 * @param fact 고친 문장. 그대로면 null이다
	 * @param node 옮길 노드. 그대로면 null이다
	 * @param withoutReplacing 대체하려던 기억이 이미 끝났거나 다른 노드에 있음을 알고도 확정하는가
	 * @param agents 승인하는 사람이 본 후보의 전문가. null이면 견주지 않는다(먼저 열어 둔 옛 화면)
	 */
	record Approval(String fact, UUID node, boolean withoutReplacing, Set<String> agents) {
		static final Approval AS_IS = new Approval(null, null, false, null);
	}

	/**
	 * 후보를 확정한다. 대체하려던 기억이 있으면 함께 끝내고, 지금 그 기억을 쓰는 전문가도 이어서 쓴다. 문장과 시작일이 그 기억과 같으면 함께 쓰기라(SHARE), 대체하지 않고 그
	 * 기억에 전문가만 더한 뒤 후보를 끝낸다. 그래야 그 기억을 취소했을 때 같은 문장이 되살아나지 않고, 쓰인 기록도 이어진다. 승인 권한은 부르는
	 * 쪽이 확인한다. 후보가 만료됐거나 이미 처리됐거나 승인하는 사람이 본 것과 전문가가 다르면 409다.
	 */
	void confirm(UUID tenant, UUID id, UUID requestId, CurrentActor approver, Approval approval) {
		String fact = approval.fact() == null ? null : text(approval.fact());
		applied(() -> {
			Memory candidate = lock(tenant, id, approval.node());
			Map<String, Object> asked = new HashMap<>(Map.of("edited", fact != null, "withoutReplacing", approval.withoutReplacing()));
			if (approval.node() != null) asked.put("nodeId", approval.node().toString());
			if (approval.agents() != null) asked.put("expectedAgents", Set.copyOf(approval.agents()));
			KnowledgeRequest request = request(candidate, requestId, KnowledgeActor.user(approver.userId()), "CONFIRMED", asked);
			if (audits.replayed(request).isPresent()) {
				if (fact != null) requireSame(fact, candidate.fact());
				return null;
			}
			if (!candidate.waiting()) throw ThreadDocumentException.memoryConflict();
			if (approval.agents() != null) requireAgents(candidate, approval.agents());
			UUID node = approval.node() == null ? candidate.node() : approval.node();
			requireAttachable(node);
			Memory old = candidate.previous() == null ? null : jdbc.query(SELECT + "m.id = ? and m.wrk_node_id = ? and " + LIVE + " for update of m",
					ThreadMemoryService::memory, candidate.previous(), node).stream().findFirst().orElse(null);
			boolean gone = candidate.previous() != null && old == null;
			if (gone != approval.withoutReplacing()) throw gone ? ThreadDocumentException.memoryReplacementGone() : ThreadDocumentException.memoryConflict();
			List<String> marks = old == null ? candidate.agents() : together(old.agents(), candidate.agents());
			boolean share = old != null && old.fact().equals(fact == null ? candidate.fact() : fact) && candidate.validFrom()
					.equals(old.validFrom().isAfter(candidate.createdAt()) ? old.validFrom() : candidate.createdAt());
			boolean edited = !node.equals(candidate.node()) || fact != null && !fact.equals(candidate.fact());
			// 끝난 모양은 되돌려 끝난 기억과 같다(replace). 답변에 쓰이지 않고, 뒤를 이은 것으로 세지도 않는다.
			if (share) jdbc.update("update knw_mem set status = 'REPLACED', apv_user_id = ?, apv_at = now(), exp_at = null, fact = coalesce(?, fact),"
					+ " wrk_node_id = ?, vld_unt = vld_from - interval '1 millisecond' where id = ?", approver.userId(), fact, node, id);
			// 대체하지 않았으면 이전 기억도 끊는다. 남겨 두면 이 기억을 취소할 때 상관없는 기억이 되살아난다.
			else jdbc.update("update knw_mem set status = 'CONFIRMED', apv_user_id = ?, apv_at = now(), exp_at = null, fact = coalesce(?, fact),"
					+ " wrk_node_id = ?, agn = ?, prv_id = ?, edt = ? where id = ?", approver.userId(), fact, node, marks.toArray(String[]::new),
					old == null ? null : old.id(), edited, id);
			Memory confirmed = find(id);
			List<Related> related = old == null || share && marks.equals(old.agents()) ? List.of()
					: share ? List.of(new Related("AGENTS_CHANGED", "AGENTS_CHANGED", setAgents(old, marks, id))) : replace(old, confirmed, approver);
			Map<String, Object> before = values(candidate);
			Map<String, Object> after = graded(values(confirmed), confirmed);
			if (!node.equals(candidate.node())) {
				before.put("nodeId", candidate.node().toString());
				after.put("nodeId", node.toString());
			}
			if (share) after.put("sharedWith", old.id().toString());
			else if (!marks.equals(candidate.agents())) {
				before.put("agents", Set.copyOf(candidate.agents()));
				after.put("agents", Set.copyOf(marks));
			}
			if (gone) after.put("withoutReplacing", true);
			record(request, new KnowledgeChange(id, node, before, after, candidate.hash(), confirmed.hash()), related);
			return null;
		});
	}

	/** 후보를 받아들이지 않는다. 이유는 요청한 사람에게 보인다. */
	void reject(UUID tenant, UUID id, UUID requestId, CurrentActor actor, String why) {
		String reason = text(why);
		applied(() -> {
			Memory candidate = lock(tenant, id, null);
			KnowledgeRequest request = request(candidate, requestId, KnowledgeActor.user(actor.userId()), "REJECTED", Map.of());
			if (audits.replayed(request).isPresent()) {
				requireSame(reason, jdbc.queryForObject("select rsn from knw_mem where id = ?", String.class, id));
				return null;
			}
			if (!candidate.waiting()) throw ThreadDocumentException.memoryConflict();
			jdbc.update("update knw_mem set status = 'REJECTED', rsn = ? where id = ?", reason, id);
			KnowledgeChange change = changed(candidate, "REJECTED");
			change.after().put("reasonHash", hashOf(candidate.salt(), reason));
			record(request, change, List.of());
			return null;
		});
	}

	/**
	 * 저장한 방에서 저장한 사람이나 그 노드의 관리자가 취소한다. 관리자가 승인하면서 고쳤거나 옮겼으면 저장한 사람은 이의 요청만 남길 수 있다.
	 * @param expected 화면이 보고 있던 상태. 승인 요청을 거두려다 그사이 확정된 기억을 끝내지 않게 한다
	 */
	void cancel(UUID threadId, UUID id, UUID requestId, CurrentActor actor, String expected) {
		applied(() -> {
			Memory memory = lock(rooms.access(threadId, actor).getTenantId(), id, null);
			if (!memory.thread().equals(threadId)) throw notFound();
			boolean manages = manages(actor, memory.node());
			if (!memory.user().equals(actor.userId()) && !manages) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
			KnowledgeRequest request = cancelling(memory, requestId, actor, Map.of("expectedStatus", expected));
			if (audits.replayed(request).isPresent()) return null;
			if (!memory.status().equals(expected)) throw ThreadDocumentException.memoryConflict();
			// 그런 기억은 답변 아래에 보이지 않으므로, 노드의 관리자라도 고치거나 옮기기 전의 화면에서 누른 것이다.
			if (memory.edited()) throw manages ? ThreadDocumentException.memoryConflict() : new ResponseStatusException(HttpStatus.FORBIDDEN);
			cancel(memory, request, actor);
			return null;
		});
	}

	/**
	 * 회사 관리자가 확정 기억을 취소한다. 저장한 방이 없어져도 된다.
	 * @param from 관리자가 보고 있던 노드. 그사이 옮겨졌으면 409다. 취소하면 옮긴 곳에서도 사라지고 이전 기억도 되살아나지 않는다
	 * @param objection 보고 처리하는 이의 요청. 그사이 처리됐으면 409다
	 */
	void withdraw(UUID tenant, UUID id, UUID requestId, CurrentActor actor, UUID from, UUID objection) {
		applied(() -> {
			Memory memory = lock(tenant, id, null);
			KnowledgeRequest request = cancelling(memory, requestId, actor, seen(from, objection));
			if (audits.replayed(request).isPresent()) return null;
			// 후보는 이유를 적어 반려한다.
			if (memory.waiting() || !memory.node().equals(from)) throw ThreadDocumentException.memoryConflict();
			requireOpen(memory, objection);
			cancel(memory, request, actor);
			return null;
		});
	}

	private static KnowledgeRequest cancelling(Memory memory, UUID requestId, CurrentActor actor, Map<String, Object> asked) {
		return request(memory, requestId, KnowledgeActor.user(actor.userId()), "CANCELLED", asked);
	}

	/** 다른 기억을 대체했던 것이면 그 기억을 되살린다 — 안 그러면 맞던 기억까지 사라진다. */
	private void cancel(Memory memory, KnowledgeRequest request, CurrentActor actor) {
		if (!memory.live() && !memory.waiting()) throw ThreadDocumentException.memoryConflict();
		jdbc.update("update knw_mem set status = 'CANCELLED' where id = ?", memory.id());
		record(request, changed(memory, "CANCELLED"), withdrawn(memory, actor));
	}

	/** 쓰이던 기억을 거둘 때 함께 바뀌는 것 — 대체했던 기억을 되살리고 열린 이의 요청을 닫는다. */
	private List<Related> withdrawn(Memory memory, CurrentActor actor) {
		if (!memory.live()) return List.of();
		List<Related> related = new ArrayList<>(closeObjections(memory, actor, null));
		if (memory.previous() != null) jdbc.query(SELECT + "m.id = ? and m.wrk_node_id = ? and m.status = 'REPLACED' and m.fact is not null for update of m",
				ThreadMemoryService::memory, memory.previous(), memory.node()).forEach(old -> {
					jdbc.update("update knw_mem set status = 'CONFIRMED', vld_unt = null where id = ?", old.id());
					related.add(new Related("RESTORED", "RESTORED", changed(old, "CONFIRMED")));
				});
		return related;
	}

	/** 기한이 지난 후보를 만료시킨다. 여러 서버가 함께 돌아도 행을 잠근 뒤 다시 보므로 한 번만 기록된다. */
	@Scheduled(fixedDelayString = "${app.memory.expiry-delay:6h}", initialDelayString = "${app.memory.expiry-initial-delay:10m}")
	public void expire() {
		questions.values().removeIf(question -> question.at().isBefore(Instant.now().minus(ANSWER_WITHIN)));
		List<UUID> due;
		try {
			due = jdbc.queryForList("select id from knw_mem where status = 'CANDIDATE' and exp_at <= now() order by exp_at limit ?", UUID.class,
					EXPIRY_BATCH);
		} catch (DataAccessException error) {
			log.warn("만료할 기억 후보를 읽지 못했다 — 다음 주기에 다시 본다", error);
			return;
		}
		for (UUID id : due) {
			try {
				transactions.executeWithoutResult(tx -> jdbc.query(SELECT + "m.id = ? and m.status = 'CANDIDATE' and m.exp_at <= now() for update of m",
						ThreadMemoryService::memory, id).forEach(candidate -> {
							jdbc.update("update knw_mem set status = 'EXPIRED' where id = ?", id);
							record(request(candidate, derived("expired", id), KnowledgeActor.system(KnowledgeActor.Source.SCHEDULE), "EXPIRED", Map.of()),
									changed(candidate, "EXPIRED"), List.of());
						}));
			} catch (RuntimeException error) {
				// DB 오류 문구에는 행의 문장이 실릴 수 있어 종류만 남긴다.
				log.warn("기억 후보 만료 실패 — 다음 주기에 다시 한다 memoryId={} cause={}", id, error.getClass().getSimpleName());
			}
		}
	}

	// ------------------------------------------------------------------ 고치기·옮기기·완전 삭제

	/** 회사 관리자가 확정 기억의 문장을 고친다. from과 objection은 withdraw와 같다. */
	void rewrite(UUID tenant, UUID id, UUID requestId, CurrentActor actor, UUID from, String fact, UUID objection) {
		String text = text(fact);
		applied(() -> {
			Memory old = lock(tenant, id, null);
			KnowledgeRequest request = rewriting(old, requestId, actor, seen(from, objection));
			if (rewritten(request, text)) return null;
			if (!old.node().equals(from)) throw ThreadDocumentException.memoryConflict();
			requireOpen(old, objection);
			rewrite(old, request, actor, text);
			return null;
		});
	}

	private static KnowledgeRequest rewriting(Memory old, UUID requestId, CurrentActor actor, Map<String, Object> asked) {
		Map<String, Object> values = new HashMap<>(asked);
		values.put("replaces", old.id().toString());
		return new KnowledgeRequest(old.tenant(), requestId, KnowledgeActor.user(actor.userId()), KnowledgeTargetKind.MEMORY, null, "CREATED", null, values);
	}

	/** 이미 끝난 고치기인가. */
	private boolean rewritten(KnowledgeRequest request, String fact) {
		var done = audits.replayed(request);
		done.ifPresent(entry -> requireSame(fact, find(entry.targetId()).fact()));
		return done.isPresent();
	}

	/**
	 * 고친 문장으로 새 기억을 만들고 옛 기억을 끝낸다. 출처(방·원문·답변)는 옛 기억의 것이다 — 고친 글에는 원문이 없다. 등급(#545)도 옛 기억의 것을
	 * 그대로 잇는다. 저장한 사람은 고친 사람이다. 원래 요청한 사람으로 두면 그 사람이 정정을 취소할 수 있다.
	 */
	private void rewrite(Memory old, KnowledgeRequest request, CurrentActor actor, String fact) {
		if (!old.live() || fact.equals(old.fact())) throw ThreadDocumentException.memoryConflict();
		UUID id = UUID.randomUUID();
		// 아직 시작하지 않은 사실을 고쳤으면 시작일도 그대로다.
		jdbc.update("""
				insert into knw_mem(id, tnn_id, wrk_node_id, agn, fact, salt, status, thr_id, msg_id, ans_msg_id, user_id, call_agn, apv_user_id,
					apv_at, vld_from, prv_id, grd, grd_json)
				select ?, tnn_id, wrk_node_id, agn, ?, ?, 'CONFIRMED', thr_id, msg_id, ans_msg_id, ?, call_agn, ?, now(), greatest(now(), vld_from), id, grd, grd_json
				from knw_mem where id = ?""", id, fact, salt(), actor.userId(), actor.userId(), old.id());
		Memory next = find(id);
		record(request, created(next, old, null), replace(old, next, actor));
	}

	/** 확정 기억을 다른 노드로 옮긴다. 옮겨 승인한 것처럼 그 뒤로는 저장한 사람이 취소할 수 없다. from은 관리자가 보고 있던 노드다. */
	void move(UUID tenant, UUID id, UUID requestId, CurrentActor actor, UUID from, UUID to) {
		applied(() -> {
			Memory memory = lock(tenant, id, to);
			KnowledgeRequest request = request(memory, requestId, KnowledgeActor.user(actor.userId()), "NODE_MOVED",
					Map.of("nodeId", to.toString(), "expectedNodeId", from.toString()));
			if (audits.replayed(request).isPresent()) return null;
			if (!memory.live() || !memory.node().equals(from) || from.equals(to)) throw ThreadDocumentException.memoryConflict();
			record(request, moved(memory, to), List.of());
			return null;
		});
	}

	private KnowledgeChange moved(Memory memory, UUID to) {
		requireAttachable(to);
		jdbc.update("update knw_mem set wrk_node_id = ?, edt = true where id = ?", to, memory.id());
		return new KnowledgeChange(memory.id(), to, Map.of("nodeId", memory.node().toString()), Map.of("nodeId", to.toString()), memory.hash(), memory.hash());
	}

	/** 회사 관리자가 확정됐거나 승인을 기다리는 기억의 전문가를 바꾼다(#617). expected는 보고 있던 전문가다. */
	void changeAgents(UUID tenant, UUID id, UUID requestId, CurrentActor actor, Set<String> expected, Set<String> agents) {
		List<String> marks = marks(agents);
		applied(() -> {
			changeAgents(lock(tenant, id, null), requestId, actor, expected, marks);
			return null;
		});
	}

	/** 방에서 바꾼다. 확정된 기억은 노드의 관리자, 승인을 기다리는 기억은 저장한 방에서 저장한 사람이나 노드의 관리자다(cancel과 같다). */
	void changeRoomAgents(UUID threadId, UUID id, UUID requestId, CurrentActor actor, Set<String> expected, Set<String> agents) {
		List<String> marks = marks(agents);
		applied(() -> {
			Memory memory = lock(collabRoom(threadId, actor).getTenantId(), id, null);
			boolean manages = manages(actor, memory.node());
			if (approvedInRoom(threadId, id)) {
				if (!manages) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
			} else if (memory.live() || !memory.thread().equals(threadId) || !manages && !memory.user().equals(actor.userId())) throw notFound();
			changeAgents(memory, requestId, actor, expected, marks);
			return null;
		});
	}

	private void changeAgents(Memory memory, UUID requestId, CurrentActor actor, Set<String> expected, List<String> marks) {
		KnowledgeRequest request = request(memory, requestId, KnowledgeActor.user(actor.userId()), "AGENTS_CHANGED",
				Map.of("agents", Set.copyOf(marks), "expectedAgents", Set.copyOf(expected)));
		if (audits.replayed(request).isPresent()) return;
		if (!memory.live() && !memory.waiting()) throw ThreadDocumentException.memoryConflict();
		requireAgents(memory, expected);
		if (Set.copyOf(memory.agents()).equals(Set.copyOf(marks))) throw ThreadDocumentException.memoryConflict();
		record(request, setAgents(memory, marks, null), List.of());
	}

	/** @param sharedFrom 함께 쓰기를 승인해 바뀌면 그 요청(후보)의 id. 사람이 바로 바꾸면 null이다 */
	private KnowledgeChange setAgents(Memory memory, List<String> marks, UUID sharedFrom) {
		jdbc.update("update knw_mem set agn = ? where id = ?", marks.toArray(String[]::new), memory.id());
		Map<String, Object> after = new LinkedHashMap<>(Map.of("agents", Set.copyOf(marks)));
		if (sharedFrom != null) after.put("sharedFrom", sharedFrom.toString());
		return new KnowledgeChange(memory.id(), memory.node(), Map.of("agents", Set.copyOf(memory.agents())), after, memory.hash(), memory.hash());
	}

	private static void requireAgents(Memory memory, Set<String> expected) {
		if (!Set.copyOf(memory.agents()).equals(expected)) throw ThreadDocumentException.memoryConflict();
	}

	/** 정해진 순서로 놓는다. 공통이 들면 나머지는 뜻이 없어 공통만 남긴다. 비었거나 모르는 표시면 400이다. */
	static List<String> marks(Set<String> agents) {
		List<String> ordered = KnowledgeDocumentService.agents(agents);
		return ordered.contains(COMMON) ? List.of(COMMON) : ordered;
	}

	/** 옛 기억을 쓰던 전문가에 더한다. */
	static List<String> together(List<String> old, List<String> more) {
		return marks(Stream.concat(old.stream(), more.stream()).collect(Collectors.toSet()));
	}

	/**
	 * 문장과 salt, 반려 이유, 이의 요청의 글을 지운다. 되돌릴 수 없다. 쓰이던 기억이면 취소한 것과 같이 끝내고, 이미 끝난 기억은 상태를 그대로 둔다 —
	 * 대체된 것을 바꾸면 더 오래된 기억이 다시 쓰인다(USABLE). 색인에서는 ETL이 뺀다. 이 문장으로 고쳐 달라던 요청과 받아들여 이 기억이 된 요청은
	 * 다른 기억에 달려 있어도 글을 지운다. 승인하면서 고쳤으면 고치기 전 문장도 찾는다. 그 문장은 어디에도 없어 승인 기록의 해시와 견준다. 이유나
	 * salt가 남으면 변경 기록의 해시로 문장을 맞춰 볼 수 있어 함께 지운다. 이 기억을 함께 쓰거나 시작일만 고쳐 달라던 요청(#617)은 같은 문장을 담고 있어 함께 지운다.
	 * 이 기억을 만든 회의의 줄(#619)도 글을 비운다(unlink).
	 * @param expected 관리자가 보고 있던 상태
	 */
	void purge(UUID tenant, UUID id, UUID requestId, CurrentActor actor, String expected) {
		applied(() -> {
			Memory memory = lock(tenant, id, null);
			KnowledgeRequest request = request(memory, requestId, KnowledgeActor.user(actor.userId()), "DELETED", Map.of("expectedStatus", expected));
			if (audits.replayed(request).isPresent()) return null;
			if (memory.fact() == null || !memory.status().equals(expected)) throw ThreadDocumentException.memoryConflict();
			List<Memory> shares = jdbc.query(SELECT + "m.prv_id = ? and m.fact is not null and (" + SHARED + " or m.apv_at is null and m.fact = ?)"
					+ " order by m.id for update of m", ThreadMemoryService::memory, id, memory.fact());
			// 다른 기억의 요청도 건드리므로 id 순서로 먼저 잠근다. 겹친 완전 삭제가 서로 기다리지 않게 한다.
			List<UUID> objections = jdbc.queryForList("select id from knw_mem_obj where tnn_id = ? and (mem_id = ? or next_mem_id = ? or fact = ?"
					+ " or encode(sha256(convert_to(? || ':' || fact, 'UTF8')), 'hex') in (select bfr_content_hash from knw_adt"
					+ " where tnn_id = ? and trg_kind = 'MEMORY' and trg_id = ? and evt_kind = 'CONFIRMED')) order by id for update",
					UUID.class, tenant, id, id, memory.fact(), memory.salt(), tenant, id);
			List<Related> related = new ArrayList<>(withdrawn(memory, actor));
			KnowledgeChange change = erase(memory);
			shares.forEach(share -> related.add(new Related("DELETED", "DELETED:" + share.id(), erase(share))));
			jdbc.update("update knw_mem_obj set rsn = null, fact = null, salt = null, prc_rsn = null where id = any(?)",
					(Object) objections.toArray(UUID[]::new));
			unlink(memory, Stream.concat(Stream.of(id), shares.stream().map(Memory::id)).toArray(UUID[]::new));
			record(request, change, related);
			return null;
		});
	}

	/**
	 * 완전 삭제하는 기억을 보낸 회의의 줄(#619). 자기 글로 그 기억을 만든 줄은 그 뒤 고쳤어도 글을 비운다. 있던 기억을 함께 쓰려고 이은 줄은 글이 다를 수 있어,
	 * 지우는 문장과 같을 때만 비우고 아니면 이은 것만 끊는다.
	 */
	private void unlink(Memory memory, UUID[] erased) {
		record Line(UUID id, String text, boolean made) {
		}
		// 줄을 고치는 중이면 기다렸다가 고친 글을 본다.
		Map<Boolean, List<UUID>> lines = jdbc.query("select i.id, i.content, exists (select 1 from knw_adt a where a.trg_id = any(?) and " + MADE_BY_LINE
				+ " and a.aft_json ->> 'sharedWith' is null) as made from thr_mtn_item i where i.tnn_id = ? and i.mem_id && ?::uuid[] and i.deleted_at is null"
				+ " order by i.id for no key update of i",
				(rs, row) -> new Line(rs.getObject("id", UUID.class), rs.getString("content"), rs.getBoolean("made")), erased, memory.tenant(), erased).stream()
				.collect(Collectors.partitioningBy(line -> line.made() || collapse(line.text()).equals(memory.fact()),
						Collectors.mapping(Line::id, Collectors.toList())));
		jdbc.update("update thr_mtn_item set " + MeetingService.CLEARED + " where id = any(?)", (Object) lines.get(true).toArray(UUID[]::new));
		jdbc.update("update thr_mtn_item set mem_id = array(select s.mem from unnest(mem_id) with ordinality s(mem, ord) where s.mem <> all(?::uuid[]) order by s.ord)"
				+ " where id = any(?)", erased, lines.get(false).toArray(UUID[]::new));
	}

	private KnowledgeChange erase(Memory memory) {
		String status = Set.of("CANDIDATE", "CONFIRMED").contains(memory.status()) ? "CANCELLED" : memory.status();
		jdbc.update("update knw_mem set status = ?, fact = null, salt = null, rsn = null where id = ?", status, memory.id());
		return new KnowledgeChange(memory.id(), memory.node(), values(memory), Map.of("status", status, "purged", true), memory.hash(), null);
	}

	// ------------------------------------------------------------------ 되돌리기

	/** 대체로 이어진 기억 하나. 되돌리면 이 가운데 둘이 함께 쓰이게 되는지 본다. usable은 앞날에 끝나는 것도 센다(USABLE). */
	private record Kin(UUID id, UUID node, boolean live, boolean usable) {
	}

	/**
	 * 기억마다 대체로 이어진 기억 모두(자신도 든다). 가장 앞의 것까지 올라간 뒤 그 뒤를 이은 것을 모두 찾는다. 취소된 기억이면, 대체하지
	 * 않고 승인해 연결이 끊긴 상대(confirm)와 그 뒤를 이은 것도 같은 노드에 있을 때 함께 찾는다. 어느 쪽이 취소됐든 본다. 무엇을 대체하려 했는지는 저장한 기록에만 남아 있다.
	 */
	private Map<UUID, List<Kin>> families(UUID tenant, Collection<UUID> ids) {
		Map<UUID, List<Kin>> families = new HashMap<>();
		jdbc.query("""
				with recursive earlier as (
					select id as start, id, prv_id from knw_mem where tnn_id = ? and id = any(?)
					union all select e.start, p.id, p.prv_id from knw_mem p join earlier e on p.id = e.prv_id
				), family as (
					select start, id from earlier where prv_id is null
					union all select f.start, s.id from knw_mem s join family f on s.prv_id = f.id
				), apart as (
					select c.id as start, k.id, c.wrk_node_id as node from knw_mem c join knw_mem k on k.tnn_id = c.tnn_id and k.prv_id is null
					join knw_adt a on a.tnn_id = k.tnn_id and a.trg_id = k.id and a.trg_kind = 'MEMORY' and a.evt_kind = 'CREATED'
						and a.aft_json ->> 'replaces' = c.id::text
					where c.tnn_id = ? and c.id = any(?) and c.status = 'CANCELLED'
					union all
					select k.id, c.id, k.wrk_node_id from knw_mem k join knw_adt a on a.tnn_id = k.tnn_id and a.trg_id = k.id and a.trg_kind = 'MEMORY'
						and a.evt_kind = 'CREATED' join knw_mem c on c.tnn_id = k.tnn_id and c.id::text = a.aft_json ->> 'replaces'
					where k.tnn_id = ? and k.id = any(?) and k.status = 'CANCELLED' and k.prv_id is null
					union all select p.start, s.id, p.node from knw_mem s join apart p on s.prv_id = p.id
				) select f.start, m.id, m.wrk_node_id, %s as live, %s as usable
				from (select start, id, null::uuid as node from family union all select start, id, node from apart) f
				join knw_mem m on m.id = f.id and (f.node is null or m.wrk_node_id = f.node)""".formatted(LIVE, USABLE),
				rs -> {
					families.computeIfAbsent(rs.getObject("start", UUID.class), id -> new ArrayList<>())
							.add(new Kin(rs.getObject("id", UUID.class), rs.getObject("wrk_node_id", UUID.class), rs.getBoolean("live"),
									rs.getBoolean("usable")));
				}, tenant, ids.toArray(UUID[]::new), tenant, ids.toArray(UUID[]::new), tenant, ids.toArray(UUID[]::new));
		return families;
	}

	@Override
	public Map<Long, Revert> revertStates(UUID tenant, List<RecordedChange> changes) {
		List<UUID> ids = changes.stream().map(change -> change.entry().targetId()).distinct().toList();
		Map<UUID, Memory> memories = jdbc.query(SELECT + "m.tnn_id = ? and m.id = any(?)", ThreadMemoryService::memory, tenant, ids.toArray(UUID[]::new))
				.stream().collect(Collectors.toMap(Memory::id, Function.identity()));
		Map<UUID, List<Kin>> families = families(tenant, ids);
		Set<UUID> attachable = new HashSet<>(jdbc.queryForList(
				"select id from wrk_node where tnn_id = ? and status = 'ACTIVE' and kind not in ('ROOT', 'COMMON')", UUID.class, tenant));
		Map<Long, Revert> states = new HashMap<>();
		for (RecordedChange change : changes) {
			UUID id = change.entry().targetId();
			states.put(change.entry().seq(), revertState(change, memories.get(id), families.getOrDefault(id, List.of()), attachable::contains));
		}
		return states;
	}

	private static Revert revertState(RecordedChange change, Memory memory, List<Kin> family, Predicate<UUID> attachable) {
		// 완전 삭제했다. 상태만 남아 있어 다시 쓸 문장이 없다.
		if (memory == null || memory.fact() == null) return Revert.DELETED;
		Revert refused = neverReverted(change, memory);
		if (refused != null) return refused;
		List<Kin> others = family.stream().filter(kin -> !kin.id().equals(memory.id())).toList();
		List<Kin> live = others.stream().filter(Kin::live).toList();
		// 취소하거나 되살린 뒤에 옮겼으면 그 기록이 본 조직이 아니다.
		boolean sameNode = memory.node().equals(change.entry().workspaceNodeId());
		Revert state = switch (change.action()) {
			case "NODE_MOVED" -> memory.live() ? change.nodeState(memory.node()) : Revert.CHANGED;
			case "AGENTS_CHANGED" -> memory.live() || memory.waiting() ? change.agentsState(memory.agents()) : Revert.CHANGED;
			case "RESTORED" -> RecordedChange.state(memory.live() && sameNode);
			case "REPLACED" -> RecordedChange.state(memory.status().equals("REPLACED") && live.size() == 1 && live.get(0).node().equals(memory.node())
					&& live.get(0).id().toString().equals(RecordedChange.text(change.after(), "replacedBy")));
			default -> !memory.status().equals("CANCELLED") || !sameNode ? Revert.CHANGED : others.stream().anyMatch(Kin::usable) ? Revert.SUCCEEDED
					: Revert.AVAILABLE;
		};
		if (state != Revert.AVAILABLE || Set.of("RESTORED", "AGENTS_CHANGED").contains(change.action())) return state;
		return attachable.test(change.action().equals("NODE_MOVED") ? change.nodeBefore() : memory.node()) ? state : Revert.NODE_CLOSED;
	}

	/**
	 * 되돌리는 길이 없는 기록이면 그 이유, 있으면 null이다. 대체는 저장 · 승인 · 고치기 어느 길이든 옛 기억에 REPLACED를 남기므로 그 줄에서만
	 * 되돌린다. 승인을 거두는 것은 취소이고, 반려했거나 거두었거나 만료된 요청은 다시 받으면 된다.
	 */
	private static Revert neverReverted(RecordedChange change, Memory memory) {
		String before = RecordedChange.text(change.before(), "status");
		return switch (change.action()) {
			case "NODE_MOVED", "AGENTS_CHANGED", "REPLACED" -> null;
			case "CANCELLED" -> "CONFIRMED".equals(before) ? null : Revert.REQUEST;
			case "REJECTED", "EXPIRED" -> Revert.REQUEST;
			// 되돌리기로 다시 확정한 것이면 다시 취소한다. 그 밖은 대체를 되돌렸거나, 대체했던 기억이 취소돼 되살아난 것이다.
			case "RESTORED" -> "CANCELLED".equals(before) ? null : change.after().has(KnowledgeRevert.REVERTED_SEQ) ? Revert.TOGETHER : Revert.REVIVED;
			case "CREATED" -> "CONFIRMED".equals(RecordedChange.text(change.after(), "status")) && change.after().has("replaces") ? Revert.TOGETHER : Revert.MEMORY;
			// 대체하지 않고 승인했으면 이전 기억과의 연결이 끊겨 있다. 함께 쓰기를 승인한 것은 그 기억의 전문가를 되돌린다.
			case "CONFIRMED" -> memory.previous() != null && !change.after().has("sharedWith") ? Revert.TOGETHER : Revert.MEMORY;
			case "OBJECTION_ACCEPTED" -> Revert.OBJECTION_CLOSED;
			case "OBJECTED", "OBJECTION_REJECTED" -> Revert.MEMORY;
			case "DELETED" -> Revert.DELETED;
			default -> Revert.UNSUPPORTED;
		};
	}

	/**
	 * 대체, 취소, 옮기기, 전문가 바꾸기를 되돌린다. 행을 새로 만들지 않고 상태나 노드, 전문가만 바꾸므로 등급(#545)은 그대로다. 받아들인 이의 요청은 다시 열지 않는다.
	 * 이어진 기억이 있는 노드를 모두 잠근다 — 옮긴 기억은 노드가 달라, 자기 노드만 잠그면 겹친 요청이 둘을 함께 되살릴 수 있다.
	 */
	@Override
	public void revert(KnowledgeRevert revert) {
		RecordedChange change = revert.change();
		UUID tenant = change.entry().tenantId();
		UUID id = change.entry().targetId();
		UUID to = change.action().equals("NODE_MOVED") ? change.nodeBefore() : null;
		applied(() -> {
			Set<UUID> nodes = new HashSet<>();
			if (to != null) nodes.add(to);
			families(tenant, List.of(id)).getOrDefault(id, List.of()).forEach(kin -> nodes.add(kin.node()));
			Memory memory = lockAll(tenant, id, nodes);
			KnowledgeRequest request = revert.request(switch (change.action()) {
				case "NODE_MOVED", "AGENTS_CHANGED" -> change.action();
				case "RESTORED" -> "CANCELLED";
				default -> "RESTORED";
			});
			if (audits.replayed(request).isPresent()) return null;
			List<Kin> family = families(tenant, List.of(id)).get(id);
			if (family.stream().anyMatch(kin -> !nodes.contains(kin.node()))) throw new NodeChanged();
			KnowledgeRevert.require(revertState(change, memory, family, node -> lockNode(node).attachable()));
			switch (change.action()) {
				case "NODE_MOVED" -> record(request, revert.mark(moved(memory, to)), List.of());
				case "AGENTS_CHANGED" -> record(request, revert.mark(setAgents(memory, marks(RecordedChange.agents(change.before())), null)), List.of());
				case "RESTORED" -> {
					// 이어진 기억이 하나도 쓰이지 않던 때로 돌아간다. 취소(withdrawn)와 달리 이전 기억을 되살리지 않는다.
					jdbc.update("update knw_mem set status = 'CANCELLED' where id = ?", id);
					record(request, revert.mark(changed(memory, "CANCELLED")), closeObjections(memory, revert.actor(), null));
				}
				default -> {
					jdbc.update("update knw_mem set status = 'CONFIRMED', vld_unt = null where id = ?", id);
					List<Related> related = new ArrayList<>();
					if (change.action().equals("REPLACED")) family.stream().filter(kin -> kin.live() && !kin.id().equals(id))
							.forEach(next -> related.addAll(replace(find(next.id()), memory, revert.actor())));
					record(request, revert.mark(changed(memory, "CONFIRMED")), related);
				}
			}
			return null;
		});
	}

	// ------------------------------------------------------------------ 이의 요청

	/** 이의 요청 하나. 글은 완전 삭제하면 비어 있다. 다른 기억을 완전 삭제했을 때는 열린 채로 글만 비기도 한다. */
	private record Objection(UUID id, String reason, String fact, String salt, String status, String processedReason) {

		String hash() {
			return salt == null ? null : hashOf(salt, reason + "\n" + (fact == null ? "" : fact));
		}
	}

	/**
	 * 노드의 관리자가 방에서 틀린 기억을 바로 거둔다. fact가 있으면 그 문장으로 대체한다. 그사이 권한이 없어졌으면 403이다. 기밀로 다루는 기억의 새 문장은
	 * 회사 관리자가 확인해야 해서 역시 403이다 — 화면은 이의 요청으로 보낸다(RoomMemoriesView.Action). expected는 cancel, from은 withdraw와 같다.
	 */
	void correct(UUID threadId, UUID id, UUID requestId, CurrentActor actor, String expected, UUID from, String fact) {
		String text = fact == null ? null : text(fact);
		applied(() -> {
			Memory memory = lockInRoom(threadId, actor, id);
			if (!manages(actor, memory.node()) || (text != null && memory.treatedAs() == Grade.SECRET))
				throw new ResponseStatusException(HttpStatus.FORBIDDEN);
			Map<String, Object> asked = Map.of("expectedStatus", expected, "expectedNodeId", from.toString());
			KnowledgeRequest request = text == null ? cancelling(memory, requestId, actor, asked) : rewriting(memory, requestId, actor, asked);
			if (text == null ? audits.replayed(request).isPresent() : rewritten(request, text)) return null;
			if (!memory.status().equals(expected) || !memory.node().equals(from)) throw ThreadDocumentException.memoryConflict();
			if (text == null) cancel(memory, request, actor);
			else rewrite(memory, request, actor, text);
			return null;
		});
	}

	/** 방의 참여자가 틀렸다고 알린다. 처리될 때까지 기억은 그대로 쓰인다. */
	void object(UUID threadId, UUID id, UUID requestId, CurrentActor actor, String why, String fact) {
		String reason = text(why);
		String proposed = fact == null ? null : text(fact);
		applied(() -> {
			Memory memory = lockInRoom(threadId, actor, id);
			KnowledgeRequest request = request(memory, requestId, KnowledgeActor.user(actor.userId()), "OBJECTED",
					Map.of("roomId", threadId.toString(), "proposed", proposed != null));
			// 재전송이 앞서 남긴 글과 비교할 수 있게, 요청에서 정해지는 id를 쓴다.
			UUID objection = derived("objection:" + memory.tenant() + ":" + actor.userId(), requestId);
			if (audits.replayed(request).isPresent()) {
				Objection before = objection(objection);
				requireSame(reason, before.reason());
				if (proposed != null) requireSame(proposed, before.fact());
				return null;
			}
			if (!memory.live()) throw ThreadDocumentException.memoryConflict();
			if (Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from knw_mem_obj where mem_id = ? and user_id = ? and status = 'OPEN')",
					Boolean.class, id, actor.userId()))) throw ThreadDocumentException.memoryObjectionOpen();
			jdbc.update("insert into knw_mem_obj(id, tnn_id, mem_id, user_id, thr_id, rsn, fact, salt) values (?, ?, ?, ?, ?, ?, ?, ?)", objection,
					memory.tenant(), id, actor.userId(), threadId, reason, proposed, salt());
			record(request, new KnowledgeChange(id, memory.node(), null, Map.of("objectionId", objection.toString(), "objection", "OPEN",
					"proposed", proposed != null), null, objection(objection).hash()), List.of());
			return null;
		});
	}

	/** 이의 요청을 받아들이지 않는다. 받아들이는 길은 withdraw와 rewrite다. */
	void rejectObjection(UUID tenant, UUID objection, UUID requestId, CurrentActor actor, String why) {
		String reason = text(why);
		applied(() -> {
			UUID id = jdbc.queryForList("select mem_id from knw_mem_obj where id = ? and tnn_id = ?", UUID.class, objection, tenant).stream().findFirst()
					.orElseThrow(ThreadMemoryService::notFound);
			Memory memory = lock(tenant, id, null);
			KnowledgeRequest request = request(memory, requestId, KnowledgeActor.user(actor.userId()), "OBJECTION_REJECTED", objectionValue(objection));
			Objection before = objection(objection);
			if (audits.replayed(request).isPresent()) {
				requireSame(reason, before.processedReason());
				return null;
			}
			requireOpen(memory, objection);
			jdbc.update("update knw_mem_obj set status = 'REJECTED', prc_user_id = ?, prc_rsn = ?, prc_at = now() where id = ?", actor.userId(), reason,
					objection);
			KnowledgeChange change = processed(memory, before, "REJECTED");
			if (before.salt() != null) change.after().put("reasonHash", hashOf(before.salt(), reason));
			record(request, change, List.of());
			return null;
		});
	}

	/** 기억이 끝나면 그 기억의 열린 이의 요청은 반영된 것이다. 이의 요청의 상태는 기억 행을 잠근 채로만 바꾼다. next는 받아들여 새로 생긴 기억이다. */
	private List<Related> closeObjections(Memory memory, CurrentActor actor, UUID next) {
		// 다른 기억을 완전 삭제하는 쪽(purge)도 이 행들을 잠글 수 있다. 같은 순서로 잠가 서로 기다리지 않게 한다.
		List<UUID> open = jdbc.queryForList("select id from knw_mem_obj where mem_id = ? and status = 'OPEN' order by id for update", UUID.class,
				memory.id());
		return jdbc.query("update knw_mem_obj set status = 'ACCEPTED', prc_user_id = ?, prc_at = now(), next_mem_id = ? where id = any(?) returning *",
				ThreadMemoryService::objection, actor.userId(), next, open.toArray(UUID[]::new)).stream()
				.map(closed -> new Related("OBJECTION_ACCEPTED", "OBJECTION_ACCEPTED:" + closed.id(), processed(memory, closed, "ACCEPTED"))).toList();
	}

	private static KnowledgeChange processed(Memory memory, Objection objection, String status) {
		return new KnowledgeChange(memory.id(), memory.node(), Map.of("objectionId", objection.id().toString(), "objection", "OPEN"),
				new LinkedHashMap<>(Map.of("objectionId", objection.id().toString(), "objection", status)), objection.hash(), objection.hash());
	}

	private Objection objection(UUID id) {
		return jdbc.queryForObject("select * from knw_mem_obj where id = ?", ThreadMemoryService::objection, id);
	}

	private static Objection objection(ResultSet rs, int row) throws SQLException {
		return new Objection(rs.getObject("id", UUID.class), rs.getString("rsn"), rs.getString("fact"), rs.getString("salt"), rs.getString("status"),
				rs.getString("prc_rsn"));
	}

	/** 보고 처리하는 이의 요청이 아직 열려 있어야 한다. */
	private void requireOpen(Memory memory, UUID objection) {
		if (objection != null && jdbc.queryForList("select 1 from knw_mem_obj where id = ? and mem_id = ? and status = 'OPEN'", objection, memory.id())
				.isEmpty()) throw ThreadDocumentException.memoryConflict();
	}

	/** 관리자가 보고 처리한 것. */
	private static Map<String, Object> seen(UUID from, UUID objection) {
		Map<String, Object> values = objectionValue(objection);
		values.put("expectedNodeId", from.toString());
		return values;
	}

	private static Map<String, Object> objectionValue(UUID objection) {
		return new HashMap<>(objection == null ? Map.of() : Map.of("objectionId", objection.toString()));
	}

	// ------------------------------------------------------------------ 방 기억 목록

	/** 이 방에서 쓰일 수 있는 기억과, 보는 사람이 이 방에서 남긴 요청. 1:1 방에는 없다(404). */
	RoomMemoriesView inRoom(UUID threadId, CurrentActor viewer) {
		return transactions.execute(tx -> {
			Thr room = collabRoom(threadId, viewer);
			UUID tenant = room.getTenantId();
			boolean savable = savable(room.getWorkspaceNodeId());
			Map<UUID, Boolean> managed = new HashMap<>();
			List<RoomMemoriesView.Usable> usable = jdbc.query(IN_ROOM.formatted("m.*, n.name as node_name, " + LIVE + " as live, " + WAITING
					+ " as waiting, (select p.fact from knw_mem p where p.id = m.prv_id and p.wrk_node_id = m.wrk_node_id and p.status = 'REPLACED') as revives,"
					+ " exists(select 1 from knw_mem_obj o where o.mem_id = m.id and o.user_id = ? and o.status = 'OPEN') as objected")
					+ " and " + USABLE + " order by m.created_at desc, m.id", (rs, row) -> {
						Memory memory = memory(rs, row);
						Instant until = instant(rs, "vld_unt");
						RoomMemoriesView.Action action = !memory.live() ? null
								: !managed.computeIfAbsent(memory.node(), node -> manages(viewer, node)) ? RoomMemoriesView.Action.OBJECT
										: memory.treatedAs() == Grade.SECRET ? RoomMemoriesView.Action.WITHDRAW : RoomMemoriesView.Action.DIRECT;
						return new RoomMemoriesView.Usable(memory.id(), memory.node(), memory.agents(), rs.getString("node_name"), memory.fact(),
								day(memory.createdAt()), startsOn(memory),
								until == null ? null : day(until), memory.status(), action,
								action != null && action != RoomMemoriesView.Action.OBJECT ? rs.getString("revives") : null, rs.getBoolean("objected"));
					}, viewer.userId(), threadId);
			// 승인된 것은 다른 사람이 승인했을 때만 요청의 결과다. 관리자가 바로 저장한 것은 요청이 아니다.
			List<RoomMemoriesView.Request> requests = jdbc.query("select m.*, n.name as node_name, m.status = 'CANDIDATE' and m.exp_at <= now() as overdue,"
					+ " " + SHARE + " as share, exists(select 1 from knw_mem p where p.id = m.prv_id and " + PREVIOUS_LIVE
					+ " and p.wrk_node_id = m.wrk_node_id) as replaces"
					+ " from knw_mem m join wrk_node n on n.id = m.wrk_node_id where m.tnn_id = ? and m.thr_id = ? and m.user_id = ?"
					+ " and (m.status in ('CANDIDATE', 'REJECTED', 'EXPIRED') or (m.status = 'CONFIRMED' or " + SHARED + " and " + SHARING
					+ ") and m.apv_user_id <> m.user_id or (m.fact is null and m.apv_at is null)) order by m.created_at desc, m.id limit " + REQUESTS,
					(rs, row) -> new RoomMemoriesView.Request(rs.getObject("id", UUID.class), KnowledgeDocumentService.agents(rs),
							rs.getString("node_name"), rs.getString("fact"), rs.getBoolean("overdue") ? "EXPIRED"
									: rs.getString("status").equals("REPLACED") ? "CONFIRMED" : rs.getString("status"),
							rs.getString("rsn"), day(instant(rs, "created_at")),
							rs.getString("status").equals("CANDIDATE") ? day(instant(rs, "exp_at")) : null,
							rs.getBoolean("replaces") && !rs.getBoolean("share"), rs.getBoolean("share")),
					tenant, threadId, viewer.userId());
			List<RoomMemoriesView.Objection> objections = jdbc.query("select o.*, m.fact as memory_fact from knw_mem_obj o join knw_mem m on m.id = o.mem_id"
					+ " where o.tnn_id = ? and o.thr_id = ? and o.user_id = ? order by o.created_at desc, o.id limit " + REQUESTS,
					(rs, row) -> new RoomMemoriesView.Objection(rs.getObject("id", UUID.class), rs.getString("memory_fact"), rs.getString("rsn"),
							rs.getString("fact"), rs.getString("status"), rs.getString("prc_rsn"), day(instant(rs, "created_at"))),
					tenant, threadId, viewer.userId());
			return new RoomMemoriesView(savable, usable, requests, objections);
		});
	}

	/** 이 노드의 방에서 기억을 남길 수 있는가. */
	boolean savable(UUID node) {
		return enabled() && !jdbc.queryForList("select 1 from wrk_node where id = ? and status = 'ACTIVE' and kind not in ('ROOT', 'COMMON')", node).isEmpty();
	}

	private Thr collabRoom(UUID threadId, CurrentActor actor) {
		Thr room = rooms.access(threadId, actor);
		if (room.getKind() != ThrKind.COLLAB) throw notFound();
		return room;
	}

	/** 방의 노드 경로에 붙어 있고 확정된 적이 있는 기억만 잠근다. 다른 사람의 후보는 있는지도 알리지 않는다(404). */
	private Memory lockInRoom(UUID threadId, CurrentActor actor, UUID id) {
		Memory memory = lock(collabRoom(threadId, actor).getTenantId(), id, null);
		if (!approvedInRoom(threadId, id)) throw notFound();
		return memory;
	}

	private boolean approvedInRoom(UUID threadId, UUID id) {
		return !jdbc.queryForList(IN_ROOM.formatted("m.id") + " and m.id = ? and m.apv_at is not null", UUID.class, threadId, id).isEmpty();
	}

	// ------------------------------------------------------------------ 답변에 쓰기

	private record Usable(UUID tenant, MemoryRecall.Memory memory, boolean indexed, boolean overdue) {
	}

	/**
	 * 이 방에서 이 전문가가 쓸 수 있는 기억 가운데 질문과 관련된 것. agent가 null이면({@code @AI}) 공통만이다. 오류를 내지 않는다 — 시간을
	 * 넘기거나 실패하면 빠졌다고 남기고 기억 없이 답하게 한다.
	 */
	Mono<MemoryRecall> recall(UUID thread, CurrentActor actor, Agent agent, String question) {
		String text = question(question);
		if (!enabled() || text.isEmpty()) return Mono.just(MemoryRecall.NONE);
		// 시간을 넘겨도 DB 조회는 끝까지 둔다(cache). 권한 정책을 다시 읽는 중에 끊기면 잠시 동안 모든 권한 확인이 실패한다.
		return Mono.fromCallable(() -> usable(thread, actor, agent)).subscribeOn(Schedulers.boundedElastic()).cache()
				.flatMap(usable -> usable.isEmpty() ? Mono.just(MemoryRecall.NONE)
						: Mono.fromCallable(() -> relevant(thread, usable, text)).subscribeOn(searches))
				.timeout(recallTimeout)
				.onErrorResume(error -> {
					// DB 오류 문구에는 행의 문장이 실릴 수 있어 종류만 남긴다.
					log.warn("기억 빠짐 — 기억 없이 답한다 threadId={} cause={}", thread, error.getClass().getSimpleName());
					return Mono.just(MemoryRecall.MISSED);
				});
	}

	/** 기억을 찾을 때 쓰는 질문. 함께 보일 문서도 이것으로 찾는다. 멘션은 모든 기억에 똑같이 붙는 말이라 뺀다. */
	static String question(String prompt) {
		String text = Normalizer.normalize(collapse(AiMentionParser.parse(prompt).prompt()), Normalizer.Form.NFC);
		return text.codePointCount(0, text.length()) <= MAX_QUESTION_CHARS ? text : text.substring(0, text.offsetByCodePoints(0, MAX_QUESTION_CHARS));
	}

	/**
	 * 방의 노드에서 ROOT까지에 붙은 지금 맞는 기억(USABLE). 부른 사람의 권한으로 거르지 않는다(KnowledgeScopeService와 같다) — 방에 들어올 수 있는지만 본다.
	 */
	private List<Usable> usable(UUID thread, CurrentActor actor, Agent agent) {
		String[] marks = agent == null ? new String[] { COMMON } : new String[] { agent.key(), COMMON };
		return transactions.execute(tx -> {
			rooms.access(thread, actor);
			Instant now = Instant.now();
			return jdbc.query(IN_ROOM.formatted("m.*, n.name as node_name, (m.idx_status = 'DONE' and m.emb_mdl is not distinct from ?) as indexed,"
					+ " m.apv_at < now() - make_interval(secs => ?) as overdue") + " and m.agn && ?::text[] and " + USABLE,
					(rs, row) -> {
						Instant from = rs.getObject("vld_from", OffsetDateTime.class).toInstant();
						return new Usable(rs.getObject("tnn_id", UUID.class), new MemoryRecall.Memory(rs.getObject("id", UUID.class),
								rs.getString("fact"), KnowledgeDocumentService.agents(rs), rs.getString("node_name"),
								LocalDate.ofInstant(rs.getObject("created_at", OffsetDateTime.class).toInstant(), zone),
								from.isAfter(now) ? LocalDate.ofInstant(from, zone) : null, 0, grade(rs)),
								rs.getBoolean("indexed"), rs.getBoolean("overdue"));
					},
					searcher.model(), INDEX_LAG.toSeconds(), thread, marks);
		});
	}

	/** 색인은 어느 기억이 관련됐는지만 고른다. 문장은 DB에서 읽은 것을 쓴다. */
	private MemoryRecall relevant(UUID thread, List<Usable> usable, String question) {
		boolean missed = usable.stream().anyMatch(each -> !each.indexed() && each.overdue());
		if (missed) log.warn("기억 빠짐 — 색인되지 않은 기억이 있다 threadId={}", thread);
		Map<UUID, MemoryRecall.Memory> indexed = usable.stream().filter(Usable::indexed).map(Usable::memory)
				.collect(Collectors.toMap(MemoryRecall.Memory::id, Function.identity()));
		try {
			return new MemoryRecall(searcher.relevant(usable.get(0).tenant(), indexed.keySet(), question).stream()
					.filter(found -> indexed.containsKey(found.id())).map(found -> indexed.get(found.id()).scored(found.score())).toList(), missed);
		} catch (RagUnavailableException unavailable) {
			log.warn("기억 빠짐 — 기억 없이 답한다 threadId={}: {}", thread, unavailable.getMessage());
			return MemoryRecall.MISSED;
		}
	}

	/** 답변에 쓰인 기억이 어디서 나왔는지. saver는 저장한 사람의 로그인 식별자다. 화면에 내보내지 않는다. */
	record Origin(String saver, MemorySource.RoomState roomState, UUID thread, String title) {
	}

	/** 지금 보는 방의 답변에 쓰였거나 쓰일 수 있는 기억만 알려준다. 다른 방의 기억이면 있는지도 알리지 않는다(404). */
	Origin origin(UUID threadId, UUID id, CurrentActor viewer) {
		record Row(UUID tenant, UUID thread, String saver) {
		}
		Row found = transactions.execute(tx -> {
			UUID tenant = rooms.access(threadId, viewer).getTenantId();
			return jdbc.query("select m.tnn_id, m.thr_id, u.keycloak_subj from knw_mem m join app_user u on u.id = m.user_id where m.id = ? and m.tnn_id = ?"
					+ " and (exists (select 1 from knw_mem_use s join msg a on a.id = s.msg_id where s.mem_id = m.id and a.thr_id = ?)"
					+ " or exists (" + IN_ROOM.formatted("1") + " and h.kind = 'COLLAB' and m.id = ? and " + USABLE + "))",
					(rs, row) -> new Row(rs.getObject("tnn_id", UUID.class), rs.getObject("thr_id", UUID.class), rs.getString("keycloak_subj")),
					id, tenant, threadId, threadId, id).stream().findFirst().orElseThrow(ThreadMemoryService::notFound);
		});
		Room room = room(found.thread(), viewer);
		return new Origin(found.saver(), room.state(), room.id(), room.title());
	}

	/** 방 하나를 보는 사람에게 어디까지 알릴지. id와 제목은 볼 수 있을 때만 있다. */
	record Room(MemorySource.RoomState state, UUID id, String title) {
	}

	Room room(UUID threadId, CurrentActor viewer) {
		if (jdbc.queryForList("select id from thr where id = ?", threadId).isEmpty()) return new Room(MemorySource.RoomState.DELETED, null, null);
		try {
			Thr room = transactions.execute(tx -> rooms.access(threadId, viewer));
			return new Room(MemorySource.RoomState.VISIBLE, room.getId(), room.getTitle());
		} catch (ResponseStatusException hidden) {
			return new Room(MemorySource.RoomState.HIDDEN, null, null);
		}
	}

	// ------------------------------------------------------------------ 조회

	/** 답변마다 저장한 기억을 저장한 순서대로. 완전 삭제됐거나 관리자가 승인하면서 고쳤거나 옮긴 것은 뺀다 — 이 방에서 한 말이 아니다. 회의 기록에서 보낸 것(#619)도 그 답변이 저장한 것이 아니다. 읽지 못하면 비워 둔다 — 대화 이력까지 막지 않는다. */
	Map<UUID, List<MemoryView>> byAnswer(Collection<UUID> answers, String subject) {
		if (answers.isEmpty()) return Map.of();
		record Row(UUID answer, Memory memory, String nodeName, String saver, Boolean sharing) {
		}
		try {
			List<Row> rows = jdbc.query("select m.*, " + LIVE + " as live, " + WAITING + " as waiting, n.name as node_name, u.keycloak_subj, case when "
					+ SHARE + " then " + SHARING + " end as sharing"
					+ " from knw_mem m join wrk_node n on n.id = m.wrk_node_id join app_user u on u.id = m.user_id"
					+ " where m.ans_msg_id = any(?) and m.fact is not null and not m.edt"
					+ " and not exists (select 1 from knw_mem p where p.id = m.prv_id and p.ans_msg_id = m.ans_msg_id) and not " + FROM_MEETING
					+ " order by m.created_at, m.id",
					(rs, row) -> new Row(rs.getObject("ans_msg_id", UUID.class), memory(rs, row), rs.getString("node_name"), rs.getString("keycloak_subj"),
							rs.getObject("sharing", Boolean.class)),
					(Object) answers.toArray(UUID[]::new));
			Map<UUID, Boolean> managed = new HashMap<>();
			Map<UUID, List<MemoryView>> views = new HashMap<>();
			for (Row row : rows) {
				boolean mine = subject != null && (row.saver().equals(subject)
						|| managed.computeIfAbsent(row.memory().node(), node -> manages(subject, node)));
				views.computeIfAbsent(row.answer(), answer -> new ArrayList<>()).add(view(row.memory(), row.nodeName(), mine, row.sharing()));
			}
			return views;
		} catch (DataAccessException error) {
			log.warn("답변이 저장한 기억을 읽지 못했다: {}", error.getClass().getSimpleName());
			return Map.of();
		}
	}

	/**
	 * 이 가운데 지금 쓰이지 않는 기억(이슈 #625). USABLE의 반대다. USABLE로 바로 물으면 유효 종료가 남은 대체마다 표를 훑으므로, 그런 것만 모아 뒤를
	 * 이은 기억을 한 번에 찾는다. 읽지 못하면 비워 둔다 — 대화 이력까지 막지 않는다.
	 */
	Set<UUID> ended(Collection<UUID> memories) {
		if (memories.isEmpty()) return Set.of();
		try {
			Set<UUID> ended = new HashSet<>();
			List<UUID> kept = new ArrayList<>();
			jdbc.query("select m.id, " + KEPT + " as kept from knw_mem m where m.id = any(?) and " + LIVE + " is not true", rs -> {
				(rs.getBoolean("kept") ? kept : ended).add(rs.getObject("id", UUID.class));
			}, (Object) memories.toArray(UUID[]::new));
			if (!kept.isEmpty())
				ended.addAll(jdbc.queryForList("with recursive successor as (select prv_id as origin, id, vld_from, vld_unt from knw_mem where prv_id = any(?) and "
						+ SUCCEEDS + " union all select p.origin, s.id, s.vld_from, s.vld_unt from knw_mem s join successor p on s.prv_id = p.id where s."
						+ SUCCEEDS + ") select distinct origin from successor where " + STARTED, UUID.class, (Object) kept.toArray(UUID[]::new)));
			return ended;
		} catch (DataAccessException error) {
			log.warn("근거로 쓴 기억의 상태를 읽지 못했다: {}", error.getClass().getSimpleName());
			return Set.of();
		}
	}

	/** @param sharing 함께 쓰기 요청이면 지금 함께 쓰는가(sharing). 아니면 null이다 */
	private static MemoryView view(Memory memory, String nodeName, boolean mine, Boolean sharing) {
		// 승인된 함께 쓰기는 끝난 행이라, 지금 상태는 함께 쓰는 기억을 따른다.
		String status = sharing != null && memory.status().equals("REPLACED") ? sharing ? "CONFIRMED" : "CANCELLED" : memory.status();
		return new MemoryView(memory.id(), memory.agents(), nodeName, memory.fact(), status,
				memory.grade() == Grade.SECRET, mine && (memory.live() || memory.waiting()), sharing != null);
	}

	/** 함께 쓰기 요청이면 지금 함께 쓰는지, 아니면 null이다. */
	private Boolean sharing(UUID id) {
		return jdbc.queryForObject("select case when " + SHARE + " then " + SHARING + " end from knw_mem m where m.id = ?", Boolean.class, id);
	}

	// ------------------------------------------------------------------ 공통

	/**
	 * 동시에 온 같은 요청에 졌으면 한 번 더 한다. 그때는 앞 결과를 찾아 돌려주고, 다른 이유로 실패했으면 같은 예외가 다시 난다. 기억이 그사이
	 * 옮겨졌을 때도 그렇다 — 옮긴 것이 이 요청의 앞 시도일 수 있다.
	 */
	private <T> T applied(Supplier<T> work) {
		try {
			return transactions.execute(tx -> work.get());
		} catch (KnowledgeChangeReplayedException | DataIntegrityViolationException | NodeChanged lost) {
			try {
				return transactions.execute(tx -> work.get());
			} catch (NodeChanged again) {
				throw ThreadDocumentException.memoryConflict();
			}
		}
	}

	/**
	 * 옛 기억을 끝내고 열린 이의 요청을 닫는다. 유효 종료는 새 기억의 유효 시작이되 옛 기억의 시작보다 앞서지 않는다. 대체를 되돌려 앞의 기억에
	 * 자리를 내주는 것이면 시작보다 앞서 끝낸다. 보통의 대체는 그렇게 끝나지 않으므로, 이것으로 되돌려 끝난 것을 가린다(USABLE).
	 */
	private List<Related> replace(Memory old, Memory next, CurrentActor actor) {
		List<Related> related = new ArrayList<>(closeObjections(old, actor, next.id()));
		boolean undone = next.id().equals(old.previous());
		Instant until = undone ? old.validFrom().minusMillis(1) : next.validFrom().isAfter(old.validFrom()) ? next.validFrom() : old.validFrom();
		jdbc.update("update knw_mem set status = 'REPLACED', vld_unt = ? where id = ?", OffsetDateTime.ofInstant(until, ZoneOffset.UTC), old.id());
		KnowledgeChange change = changed(old, "REPLACED");
		change.after().put("validUntil", until.toString());
		change.after().put("replacedBy", next.id().toString());
		related.add(new Related("REPLACED", "REPLACED", change));
		return related;
	}

	/** 한 요청이 함께 바꾼 것. 요청 키 하나는 기록 한 줄이라 key로 키를 따로 만든다. */
	private record Related(String action, String key, KnowledgeChange change) {
	}

	/** 행을 모두 바꾼 뒤에 부른다(KnowledgeAuditWriter 머리말). */
	private void record(KnowledgeRequest request, KnowledgeChange change, List<Related> related) {
		audits.record(request, change);
		for (Related each : related)
			audits.record(new KnowledgeRequest(request.tenantId(), derived(each.key(), request.key()), request.actor(), KnowledgeTargetKind.MEMORY,
					each.change().targetId(), each.action(), null, Map.of("cause", request.key().toString())), each.change());
	}

	/** @param line 보낸 회의의 줄. 회의 기록에서 보내지 않았으면 null이다 */
	private static KnowledgeChange created(Memory saved, Memory replaced, UUID line) {
		Map<String, Object> after = graded(values(saved), saved);
		after.put("agents", Set.copyOf(saved.agents()));
		after.put("nodeId", saved.node().toString());
		after.put("validFrom", saved.validFrom().toString());
		if (replaced != null) after.put("replaces", replaced.id().toString());
		if (line != null) after.putAll(Map.of("meeting", true, "lineId", line.toString()));
		return new KnowledgeChange(saved.id(), saved.node(), null, after, null, saved.hash());
	}

	private static KnowledgeChange changed(Memory memory, String status) {
		return new KnowledgeChange(memory.id(), memory.node(), values(memory), new LinkedHashMap<>(Map.of("status", status)), memory.hash(),
				memory.hash());
	}

	private static Map<String, Object> values(Memory memory) {
		return new LinkedHashMap<>(Map.of("status", memory.status()));
	}

	/** 저장하고 승인한 기록에 등급을 남긴다. 요청의 값이 아니라 서버가 정한 값이라 요청 지문에는 넣지 않는다. */
	private static Map<String, Object> graded(Map<String, Object> values, Memory memory) {
		if (memory.grade() != null) values.put("grade", memory.grade().name());
		return values;
	}

	private static KnowledgeRequest request(Memory memory, UUID key, KnowledgeActor actor, String action, Map<String, Object> asked) {
		return new KnowledgeRequest(memory.tenant(), key, actor, KnowledgeTargetKind.MEMORY, memory.id(), action, null, asked);
	}

	/**
	 * 고객사를 잠그고, 기억이 붙은 노드와 함께 잠글 노드(옮길 곳 등)를 id 순서로 잠근 뒤 기억을 잠근다. 두 요청이 서로 반대로 옮겨도 멈추지 않는다.
	 * 그사이 노드가 바뀌었으면 처음부터 다시 한다(applied).
	 */
	private Memory lock(UUID tenant, UUID id, UUID target) {
		return lockAll(tenant, id, target == null ? Set.of() : Set.of(target));
	}

	private Memory lockAll(UUID tenant, UUID id, Set<UUID> targets) {
		if (jdbc.queryForList("select id from tnn where id = ? and status = 'ACTIVE' for share", tenant).isEmpty()) throw notFound();
		UUID node = jdbc.queryForList("select wrk_node_id from knw_mem where id = ? and tnn_id = ?", UUID.class, id, tenant).stream().findFirst()
				.orElseThrow(ThreadMemoryService::notFound);
		for (UUID target : targets)
			if (jdbc.queryForList("select 1 from wrk_node where id = ? and tnn_id = ?", target, tenant).isEmpty()) throw notFound();
		Stream.concat(Stream.of(node), targets.stream()).distinct().sorted().forEach(this::lockNode);
		Memory memory = jdbc.queryForObject(SELECT + "m.id = ? for update of m", ThreadMemoryService::memory, id);
		if (!memory.node().equals(node)) throw new NodeChanged();
		return memory;
	}

	private void requireAttachable(UUID node) {
		if (!lockNode(node).attachable()) throw ThreadDocumentException.memoryNodeNotAttachable();
	}

	/** 요청 지문에 넣을 수 없는 글이라 여기서 비교한다(KnowledgeAuditWriter 머리말). 완전 삭제했으면 비교할 글이 없다. */
	private static void requireSame(String asked, String stored) {
		if (stored != null && !stored.equals(asked)) throw new KnowledgeRequestConflictException();
	}

	private Node lockNode(UUID id) {
		return jdbc.queryForObject("select name, kind, status from wrk_node where id = ? for no key update",
				(rs, row) -> new Node(id, rs.getString("name"), rs.getString("kind").equals("COMMON"),
						rs.getString("status").equals("ACTIVE") && !Set.of("ROOT", "COMMON").contains(rs.getString("kind"))), id);
	}

	private Memory find(UUID id) {
		return jdbc.queryForObject(SELECT + "m.id = ?", ThreadMemoryService::memory, id);
	}

	boolean manages(CurrentActor actor, UUID node) {
		return manages(actor.subject(), node);
	}

	/** 판정 스위치가 꺼진 배포에서 늘 허용하는 WorkspaceAuthorizer는 쓰지 않는다. 그러면 누구나 확정하게 된다. */
	private boolean manages(String subject, UUID node) {
		return nodes.findById(node).filter(found -> managers.hasDirectManage(subject, found)).isPresent();
	}

	private static Memory memory(ResultSet rs, int row) throws SQLException {
		return new Memory(rs.getObject("id", UUID.class), rs.getObject("tnn_id", UUID.class), rs.getObject("wrk_node_id", UUID.class),
				KnowledgeDocumentService.agents(rs), rs.getString("fact"), rs.getString("salt"), rs.getString("status"),
				rs.getObject("thr_id", UUID.class), rs.getObject("user_id", UUID.class), rs.getObject("created_at", OffsetDateTime.class).toInstant(),
				rs.getObject("vld_from", OffsetDateTime.class).toInstant(), rs.getObject("prv_id", UUID.class), rs.getBoolean("edt"),
				grade(rs), rs.getBoolean("live"), rs.getBoolean("waiting"));
	}

	private static Grade grade(ResultSet rs) throws SQLException {
		String grade = rs.getString("grd");
		return grade == null ? null : Grade.valueOf(grade);
	}

	/** 공백을 하나로 모아 저장한다. 그래서 같은 문장인지는 글자 그대로 비교하면 된다. */
	static String clean(String fact) {
		String text = collapse(fact);
		if (text.codePoints().noneMatch(Character::isLetterOrDigit)) throw new Refused("저장할 문장이 비어 있습니다.");
		if (text.chars().anyMatch(Character::isISOControl)) throw new Refused("저장할 문장에 쓸 수 없는 글자가 있습니다.");
		if (text.codePointCount(0, text.length()) > MAX_FACT_CHARS)
			throw new Refused("저장할 문장이 " + MAX_FACT_CHARS + "자를 넘습니다. 짧은 사실 문장 하나로 줄여야 합니다.");
		return text;
	}

	/** 사람이 적은 문장이나 이유. 저장 도구와 같은 규칙이고, 어긋나면 400이다. */
	private static String text(String written) {
		try {
			return clean(written);
		} catch (Refused refused) {
			throw ThreadDocumentException.memoryTextInvalid();
		}
	}

	private static String salt() {
		byte[] random = new byte[16];
		RANDOM.nextBytes(random);
		return HexFormat.of().formatHex(random);
	}

	private LocalDate day(Instant at) {
		return LocalDate.ofInstant(at, zone);
	}

	private static Instant instant(ResultSet rs, String column) throws SQLException {
		OffsetDateTime at = rs.getObject(column, OffsetDateTime.class);
		return at == null ? null : at.toInstant();
	}

	static String collapse(String text) {
		return text == null ? "" : text.replaceAll("[\\s\\p{Z}]+", " ").strip();
	}

	private static UUID uuid(String text) {
		try {
			return UUID.fromString(text.strip());
		} catch (IllegalArgumentException notId) {
			return null;
		}
	}

	private static UUID derived(String use, UUID from) {
		return UUID.nameUUIDFromBytes(("memory-" + use + ":" + from).getBytes(StandardCharsets.UTF_8));
	}

	private static String hashOf(String salt, String fact) {
		return ThreadDocumentService.digest((salt + ":" + fact).getBytes(StandardCharsets.UTF_8));
	}

	private static ResponseStatusException notFound() {
		return new ResponseStatusException(HttpStatus.NOT_FOUND);
	}
}
