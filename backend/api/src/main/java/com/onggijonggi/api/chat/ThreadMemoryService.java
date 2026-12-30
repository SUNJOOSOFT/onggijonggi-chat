package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.authz.DirectManageAuthorizer;
import com.onggijonggi.api.chat.KnowledgeAuditView.Revert;
import com.onggijonggi.api.rag.MemorySearcher;
import com.onggijonggi.api.rag.RagUnavailableException;
import com.onggijonggi.common.authz.WorkspaceNodeRepository;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.domain.ThrKind;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 *               바꾸는 길은 모두 고객사 → (방) → 노드 → 기억 → 이의 요청 → 변경 기록 순서로 잠근다. 노드 행이 같은 노드의 저장·대체·취소를 줄 세운다.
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
	/**
	 * 답변에 쓰는 범위. 앞날부터 바뀌는 대체면 그날까지는 이전 기억이 맞으므로, 끝난 기억이라도 유효 종료 전이면 함께 쓴다. 이전 기억을 대체한 것이 다시
	 * 더 이른 날짜로 대체됐으면 유효 종료가 남아 있어도 이미 낡은 값이다. 그래서 뒤를 이은 기억 가운데 시작한 것이 있는지도 본다. 시작하기 전에
	 * 대체된 기억(유효 종료 = 시작)은 쓰일 날이 없다. 되돌려 끝난 기억(#546)은 유효 종료가 시작보다 앞서고(replace), 뒤를 이은 것으로 세지
	 * 않는다. 저장·취소·노드 끄기는 LIVE만 본다.
	 */
	static final String USABLE = """
			(%s or (m.status = 'REPLACED' and m.fact is not null and m.vld_unt > greatest(now(), m.vld_from) and not exists (
				with recursive successor as (
					select id, vld_from, vld_unt from knw_mem where prv_id = m.id and status in ('CONFIRMED', 'REPLACED')
					union all
					select s.id, s.vld_from, s.vld_unt from knw_mem s join successor p on s.prv_id = p.id where s.status in ('CONFIRMED', 'REPLACED')
				) select 1 from successor where vld_from <= now() and (vld_unt is null or vld_unt >= vld_from))))""".formatted(LIVE);
	static final String WAITING = "(m.status = 'CANDIDATE' and m.exp_at > now())";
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
	 * @param called 부른 전문가. {@code @AI}면 null이고 늘 공통으로 저장한다
	 * @param validFrom 사용자가 말한 적용 시작일. 없으면 null
	 * @param replaces 사용자가 대체하라고 한 기억의 id나 문장. 없으면 null
	 * @param keepBoth 비슷한 기억이 있어도 따로 남기라고 했는가
	 * @param ended 턴이 끝났는가. 비슷한 기억을 찾는 데 오래 걸릴 수 있어, 저장하기 직전에 한 번 더 본다
	 * @param seen 저장을 부른 순간까지 그 답변이 본 것의 등급. 기억이 이것을 물려받는다(#545)
	 */
	record Save(UUID thread, CurrentActor actor, UUID key, UUID originMsg, UUID answerMsg, Agent called, boolean common, String fact,
			LocalDate validFrom, String replaces, boolean keepBoth, Predicate<UUID> asked, BooleanSupplier ended, SeenGrade seen) {

		String mark() {
			return common || called == null ? COMMON : called.key();
		}

		/** 부른 전문가가 볼 수 있는 표시. 대체할 기억은 이 안에서만 찾는다. */
		String[] visibleMarks() {
			return called == null ? new String[] { COMMON } : new String[] { called.key(), COMMON };
		}
	}

	/** 이미 있는 비슷한 기억. waiting이면 아직 승인을 기다리는 후보라 대체할 수 없다. grade가 null이면 등급이 생기기 전에 저장한 것이다. */
	record Similar(UUID id, String fact, LocalDate savedOn, boolean waiting, Grade grade) {
	}

	/** saved가 null이면 저장하지 않았고 similar에 이유가 있다. similarityChecked가 false면 비슷한 기억을 확인하지 못하고 저장했다. */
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
		return applied(() -> save(command, fact, nearby, seen));
	}

	private Outcome save(Save command, String fact, Nearby nearby, SeenGrade seen) {
		Thr thread = rooms.access(command.thread(), command.actor());
		Node node = lockNode(thread.getWorkspaceNodeId());
		KnowledgeRequest request = new KnowledgeRequest(thread.getTenantId(), command.key(), KnowledgeActor.user(command.actor().userId()),
				KnowledgeTargetKind.MEMORY, null, "CREATED", null, requestValues(command));
		var done = audits.replayed(request);
		if (done.isPresent()) {
			Memory before = find(done.get().targetId());
			// 문장은 요청 지문에 넣을 수 없어 여기서 비교한다(KnowledgeAuditWriter 머리말).
			if (!fact.equals(before.fact())) throw new KnowledgeRequestConflictException();
			return new Outcome(view(before, node.name(), true), List.of(), true);
		}
		// 중지한 뒤에 저장하면 이미 나간 끝 프레임에 없어, 화면에 확인 문구도 [취소]도 보이지 않는다.
		if (command.ended().getAsBoolean()) throw new Refused("답변이 이미 끝났습니다.");
		if (node.common()) throw new Refused("이 방은 회사 공용 워크스페이스에 있어 기억을 남길 수 없습니다. 회사 전체에 해당하는 내용은 "
				+ "회사 관리자에게 전문가 지침이나 서류철에 넣어 달라고 요청해 주세요.");
		if (!node.attachable()) throw new Refused("이 방의 워크스페이스에는 기억을 남길 수 없습니다.");

		Memory old = command.replaces() == null ? null : replaceTarget(command, node.id(), nearby.ids());
		// 답변에 쓰는 기억이 문맥에 있어 모델이 묻지 않고도 대체할 것을 댈 수 있다. 물은 적이 없으면 비슷한 기억처럼 돌려줘 먼저 묻게 한다.
		if (old != null && !command.asked().test(old.id())) return new Outcome(null, List.of(similar(old)), true);
		if (old == null && (command.replaces() != null || !command.keepBoth())) {
			List<Similar> similar = similar(node.id(), command.mark(), fact, nearby.ids());
			if (!similar.isEmpty()) return new Outcome(null, similar, true);
			if (command.replaces() != null) throw new Refused("대체할 기억을 찾지 못했습니다. 이미 취소됐거나 대체됐을 수 있습니다.");
		}

		// 옛 문장을 고쳐 쓴 것이라 옛 기억의 등급도 함께 센다.
		SeenGrade sources = old == null ? seen : seen.plus(SeenGrade.memories(Map.of(old.id(), old.treatedAs())));
		Grade grade = sources.effective();
		// 기밀 근거에서 나온 문장이 방을 넘어 퍼지기 전에 회사 관리자가 본다.
		boolean confirmed = grade != Grade.SECRET && manages(command.actor(), node.id());
		// 후보에는 부탁한 전문가만 둔다. 옛 기억을 쓰던 전문가는 승인하는 순간에 합친다(confirm).
		List<String> marks = confirmed && old != null ? together(old.agents(), List.of(command.mark())) : List.of(command.mark());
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

		record(request, created(saved, old), related);
		return new Outcome(view(saved, node.name(), true), List.of(), nearby.checked());
	}

	/** 요청에 담겨 온 값만 넣는다. 대체할 기억을 문장으로 가리켰으면 문장 대신 그렇다는 것만 남긴다. */
	private static Map<String, Object> requestValues(Save command) {
		Map<String, Object> values = new HashMap<>();
		values.put("agent", command.mark());
		values.put("answerId", command.answerMsg().toString());
		values.put("keepBoth", command.keepBoth());
		if (command.validFrom() != null) values.put("validFrom", command.validFrom().toString());
		if (command.replaces() != null) {
			UUID id = uuid(command.replaces());
			values.put("replaces", id == null ? "fact" : id.toString());
		}
		return values;
	}

	/**
	 * 확정한 지 INDEX_LAG가 지났는데도 색인에 없는 기억이 있으면(색인이 끊겼거나 다시 채우는 중) 확인하지 못했다고 한다. 막 저장한 것은 색인이 곧
	 * 따라오고 같은 문장은 DB에서 걸리므로, 저장할 때마다 확인하지 못했다고 알리지 않게 뺀다.
	 */
	private Nearby nearby(Save command, String fact) {
		record Row(UUID id, boolean indexed, boolean overdue) {
		}
		List<Row> live = jdbc.query("select m.id, (m.idx_status = 'DONE' and m.emb_mdl is not distinct from ?) as indexed,"
				+ " m.apv_at < now() - make_interval(secs => ?) as overdue from knw_mem m join thr t on t.wrk_node_id = m.wrk_node_id"
				+ " where t.id = ? and m.agn @> ?::text[] and " + LIVE,
				(rs, row) -> new Row(rs.getObject("id", UUID.class), rs.getBoolean("indexed"), rs.getBoolean("overdue")),
				searcher.model(), INDEX_LAG.toSeconds(), command.thread(), new String[] { command.mark() });
		List<UUID> indexed = live.stream().filter(Row::indexed).map(Row::id).toList();
		boolean complete = live.stream().noneMatch(row -> !row.indexed() && row.overdue());
		if (indexed.isEmpty()) return new Nearby(List.of(), complete);
		try {
			UUID tenant = jdbc.queryForObject("select tnn_id from thr where id = ?", UUID.class, command.thread());
			return new Nearby(searcher.similar(tenant, indexed, fact), complete);
		} catch (RagUnavailableException unavailable) {
			log.warn("비슷한 기억을 확인하지 못했다 threadId={}: {}", command.thread(), unavailable.getMessage());
			return new Nearby(List.of(), false);
		}
	}

	/** 같은 노드·같은 표시에서 뜻이 비슷한 확정 기억과, 색인이 늦어도 걸리게 문장이 똑같은 확정 기억·대기 중 후보. */
	private List<Similar> similar(UUID node, String mark, String fact, List<UUID> nearby) {
		return jdbc.query(SELECT + "m.wrk_node_id = ? and m.agn @> ?::text[] and ((" + LIVE + " and m.id = any(?)) or ((" + LIVE + " or " + WAITING
				+ ") and m.fact = ?)) order by m.created_at", ThreadMemoryService::memory, node, new String[] { mark },
				nearby.toArray(UUID[]::new), fact).stream()
				.map(this::similar).toList();
	}

	private Similar similar(Memory memory) {
		return new Similar(memory.id(), memory.fact(), LocalDate.ofInstant(memory.createdAt(), zone), memory.waiting(), memory.grade());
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
				ThreadMemoryService::memory, node, command.visibleMarks(), collapse(command.replaces()), new String[] { command.mark() });
		if (!same.isEmpty()) return same.get(0);
		if (Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from knw_mem m where m.wrk_node_id = ? and m.agn && ?::text[] and m.fact = ?)",
				Boolean.class, node, command.visibleMarks(), collapse(command.replaces())))) return null;
		List<Memory> close = jdbc.query(scope + " and m.id = any(?) for update of m", ThreadMemoryService::memory, node, command.visibleMarks(),
				nearby.toArray(UUID[]::new));
		return close.size() == 1 ? close.get(0) : null;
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
	 * 후보를 확정한다. 대체하려던 기억이 있으면 함께 끝내고, 지금 그 기억을 쓰는 전문가도 이어서 쓴다. 승인 권한은 부르는 쪽이 확인한다. 후보가
	 * 만료됐거나 이미 처리됐거나 승인하는 사람이 본 것과 전문가가 다르면 409다.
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
			boolean edited = !node.equals(candidate.node()) || fact != null && !fact.equals(candidate.fact());
			// 대체하지 않았으면 이전 기억도 끊는다. 남겨 두면 이 기억을 취소할 때 상관없는 기억이 되살아난다.
			jdbc.update("update knw_mem set status = 'CONFIRMED', apv_user_id = ?, apv_at = now(), exp_at = null, fact = coalesce(?, fact),"
					+ " wrk_node_id = ?, agn = ?, prv_id = ?, edt = ? where id = ?", approver.userId(), fact, node, marks.toArray(String[]::new),
					old == null ? null : old.id(), edited, id);
			Memory confirmed = find(id);
			List<Related> related = old == null ? List.of() : replace(old, confirmed, approver);
			Map<String, Object> before = values(candidate);
			Map<String, Object> after = graded(values(confirmed), confirmed);
			if (!node.equals(candidate.node())) {
				before.put("nodeId", candidate.node().toString());
				after.put("nodeId", node.toString());
			}
			if (!marks.equals(candidate.agents())) {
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
		record(request, created(next, old), replace(old, next, actor));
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
		record(request, setAgents(memory, marks), List.of());
	}

	private KnowledgeChange setAgents(Memory memory, List<String> marks) {
		jdbc.update("update knw_mem set agn = ? where id = ?", marks.toArray(String[]::new), memory.id());
		return new KnowledgeChange(memory.id(), memory.node(), Map.of("agents", Set.copyOf(memory.agents())), Map.of("agents", Set.copyOf(marks)),
				memory.hash(), memory.hash());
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
	 * salt가 남으면 변경 기록의 해시로 문장을 맞춰 볼 수 있어 함께 지운다.
	 * @param expected 관리자가 보고 있던 상태
	 */
	void purge(UUID tenant, UUID id, UUID requestId, CurrentActor actor, String expected) {
		applied(() -> {
			Memory memory = lock(tenant, id, null);
			KnowledgeRequest request = request(memory, requestId, KnowledgeActor.user(actor.userId()), "DELETED", Map.of("expectedStatus", expected));
			if (audits.replayed(request).isPresent()) return null;
			if (memory.fact() == null || !memory.status().equals(expected)) throw ThreadDocumentException.memoryConflict();
			// 다른 기억의 요청도 건드리므로 id 순서로 먼저 잠근다. 겹친 완전 삭제가 서로 기다리지 않게 한다.
			List<UUID> objections = jdbc.queryForList("select id from knw_mem_obj where tnn_id = ? and (mem_id = ? or next_mem_id = ? or fact = ?"
					+ " or encode(sha256(convert_to(? || ':' || fact, 'UTF8')), 'hex') in (select bfr_content_hash from knw_adt"
					+ " where tnn_id = ? and trg_kind = 'MEMORY' and trg_id = ? and evt_kind = 'CONFIRMED')) order by id for update",
					UUID.class, tenant, id, id, memory.fact(), memory.salt(), tenant, id);
			List<Related> related = withdrawn(memory, actor);
			String status = Set.of("CANDIDATE", "CONFIRMED").contains(memory.status()) ? "CANCELLED" : memory.status();
			jdbc.update("update knw_mem set status = ?, fact = null, salt = null, rsn = null where id = ?", status, id);
			jdbc.update("update knw_mem_obj set rsn = null, fact = null, salt = null, prc_rsn = null where id = any(?)",
					(Object) objections.toArray(UUID[]::new));
			record(request, new KnowledgeChange(id, memory.node(), values(memory), Map.of("status", status, "purged", true), memory.hash(), null), related);
			return null;
		});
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
			// 대체하지 않고 승인했으면 이전 기억과의 연결이 끊겨 있다.
			case "CONFIRMED" -> memory.previous() != null ? Revert.TOGETHER : Revert.MEMORY;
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
				case "AGENTS_CHANGED" -> record(request, revert.mark(setAgents(memory, marks(RecordedChange.agents(change.before())))), List.of());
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
			boolean savable = enabled() && !jdbc.queryForList("select 1 from wrk_node where id = ? and status = 'ACTIVE' and kind not in ('ROOT', 'COMMON')",
					room.getWorkspaceNodeId()).isEmpty();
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
								day(memory.createdAt()), memory.validFrom().isAfter(Instant.now()) ? day(memory.validFrom()) : null,
								until == null ? null : day(until), memory.status(), action,
								action != null && action != RoomMemoriesView.Action.OBJECT ? rs.getString("revives") : null, rs.getBoolean("objected"));
					}, viewer.userId(), threadId);
			// 승인된 것은 다른 사람이 승인했을 때만 요청의 결과다. 관리자가 바로 저장한 것은 요청이 아니다.
			List<RoomMemoriesView.Request> requests = jdbc.query("select m.*, n.name as node_name, m.status = 'CANDIDATE' and m.exp_at <= now() as overdue,"
					+ " exists(select 1 from knw_mem p where p.id = m.prv_id and " + PREVIOUS_LIVE + " and p.wrk_node_id = m.wrk_node_id) as replaces"
					+ " from knw_mem m join wrk_node n on n.id = m.wrk_node_id where m.tnn_id = ? and m.thr_id = ? and m.user_id = ?"
					+ " and (m.status in ('CANDIDATE', 'REJECTED', 'EXPIRED') or (m.status = 'CONFIRMED' and m.apv_user_id <> m.user_id)"
					+ " or (m.fact is null and m.apv_at is null)) order by m.created_at desc, m.id limit " + REQUESTS,
					(rs, row) -> new RoomMemoriesView.Request(rs.getObject("id", UUID.class), KnowledgeDocumentService.agents(rs),
							rs.getString("node_name"), rs.getString("fact"), rs.getBoolean("overdue") ? "EXPIRED" : rs.getString("status"),
							rs.getString("rsn"), day(instant(rs, "created_at")),
							rs.getString("status").equals("CANDIDATE") ? day(instant(rs, "exp_at")) : null, rs.getBoolean("replaces")),
					tenant, threadId, viewer.userId());
			List<RoomMemoriesView.Objection> objections = jdbc.query("select o.*, m.fact as memory_fact from knw_mem_obj o join knw_mem m on m.id = o.mem_id"
					+ " where o.tnn_id = ? and o.thr_id = ? and o.user_id = ? order by o.created_at desc, o.id limit " + REQUESTS,
					(rs, row) -> new RoomMemoriesView.Objection(rs.getObject("id", UUID.class), rs.getString("memory_fact"), rs.getString("rsn"),
							rs.getString("fact"), rs.getString("status"), rs.getString("prc_rsn"), day(instant(rs, "created_at"))),
					tenant, threadId, viewer.userId());
			return new RoomMemoriesView(savable, usable, requests, objections);
		});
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

	/** 답변마다 저장한 기억을 저장한 순서대로. 완전 삭제됐거나 관리자가 승인하면서 고쳤거나 옮긴 것은 뺀다 — 이 방에서 한 말이 아니다. 읽지 못하면 비워 둔다 — 대화 이력까지 막지 않는다. */
	Map<UUID, List<MemoryView>> byAnswer(Collection<UUID> answers, String subject) {
		if (answers.isEmpty()) return Map.of();
		record Row(UUID answer, Memory memory, String nodeName, String saver) {
		}
		try {
			List<Row> rows = jdbc.query("select m.*, " + LIVE + " as live, " + WAITING + " as waiting, n.name as node_name, u.keycloak_subj"
					+ " from knw_mem m join wrk_node n on n.id = m.wrk_node_id join app_user u on u.id = m.user_id"
					+ " where m.ans_msg_id = any(?) and m.fact is not null and not m.edt"
					+ " and not exists (select 1 from knw_mem p where p.id = m.prv_id and p.ans_msg_id = m.ans_msg_id) order by m.created_at, m.id",
					(rs, row) -> new Row(rs.getObject("ans_msg_id", UUID.class), memory(rs, row), rs.getString("node_name"), rs.getString("keycloak_subj")),
					(Object) answers.toArray(UUID[]::new));
			Map<UUID, Boolean> managed = new HashMap<>();
			Map<UUID, List<MemoryView>> views = new HashMap<>();
			for (Row row : rows) {
				boolean mine = subject != null && (row.saver().equals(subject)
						|| managed.computeIfAbsent(row.memory().node(), node -> manages(subject, node)));
				views.computeIfAbsent(row.answer(), answer -> new ArrayList<>()).add(view(row.memory(), row.nodeName(), mine));
			}
			return views;
		} catch (DataAccessException error) {
			log.warn("답변이 저장한 기억을 읽지 못했다: {}", error.getClass().getSimpleName());
			return Map.of();
		}
	}

	private static MemoryView view(Memory memory, String nodeName, boolean mine) {
		return new MemoryView(memory.id(), memory.agents(), nodeName, memory.fact(), memory.status(),
				memory.grade() == Grade.SECRET, mine && (memory.live() || memory.waiting()));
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

	private static KnowledgeChange created(Memory saved, Memory replaced) {
		Map<String, Object> after = graded(values(saved), saved);
		after.put("agents", Set.copyOf(saved.agents()));
		after.put("nodeId", saved.node().toString());
		after.put("validFrom", saved.validFrom().toString());
		if (replaced != null) after.put("replaces", replaced.id().toString());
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

	private boolean manages(CurrentActor actor, UUID node) {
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
