package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.common.knowledge.KnowledgeActor;
import com.onggijonggi.common.knowledge.KnowledgeAuditEntry;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import com.onggijonggi.common.knowledge.KnowledgeChange;
import com.onggijonggi.common.knowledge.KnowledgeChangeReplayedException;
import com.onggijonggi.common.knowledge.KnowledgeRequest;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : KnowledgeSkillService.java
 * Description : 노드에 붙는 조직 스킬의 만들기·고치기·되돌리기·전문가 표시 변경·이동·켜고 끄기·삭제와 조회(이슈 #540). 플랫폼 관리자 인가는
 *               SecurityConfig가 경로로 한다. 호출부는 boundedElastic에서 실행한다.
 *               잠금은 서류철(KnowledgeDocumentService)과 같은 순서다: 고객사 → 스킬 → 노드 → (이미 끝난 요청인지) → 변경 → 기록.
 *               글(label·설명·본문)은 버전에 속해 expectedVersion으로 겹친 저장을 가리고, 나머지는 스킬에 속해 이력이 변경 기록에만 남는다.
 *               방에서 읽는 쪽은 OrganizationSkills다.
 */
@Service
public class KnowledgeSkillService {

	static final int MAX_LABEL_LENGTH = 60;

	/** 스킬과 지금 쓰는 버전. */
	private static final String CURRENT = "select s.*, v.lbl, v.dsc, v.content from knw_skl s join knw_skl_ver v on v.skl_id = s.id and v.ver = s.cur_ver";

	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final KnowledgeAuditWriter audits;
	private final SkillDefinitions builtIns;
	private final ObjectMapper json;
	private final int maxBodyChars;

	KnowledgeSkillService(JdbcTemplate jdbc, PlatformTransactionManager manager, KnowledgeAuditWriter audits, SkillDefinitions builtIns,
			ObjectMapper json, @Value("${app.thread.ai.skill.max-body-chars:6000}") int maxBodyChars) {
		this.jdbc = jdbc;
		this.transactions = new TransactionTemplate(manager);
		this.audits = audits;
		this.builtIns = builtIns;
		this.json = json;
		this.maxBodyChars = maxBodyChars;
	}

	private record Text(String label, String description, String body) {

		String hash() { return AgentDefinitions.sha256(body); }

		/** 변경 기록에 남길 속성. 본문은 해시만 남긴다. */
		Map<String, Object> values(int version) {
			return new HashMap<>(Map.of("version", version, "label", label, "description", description));
		}
	}
	private record Skill(UUID id, UUID node, String name, List<String> agents, String status, int version, Text text) { }
	private record Node(UUID id, boolean attachable) { }
	/** 잠근 스킬(만들기면 null)과 노드(없거나 다른 회사 것이면 null). */
	private record Locked(Skill skill, Node node) { }

	// ------------------------------------------------------------------ 조회

	/** 그 노드에 바로 붙은 스킬. 사용하지 않는 것과 초안도 나온다. */
	public KnowledgeSkillsView list(String tenantKey, UUID node) {
		UUID tenant = tenant(tenantKey);
		if (jdbc.queryForList("select 1 from wrk_node where id = ? and tnn_id = ?", node, tenant).isEmpty()) throw notFound();
		return new KnowledgeSkillsView(SkillDefinitions.MAX_NAME_LENGTH, MAX_LABEL_LENGTH, SkillDefinitions.MAX_DESCRIPTION_LENGTH, maxBodyChars,
				views("s.wrk_node_id = ? and s.status <> 'DELETED'", node));
	}

	/** 새 버전부터. 삭제된 스킬도 볼 수 있다. */
	public List<KnowledgeSkillsView.Version> versions(String tenantKey, UUID skill) {
		requireSkill(tenant(tenantKey), skill);
		return jdbc.query("select * from knw_skl_ver where skl_id = ? order by ver desc", (rs, row) -> new KnowledgeSkillsView.Version(
				rs.getInt("ver"), rs.getString("lbl"), rs.getString("dsc"), rs.getString("content"), rs.getObject("src_ver", Integer.class),
				rs.getObject("user_id", UUID.class), null, rs.getTimestamp("created_at").toInstant()), skill);
	}

	/** 새 변경부터. 삭제된 스킬도 볼 수 있다. */
	public List<KnowledgeDocumentView.Event> history(String tenantKey, UUID skill) {
		UUID tenant = tenant(tenantKey);
		requireSkill(tenant, skill);
		return jdbc.query("select " + KnowledgeAuditEntry.COLUMNS + " from knw_adt where tnn_id = ? and trg_kind = ? and trg_id = ? order by seq desc",
				KnowledgeAuditEntry.MAPPER, tenant, KnowledgeTargetKind.SKILL.name(), skill).stream()
				.map(entry -> KnowledgeDocumentView.Event.of(entry, json)).toList();
	}

	// ------------------------------------------------------------------ 변경

	/** @param name 모델이 부를 이름. 비우면 만들어 준다. */
	public KnowledgeSkillsView.Skill create(String tenantKey, CurrentActor actor, UUID requestId, UUID node, String name, Set<String> agents,
			String label, String description, String body) {
		String asked = name == null ? "" : name.strip();
		if (!asked.isEmpty() && !SkillDefinitions.validName(asked)) throw KnowledgeSkillException.invalidName();
		List<String> marks = KnowledgeDocumentService.agents(agents);
		Text text = text(label, description, body);
		// 만들어 준 이름은 요청에 넣지 않는다. 보낼 때마다 달라 정상 재전송이 충돌이 된다.
		KnowledgeRequest request = request(tenantKey, actor, requestId, null, "CREATED", Map.of("nodeId", node.toString(), "name", asked,
				"agents", Set.copyOf(marks), "label", text.label(), "description", text.description(), "contentHash", text.hash()));
		return view(change(request, node, locked -> {
			requireAttachable(locked.node());
			String chosen = asked.isEmpty() ? "skill-" + UUID.randomUUID().toString().substring(0, 8) : asked;
			if (builtIns.contains(chosen)) throw KnowledgeSkillException.nameReserved();
			UUID skill = UUID.randomUUID();
			jdbc.update("insert into knw_skl(id, tnn_id, wrk_node_id, name, agn, cur_ver) values (?, ?, ?, ?, ?, 1)", skill, request.tenantId(),
					node, chosen, marks.toArray(String[]::new));
			addVersion(skill, 1, text, null, actor);
			Map<String, Object> after = text.values(1);
			after.putAll(Map.of("nodeId", node.toString(), "name", chosen, "agents", Set.copyOf(marks), "status", "ACTIVE"));
			return new KnowledgeChange(skill, node, null, after, null, text.hash());
		}).targetId());
	}

	/** @param expectedVersion 관리자가 보고 고친 버전. 지금 버전과 다르면 저장하지 않는다. */
	public KnowledgeSkillsView.Saved save(String tenantKey, UUID skill, CurrentActor actor, UUID requestId, int expectedVersion, String label,
			String description, String body) {
		Text text = text(label, description, body);
		return addVersion(request(tenantKey, actor, requestId, skill, "SAVED",
				Map.of("label", text.label(), "description", text.description(), "contentHash", text.hash())), actor, expectedVersion, null, () -> text);
	}

	/** 이전 버전의 글로 새 버전을 쌓는다. 옛 버전은 그대로 둔다. */
	public KnowledgeSkillsView.Saved restore(String tenantKey, UUID skill, CurrentActor actor, UUID requestId, int expectedVersion, int version) {
		return addVersion(request(tenantKey, actor, requestId, skill, "RESTORED", Map.of("version", version)), actor, expectedVersion, version,
				() -> jdbc.query("select lbl, dsc, content from knw_skl_ver where skl_id = ? and ver = ?", (rs, row) -> text(rs), skill, version)
						.stream().findFirst().orElseThrow(KnowledgeSkillService::notFound));
	}

	public KnowledgeSkillsView.Skill changeAgents(String tenantKey, UUID skill, CurrentActor actor, UUID requestId, Set<String> agents) {
		List<String> marks = KnowledgeDocumentService.agents(agents);
		KnowledgeRequest request = request(tenantKey, actor, requestId, skill, "AGENTS_CHANGED", Map.of("agents", Set.copyOf(marks)));
		return view(change(request, null, locked -> {
			Set<String> before = Set.copyOf(locked.skill().agents());
			// 기록 없는 성공으로 답하면 늦게 온 재전송이 나중 변경을 되돌릴 수 있다. 아래도 같다.
			if (before.equals(Set.copyOf(marks))) throw KnowledgeSkillException.stateConflict();
			jdbc.update("update knw_skl set agn = ?, updated_at = now() where id = ?", marks.toArray(String[]::new), skill);
			return new KnowledgeChange(skill, locked.skill().node(), Map.of("agents", before), Map.of("agents", Set.copyOf(marks)), null, null);
		}).targetId());
	}

	public KnowledgeSkillsView.Skill move(String tenantKey, UUID skill, CurrentActor actor, UUID requestId, UUID node) {
		KnowledgeRequest request = request(tenantKey, actor, requestId, skill, "NODE_MOVED", Map.of("nodeId", node.toString()));
		return view(change(request, node, locked -> {
			UUID before = locked.skill().node();
			if (before.equals(node)) throw KnowledgeSkillException.stateConflict();
			requireAttachable(locked.node());
			jdbc.update("update knw_skl set wrk_node_id = ?, updated_at = now() where id = ?", node, skill);
			return new KnowledgeChange(skill, node, Map.of("nodeId", before.toString()), Map.of("nodeId", node.toString()), null, null);
		}).targetId());
	}

	/** 초안은 여기서 켜지 않는다. 승인을 거쳐야 한다. */
	public KnowledgeSkillsView.Skill setEnabled(String tenantKey, UUID skill, CurrentActor actor, UUID requestId, boolean enabled) {
		String from = enabled ? "DISABLED" : "ACTIVE";
		String to = enabled ? "ACTIVE" : "DISABLED";
		return view(change(request(tenantKey, actor, requestId, skill, enabled ? "ENABLED" : "DISABLED", Map.of()), null, locked -> {
			if (!locked.skill().status().equals(from)) throw KnowledgeSkillException.stateConflict();
			// 쓰지 않는 스킬은 노드를 끄는 것을 막지 않아, 그사이 노드가 꺼졌을 수 있다.
			if (enabled) requireAttachable(locked.node());
			jdbc.update("update knw_skl set status = ?, updated_at = now() where id = ?", to, skill);
			return new KnowledgeChange(skill, locked.skill().node(), Map.of("status", from), Map.of("status", to), null, null);
		}).targetId());
	}

	/** 목록과 답변에서 빠지고 되살릴 수 없다. 글과 기록은 남긴다. */
	public void delete(String tenantKey, UUID skill, CurrentActor actor, UUID requestId) {
		change(request(tenantKey, actor, requestId, skill, "DELETED", Map.of()), null, locked -> {
			Skill before = locked.skill();
			jdbc.update("update knw_skl set status = 'DELETED', deleted_at = now(), updated_at = now() where id = ?", skill);
			Map<String, Object> values = before.text().values(before.version());
			values.putAll(Map.of("nodeId", before.node().toString(), "name", before.name(), "agents", Set.copyOf(before.agents()),
					"status", before.status()));
			return new KnowledgeChange(skill, before.node(), values, null, before.text().hash(), null);
		});
	}

	// ------------------------------------------------------------------ 공통 길

	private KnowledgeSkillsView.Saved addVersion(KnowledgeRequest request, CurrentActor actor, int expectedVersion, Integer restoredFrom,
			Supplier<Text> next) {
		KnowledgeAuditEntry entry = change(request, null, locked -> {
			Skill before = locked.skill();
			if (before.version() != expectedVersion) throw KnowledgeSkillException.versionConflict();
			Text text = next.get();
			int version = before.version() + 1;
			addVersion(before.id(), version, text, restoredFrom, actor);
			jdbc.update("update knw_skl set cur_ver = ?, updated_at = now() where id = ?", version, before.id());
			Map<String, Object> after = text.values(version);
			if (restoredFrom != null) after.put("restoredFrom", restoredFrom);
			return new KnowledgeChange(before.id(), before.node(), before.text().values(before.version()), after, before.text().hash(), text.hash());
		});
		// 재전송이면 그사이 버전이 늘었어도 앞에서 만든 번호로 답한다.
		return new KnowledgeSkillsView.Saved(json.readTree(entry.afterJson()).get("version").asInt());
	}

	private void addVersion(UUID skill, int version, Text text, Integer restoredFrom, CurrentActor actor) {
		jdbc.update("insert into knw_skl_ver(skl_id, ver, lbl, dsc, content, src_ver, user_id) values (?, ?, ?, ?, ?, ?, ?)", skill, version,
				text.label(), text.description(), text.body(), restoredFrom, actor.userId());
	}

	/** 모든 변경이 여기로 온다. work는 상태 검사와 변경을 하고 기록할 내용을 돌려준다. */
	private KnowledgeAuditEntry change(KnowledgeRequest request, UUID node, Function<Locked, KnowledgeChange> work) {
		try {
			return transactions.execute(tx -> {
				Locked locked = lock(request.tenantId(), request.targetId(), node);
				var done = audits.replayed(request);
				if (done.isPresent()) return done.get();
				if (locked.node() == null || (locked.skill() != null && locked.skill().status().equals("DELETED"))) throw notFound();
				return audits.record(request, work.apply(locked));
			});
		} catch (KnowledgeChangeReplayedException | DataIntegrityViolationException lost) {
			// 동시에 온 같은 요청에 졌을 수 있다(KnowledgeAuditWriter 머리말). 내 변경은 되돌려졌다.
			return transactions.execute(tx -> audits.replayed(request).orElseThrow(() -> nameTaken(lost) ? KnowledgeSkillException.nameTaken() : lost));
		}
	}

	/** 다른 노드에서 동시에 만드는 요청끼리는 잠금이 겹치지 않아, 같은 이름은 유일 인덱스만 가린다. */
	private static boolean nameTaken(RuntimeException error) {
		return String.valueOf(error.getMessage()).contains("uq_knw_skl_name");
	}

	private KnowledgeRequest request(String tenantKey, CurrentActor actor, UUID requestId, UUID skill, String action, Map<String, Object> values) {
		return new KnowledgeRequest(tenant(tenantKey), requestId, KnowledgeActor.user(actor.userId()), KnowledgeTargetKind.SKILL, skill, action,
				null, values);
	}

	/**
	 * 고객사 → 스킬 → 노드 순서로 잠근다. node가 null이면 스킬이 지금 붙어 있는 노드를 잠근다. 고객사 행의 FOR SHARE는 노드를 끄는 두
	 * 길(FOR UPDATE)과, 노드 행은 동시에 온 같은 만들기 요청끼리 줄을 세운다.
	 */
	private Locked lock(UUID tenant, UUID skill, UUID node) {
		if (jdbc.queryForList("select id from tnn where id = ? and status = 'ACTIVE' for share", tenant).isEmpty()) throw notFound();
		Skill found = null;
		if (skill != null) {
			// 버전과 조인해 잠그면, 기다리는 사이 새 버전이 생겼을 때 그 버전 행을 보지 못한다. 잠근 뒤 따로 읽는다.
			if (jdbc.queryForList("select id from knw_skl where id = ? and tnn_id = ? for update", skill, tenant).isEmpty()) throw notFound();
			found = jdbc.queryForObject(CURRENT + " where s.id = ?", (rs, row) -> new Skill(skill, rs.getObject("wrk_node_id", UUID.class),
					rs.getString("name"), KnowledgeDocumentService.agents(rs), rs.getString("status"), rs.getInt("cur_ver"), text(rs)), skill);
		}
		return new Locked(found, jdbc.query("select id, status = 'ACTIVE' and kind <> 'ROOT' as attachable from wrk_node"
				+ " where id = ? and tnn_id = ? for no key update",
				(rs, row) -> new Node(rs.getObject("id", UUID.class), rs.getBoolean("attachable")),
				node == null ? found.node() : node, tenant).stream().findFirst().orElse(null));
	}

	private static void requireAttachable(Node node) {
		if (!node.attachable()) throw KnowledgeSkillException.nodeNotAttachable();
	}

	// ------------------------------------------------------------------ 입력·응답

	/** 저장할 모양으로 다듬는다. 글자는 코드 포인트로 센다. */
	private Text text(String label, String description, String body) {
		String content = AgentInstructionStore.trim(body.replace("\r\n", "\n"));
		if (blank(content) || length(content) > maxBodyChars
				|| content.codePoints().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\t')) throw KnowledgeSkillException.invalidBody();
		return new Text(oneLine(label, MAX_LABEL_LENGTH, KnowledgeSkillException::invalidLabel),
				oneLine(description, SkillDefinitions.MAX_DESCRIPTION_LENGTH, KnowledgeSkillException::invalidDescription), content);
	}

	/** 방 전체에 보이거나(label) 도구 설명의 목록에 한 줄로 들어가는(설명) 글이라, 줄을 바꾸거나 글을 뒤집는 문자를 받지 않는다. */
	private static String oneLine(String value, int limit, Supplier<KnowledgeSkillException> refused) {
		String text = AgentInstructionStore.trim(value);
		if (blank(text) || length(text) > limit || text.codePoints().anyMatch(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029
				|| ThreadDocumentService.bidiControl(c))) throw refused.get();
		return text;
	}

	/** 폭 없는 공백 같은 서식 문자만 있어도 화면에는 빈 글로 보인다. */
	private static boolean blank(String text) {
		return text.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c) || Character.getType(c) == Character.FORMAT);
	}

	private static int length(String text) {
		return text.codePointCount(0, text.length());
	}

	private static Text text(ResultSet rs) throws SQLException {
		return new Text(rs.getString("lbl"), rs.getString("dsc"), rs.getString("content"));
	}

	private UUID tenant(String key) {
		return jdbc.queryForList("select id from tnn where tnn_key = ? and status = 'ACTIVE'", UUID.class, key).stream().findFirst()
				.orElseThrow(KnowledgeSkillService::notFound);
	}

	private void requireSkill(UUID tenant, UUID skill) {
		if (jdbc.queryForList("select 1 from knw_skl where id = ? and tnn_id = ?", skill, tenant).isEmpty()) throw notFound();
	}

	/** 삭제된 스킬도 돌려준다. 삭제된 뒤에 온 재전송에도 앞 결과로 답한다. */
	private KnowledgeSkillsView.Skill view(UUID skill) {
		return views("s.id = ?", skill).get(0);
	}

	private List<KnowledgeSkillsView.Skill> views(String where, UUID id) {
		return jdbc.query(CURRENT + " where " + where + " order by s.created_at, s.id", (rs, row) -> new KnowledgeSkillsView.Skill(
				rs.getObject("id", UUID.class), rs.getObject("wrk_node_id", UUID.class), rs.getString("name"), KnowledgeDocumentService.agents(rs),
				rs.getString("status"), builtIns.contains(rs.getString("name")), rs.getInt("cur_ver"), rs.getString("lbl"), rs.getString("dsc"),
				rs.getString("content"), rs.getTimestamp("updated_at").toInstant()), id);
	}

	private static ResponseStatusException notFound() { return new ResponseStatusException(HttpStatus.NOT_FOUND); }
}
