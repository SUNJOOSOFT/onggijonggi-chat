package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.authz.DirectManageAuthorizer;
import com.onggijonggi.api.rag.MemorySearcher;
import com.onggijonggi.api.rag.RagUnavailableException;
import com.onggijonggi.common.authz.WorkspaceNodeRepository;
import com.onggijonggi.common.chat.domain.Thr;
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

/**
 * Class Name : ThreadMemoryService.java
 * Description : 협업방에서 남긴 기억(knw_mem, #541)의 저장·확정·취소·만료와, 답변에 쓸 기억 고르기. 기억의 상태는 여기서만 바꾼다. 정본은 DB이고 색인은 ETL이 따라간다.
 *               바꾸는 길은 모두 고객사 → (방) → 노드 → 기억 → 변경 기록 순서로 잠근다. 노드 행이 같은 노드의 저장·대체·취소를 줄 세운다.
 *               변경 기록과 서버 로그에 문장을 남기지 않는다. 기록에는 salt를 섞은 해시만 남는다.
 */
@Service
public class ThreadMemoryService {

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

	private static final String LIVE = "(m.status = 'CONFIRMED' and (m.vld_unt is null or m.vld_unt > now()))";
	/**
	 * 답변에 쓰는 범위. 앞날부터 바뀌는 대체면 그날까지는 이전 기억이 맞으므로, 끝난 기억이라도 유효 종료 전이면 함께 쓴다. 이전 기억을 대체한 것이 다시
	 * 더 이른 날짜로 대체됐으면 유효 종료가 남아 있어도 이미 낡은 값이다. 그래서 뒤를 이은 기억 가운데 시작한 것이 있는지도 본다. 시작하기 전에
	 * 대체된 기억(유효 종료 = 시작)은 쓰일 날이 없다. 저장·취소·노드 끄기는 LIVE만 본다.
	 */
	private static final String USABLE = """
			(%s or (m.status = 'REPLACED' and m.fact is not null and m.vld_unt > greatest(now(), m.vld_from) and not exists (
				with recursive successor as (
					select id, vld_from from knw_mem where prv_id = m.id and status in ('CONFIRMED', 'REPLACED')
					union all
					select s.id, s.vld_from from knw_mem s join successor p on s.prv_id = p.id where s.status in ('CONFIRMED', 'REPLACED')
				) select 1 from successor where vld_from <= now())))""".formatted(LIVE);
	private static final String WAITING = "(m.status = 'CANDIDATE' and m.exp_at > now())";
	private static final String SELECT = "select m.*, " + LIVE + " as live, " + WAITING + " as waiting from knw_mem m where ";

	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final KnowledgeAuditWriter audits;
	private final ThreadOutputService rooms;
	private final WorkspaceNodeRepository nodes;
	private final DirectManageAuthorizer managers;
	private final MemorySearcher searcher;
	private final ZoneId zone;
	private final Scheduler searches;
	private final Duration recallTimeout;
	/** 방마다 마지막으로 물은 것. expire()가 오래된 것을 치운다. */
	private final Map<UUID, Question> questions = new ConcurrentHashMap<>();

