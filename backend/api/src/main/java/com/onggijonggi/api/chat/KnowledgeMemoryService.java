package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.rag.KnowledgeSearch;
import com.onggijonggi.api.rag.MemorySearcher;
import com.onggijonggi.api.rag.RagUnavailableException;
import com.onggijonggi.api.rag.SearchResult;
import com.onggijonggi.common.document.DocumentGrade;
import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.knowledge.KnowledgeAuditEntry;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Class Name : KnowledgeMemoryService.java
 * Description : 기억 관리 화면(#542)의 조회. 플랫폼 관리자 인가는 SecurityConfig가 경로로 한다. 상태를 바꾸는 것은 모두 ThreadMemoryService다.
 *               관리자가 참여하지 않은 방의 글은 source()로만 나간다 — 처리를 기다리는 기억 하나의 원문과 앞뒤 몇 개뿐이고, 어느 방인지는
 *               알리지 않는다. 호출부는 boundedElastic에서 실행한다.
 */
@Service
public class KnowledgeMemoryService {

	private static final Logger log = LoggerFactory.getLogger(KnowledgeMemoryService.class);

	/** 원문 앞과 뒤로 각각 보이는 메시지 수. */
	private static final int AROUND = 5;
	private static final int DOCUMENTS = 3;
	private static final int ANSWERS = 50;
	static final int PAGE = 50;

	private static final String LIVE = ThreadMemoryService.LIVE;
	private static final String WAITING = ThreadMemoryService.WAITING;
	private static final String OBJECTED = "exists (select 1 from knw_mem_obj o where o.mem_id = m.id and o.status = 'OPEN')";
	private static final String PREVIOUS_LIVE = ThreadMemoryService.PREVIOUS_LIVE;
	/** 기억과 그 노드·이전 기억·쓰인 수. 뒤에 조건과 순서를 잇는다. */
	private static final String ITEM = "select m.*, n.name as node_name, n.status = 'ACTIVE' as node_active, " + WAITING
			+ " as waiting, " + ThreadMemoryService.USABLE + " as usable, m.exp_at <= now() + interval '7 days' as expiring, p.fact as previous_fact, p.agn as previous_agents, case when "
			+ PREVIOUS_LIVE + " then p.wrk_node_id end as previous_node_id, " + LIVE
			+ " and p.wrk_node_id = m.wrk_node_id and p.status = 'REPLACED' and p.fact is not null as revives, " + ThreadMemoryService.SHARE + " as share,"
			+ " used.total as uses, used.last_at from knw_mem m join wrk_node n on n.id = m.wrk_node_id left join knw_mem p on p.id = m.prv_id"
			+ " cross join lateral (select count(*) as total, max(created_at) as last_at from knw_mem_use where mem_id = m.id) used where m.tnn_id = ? and ";
	private static final List<String> EVENT_VALUES = List.of("status", "nodeId", "replaces", "withoutReplacing", "grade", "agents", "sharedWith", "meeting",
			KnowledgeRevert.REVERTED_SEQ);
	private static final String NEWEST = " order by m.created_at desc, m.id desc";

	private final JdbcTemplate jdbc;
	private final ThreadMemoryService memories;
	private final MemorySearcher searcher;
	private final KnowledgeSearch documents;
	private final DocumentGrades grades;
	private final ObjectMapper json;

	KnowledgeMemoryService(JdbcTemplate jdbc, ThreadMemoryService memories, MemorySearcher searcher, KnowledgeSearch documents, DocumentGrades grades,
			ObjectMapper json) {
		this.jdbc = jdbc;
		this.memories = memories;
		this.searcher = searcher;
		this.documents = documents;
		this.grades = grades;
		this.json = json;
	}

	UUID tenant(String key) {
		return jdbc.queryForList("select id from tnn where tnn_key = ? and status = 'ACTIVE'", UUID.class, key).stream().findFirst()
				.orElseThrow(KnowledgeMemoryService::notFound);
	}

	// ------------------------------------------------------------------ 목록

	/** 그 노드에 바로 붙어 답변에 쓰이는 기억. */
	List<KnowledgeMemoriesView.Item> confirmed(String tenantKey, UUID node) {
		UUID tenant = tenant(tenantKey);
		if (jdbc.queryForList("select 1 from wrk_node where id = ? and tnn_id = ?", node, tenant).isEmpty()) throw notFound();
		return items("m.wrk_node_id = ? and " + ThreadMemoryService.USABLE + NEWEST, tenant, node);
	}

	/** 기한이 가까운 후보부터, 오래된 이의 요청부터. */
	KnowledgeMemoriesView.Waiting waiting(String tenantKey) {
		UUID tenant = tenant(tenantKey);
		List<KnowledgeMemoriesView.Item> candidates = items(WAITING + " order by m.exp_at, m.id", tenant);
		Map<UUID, KnowledgeMemoriesView.Item> objected = new HashMap<>();
		items(OBJECTED, tenant).forEach(item -> objected.put(item.id(), item));
		List<KnowledgeMemoriesView.Objection> objections = jdbc.query("select * from knw_mem_obj where tnn_id = ? and status = 'OPEN' order by created_at, id",
				(rs, row) -> new KnowledgeMemoriesView.Objection(rs.getObject("id", UUID.class), objected.get(rs.getObject("mem_id", UUID.class)),
						rs.getString("rsn"), rs.getString("fact"), rs.getObject("user_id", UUID.class), null, instant(rs, "created_at")), tenant).stream()
				// 두 조회 사이에 새로 온 요청은 다음에 읽을 때 보인다.
				.filter(objection -> objection.memory() != null).toList();
		return new KnowledgeMemoriesView.Waiting(candidates, objections);
	}

	KnowledgeMemoriesView.Counts counts(String tenantKey) {
		UUID tenant = tenant(tenantKey);
		Map<UUID, Integer> nodes = new LinkedHashMap<>();
		jdbc.query("select m.wrk_node_id, count(*) as total from knw_mem m where m.tnn_id = ? and " + ThreadMemoryService.USABLE + " group by m.wrk_node_id",
				rs -> { nodes.put(rs.getObject("wrk_node_id", UUID.class), rs.getInt("total")); }, tenant);
		Integer waiting = jdbc.queryForObject("select (select count(*) from knw_mem m where m.tnn_id = ? and " + WAITING
				+ ") + (select count(*) from knw_mem_obj where tnn_id = ? and status = 'OPEN')", Integer.class, tenant, tenant);
		return new KnowledgeMemoriesView.Counts(waiting, nodes);
	}

	/** 정리 후보 — 확정된 지 180일이 넘었고 180일 동안 쓰이지 않은 기억. 저절로 지우지 않는다. */
	List<KnowledgeMemoriesView.Item> stale(String tenantKey) {
		return items(LIVE + " and m.apv_at < now() - interval '180 days' and (used.last_at is null or used.last_at < now() - interval '180 days')"
				+ " order by coalesce(used.last_at, m.apv_at), m.id", tenant(tenantKey));
	}

	/** 끝난 기억. 유효 종료가 아직 오지 않은 대체된 기억도 있다(Item.usable). 완전 삭제하려면 찾을 수 있어야 한다. 이미 완전 삭제한 것은 빼고, before 다음부터 PAGE개다. */
	List<KnowledgeMemoriesView.Item> ended(String tenantKey, UUID before) {
		UUID tenant = tenant(tenantKey);
		return items("not " + LIVE + " and not coalesce(" + WAITING + ", false) and m.fact is not null and (?::uuid is null or (m.created_at, m.id) <"
				+ " (select b.created_at, b.id from knw_mem b where b.id = ? and b.tnn_id = m.tnn_id))" + NEWEST + " limit " + PAGE, tenant, before, before);
	}

	// ------------------------------------------------------------------ 처리할 때 견줄 것

	/**
	 * 처리를 기다리는 기억의 원문과 앞뒤 대화. 끝난 기억이면 404다 — 처리한 뒤에도 방의 글을 읽는 길이 되지 않게 한다. 관리자가 참여하지 않은 방의
	 * 글이라 지식 감사(#546)의 원본 열람처럼 누가 열었는지 서버 로그에 남긴다.
	 */
	KnowledgeMemoriesView.Source source(String tenantKey, UUID id, CurrentActor viewer) {
		UUID tenant = tenant(tenantKey);
		if (jdbc.queryForList("select 1 from knw_mem m where m.id = ? and m.tnn_id = ? and (" + WAITING + " or " + OBJECTED + ")", id, tenant).isEmpty())
			throw notFound();
		String message = "select a.id, a.seq, a.ath_kind, a.pyl_json, a.content, a.created_at, b.user_id, a.id = o.id as origin from o join msg a"
				+ " on a.thr_id = o.thr_id left join thr_mbr b on b.id = a.thr_mbr_id where ";
		String readable = " and a.ath_kind in ('HUMAN', 'AGENT') and a.status <> 'PENDING' and a.content <> ''";
		List<KnowledgeMemoriesView.Message> messages = jdbc.query("with o as (select x.id, x.thr_id, x.seq from knw_mem m"
				+ " join thr t on t.id = m.thr_id and t.tnn_id = m.tnn_id and t.kind = 'COLLAB' join msg x on x.id = m.msg_id and x.thr_id = t.id"
				+ " where m.id = ? and m.tnn_id = ?)"
				+ " (" + message + "a.seq < o.seq" + readable + " order by a.seq desc limit " + AROUND + ")"
				+ " union all (" + message + "a.id = o.id)"
				+ " union all (" + message + "a.seq > o.seq" + readable + " order by a.seq limit " + AROUND + ") order by seq",
				(rs, row) -> new KnowledgeMemoriesView.Message(rs.getObject("user_id", UUID.class), null,
						rs.getString("ath_kind").equals("HUMAN") ? null : agent(rs.getString("pyl_json"), "ai"), rs.getString("content"),
						instant(rs, "created_at"), rs.getBoolean("origin")), id, tenant);
		if (!messages.isEmpty()) log.info("기억 원문 열람 userId={} tenantId={} memoryId={}", viewer.userId(), tenant, id);
		return new KnowledgeMemoriesView.Source(messages.isEmpty(), messages, meeting(id));
	}

	/** 관리자가 고쳐 새로 만든 기억도 출처가 옛 기억의 것이라(rewrite), 같은 답변에서 온 앞 기억까지 본다. */
	private KnowledgeMemoriesView.Meeting meeting(UUID id) {
		return jdbc.query("""
				with recursive earlier as (
					select id, tnn_id, prv_id, ans_msg_id, 0 as depth from knw_mem where id = ?
					union all
					select p.id, p.tnn_id, p.prv_id, p.ans_msg_id, e.depth + 1 from knw_mem p join earlier e on p.id = e.prv_id and p.ans_msg_id = e.ans_msg_id
				) select cardinality(i.msg_seq) = 0 as written from earlier e join knw_adt a on a.tnn_id = e.tnn_id and a.trg_id = e.id
					and a.trg_kind = 'MEMORY' and a.evt_kind = 'CREATED'
				join thr_mtn_item i on i.tnn_id = a.tnn_id and i.id::text = a.aft_json ->> 'lineId' order by e.depth limit 1""",
				(rs, row) -> rs.getBoolean("written") ? KnowledgeMemoriesView.Meeting.WRITTEN : KnowledgeMemoriesView.Meeting.DISCUSSED, id).stream()
				.findFirst().orElse(null);
	}

	/** 같은 노드와 그 위 노드의 확정 기억 가운데 뜻이 비슷하거나 문장이 같은 것. 전문가 표시는 가리지 않는다. */
	KnowledgeMemoriesView.SimilarMemories similar(String tenantKey, UUID id) {
		UUID tenant = tenant(tenantKey);
		String fact = fact(tenant, id);
		String near = "select m.id from knw_mem m where m.tnn_id = ? and m.id <> ? and " + LIVE
				+ " and m.wrk_node_id = any(select unnest(n.path) from knw_mem c join wrk_node n on n.id = c.wrk_node_id where c.id = ?) and ";
		List<UUID> indexed = jdbc.queryForList(near + "m.idx_status = 'DONE' and m.emb_mdl = ?", UUID.class, tenant, id, id, searcher.model());
		boolean checked = searcher.configured() && jdbc.queryForList(near + "(m.idx_status <> 'DONE' or m.emb_mdl is distinct from ?) limit 1", UUID.class,
				tenant, id, id, searcher.model()).isEmpty();
		List<UUID> found = new ArrayList<>(jdbc.queryForList(near + "m.fact = ?", UUID.class, tenant, id, id, fact));
		try {
			if (searcher.configured()) found.addAll(searcher.similar(tenant, indexed, fact));
		} catch (RagUnavailableException unavailable) {
			log.warn("비슷한 기억을 확인하지 못했다 memoryId={}: {}", id, unavailable.getMessage());
			checked = false;
		}
		return new KnowledgeMemoriesView.SimilarMemories(checked, items(LIVE + " and m.id = any(?)" + NEWEST, tenant, (Object) found.toArray(UUID[]::new)));
	}

	/** 기억이 쓰일 방에서 찾을 수 있는 서류철 가운데 관련된 것. 문서마다 가장 관련된 부분 하나다. */
	Mono<KnowledgeMemoriesView.RelatedDocuments> documents(String tenantKey, UUID id) {
		record Asked(UUID tenant, UUID node, List<String> marks, String fact) {
		}
		return Mono.fromCallable(() -> {
			UUID tenant = tenant(tenantKey);
			String fact = fact(tenant, id);
			return jdbc.queryForObject("select wrk_node_id, agn from knw_mem where id = ?", (rs, row) -> new Asked(tenant,
					rs.getObject("wrk_node_id", UUID.class), Stream.concat(Stream.of(ThreadMemoryService.COMMON), Stream.of((String[]) rs.getArray("agn").getArray()))
							.distinct().toList(), fact), id);
		}).subscribeOn(Schedulers.boundedElastic())
				.flatMap(asked -> documents.searchFrom(asked.tenant(), asked.node(), asked.marks(), asked.fact()))
				.map(result -> {
					Map<UUID, KnowledgeMemoriesView.Excerpt> best = new LinkedHashMap<>();
					for (KnowledgeSearch.Found found : result.found())
						best.putIfAbsent(found.document().document(), new KnowledgeMemoriesView.Excerpt(found.document().document(), found.document().title(),
								found.document().versionSeq(), found.document().node(), found.chunk().loc(), found.chunk().content()));
					return new KnowledgeMemoriesView.RelatedDocuments(result.status() != SearchResult.Status.UNAVAILABLE,
							best.values().stream().limit(DOCUMENTS).toList());
				});
	}

	/**
	 * 기억의 등급이 어디서 왔는지(#545). 그때 판정 전이라 기밀이 된 기억도 있어, 문서마다 저장할 때와 지금의 등급을 함께 준다. 방 문서의 제목은 관리자도 그
	 * 방을 볼 수 있을 때만 있다.
	 */
	KnowledgeMemoriesView.Grounds grounds(String tenantKey, UUID id, CurrentActor viewer) {
		UUID tenant = tenant(tenantKey);
		requireMemory(tenant, id);
		record Saved(String grade, String seen) {
		}
		Saved saved = jdbc.queryForObject("select grd, grd_json from knw_mem where id = ?",
				(rs, row) -> new Saved(rs.getString("grd"), rs.getString("grd_json")), id);
		if (saved.grade() == null) return new KnowledgeMemoriesView.Grounds(List.of(), List.of(), false);
		SeenGrade seen = SeenGrade.fromJson(json, saved.seen());
		record Found(UUID room, String title) {
		}
		// 지운 문서의 이름은 보이지 않는다.
		Map<UUID, Found> threadDocuments = new HashMap<>();
		jdbc.query("select id, thr_id, case when status <> 'DELETED' then file_name end as title from thr_doc where tnn_id = ? and id = any(?)",
				rs -> { threadDocuments.put(rs.getObject("id", UUID.class), new Found(rs.getObject("thr_id", UUID.class), rs.getString("title"))); },
				tenant, seen.docs().keySet().toArray(UUID[]::new));
		Map<UUID, String> titles = new HashMap<>();
		jdbc.query("select id, title from knw_doc where tnn_id = ? and id = any(?) and status <> 'DELETED'",
				rs -> { titles.put(rs.getObject("id", UUID.class), rs.getString("title")); }, tenant, seen.knowledge().keySet().toArray(UUID[]::new));
		Map<UUID, DocumentGrades.Row> threadGrades = grades.find(threadDocuments.keySet());
		Map<UUID, Grade> knowledgeGrades = grades.knowledge(seen.knowledge().keySet());

		List<KnowledgeMemoriesView.GroundDocument> shown = new ArrayList<>();
		List<Grade> hidden = new ArrayList<>();
		List<Grade> hiddenNow = new ArrayList<>();
		Map<UUID, Boolean> visible = new HashMap<>();
		seen.docs().forEach((document, then) -> {
			Found found = threadDocuments.get(document);
			Grade now = found == null ? null : threadGrades.get(document).grade().settled();
			if (found != null && !visible.computeIfAbsent(found.room(), room -> memories.room(room, viewer).state() == MemorySource.RoomState.VISIBLE)) {
				hidden.add(then);
				hiddenNow.add(now);
			} else shown.add(new KnowledgeMemoriesView.GroundDocument(KnowledgeMemoriesView.GroundKind.THREAD_DOCUMENT, found == null ? null : found.title(),
					DocumentGrade.name(then), found == null ? null : DocumentGrade.name(now)));
		});
		seen.knowledge().forEach((document, then) -> shown.add(new KnowledgeMemoriesView.GroundDocument(KnowledgeMemoriesView.GroundKind.KNOWLEDGE_DOCUMENT,
				titles.get(document), DocumentGrade.name(then), DocumentGrade.name(knowledgeGrades.get(document)))));
		return new KnowledgeMemoriesView.Grounds(shown, Stream.of(group(KnowledgeMemoriesView.GroundKind.HIDDEN_DOCUMENT, hidden, highest(hiddenNow)),
				group(KnowledgeMemoriesView.GroundKind.MEMORY, seen.memories().values(), null),
				group(KnowledgeMemoriesView.GroundKind.SKILL, seen.skills().values(), null)).filter(group -> group.count() > 0).toList(),
				seen.itemized().compareTo(Grade.valueOf(saved.grade())) < 0);
	}

	private static KnowledgeMemoriesView.GroundGroup group(KnowledgeMemoriesView.GroundKind kind, Collection<Grade> saved, String now) {
		return new KnowledgeMemoriesView.GroundGroup(kind, saved.size(), highest(saved), now);
	}

	private static String highest(Collection<Grade> grades) {
		return DocumentGrade.name(grades.contains(Grade.SECRET) ? Grade.SECRET : grades.contains(null) ? null
				: grades.stream().reduce(Grade.NORMAL, Grade::max));
	}

	// ------------------------------------------------------------------ 영향과 이력

	/** 이 기억이 쓰인 답변. 방의 제목은 관리자도 그 방을 볼 수 있을 때만 있다. 답변이나 방이 지워졌어도 센다. */
	KnowledgeMemoriesView.Uses uses(String tenantKey, UUID id, CurrentActor viewer) {
		requireMemory(tenant(tenantKey), id);
		record Row(Instant at, UUID thread, String agent) {
		}
		List<Row> rows = jdbc.query("select s.created_at, a.thr_id, a.pyl_json from knw_mem_use s left join msg a on a.id = s.msg_id where s.mem_id = ?"
				+ " order by s.created_at desc, s.msg_id limit " + ANSWERS, (rs, row) -> new Row(instant(rs, "created_at"), rs.getObject("thr_id", UUID.class),
						agent(rs.getString("pyl_json"), null)), id);
		Map<UUID, ThreadMemoryService.Room> rooms = new HashMap<>();
		List<KnowledgeMemoriesView.Use> answers = rows.stream().map(row -> {
			if (row.thread() == null) return new KnowledgeMemoriesView.Use(row.at(), null, MemorySource.RoomState.DELETED, null, null);
			ThreadMemoryService.Room room = rooms.computeIfAbsent(row.thread(), thread -> memories.room(thread, viewer));
			return new KnowledgeMemoriesView.Use(row.at(), row.agent(), room.state(), room.id(), room.title());
		}).toList();
		return new KnowledgeMemoriesView.Uses(jdbc.queryForObject("select count(*) from knw_mem_use where mem_id = ?", Integer.class, id), answers);
	}

	/** 대체로 이어진 기억과, 이 기억의 변경 기록. 승인되지 않은 후보와 함께 쓰기 요청은 이어진 것으로 보지 않는다. */
	KnowledgeMemoriesView.History history(String tenantKey, UUID id) {
		UUID tenant = tenant(tenantKey);
		requireMemory(tenant, id);
		List<KnowledgeMemoriesView.Version> lineage = jdbc.query("""
				with recursive earlier as (
					select m.id, case when not %s then m.prv_id end as prv_id from knw_mem m where m.id = ?
					union all select p.id, p.prv_id from knw_mem p join earlier e on p.id = e.prv_id
				), later as (
					select id from knw_mem where id = ?
					union all select s.id from knw_mem s join later l on s.prv_id = l.id where s.apv_at is not null and not %s
				) select m.*, %s as usable, %s as waiting from knw_mem m where m.id in (select id from earlier union select id from later)
				order by m.created_at, m.id""".formatted(ThreadMemoryService.SHARED, ThreadMemoryService.SHARED.replace("m.", "s."),
						ThreadMemoryService.USABLE, WAITING),
				(rs, row) -> new KnowledgeMemoriesView.Version(rs.getObject("id", UUID.class), KnowledgeDocumentService.agents(rs), rs.getString("fact"), rs.getString("status"),
						rs.getBoolean("usable"), instant(rs, "vld_from"), instant(rs, "vld_unt"),
						rs.getBoolean("waiting") ? instant(rs, "exp_at") : null), id, id);
		List<KnowledgeDocumentView.Event> events = jdbc.query("select " + KnowledgeAuditEntry.COLUMNS
				+ " from knw_adt where tnn_id = ? and trg_kind = ? and trg_id = ? order by seq desc", KnowledgeAuditEntry.MAPPER, tenant,
				KnowledgeTargetKind.MEMORY.name(), id).stream().map(entry -> event(KnowledgeDocumentView.Event.of(entry, json))).toList();
		return new KnowledgeMemoriesView.History(lineage, events);
	}

	/** 화면이 쓰는 값만 보낸다. 변경 기록에는 이유의 해시나 관련된 것의 id처럼 알릴 필요가 없는 값도 있다. */
	private KnowledgeDocumentView.Event event(KnowledgeDocumentView.Event full) {
		return new KnowledgeDocumentView.Event(full.seq(), full.action(), full.actorUserId(), full.actorName(), full.source(), full.reason(),
				shown(full.before()), shown(full.after()), full.createdAt());
	}

	private JsonNode shown(JsonNode values) {
		if (values == null) return null;
		ObjectNode shown = json.createObjectNode();
		for (String name : EVENT_VALUES) if (values.has(name)) shown.set(name, values.get(name));
		return shown;
	}

	// ------------------------------------------------------------------ 공통

	private List<KnowledgeMemoriesView.Item> items(String where, Object... args) {
		return jdbc.query(ITEM + where, (rs, row) -> new KnowledgeMemoriesView.Item(rs.getObject("id", UUID.class), rs.getObject("wrk_node_id", UUID.class),
				rs.getString("node_name"), rs.getBoolean("node_active"), KnowledgeDocumentService.agents(rs), rs.getString("fact"),
				rs.getString("status"), rs.getBoolean("usable"), rs.getString("rsn"), rs.getObject("user_id", UUID.class), null, instant(rs, "created_at"), instant(rs, "apv_at"),
				instant(rs, "vld_from"), instant(rs, "vld_unt"), rs.getBoolean("waiting") ? instant(rs, "exp_at") : null,
				rs.getBoolean("waiting") && rs.getBoolean("expiring"), rs.getObject("prv_id") != null, rs.getString("previous_fact"),
				rs.getObject("previous_node_id", UUID.class), together(rs), rs.getBoolean("share"), rs.getBoolean("revives"),
				rs.getInt("uses"), instant(rs, "last_at"), rs.getString("grd") == null ? null : Grade.valueOf(rs.getString("grd"))), args);
	}

	private static List<String> together(ResultSet rs) throws SQLException {
		return rs.getArray("previous_agents") == null ? null : ThreadMemoryService.together(List.of((String[]) rs.getArray("previous_agents").getArray()),
				KnowledgeDocumentService.agents(rs));
	}

	/** 다른 회사의 것이거나 완전 삭제됐으면 404다. */
	private String fact(UUID tenant, UUID id) {
		return jdbc.queryForList("select fact from knw_mem where id = ? and tnn_id = ? and fact is not null", String.class, id, tenant).stream().findFirst()
				.orElseThrow(KnowledgeMemoryService::notFound);
	}

	private void requireMemory(UUID tenant, UUID id) {
		if (jdbc.queryForList("select 1 from knw_mem where id = ? and tnn_id = ?", id, tenant).isEmpty()) throw notFound();
	}

	private String agent(String payload, String unnamed) {
		Agent agent = Agent.fromPylJson(json, payload);
		return agent == null ? unnamed : agent.key();
	}

	private static Instant instant(ResultSet rs, String column) throws SQLException {
		OffsetDateTime at = rs.getObject(column, OffsetDateTime.class);
		return at == null ? null : at.toInstant();
	}

	private static ResponseStatusException notFound() {
		return new ResponseStatusException(HttpStatus.NOT_FOUND);
	}
}
