package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.chat.KnowledgeAuditView.Change;
import com.onggijonggi.api.chat.KnowledgeAuditView.Revert;
import com.onggijonggi.api.chat.KnowledgeAuditView.ReviewState;
import com.onggijonggi.api.chat.KnowledgeAuditView.Signal;
import com.onggijonggi.api.knowledge.KnowledgeAuditVerifier;
import com.onggijonggi.common.document.KnowledgeGrade;
import com.onggijonggi.common.knowledge.KnowledgeActor;
import com.onggijonggi.common.knowledge.KnowledgeAuditEntry;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import com.onggijonggi.common.knowledge.KnowledgeChange;
import com.onggijonggi.common.knowledge.KnowledgeRequest;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : KnowledgeAuditService.java
 * Description : 지식 감사 화면(#546)의 조회와 [확인함]. 공통 지식 변경 기록(knw_adt)을 읽고, 위험 신호와 마지막 확인일은 저장하지 않고
 *               읽을 때마다 기록에서 구한다. 확인도 같은 기록에 새 동작(REVIEWED)으로 남긴다. 내용을 연 것은 서버 로그에 남긴다.
 *               인가는 SecurityConfig가 경로로 한다. AdminNames와 서류철 원본을 함께 쓰려고 chat 패키지에 둔다.
 */
@Service
public class KnowledgeAuditService {

	private static final Logger log = LoggerFactory.getLogger(KnowledgeAuditService.class);

	static final int PAGE_SIZE = 50;
	private static final int RECHECK_LIMIT = 100;
	/** 위험 신호를 찾는 기간. */
	private static final Duration SIGNAL_PERIOD = Duration.ofDays(90);

	private static final String REVIEWED = "REVIEWED";
	/** 확인 기록이 본 기록의 순번. 색인 ix_knw_adt_reviewed와 같은 식이어야 한다. */
	private static final String REVIEWED_SEQ = "(aft_json ->> 'reviewedSeq')::bigint";
	/** 기억을 글까지 볼 수 있는 사람(플랫폼 관리자)이 확인했다는 표시. 기록에는 그때의 역할이 남지 않는다. */
	private static final String TEXT_VISIBLE = "textVisible";

	/**
	 * 최근 기록마다의 위험 신호. 거르기 전의 모든 기록으로 세야 하므로 거르는 조건은 바깥에만 붙인다. 짧은 시간의 많은 변경은 이어진
	 * :burst건이 :window 안에 들면 그 안의 모두에 붙인다 — 뒤늦게 기준을 넘어도 앞의 것까지 표시된다.
	 * 기억을 고치거나 취소하거나 함께 쓰기를 승인할 때(#617) 함께 남는 기록(#542)은 사람이 따로 바꾼 것이 아니라 세지 않는다. 되돌린 기록은 동작이 같아도 사람이 한 것이라 센다.
	 * 두 시각을 빼지 않고 비교한다. 누가 한 기록의 시각을 infinity로 고쳤으면 빼기가 실패해 목록 전체가 열리지 않는다.
	 * 지침에는 노드가 없지만 공통 지침은 모든 전문가의 답변에 들어가므로 넓은 변경이다. 옮긴 것은 떠난 노드도 본다 — 그 아래의 방에서
	 * 한꺼번에 사라진다. 떠난 노드도 글자로 견준다. 고친 기록의 잘못된 id를 uuid로 바꾸다 실패하면 목록 전체가 열리지 않는다.
	 * wide_node는 exists로 잇지 않는다. 조건이 기록에 매이면 기록마다 넓은 노드를 모두 훑는다. in은 한 번 만든 해시에서 찾는다.
	 */
	private static final String SIGNALS = """
			with wide_node as (
			  select n.id::text as id from wrk_node n left join wrk_node p on p.id = n.prn_id
			  where n.tnn_id = :tenant and (n.kind = 'COMMON' or p.kind = 'ROOT')
			), recent as (
			  select seq, trg_kind, trg_id, evt_kind, wrk_node_id, created_at, aft_json ->> 'objectionId' as objection,
			         case when evt_kind = 'NODE_MOVED' then bfr_json ->> 'nodeId' end as left_node,
			         counted_user, created_at <= lag(created_at, :burst - 1) over (partition by counted_user order by created_at, seq)
			             + :window * interval '1 second' as closes
			  from knw_adt cross join lateral (select case when trg_kind = 'MEMORY' and aft_json ->> 'revertedSeq' is null
			        and (evt_kind in ('OBJECTION_ACCEPTED', 'REPLACED', 'RESTORED') or aft_json ->> 'sharedFrom' is not null)
			      then null else act_user_id end as counted_user) counted where tnn_id = :tenant and created_at >= :since and evt_kind <> 'REVIEWED'
			), widely_used as (
			  select mem_id from knw_mem_use where mem_id in (select trg_id from recent where trg_kind = 'MEMORY')
			  group by mem_id having count(*) >= :uses
			), signals as (
			  select seq,
			         coalesce(wrk_node_id::text in (select id from wide_node) or left_node in (select id from wide_node), false)
			             or trg_kind = 'INSTRUCTION' and exists (select 1 from agn_ins i where i.id = recent.trg_id and i.agn_key = 'common') as wide,
			         counted_user is not null and coalesce(bool_or(closes) over (partition by counted_user order by created_at, seq
			             rows between current row and (:burst - 1) following), false) as burst,
			         trg_kind = 'GRADE' and evt_kind = 'LOWERED' as lowered,
			         trg_kind = 'MEMORY' and trg_id in (select mem_id from widely_used) as used,
			         trg_kind = 'MEMORY' and evt_kind = 'OBJECTED' and coalesce(objection in (select id::text from knw_mem_obj
			             where tnn_id = :tenant and status = 'OPEN'), false) as objected
			  from recent
			)
			""";

	/**
	 * 지금 쓰는 서류철, 스킬, 지침, 확정 기억의 마지막 확인일. 기준은 마지막으로 사람이 바꾼 기록이고, 사람이 바꾼 적이 없으면(설치 파일에서 들여온 지침)
	 * 처음 들어온 기록이다. 확인은 그 기록이나 그 뒤의 것을 본 것만, 바꾼 사람이 아닌 사람의 것만 센다 — 아니면 자기가 바꾼 것을
	 * 남의 옛 기록을 확인해 넘길 수 있다. 역할 설명(ROLE_CHANGED)과 등급(GRADE)의 변경은 글을 다시 읽은 것이
	 * 아니라서, 바꾼 것도 확인한 것도 세지 않는다. 기억의 이의 요청도 그렇다. 기억의 글은 감사자에게 보이지 않으므로, 기억은 글을 볼 수 있는
	 * 사람의 확인(TEXT_VISIBLE)만 센다.
	 * 보는 사람이 확인할 수 없는 것은 뒤로 보낸다. 앞에 두면 줄지 않는 줄이 :limit을 다 채워, 확인할 수 있는 것이 끝내 나오지 않는다.
	 */
	private static final String RECHECK = """
			with live as (
			  select 'FOLDER' as kind, id, title, wrk_node_id as node
			  from knw_doc where tnn_id = :tenant and status = 'ACTIVE' and cur_ver_id is not null
			  union all
			  select 'SKILL', s.id, v.lbl, s.wrk_node_id
			  from knw_skl s join knw_skl_ver v on v.skl_id = s.id and v.ver = s.cur_ver where s.tnn_id = :tenant and s.status = 'ACTIVE'
			  union all
			  select 'INSTRUCTION', i.id, i.agn_key, null from agn_ins i
			  where i.tnn_id = :tenant and (select v.content from agn_ins_ver v where v.agn_ins_id = i.id order by v.ver desc limit 1) <> ''
			  union all
			  select 'MEMORY', m.id, null, m.wrk_node_id from knw_mem m where m.tnn_id = :tenant and %s
			), checked as (
			  select live.*, base.seq, base.act_user_id, base.src_kind, greatest(base.created_at, (
			      select max(review.created_at) from knw_adt review
			      join knw_adt seen on seen.tnn_id = review.tnn_id and seen.seq = (review.aft_json ->> 'reviewedSeq')::bigint
			      where review.tnn_id = :tenant and review.trg_id = live.id and review.trg_kind = live.kind and review.evt_kind = 'REVIEWED'
			      and seen.evt_kind not in ('ROLE_CHANGED', 'OBJECTED', 'OBJECTION_ACCEPTED', 'OBJECTION_REJECTED') and seen.seq >= base.seq
			      and (live.kind <> 'MEMORY' or review.aft_json ->> 'textVisible' = 'true')
			      and review.act_user_id is distinct from base.act_user_id)) as checked_at
			  from live cross join lateral (
			    select seq, act_user_id, src_kind, created_at from knw_adt
			    where tnn_id = :tenant and trg_id = live.id and trg_kind = live.kind and evt_kind not in ('REVIEWED', 'ROLE_CHANGED', 'OBJECTED', 'OBJECTION_ACCEPTED', 'OBJECTION_REJECTED')
			    order by act_user_id is null, case when act_user_id is null then seq else -seq end limit 1) base
			)
			select checked.*, count(*) over () as total, m.agn as agents, m.created_at as saved_at,
			       (select count(*) from knw_mem_use u where u.mem_id = m.id) as uses
			from checked left join knw_mem m on m.id = checked.id and checked.kind = 'MEMORY'
			where checked_at < :due
			order by (act_user_id = :actor or kind = 'MEMORY' and not :manages) is true, checked_at, checked.id limit :limit
			""".formatted(ThreadMemoryService.LIVE);

	/** 목록의 조건. null은 거르지 않는다. */
	public record Filter(boolean attention, KnowledgeTargetKind kind, UUID nodeId, UUID actorId, Instant from, Instant to, boolean system,
			Long before) { }

	/** 서류철의 버전. */
	private static final String FOLDER_VERSIONS = """
			select v.ver_seq as ver, v.id = d.cur_ver_id is true as current, null as content, v.id, v.file_name, v.file_size
			from knw_doc d join knw_doc_ver v on v.doc_id = d.id
			where d.tnn_id = ? and d.id = ? and (v.id = d.cur_ver_id or v.ver_seq = any(?)) order by ver""";
	/** 방에서 만든 초안의 글은 방의 대화에서 나온 것이라, 관리자가 승인한 버전부터 보인다. 승인하지 않은 초안은 보일 것이 없다. */
	private static final String SKILL_VERSIONS = """
			select v.ver, v.ver = s.cur_ver as current, v.lbl || E'\\n' || v.dsc || E'\\n\\n' || v.content as content
			from knw_skl s join knw_skl_ver v on v.skl_id = s.id
			where s.tnn_id = ? and s.id = ? and (v.ver = s.cur_ver or v.ver = any(?))
			  and (s.src_thr_id is null or v.ver >= (select min((a.aft_json ->> 'version')::int) from knw_adt a
			      where a.tnn_id = s.tnn_id and a.trg_id = s.id and a.trg_kind = 'SKILL' and a.evt_kind = 'APPROVED'))
			order by v.ver""";
	private static final String INSTRUCTION_VERSIONS = """
			select v.ver, v.ver = (select max(ver) from agn_ins_ver where agn_ins_id = i.id) as current, v.content
			from agn_ins i join agn_ins_ver v on v.agn_ins_id = i.id
			where i.tnn_id = ? and i.id = ? and (v.ver = (select max(ver) from agn_ins_ver where agn_ins_id = i.id) or v.ver = any(?))
			order by v.ver""";

	private record Row(KnowledgeAuditEntry entry, List<Signal> signals) { }
	/** 기록의 대상을 찾은 곳과 보일 이름. */
	private record Target(String title, KnowledgeTargetKind kind, KnowledgeAuditView.MemoryPlace memoryPlace) { }
	private record Reviewed(long reviewedSeq, UUID userId, Instant at, boolean textVisible) { }
	private record Due(long total, long seq, String kind, String title, UUID node, Instant checkedAt, UUID changedBy, String source,
			KnowledgeAuditView.Memory memory) { }

	private final JdbcTemplate jdbc;
	private final NamedParameterJdbcTemplate named;
	private final TransactionTemplate transactions;
	private final KnowledgeAuditWriter audits;
	private final KnowledgeAuditVerifier verifier;
	private final KnowledgeSources sources;
	private final KnowledgeRevertService reverts;
	private final AdminNames names;
	private final GradeProperties grades;
	private final ObjectMapper json;
	private final int burstCount;
	private final int memoryUseCount;
	private final Duration burstWindow;
	private final Duration recheckAfter;

	KnowledgeAuditService(JdbcTemplate jdbc, PlatformTransactionManager manager, KnowledgeAuditWriter audits, KnowledgeAuditVerifier verifier,
			KnowledgeSources sources, KnowledgeRevertService reverts, AdminNames names, GradeProperties grades, ObjectMapper json,
			@Value("${app.knowledge.audit.burst-count}") int burstCount, @Value("${app.knowledge.audit.burst-window}") Duration burstWindow,
			@Value("${app.knowledge.audit.memory-use-count}") int memoryUseCount,
			@Value("${app.knowledge.audit.recheck-after}") Duration recheckAfter) {
		if (burstCount < 2) throw new IllegalArgumentException("app.knowledge.audit.burst-count는 2 이상이어야 한다: " + burstCount);
		if (memoryUseCount < 1)
			throw new IllegalArgumentException("app.knowledge.audit.memory-use-count는 1 이상이어야 한다: " + memoryUseCount);
		this.jdbc = jdbc;
		this.named = new NamedParameterJdbcTemplate(jdbc);
		this.transactions = new TransactionTemplate(manager);
		this.audits = audits;
		this.verifier = verifier;
		this.sources = sources;
		this.reverts = reverts;
		this.names = names;
		this.grades = grades;
		this.json = json;
		this.burstCount = burstCount;
		this.memoryUseCount = memoryUseCount;
		this.burstWindow = burstWindow;
		this.recheckAfter = recheckAfter;
	}

	// ------------------------------------------------------------------ 회사와 거르기

	public Mono<KnowledgeAuditView.Tenants> tenants(boolean manages) {
		return blocking(() -> new KnowledgeAuditView.Tenants(manages,
				jdbc.query("select tnn_key, name from tnn where status = 'ACTIVE' order by tnn_key",
						(rs, row) -> new KnowledgeAuditView.Tenant(rs.getString("tnn_key"), rs.getString("name")))));
	}

	public Mono<KnowledgeAuditView.Options> options(String tenantKey) {
		return blocking(() -> {
			UUID tenant = tenant(tenantKey);
			List<KnowledgeAuditView.Node> nodes = jdbc.query("""
					select n.id, p.id as parent, n.name, n.status = 'ACTIVE' as active
					from wrk_node n left join wrk_node p on p.id = n.prn_id and p.kind <> 'ROOT'
					where n.tnn_id = ? and n.kind <> 'ROOT' order by n.kind = 'COMMON' desc, n.name, n.id""",
					(rs, row) -> new KnowledgeAuditView.Node(rs.getObject("id", UUID.class), rs.getObject("parent", UUID.class),
							rs.getString("name"), rs.getBoolean("active")), tenant);
			List<UUID> people = jdbc.queryForList(
					"select distinct act_user_id from knw_adt where tnn_id = ? and act_user_id is not null", UUID.class, tenant);
			return Map.entry(nodes, people);
		}).flatMap(found -> names.ofUsers(found.getValue()).map(known -> new KnowledgeAuditView.Options(found.getKey(),
				found.getValue().stream().map(id -> new KnowledgeAuditView.Person(id, known.get(id))).toList(), grades.displayNames())));
	}

	// ------------------------------------------------------------------ 최근 바뀐 것

	/** 새 기록부터. 순번으로 이어 읽어, 읽는 사이에 기록이 늘어도 겹치거나 빠지지 않는다. */
	public Mono<KnowledgeAuditView.Changes> changes(String tenantKey, CurrentActor actor, Filter filter) {
		return blocking(() -> {
			UUID tenant = tenant(tenantKey);
			StringBuilder where = new StringBuilder();
			MapSqlParameterSource params = new MapSqlParameterSource("limit", PAGE_SIZE + 1);
			if (!filter.system()) where.append(" and act_kind = 'USER'");
			if (filter.kind() != null) condition(where, params, kindClause(filter.kind()), "kind", filter.kind().name());
			// 옮긴 것은 떠난 노드에서도 보인다.
			if (filter.nodeId() != null)
				condition(where, params, "(wrk_node_id = :node or bfr_json ->> 'nodeId' = :node::text)", "node", filter.nodeId());
			if (filter.actorId() != null) condition(where, params, "act_user_id = :actor", "actor", filter.actorId());
			if (filter.from() != null) condition(where, params, "created_at >= :from", "from", filter.from().atOffset(ZoneOffset.UTC));
			if (filter.to() != null) condition(where, params, "created_at < :to", "to", filter.to().atOffset(ZoneOffset.UTC));
			if (filter.before() != null) condition(where, params, "seq < :before", "before", filter.before());
			if (filter.attention()) where.append(" and (wide or burst or lowered or used or objected) and not exists (select 1 from knw_adt r where r.tnn_id = :tenant"
					+ " and r.evt_kind = 'REVIEWED' and (r.aft_json ->> 'reviewedSeq')::bigint = knw_adt.seq)");
			List<Row> rows = rows(tenant, where + " order by seq desc limit :limit", params);
			boolean more = rows.size() > PAGE_SIZE;
			return new Page(tenant, more ? rows.subList(0, PAGE_SIZE) : rows, more);
		}).flatMap(page -> views(page.tenant(), actor, page.rows())
				.map(items -> new KnowledgeAuditView.Changes(items, page.more() ? items.get(items.size() - 1).seq() : null)));
	}

	/** 서류철과 스킬의 등급은 서류철과 스킬을 골라도 나온다. 확인 기록에는 무엇의 등급인지가 없어 대상으로 가린다. */
	private static String kindClause(KnowledgeTargetKind kind) {
		String graded = switch (kind) {
			case FOLDER -> "knw_doc";
			case SKILL -> "knw_skl";
			default -> null;
		};
		return graded == null ? "trg_kind = :kind"
				: "(trg_kind = :kind or trg_kind = 'GRADE' and exists (select 1 from " + graded + " g where g.id = knw_adt.trg_id))";
	}

	private record Page(UUID tenant, List<Row> rows, boolean more) { }

	private static void condition(StringBuilder where, MapSqlParameterSource params, String clause, String name, Object value) {
		where.append(" and ").append(clause);
		params.addValue(name, value);
	}

	private List<Row> rows(UUID tenant, String where, MapSqlParameterSource params) {
		params.addValue("tenant", tenant).addValue("since", Instant.now().minus(SIGNAL_PERIOD).atOffset(ZoneOffset.UTC))
				.addValue("burst", burstCount).addValue("window", burstWindow.toSeconds()).addValue("uses", memoryUseCount);
		return named.query(SIGNALS + "select " + KnowledgeAuditEntry.COLUMNS + ", wide, burst, lowered, used, objected"
				+ " from knw_adt left join signals using (seq) where tnn_id = :tenant" + where, params,
				(rs, row) -> new Row(KnowledgeAuditEntry.MAPPER.mapRow(rs, row), signals(rs)));
	}

	private static List<Signal> signals(ResultSet rs) throws SQLException {
		List<Signal> signals = new ArrayList<>();
		if (rs.getBoolean("wide")) signals.add(Signal.WIDE_SCOPE);
		if (rs.getBoolean("burst")) signals.add(Signal.BURST);
		if (rs.getBoolean("lowered")) signals.add(Signal.GRADE_LOWERED);
		if (rs.getBoolean("used")) signals.add(Signal.WIDELY_USED);
		if (rs.getBoolean("objected")) signals.add(Signal.OBJECTION_OPEN);
		return signals;
	}

	private record Found(Map<UUID, Target> targets, List<Reviewed> reviews, Map<Long, Revert> reverts) { }

	/** 기록에 대상의 이름, 확인한 사람, 되돌릴 수 있는지, 사람 이름을 붙인다. */
	private Mono<List<Change>> views(UUID tenant, CurrentActor actor, List<Row> rows) {
		List<KnowledgeAuditEntry> entries = rows.stream().map(Row::entry).toList();
		return blocking(() -> new Found(targets(tenant, rows), reviews(tenant, entries.stream().map(KnowledgeAuditEntry::seq).toList()),
				reverts.states(tenant, entries)))
				.flatMap(found -> names.ofUsers(Stream.concat(entries.stream().map(KnowledgeAuditEntry::actorUserId),
						found.reviews().stream().map(Reviewed::userId)).filter(Objects::nonNull).toList())
						.map(known -> rows.stream().map(row -> view(row, found, known, actor)).toList()));
	}

	private Change view(Row row, Found found, Map<UUID, String> known, CurrentActor actor) {
		KnowledgeAuditEntry entry = row.entry();
		List<Reviewed> own = found.reviews().stream().filter(review -> review.reviewedSeq() == entry.seq()).toList();
		Target target = found.targets().get(entry.targetId());
		boolean reasonShown = reasonByManager(entry);
		return new Change(entry.seq(), entry.targetKind(), target == null ? null : target.title(),
				target == null || !entry.targetKind().equals(KnowledgeTargetKind.GRADE.name()) ? null : target.kind(), entry.workspaceNodeId(),
				entry.action(), known.get(entry.actorUserId()), entry.source(), reasonShown ? entry.reason() : null, !reasonShown && entry.reason() != null,
				tree(entry.beforeJson()), tree(entry.afterJson()), entry.createdAt(), row.signals(),
				own.stream().map(review -> new KnowledgeAuditView.Review(known.get(review.userId()), review.at())).toList(), state(entry, own, actor), openable(entry),
				found.reverts().get(entry.seq()), target == null ? null : target.memoryPlace());
	}

	/** 이유를 관리자가 썼는가. 방 문서의 등급과 기억의 이유는 방 참여자가 쓴 글이라, 관리자의 것으로 밝혀진 것만 보낸다. */
	private boolean reasonByManager(KnowledgeAuditEntry entry) {
		return switch (entry.targetKind()) {
			case "GRADE" -> List.of(KnowledgeGrade.DOCUMENT, KnowledgeGrade.SKILL).contains(gradeOf(entry));
			case "SKILL" -> entry.action().equals("REJECTED") || reverting(entry);
			case "INSTRUCTION", "FOLDER" -> reverting(entry);
			default -> false;
		};
	}

	/** 다른 변경을 되돌린 기록인가. */
	private boolean reverting(KnowledgeAuditEntry entry) {
		return entry.afterJson() != null && json.readTree(entry.afterJson()).has(KnowledgeRevert.REVERTED_SEQ);
	}

	private ReviewState state(KnowledgeAuditEntry entry, List<Reviewed> reviews, CurrentActor actor) {
		if (entry.action().equals(REVIEWED)) return ReviewState.NONE;
		if (actor.userId().equals(entry.actorUserId())) return ReviewState.OWN;
		return reviews.stream().anyMatch(review -> review.userId().equals(actor.userId()) && fresh(review))
				? ReviewState.REVIEWED : ReviewState.REVIEWABLE;
	}

	/** 서류철의 제목, 지침 칸의 이름, 스킬의 보이는 이름. 방 문서의 이름과 기억의 글은 방 참여자의 것이라 찾지 않는다. 기억은 어느 보기에 있는지만 본다. */
	private Map<UUID, Target> targets(UUID tenant, List<Row> rows) {
		Map<UUID, Target> targets = new HashMap<>();
		UUID[] ids = rows.stream().map(row -> row.entry().targetId()).distinct().toArray(UUID[]::new);
		jdbc.query("""
				select id, title, 'FOLDER' as kind, null as memory_place from knw_doc where tnn_id = ? and id = any(?)
				union all select id, agn_key, 'INSTRUCTION', null from agn_ins where tnn_id = ? and id = any(?)
				union all select s.id, v.lbl, 'SKILL', null from knw_skl s join knw_skl_ver v on v.skl_id = s.id and v.ver = s.cur_ver
				where s.tnn_id = ? and s.id = any(?)
				union all select m.id, null, 'MEMORY', case when %s or exists (select 1 from knw_mem_obj o
					where o.mem_id = m.id and o.status = 'OPEN') then 'WAITING' when %s then 'CONFIRMED' when m.fact is not null then 'ENDED' end
				from knw_mem m where m.tnn_id = ? and m.id = any(?)""".formatted(ThreadMemoryService.WAITING, ThreadMemoryService.LIVE),
				rs -> {
					String view = rs.getString("memory_place");
					targets.put(rs.getObject("id", UUID.class), new Target(rs.getString("title"), KnowledgeTargetKind.valueOf(rs.getString("kind")),
							view == null ? null : KnowledgeAuditView.MemoryPlace.valueOf(view)));
				}, tenant, ids, tenant, ids, tenant, ids, tenant, ids);
		return targets;
	}

	/** 그 기록들의 [확인함]. 먼저 한 것부터. */
	private List<Reviewed> reviews(UUID tenant, List<Long> seqs) {
		return jdbc.query("select " + REVIEWED_SEQ + " as reviewed, act_user_id, created_at, aft_json ->> '" + TEXT_VISIBLE
				+ "' = 'true' as text_visible from knw_adt"
				+ " where tnn_id = ? and evt_kind = 'REVIEWED' and " + REVIEWED_SEQ + " = any(?) order by seq",
				(rs, row) -> new Reviewed(rs.getLong("reviewed"), rs.getObject("act_user_id", UUID.class),
						rs.getTimestamp("created_at").toInstant(), rs.getBoolean("text_visible")), tenant, seqs.toArray(Long[]::new));
	}

	// ------------------------------------------------------------------ 확인함

	/**
	 * 기록 하나를 확인했다고 남긴다. 자기가 한 변경이면 거절한다. 같은 사람이 다시 눌러도 하나만 남지만, 재확인 기간이 지났으면 새로
	 * 남긴다 — 아니면 [재확인 필요]에 다시 나온 것을 같은 사람이 영영 확인할 수 없다. 기억은 감사자도 변경을 확인할 수 있지만, 글을 볼 수 있는
	 * 플랫폼 관리자(manages)의 확인만 재확인으로 친다.
	 */
	public Mono<Change> review(String tenantKey, CurrentActor actor, boolean manages, long seq) {
		return blocking(() -> {
			UUID tenant = tenant(tenantKey);
			KnowledgeAuditEntry entry = entry(tenant, seq);
			if (entry.action().equals(REVIEWED)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
			if (actor.userId().equals(entry.actorUserId())) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
			transactions.executeWithoutResult(tx -> recordReview(tenant, actor, manages, entry));
			return tenant;
		}).flatMap(tenant -> blocking(() -> rows(tenant, " and seq = :seq", new MapSqlParameterSource("seq", seq)))
				.flatMap(rows -> views(tenant, actor, rows)).map(changes -> changes.get(0)));
	}

	private void recordReview(UUID tenant, CurrentActor actor, boolean manages, KnowledgeAuditEntry entry) {
		// 이 회사의 기록을 멈춰 두고 본다. 동시에 누른 요청이 먼저 남긴 확인을 놓치지 않는다.
		jdbc.queryForList("select last_seq from knw_adt_tail where tnn_id = ? for update", tenant);
		boolean textVisible = manages && entry.targetKind().equals(KnowledgeTargetKind.MEMORY.name());
		if (reviews(tenant, List.of(entry.seq())).stream().anyMatch(review -> review.userId().equals(actor.userId()) && fresh(review)
				&& (!textVisible || review.textVisible()))) return;
		Map<String, Object> values = textVisible ? Map.of("reviewedSeq", entry.seq(), TEXT_VISIBLE, true) : Map.of("reviewedSeq", entry.seq());
		audits.record(new KnowledgeRequest(tenant, UUID.randomUUID(), KnowledgeActor.user(actor.userId()),
				KnowledgeTargetKind.valueOf(entry.targetKind()), entry.targetId(), REVIEWED, null, values),
				new KnowledgeChange(entry.targetId(), entry.workspaceNodeId(), null, values, null, null));
	}

	private boolean fresh(Reviewed review) {
		return !review.at().isBefore(Instant.now().minus(recheckAfter));
	}

	// ------------------------------------------------------------------ 재확인 필요

	/** 기간이 지나도록 아무도 바꾸거나 확인하지 않은 서류철, 스킬, 지침, 확정 기억. 보는 사람이 확인할 수 있는 것부터, 그 안에서 오래된 것부터. */
	public Mono<KnowledgeAuditView.Recheck> recheck(String tenantKey, CurrentActor actor, boolean manages) {
		return blocking(() -> named.query(RECHECK, new MapSqlParameterSource("tenant", tenant(tenantKey))
				.addValue("due", Instant.now().minus(recheckAfter).atOffset(ZoneOffset.UTC)).addValue("limit", RECHECK_LIMIT)
				.addValue("actor", actor.userId()).addValue("manages", manages),
				(rs, row) -> new Due(rs.getLong("total"), rs.getLong("seq"), rs.getString("kind"), rs.getString("title"),
						rs.getObject("node", UUID.class), rs.getTimestamp("checked_at").toInstant(), rs.getObject("act_user_id", UUID.class),
						rs.getString("src_kind"), rs.getArray("agents") == null ? null : new KnowledgeAuditView.Memory(List.of((String[]) rs.getArray("agents").getArray()),
								rs.getTimestamp("saved_at").toInstant(), rs.getInt("uses")))))
				.flatMap(due -> names.ofUsers(due.stream().map(Due::changedBy).filter(Objects::nonNull).toList())
						.map(known -> new KnowledgeAuditView.Recheck(due.isEmpty() ? 0 : due.get(0).total(), due.stream()
								.map(item -> new KnowledgeAuditView.RecheckItem(item.seq(), item.kind(), item.title(), item.node(),
										item.checkedAt(), known.get(item.changedBy()), item.source(),
										item.memory() != null && !manages ? ReviewState.MANAGER
												: actor.userId().equals(item.changedBy()) ? ReviewState.OWN : ReviewState.REVIEWABLE, item.memory()))
								.toList())));
	}

	// ------------------------------------------------------------------ 내용

	/**
	 * 기록이 가리키는 버전과 지금 쓰는 버전. 기록에는 해시만 있어 각 기능의 버전 표에서 읽는다. 등급은 버전을 바꾸지 않으므로 바꾸기
	 * 전과 뒤가 아니라 등급을 바꾼 버전 하나다.
	 */
	public Mono<KnowledgeAuditView.Content> content(String tenantKey, CurrentActor actor, long seq) {
		return blocking(() -> {
			UUID tenant = tenant(tenantKey);
			KnowledgeAuditEntry entry = entry(tenant, seq);
			if (!openable(entry)) throw notFound();
			boolean grade = entry.targetKind().equals(KnowledgeTargetKind.GRADE.name());
			Integer graded = grade ? version(entry.afterJson()) : null;
			Integer before = grade ? null : version(entry.beforeJson());
			Integer after = grade ? null : version(entry.afterJson());
			Integer[] wanted = Stream.of(before, after, graded).filter(Objects::nonNull).toArray(Integer[]::new);
			boolean skill = entry.targetKind().equals(KnowledgeTargetKind.SKILL.name()) || gradeOf(entry).equals(KnowledgeGrade.SKILL);
			boolean folder = !skill && !entry.targetKind().equals(KnowledgeTargetKind.INSTRUCTION.name());
			KnowledgeAuditView.Content content = folder && !live(tenant, entry.targetId()) ? new KnowledgeAuditView.Content(true, List.of())
					: new KnowledgeAuditView.Content(false, jdbc.query(skill ? SKILL_VERSIONS : folder ? FOLDER_VERSIONS : INSTRUCTION_VERSIONS,
							(rs, row) -> {
						int version = rs.getInt("ver");
						return new KnowledgeAuditView.Version(version, Objects.equals(version, before), Objects.equals(version, after),
								Objects.equals(version, graded), rs.getBoolean("current"), rs.getString("content"),
								folder ? new KnowledgeAuditView.File(rs.getObject("id", UUID.class), rs.getString("file_name"),
										rs.getLong("file_size")) : null);
					}, tenant, entry.targetId(), wanted));
			log.info("지식 감사 열람 userId={} tenantId={} seq={} kind={} targetId={}", actor.userId(), tenant, seq, entry.targetKind(),
					entry.targetId());
			return content;
		});
	}

	/** 서류철 한 버전의 원본. 저장소에서 읽는 사이에 삭제됐으면 돌려주지 않는다. */
	public Mono<ThreadDocumentService.Original> original(String tenantKey, CurrentActor actor, long seq, UUID versionId) {
		return blocking(() -> {
			UUID tenant = tenant(tenantKey);
			KnowledgeAuditEntry entry = entry(tenant, seq);
			UUID document = entry.targetId();
			if (!openable(entry) || !live(tenant, document)) throw notFound();
			record Stored(String name, String hash) { }
			Stored stored = jdbc.query("select file_name, content_hash from knw_doc_ver where id = ? and doc_id = ?",
					(rs, row) -> new Stored(rs.getString(1), rs.getString(2)), versionId, document).stream().findFirst()
					.orElseThrow(KnowledgeAuditService::notFound);
			byte[] bytes;
			try {
				bytes = sources.read(tenant, document, versionId, stored.hash());
			} catch (ThreadDocumentException unavailable) {
				if (!live(tenant, document)) throw notFound();
				throw unavailable;
			}
			if (!live(tenant, document)) throw notFound();
			log.info("지식 감사 원본 열람 userId={} tenantId={} seq={} targetId={} versionId={}", actor.userId(), tenant, seq, document, versionId);
			return new ThreadDocumentService.Original(stored.name(), bytes);
		});
	}

	/** 서류철이 남아 있는가. 삭제하면 버전 행은 남고 원본은 지워진다. */
	private boolean live(UUID tenant, UUID document) {
		return !jdbc.queryForList("select 1 from knw_doc where tnn_id = ? and id = ? and status = 'ACTIVE'", tenant, document).isEmpty();
	}

	/**
	 * 등급 기록은 서류철과 스킬의 것만 연다. 방 문서는 회사 지식이 아니라 방의 것이고, 플랫폼 관리자에게도 방의 자료를 볼 권한은 없다.
	 * 승인하지 않은 초안의 글도 아직 회사 지식이 아니다.
	 */
	private boolean openable(KnowledgeAuditEntry entry) {
		if (entry.action().equals(REVIEWED)) return false;
		return switch (entry.targetKind()) {
			case "FOLDER", "INSTRUCTION" -> true;
			case "SKILL" -> !List.of("DRAFTED", "REJECTED").contains(entry.action());
			case "GRADE" -> List.of(KnowledgeGrade.DOCUMENT, KnowledgeGrade.SKILL).contains(gradeOf(entry));
			default -> false;
		};
	}

	/** 등급의 기록이 적은, 무엇의 등급인지. 적혀 있지 않으면 빈 글자다. */
	private String gradeOf(KnowledgeAuditEntry entry) {
		return entry.afterJson() == null ? "" : json.readTree(entry.afterJson()).path("of").asString("");
	}

	private Integer version(String values) {
		JsonNode version = values == null ? null : json.readTree(values).get("version");
		return version == null || !version.isInt() ? null : version.asInt();
	}

	// ------------------------------------------------------------------ 무결성 검사

	public Mono<KnowledgeAuditView.Verification> verification(String tenantKey) {
		return blocking(() -> verification(tenant(tenantKey)));
	}

	public Mono<KnowledgeAuditView.Verification> verify(String tenantKey) {
		return blocking(() -> {
			UUID tenant = tenant(tenantKey);
			verifier.start(tenant);
			return verification(tenant);
		});
	}

	private KnowledgeAuditView.Verification verification(UUID tenant) {
		// 결과보다 먼저 본다. 나중에 보면 그 사이에 끝난 검사가 옛 결과와 함께 "끝났다"로 보인다.
		boolean running = verifier.isRunning(tenant);
		return jdbc.query("select chc_at, last_seq, err_cnt, err_json from knw_adt_vrf where tnn_id = ?",
				(rs, row) -> new KnowledgeAuditView.Verification(running, rs.getTimestamp("chc_at").toInstant(), rs.getLong("last_seq"),
						rs.getLong("err_cnt"), Arrays.asList(json.readValue(rs.getString("err_json"), KnowledgeAuditView.Break[].class))),
				tenant).stream().findFirst().orElse(new KnowledgeAuditView.Verification(running, null, 0, 0, List.of()));
	}

	// ------------------------------------------------------------------ 공통

	private UUID tenant(String key) {
		return jdbc.queryForList("select id from tnn where tnn_key = ? and status = 'ACTIVE'", UUID.class, key).stream().findFirst()
				.orElseThrow(KnowledgeAuditService::notFound);
	}

	private KnowledgeAuditEntry entry(UUID tenant, long seq) {
		return jdbc.query("select " + KnowledgeAuditEntry.COLUMNS + " from knw_adt where tnn_id = ? and seq = ?", KnowledgeAuditEntry.MAPPER,
				tenant, seq).stream().findFirst().orElseThrow(KnowledgeAuditService::notFound);
	}

	private JsonNode tree(String values) {
		return values == null ? null : json.readTree(values);
	}

	private static ResponseStatusException notFound() {
		return new ResponseStatusException(HttpStatus.NOT_FOUND);
	}

	private static <T> Mono<T> blocking(Callable<T> work) {
		return Mono.fromCallable(work).subscribeOn(Schedulers.boundedElastic());
	}
}