	public ThreadMemoryService(JdbcTemplate jdbc, PlatformTransactionManager manager, KnowledgeAuditWriter audits, ThreadOutputService rooms,
			WorkspaceNodeRepository nodes, DirectManageAuthorizer managers, MemorySearcher searcher,
			@Qualifier("ragSearchScheduler") Scheduler searches, @Value("${app.memory.recall.timeout:1s}") Duration recallTimeout,
			@Value("${app.thread.ai.time-zone:Asia/Seoul}") String zone) {
		this.jdbc = jdbc;
		this.transactions = new TransactionTemplate(manager);
		this.audits = audits;
		this.rooms = rooms;
		this.nodes = nodes;
		this.managers = managers;
		this.searcher = searcher;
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
	 */
	record Save(UUID thread, CurrentActor actor, UUID key, UUID originMsg, UUID answerMsg, Agent called, boolean common, String fact,
			LocalDate validFrom, String replaces, boolean keepBoth, Predicate<UUID> asked, BooleanSupplier ended) {

		String mark() {
			return common || called == null ? COMMON : called.key();
		}

		/** 부른 전문가가 볼 수 있는 표시. 대체할 기억은 이 안에서만 찾는다. */
		String[] visibleMarks() {
			return called == null ? new String[] { COMMON } : new String[] { called.key(), COMMON };
		}
	}

	/** 이미 있는 비슷한 기억. waiting이면 아직 승인을 기다리는 후보라 대체할 수 없다. */
	record Similar(UUID id, String fact, LocalDate savedOn, boolean waiting) {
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
			Instant createdAt, Instant validFrom, UUID previous, boolean live, boolean waiting) {

		String hash() {
			return hashOf(salt, fact);
		}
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
		return applied(() -> save(command, fact, nearby));
	}

	private Outcome save(Save command, String fact, Nearby nearby) {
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

		boolean confirmed = manages(command.actor(), node.id());
		UUID id = UUID.randomUUID();
		byte[] random = new byte[16];
		RANDOM.nextBytes(random);
		UUID approver = confirmed ? command.actor().userId() : null;
		jdbc.update("""
				insert into knw_mem(id, tnn_id, wrk_node_id, agn, fact, salt, status, thr_id, msg_id, ans_msg_id, user_id, call_agn,
					apv_user_id, apv_at, vld_from, prv_id, exp_at)
				values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, case when ? then now() end, coalesce(?::timestamptz, now()), ?,
					case when ? then null else now() + make_interval(days => ?) end)""",
				id, thread.getTenantId(), node.id(), new String[] { command.mark() }, fact, HexFormat.of().formatHex(random),
				confirmed ? "CONFIRMED" : "CANDIDATE", command.thread(), command.originMsg(), command.answerMsg(), command.actor().userId(),
				command.called() == null ? null : command.called().key(), approver, confirmed,
				command.validFrom() == null ? null : command.validFrom().atStartOfDay(zone).toOffsetDateTime(),
				old == null ? null : old.id(), confirmed, CANDIDATE_DAYS);
		Memory saved = find(id);
		KnowledgeChange ended = confirmed && old != null ? replace(old, saved) : null;

		Map<String, Object> after = values(saved);
		after.put("agents", Set.copyOf(saved.agents()));
		after.put("nodeId", node.id().toString());
		after.put("validFrom", saved.validFrom().toString());
		if (old != null) after.put("replaces", old.id().toString());
		audits.record(request, new KnowledgeChange(id, node.id(), null, after, null, saved.hash()));
		if (ended != null) recordRelated(request, "REPLACED", ended);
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
		return new Similar(memory.id(), memory.fact(), LocalDate.ofInstant(memory.createdAt(), zone), memory.waiting());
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

	// ------------------------------------------------------------------ 확정·취소·만료

	/**
	 * 후보를 확정한다. 대체하려던 기억이 있으면 함께 끝낸다. 승인 권한은 부르는 쪽(#542)이 확인한다. 만료됐거나, 대체하려던 기억이 이미
	 * 끝났거나, 노드가 꺼졌으면 409다.
	 */
	void confirm(UUID tenant, UUID id, UUID requestId, CurrentActor approver) {
		applied(() -> {
			if (jdbc.queryForList("select id from tnn where id = ? and status = 'ACTIVE' for share", tenant).isEmpty()) throw notFound();
			Memory candidate = lock(tenant, id);
			KnowledgeRequest request = request(candidate, requestId, KnowledgeActor.user(approver.userId()), "CONFIRMED");
			if (audits.replayed(request).isPresent()) return null;
			if (!candidate.waiting() || !lockNode(candidate.node()).attachable()) throw ThreadDocumentException.memoryConflict();
			Memory old = candidate.previous() == null ? null : jdbc.query(SELECT + "m.id = ? and " + LIVE + " for update of m",
					ThreadMemoryService::memory, candidate.previous()).stream().findFirst().orElseThrow(ThreadDocumentException::memoryConflict);
			jdbc.update("update knw_mem set status = 'CONFIRMED', apv_user_id = ?, apv_at = now(), exp_at = null where id = ?",
					approver.userId(), id);
			KnowledgeChange ended = old == null ? null : replace(old, candidate);
			record(request, candidate, "CONFIRMED");
			if (ended != null) recordRelated(request, "REPLACED", ended);
			return null;
		});
	}

	/** 저장한 사람이나 그 노드의 관리자가 취소한다. 다른 기억을 대체했던 것이면 그 기억을 되살린다 — 안 그러면 맞던 기억까지 사라진다. */
	void cancel(UUID threadId, UUID id, UUID requestId, CurrentActor actor) {
		applied(() -> {
			Memory memory = lock(rooms.access(threadId, actor).getTenantId(), id);
			if (!memory.thread().equals(threadId)) throw notFound();
			if (!memory.user().equals(actor.userId()) && !manages(actor, memory.node())) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
			KnowledgeRequest request = request(memory, requestId, KnowledgeActor.user(actor.userId()), "CANCELLED");
			if (audits.replayed(request).isPresent()) return null;
			if (!memory.live() && !memory.waiting()) throw ThreadDocumentException.memoryConflict();
			jdbc.update("update knw_mem set status = 'CANCELLED' where id = ?", id);
			Memory old = !memory.live() || memory.previous() == null ? null : jdbc.query(SELECT
					+ "m.id = ? and m.wrk_node_id = ? and m.status = 'REPLACED' and m.fact is not null for update of m", ThreadMemoryService::memory,
					memory.previous(), memory.node()).stream().findFirst().orElse(null);
			if (old != null) jdbc.update("update knw_mem set status = 'CONFIRMED', vld_unt = null where id = ?", old.id());
			record(request, memory, "CANCELLED");
			if (old != null) recordRelated(request, "RESTORED", changed(old, "CONFIRMED"));
			return null;
		});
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
							record(request(candidate, derived("expired", id), KnowledgeActor.system(KnowledgeActor.Source.SCHEDULE), "EXPIRED"),
									candidate, "EXPIRED");
						}));
			} catch (RuntimeException error) {
				// DB 오류 문구에는 행의 문장이 실릴 수 있어 종류만 남긴다.
				log.warn("기억 후보 만료 실패 — 다음 주기에 다시 한다 memoryId={} cause={}", id, error.getClass().getSimpleName());
			}
		}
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

	/** 멘션은 모든 기억에 똑같이 붙는 말이라 뺀다. */
	private static String question(String prompt) {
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
			return jdbc.query("select m.*, n.name as node_name, (m.idx_status = 'DONE' and m.emb_mdl is not distinct from ?) as indexed,"
					+ " m.apv_at < now() - make_interval(secs => ?) as overdue from thr h join wrk_node room on room.id = h.wrk_node_id"
					+ " join wrk_node n on n.id = any(room.path) join knw_mem m on m.wrk_node_id = n.id and m.tnn_id = h.tnn_id"
					+ " where h.id = ? and m.agn && ?::text[] and " + USABLE,
					(rs, row) -> {
						Instant from = rs.getObject("vld_from", OffsetDateTime.class).toInstant();
						return new Usable(rs.getObject("tnn_id", UUID.class), new MemoryRecall.Memory(rs.getObject("id", UUID.class),
								rs.getString("fact"), ((String[]) rs.getArray("agn").getArray())[0], rs.getString("node_name"),
								LocalDate.ofInstant(rs.getObject("created_at", OffsetDateTime.class).toInstant(), zone),
								from.isAfter(now) ? LocalDate.ofInstant(from, zone) : null, 0),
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

	/** 지금 보는 방의 답변에 쓰인 기억만 알려준다. 다른 방의 기억이면 있는지도 알리지 않는다(404). */
	Origin origin(UUID threadId, UUID id, CurrentActor viewer) {
		record Row(UUID tenant, UUID thread, String saver) {
		}
		Row found = transactions.execute(tx -> {
			UUID tenant = rooms.access(threadId, viewer).getTenantId();
			return jdbc.query("select m.tnn_id, m.thr_id, u.keycloak_subj from knw_mem m join app_user u on u.id = m.user_id where m.id = ? and m.tnn_id = ?"
					+ " and exists (select 1 from knw_mem_use s join msg a on a.id = s.msg_id where s.mem_id = m.id and a.thr_id = ?)",
					(rs, row) -> new Row(rs.getObject("tnn_id", UUID.class), rs.getObject("thr_id", UUID.class), rs.getString("keycloak_subj")),
					id, tenant, threadId).stream().findFirst().orElseThrow(ThreadMemoryService::notFound);
		});
		if (jdbc.queryForList("select id from thr where id = ?", found.thread()).isEmpty())
			return new Origin(found.saver(), MemorySource.RoomState.DELETED, null, null);
		try {
			Thr room = transactions.execute(tx -> rooms.access(found.thread(), viewer));
			return new Origin(found.saver(), MemorySource.RoomState.VISIBLE, room.getId(), room.getTitle());
		} catch (ResponseStatusException hidden) {
			return new Origin(found.saver(), MemorySource.RoomState.HIDDEN, null, null);
		}
	}

	// ------------------------------------------------------------------ 조회

	/** 답변마다 저장한 기억을 저장한 순서대로. 완전 삭제된 것은 뺀다. 읽지 못하면 비워 둔다 — 대화 이력까지 막지 않는다. */
	Map<UUID, List<MemoryView>> byAnswer(Collection<UUID> answers, String subject) {
		if (answers.isEmpty()) return Map.of();
		record Row(UUID answer, Memory memory, String nodeName, String saver) {
		}
		try {
			List<Row> rows = jdbc.query("select m.*, " + LIVE + " as live, " + WAITING + " as waiting, n.name as node_name, u.keycloak_subj"
					+ " from knw_mem m join wrk_node n on n.id = m.wrk_node_id join app_user u on u.id = m.user_id"
					+ " where m.ans_msg_id = any(?) and m.fact is not null order by m.created_at, m.id",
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
		return new MemoryView(memory.id(), memory.agents().get(0), nodeName, memory.fact(), memory.status(),
				mine && (memory.live() || memory.waiting()));
	}

	// ------------------------------------------------------------------ 공통

	/** 동시에 온 같은 요청에 졌으면 한 번 더 한다. 그때는 앞 결과를 찾아 돌려주고, 다른 이유로 실패했으면 같은 예외가 다시 난다. */
	private <T> T applied(Supplier<T> work) {
		try {
			return transactions.execute(tx -> work.get());
		} catch (KnowledgeChangeReplayedException | DataIntegrityViolationException lost) {
			return transactions.execute(tx -> work.get());
		}
	}

	/** 옛 기억을 끝내고 기록할 내용을 돌려준다. 유효 종료는 새 기억의 유효 시작이되 옛 기억의 시작보다 앞서지 않는다. */
	private KnowledgeChange replace(Memory old, Memory next) {
		Instant until = next.validFrom().isAfter(old.validFrom()) ? next.validFrom() : old.validFrom();
		jdbc.update("update knw_mem set status = 'REPLACED', vld_unt = ? where id = ?", OffsetDateTime.ofInstant(until, ZoneOffset.UTC), old.id());
		KnowledgeChange change = changed(old, "REPLACED");
		change.after().put("validUntil", until.toString());
		change.after().put("replacedBy", next.id().toString());
		return change;
	}

	private void record(KnowledgeRequest request, Memory before, String status) {
		audits.record(request, changed(before, status));
	}

	/** 한 요청이 함께 바꾼 다른 기억. 요청 키 하나는 기록 한 줄이라 키를 따로 만든다. */
	private void recordRelated(KnowledgeRequest cause, String action, KnowledgeChange change) {
		audits.record(new KnowledgeRequest(cause.tenantId(), derived(action, cause.key()), cause.actor(), KnowledgeTargetKind.MEMORY,
				change.targetId(), action, null, Map.of("cause", cause.key().toString())), change);
	}

	private static KnowledgeChange changed(Memory memory, String status) {
		return new KnowledgeChange(memory.id(), memory.node(), values(memory), new LinkedHashMap<>(Map.of("status", status)), memory.hash(),
				memory.hash());
	}

	private static Map<String, Object> values(Memory memory) {
		return new LinkedHashMap<>(Map.of("status", memory.status()));
	}

	private static KnowledgeRequest request(Memory memory, UUID key, KnowledgeActor actor, String action) {
		return new KnowledgeRequest(memory.tenant(), key, actor, KnowledgeTargetKind.MEMORY, memory.id(), action, null, Map.of());
	}

	/** 기억이 붙은 노드를 먼저 잠그고 기억을 잠근다. 그사이 노드가 바뀌었으면 다시 보게 한다. */
	private Memory lock(UUID tenant, UUID id) {
		UUID node = jdbc.queryForList("select wrk_node_id from knw_mem where id = ? and tnn_id = ?", UUID.class, id, tenant).stream().findFirst()
				.orElseThrow(ThreadMemoryService::notFound);
		lockNode(node);
		Memory memory = jdbc.queryForObject(SELECT + "m.id = ? for update of m", ThreadMemoryService::memory, id);
		if (!memory.node().equals(node)) throw ThreadDocumentException.memoryConflict();
		return memory;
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
				List.of((String[]) rs.getArray("agn").getArray()), rs.getString("fact"), rs.getString("salt"), rs.getString("status"),
				rs.getObject("thr_id", UUID.class), rs.getObject("user_id", UUID.class), rs.getObject("created_at", OffsetDateTime.class).toInstant(),
				rs.getObject("vld_from", OffsetDateTime.class).toInstant(), rs.getObject("prv_id", UUID.class), rs.getBoolean("live"),
				rs.getBoolean("waiting"));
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
