package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.document.KnowledgeGrade;
import com.onggijonggi.common.knowledge.KnowledgeActor;
import com.onggijonggi.common.knowledge.KnowledgeAuditEntry;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import com.onggijonggi.common.knowledge.KnowledgeChange;
import com.onggijonggi.common.knowledge.KnowledgeChangeReplayedException;
import com.onggijonggi.common.knowledge.KnowledgeRequest;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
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
 *               보안 등급은 서류철(#545)과 같은 규칙(KnowledgeGrade)이다. AI 판정은 ETL(SkillTagStore)이 스킬 행을 잠그고 남긴다.
 *               협업방에서 만든 초안(DRAFT)은 여기서 승인하거나 반려한다. 반려하면 삭제와 같은 상태가 되고 이유는 변경 기록에 남는다.
 *               방에서 읽는 쪽은 OrganizationSkills다.
 */
@Service
public class KnowledgeSkillService implements KnowledgeReverter {

	static final int MAX_LABEL_LENGTH = 60;

	private static final String APPROVED = "APPROVED";
	private static final String REJECTED = "REJECTED";
	private static final String RESTORED = "RESTORED";
	/** 이동 요청의 값 가운데 관리자가 본 상태. */
	private static final String EXPECTED_STATUS = "expectedStatus";

	/** 한 방에서 승인을 기다릴 수 있는 초안 수. */
	static final int MAX_DRAFTS_PER_ROOM = 20;

	private static final Logger log = LoggerFactory.getLogger(KnowledgeSkillService.class);

	/** 스킬과 지금 쓰는 버전, 그 버전의 AI 판정. */
	private static final String CURRENT = "select s.id, s.wrk_node_id, s.name, s.agn, s.status, s.cur_ver, s.updated_at, v.lbl, v.dsc, v.content, "
			+ KnowledgeGrade.SKILL_COLUMNS + ", t.grd_rsn, t.err, t.next_at from knw_skl s join knw_skl_ver v on v.skl_id = s.id and v.ver = s.cur_ver"
			+ " left join knw_skl_tag t on t.skl_id = s.id and t.ver = s.cur_ver";

	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final KnowledgeAuditWriter audits;
	private final SkillDefinitions builtIns;
	private final ObjectMapper json;
	private final GradeProperties grades;
	private final ThreadOutputService rooms;
	private final int maxBodyChars;

	KnowledgeSkillService(JdbcTemplate jdbc, PlatformTransactionManager manager, KnowledgeAuditWriter audits, SkillDefinitions builtIns,
			ObjectMapper json, GradeProperties grades, ThreadOutputService rooms, @Value("${app.thread.ai.skill.max-body-chars:6000}") int maxBodyChars) {
		this.jdbc = jdbc;
		this.transactions = new TransactionTemplate(manager);
		this.audits = audits;
		this.builtIns = builtIns;
		this.json = json;
		this.grades = grades;
		this.rooms = rooms;
		this.maxBodyChars = maxBodyChars;
	}

	private record Text(String label, String description, String body) {

		String hash() { return AgentDefinitions.sha256(body); }

		/** 변경 기록에 남길 속성. 본문은 해시만 남긴다. */
		Map<String, Object> values(int version) {
			return new HashMap<>(Map.of("version", version, "label", label, "description", description));
		}
	}
	private record Skill(UUID id, UUID node, String name, List<String> agents, String status, int version, Text text,
			KnowledgeGrade grade) {

		/** 지우거나 반려할 때 변경 기록에 남길 속성. */
		Map<String, Object> values() {
			Map<String, Object> values = text.values(version);
			values.putAll(Map.of("nodeId", node.toString(), "name", name, "agents", Set.copyOf(agents), "status", status));
			return values;
		}
	}
	private record Node(UUID id, boolean attachable, boolean common) { }
	/** 잠근 스킬(만들기면 null)과 노드(없거나 다른 회사 것이면 null). */
	private record Locked(Skill skill, Node node) { }

	// ------------------------------------------------------------------ 조회

	/**
	 * 협업방의 답변이 만들려는 초안.
	 *
	 * @param called 부른 전문가. {@code @AI}면 null이고 누구나 쓰는 스킬이 된다
	 * @param suggested 답변이 물려받은 등급
	 * @param ended 턴이 끝났는가. 저장하기 직전에 한 번 더 본다
	 */
	record DraftCommand(UUID thread, CurrentActor actor, UUID answerMsg, Agent called, Grade suggested, String label, String description, String body,
			BooleanSupplier ended) { }

	/** 그 노드에 바로 붙은 스킬. 사용하지 않는 것도 나온다. 초안은 회사 전체를 모아 따로 준다(review). */
	public KnowledgeSkillsView list(String tenantKey, UUID node) {
		UUID tenant = tenant(tenantKey);
		if (jdbc.queryForList("select 1 from wrk_node where id = ? and tnn_id = ?", node, tenant).isEmpty()) throw notFound();
		return new KnowledgeSkillsView(SkillDefinitions.MAX_NAME_LENGTH, MAX_LABEL_LENGTH, SkillDefinitions.MAX_DESCRIPTION_LENGTH, maxBodyChars,
				views("s.wrk_node_id = ? and s.status in ('ACTIVE', 'DISABLED')", node));
	}

	/** 회사 전체에서 승인을 기다리는 초안과 등급을 확인할 스킬. 사용하지 않는 스킬의 등급은 다시 쓸 때 확인하면 되므로 뺀다. */
	public KnowledgeSkillsView.Review review(String tenantKey) {
		UUID tenant = tenant(tenantKey);
		List<KnowledgeSkillsView.Draft> drafts = jdbc.query("select s.id, n.id as node_id, n.name, n.status = 'ACTIVE' as active, v.lbl, s.created_at"
				+ " from knw_skl s join wrk_node n on n.id = s.wrk_node_id join knw_skl_ver v on v.skl_id = s.id and v.ver = s.cur_ver"
				+ " where s.tnn_id = ? and s.status = 'DRAFT' order by s.created_at, s.id", (rs, row) -> new KnowledgeSkillsView.Draft(
						rs.getObject("id", UUID.class), rs.getObject("node_id", UUID.class), rs.getString("name"), rs.getBoolean("active"),
						rs.getString("lbl"), rs.getTimestamp("created_at").toInstant()), tenant);
		List<KnowledgeSkillsView.Attention> attention = jdbc.query(CURRENT + " where s.tnn_id = ? and s.status = 'ACTIVE' order by s.created_at, s.id",
				(rs, row) -> {
					KnowledgeNodesView.Kind kind = KnowledgeNodesView.Kind.of(KnowledgeGrade.read(rs, grades.taggingEnabled()));
					return kind == null ? null : new KnowledgeSkillsView.Attention(rs.getObject("id", UUID.class),
							rs.getObject("wrk_node_id", UUID.class), rs.getString("lbl"), kind);
				}, tenant).stream().filter(Objects::nonNull).toList();
		return new KnowledgeSkillsView.Review(drafts, attention);
	}

	/** 승인을 기다리는 초안 하나. 이미 승인했거나 반려했으면 409다. */
	public KnowledgeSkillsView.DraftDetail draft(String tenantKey, UUID skill, CurrentActor actor) {
		requireSkill(tenant(tenantKey), skill);
		KnowledgeSkillsView.Skill view = view(skill);
		if (!view.status().equals("DRAFT")) throw KnowledgeSkillException.stateConflict();
		return jdbc.queryForObject("select s.drf_grd, s.src_thr_id, s.created_at, v.user_id, n.name, n.status = 'ACTIVE' as active from knw_skl s"
				+ " join knw_skl_ver v on v.skl_id = s.id and v.ver = 1 join wrk_node n on n.id = ? where s.id = ?",
				(rs, row) -> new KnowledgeSkillsView.DraftDetail(view, rs.getString("name"), rs.getBoolean("active"),
						rs.getString("drf_grd") == null ? null : Grade.valueOf(rs.getString("drf_grd")), room(rs.getObject("src_thr_id", UUID.class), actor),
						rs.getObject("user_id", UUID.class), null, rs.getTimestamp("created_at").toInstant()), view.nodeId(), skill);
	}

	/** 방 이름은 그 방에 들어갈 수 있는 사람만 본다. 플랫폼 관리자라고 남의 방 이름을 보지는 않는다. */
	private KnowledgeSkillsView.Room room(UUID thread, CurrentActor actor) {
		if (jdbc.queryForList("select 1 from thr where id = ?", thread).isEmpty())
			return new KnowledgeSkillsView.Room(KnowledgeSkillsView.RoomState.DELETED, null);
		try {
			return new KnowledgeSkillsView.Room(KnowledgeSkillsView.RoomState.VISIBLE,
					transactions.execute(tx -> rooms.access(thread, actor).getTitle()));
		} catch (ResponseStatusException hidden) {
			return new KnowledgeSkillsView.Room(KnowledgeSkillsView.RoomState.HIDDEN, null);
		}
	}

	/** 답변마다 만든 초안. 만들 때의 이름으로 보인다. 읽지 못하면 비워 둔다 — 대화 이력까지 막지 않는다. */
	Map<UUID, SkillDraftView> draftsByAnswer(Collection<UUID> answers) {
		Map<UUID, SkillDraftView> drafts = new HashMap<>();
		if (answers.isEmpty()) return drafts;
		try {
			jdbc.query("select s.id, s.ans_msg_id, s.status, v.lbl, c.tnn_key from knw_skl s join knw_skl_ver v on v.skl_id = s.id and v.ver = 1"
					+ " join tnn c on c.id = s.tnn_id where s.ans_msg_id = any(?)", (ResultSet rs) -> {
						drafts.put(rs.getObject("ans_msg_id", UUID.class), new SkillDraftView(rs.getObject("id", UUID.class), rs.getString("tnn_key"),
								rs.getString("lbl"), rs.getString("status").equals("DRAFT")));
					}, (Object) answers.toArray(UUID[]::new));
			return drafts;
		} catch (DataAccessException error) {
			log.warn("답변이 만든 스킬 초안을 읽지 못했다: {}", error.getClass().getSimpleName());
			return Map.of();
		}
	}

	int maxBodyChars() {
		return maxBodyChars;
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
		return jdbc.query("select " + KnowledgeAuditEntry.COLUMNS + " from knw_adt where tnn_id = ? and trg_kind in (?, ?) and trg_id = ? order by seq desc",
				KnowledgeAuditEntry.MAPPER, tenant, KnowledgeTargetKind.SKILL.name(), KnowledgeTargetKind.GRADE.name(), skill).stream()
				.map(entry -> KnowledgeDocumentView.Event.of(entry, json)).toList();
	}

	// ------------------------------------------------------------------ 변경

	/** @param name 모델이 부를 이름. 비우면 만들어 준다. */
	public KnowledgeSkillsView.Skill create(String tenantKey, CurrentActor actor, UUID requestId, UUID node, String name, Set<String> agents,
			Grade grade, String label, String description, String body) {
		String asked = name == null ? "" : name.strip();
		if (!asked.isEmpty() && !SkillDefinitions.validName(asked)) throw KnowledgeSkillException.invalidName();
		List<String> marks = KnowledgeDocumentService.agents(agents);
		Text text = text(label, description, body);
		// 만들어 준 이름은 요청에 넣지 않는다. 보낼 때마다 달라 정상 재전송이 충돌이 된다.
		KnowledgeRequest request = request(tenantKey, actor, requestId, null, "CREATED", Map.of("nodeId", node.toString(), "name", asked,
				"agents", Set.copyOf(marks), "grade", grade.name(), "label", text.label(), "description", text.description(), "contentHash", text.hash()));
		return view(change(request, node, locked -> {
			requireAttachable(locked.node());
			requireNotSecret(locked.node(), grade);
			String chosen = asked.isEmpty() ? "skill-" + UUID.randomUUID().toString().substring(0, 8) : asked;
			if (builtIns.contains(chosen)) throw KnowledgeSkillException.nameReserved();
			UUID skill = UUID.randomUUID();
			jdbc.update("insert into knw_skl(id, tnn_id, wrk_node_id, name, agn, cur_ver, hmn_grd, hmn_grd_user_id) values (?, ?, ?, ?, ?, 1, ?, ?)",
					skill, request.tenantId(), node, chosen, marks.toArray(String[]::new), grade.name(), actor.userId());
			addVersion(skill, 1, text, null, actor);
			Map<String, Object> after = text.values(1);
			after.putAll(Map.of("nodeId", node.toString(), "name", chosen, "agents", Set.copyOf(marks), "grade", grade.name(), "status", "ACTIVE"));
			return new KnowledgeChange(skill, node, null, after, null, text.hash());
		}).targetId());
	}

	/**
	 * 협업방의 답변이 초안을 만든다. 방에 들어갈 수 있는 사람의 요청이면 되고 관리 권한은 보지 않는다 — 관리자가 승인해야 쓰인다. 답변 하나에 하나만
	 * 남는다. 노드 잠금이 같은 방의 요청을 줄 세워, 겹쳐 와도 방마다 둘 수 있는 수를 넘지 않는다.
	 */
	SkillDraftView draft(DraftCommand command) {
		Text text = text(command.label(), command.description(), command.body());
		// 회사 키까지 읽고 커밋한다. 커밋한 뒤에 읽다 실패하면 초안은 남았는데 만들지 못했다고 답한다.
		Supplier<SkillDraftView> once = () -> transactions.execute(tx -> {
			KnowledgeAuditEntry entry = draft(command, text);
			return new SkillDraftView(entry.targetId(),
					jdbc.queryForObject("select tnn_key from tnn where id = ?", String.class, entry.tenantId()), text.label(), true);
		});
		try {
			return once.get();
		} catch (KnowledgeChangeReplayedException | DataIntegrityViolationException lost) {
			// 동시에 온 같은 요청에 졌거나 만들어 준 이름이 겹쳤다. 다시 하면 앞 결과를 찾거나 새 이름으로 만든다.
			return once.get();
		}
	}

	private KnowledgeAuditEntry draft(DraftCommand command, Text text) {
		Thr thread = rooms.access(command.thread(), command.actor());
		Node node = lock(thread.getTenantId(), null, thread.getWorkspaceNodeId()).node();
		String mark = command.called() == null ? SkillDefinitions.COMMON : command.called().key();
		KnowledgeRequest request = new KnowledgeRequest(thread.getTenantId(),
				UUID.nameUUIDFromBytes(("skill-draft:" + command.answerMsg()).getBytes(StandardCharsets.UTF_8)),
				KnowledgeActor.user(command.actor().userId()), KnowledgeTargetKind.SKILL, null, "DRAFTED", null, Map.of("answerId",
						command.answerMsg().toString(), "label", text.label(), "description", text.description(), "contentHash", text.hash()));
		var done = audits.replayed(request);
		if (done.isPresent()) return done.get();
		// 중지한 뒤에 만들면 이미 나간 끝 프레임에 없어, 화면에 확인 문구가 보이지 않는다.
		if (command.ended().getAsBoolean()) throw KnowledgeSkillException.answerEnded();
		if (node == null) throw notFound();
		requireAttachable(node);
		if (jdbc.queryForObject("select count(*) from knw_skl where src_thr_id = ? and status = 'DRAFT'", Integer.class, command.thread())
				>= MAX_DRAFTS_PER_ROOM) throw KnowledgeSkillException.tooManyDrafts();
		UUID skill = UUID.randomUUID();
		String name = "skill-" + UUID.randomUUID().toString().substring(0, 8);
		jdbc.update("insert into knw_skl(id, tnn_id, wrk_node_id, name, agn, status, cur_ver, src_thr_id, ans_msg_id, drf_grd)"
				+ " values (?, ?, ?, ?, ?, 'DRAFT', 1, ?, ?, ?)", skill, request.tenantId(), node.id(), name, new String[] { mark }, command.thread(),
				command.answerMsg(), command.suggested().name());
		addVersion(skill, 1, text, null, command.actor());
		Map<String, Object> after = text.values(1);
		after.putAll(Map.of("nodeId", node.id().toString(), "name", name, "agents", Set.of(mark), "status", "DRAFT"));
		return audits.record(request, new KnowledgeChange(skill, node.id(), null, after, null, text.hash()));
	}

	/**
	 * 초안을 승인해 바로 쓴다. 관리자가 고친 글과 고른 등급을 함께 저장한다. 글이 그대로면 버전을 늘리지 않는다.
	 *
	 * @param expectedNode 관리자가 본 조직. 옮겨도 버전은 그대로라 따로 견준다
	 * @param expectedVersion 관리자가 보고 고친 버전
	 */
	public KnowledgeSkillsView.Skill approve(String tenantKey, UUID skill, CurrentActor actor, UUID requestId, UUID expectedNode, int expectedVersion,
			Grade grade, String label, String description, String body) {
		Text text = text(label, description, body);
		return view(change(request(tenantKey, actor, requestId, skill, APPROVED, Map.of("nodeId", expectedNode.toString(), "version", expectedVersion,
				"grade", grade.name(), "label", text.label(), "description", text.description(), "contentHash", text.hash())), null, locked -> {
			Skill before = locked.skill();
			if (!before.status().equals("DRAFT")) throw KnowledgeSkillException.stateConflict();
			if (!before.node().equals(expectedNode)) throw KnowledgeSkillException.draftMoved();
			if (before.version() != expectedVersion) throw KnowledgeSkillException.versionConflict();
			requireAttachable(locked.node());
			requireNotSecret(locked.node(), grade);
			if (builtIns.contains(before.name())) throw KnowledgeSkillException.nameReserved();
			int version = text.equals(before.text()) ? before.version() : before.version() + 1;
			if (version != before.version()) addVersion(skill, version, text, null, actor);
			jdbc.update("update knw_skl set status = 'ACTIVE', cur_ver = ?, hmn_grd = ?, hmn_grd_user_id = ?, updated_at = now() where id = ?",
					version, grade.name(), actor.userId(), skill);
			Map<String, Object> after = text.values(version);
			after.putAll(Map.of("status", "ACTIVE", "grade", grade.name()));
			Map<String, Object> values = before.text().values(before.version());
			values.put("status", before.status());
			return new KnowledgeChange(skill, before.node(), values, after, before.text().hash(), text.hash());
		}).targetId());
	}

	/** 초안을 반려한다. 되살릴 수 없다. 이유는 변경 기록에 남는다. */
	public void reject(String tenantKey, UUID skill, CurrentActor actor, UUID requestId, String reason) {
		change(new KnowledgeRequest(tenant(tenantKey), requestId, KnowledgeActor.user(actor.userId()), KnowledgeTargetKind.SKILL, skill, REJECTED,
				ThreadDocumentService.gradeReason(reason, true), Map.of()), null, locked -> {
			if (!locked.skill().status().equals("DRAFT")) throw KnowledgeSkillException.stateConflict();
			return remove(locked.skill());
		});
	}

	/** 관리자가 등급을 고른다. 규칙은 서류철과 같다(KnowledgeDocumentService.changeGrade). 초안의 등급은 승인할 때 고른다. */
	KnowledgeSkillsView.Skill changeGrade(String tenantKey, UUID skill, CurrentActor actor, KnowledgeGradeChange change) {
		return view(change(change.request(tenant(tenantKey), actor, KnowledgeGrade.SKILL, skill), null, locked -> {
			Skill before = locked.skill();
			if (before.status().equals("DRAFT")) throw KnowledgeSkillException.stateConflict();
			KnowledgeGrade now = before.grade();
			KnowledgeGrade next = change.next(String.valueOf(before.version()), now).orElseThrow(KnowledgeSkillException::stateConflict);
			return setGrade(before, actor, next);
		}).targetId());
	}

	private KnowledgeChange setGrade(Skill before, CurrentActor actor, KnowledgeGrade next) {
		KnowledgeGrade now = before.grade();
		jdbc.update("update knw_skl set hmn_grd = ?, hmn_grd_user_id = ?, chc_grd = ?, chc_ver = ?, updated_at = now() where id = ?",
				next.picked().name(), actor.userId(), next.checked() == null ? null : next.checked().name(),
				next.checked() == null ? null : before.version(), before.id());
		return new KnowledgeChange(before.id(), before.node(), KnowledgeGrade.recorded(KnowledgeGrade.SKILL, now.settled(), now.picked(), before.version()),
				KnowledgeGrade.recorded(KnowledgeGrade.SKILL, next.settled(), next.picked(), before.version()), null, null);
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
		return addVersion(request(tenantKey, actor, requestId, skill, RESTORED, Map.of("version", version)), actor, expectedVersion, version,
				() -> textOf(skill, version));
	}

	private Text textOf(UUID skill, int version) {
		return jdbc.query("select lbl, dsc, content from knw_skl_ver where skl_id = ? and ver = ?", (rs, row) -> text(rs), skill, version)
				.stream().findFirst().orElseThrow(KnowledgeSkillService::notFound);
	}

	public KnowledgeSkillsView.Skill changeAgents(String tenantKey, UUID skill, CurrentActor actor, UUID requestId, Set<String> agents) {
		List<String> marks = KnowledgeDocumentService.agents(agents);
		KnowledgeRequest request = request(tenantKey, actor, requestId, skill, "AGENTS_CHANGED", Map.of("agents", Set.copyOf(marks)));
		return view(change(request, null, locked -> {
			// 기록 없는 성공으로 답하면 늦게 온 재전송이 나중 변경을 되돌릴 수 있다. 아래도 같다.
			if (Set.copyOf(locked.skill().agents()).equals(Set.copyOf(marks))) throw KnowledgeSkillException.stateConflict();
			return setAgents(locked.skill(), marks);
		}).targetId());
	}

	private KnowledgeChange setAgents(Skill before, List<String> marks) {
		jdbc.update("update knw_skl set agn = ?, updated_at = now() where id = ?", marks.toArray(String[]::new), before.id());
		return new KnowledgeChange(before.id(), before.node(), Map.of("agents", Set.copyOf(before.agents())), Map.of("agents", Set.copyOf(marks)),
				null, null);
	}

	/** @param expectedStatus 관리자가 본 상태. 초안 화면이 이미 승인된 스킬을 옮기지 않게 한다. null이면 보지 않는다 */
	public KnowledgeSkillsView.Skill move(String tenantKey, UUID skill, CurrentActor actor, UUID requestId, UUID node, String expectedStatus) {
		Map<String, Object> values = new HashMap<>(Map.of("nodeId", node.toString()));
		if (expectedStatus != null) values.put(EXPECTED_STATUS, expectedStatus);
		return view(change(request(tenantKey, actor, requestId, skill, "NODE_MOVED", values), node, locked -> {
			if (expectedStatus != null && !locked.skill().status().equals(expectedStatus)) throw KnowledgeSkillException.stateConflict();
			if (locked.skill().node().equals(node)) throw KnowledgeSkillException.alreadyThere();
			return setNode(locked);
		}).targetId());
	}

	/** 잠근 노드로 옮긴다. */
	private KnowledgeChange setNode(Locked locked) {
		Skill before = locked.skill();
		UUID node = locked.node().id();
		requireAttachable(locked.node());
		// 판정 전이면 옮길 수 있다. 판정이 기밀로 나오면 답변에서 빠진다(KnowledgeGrade.blocked).
		requireNotSecret(locked.node(), before.grade().known());
		jdbc.update("update knw_skl set wrk_node_id = ?, updated_at = now() where id = ?", node, before.id());
		return new KnowledgeChange(before.id(), node, Map.of("nodeId", before.node().toString()), Map.of("nodeId", node.toString()), null, null);
	}

	/** 초안은 여기서 켜지 않는다. 승인을 거쳐야 한다. */
	public KnowledgeSkillsView.Skill setEnabled(String tenantKey, UUID skill, CurrentActor actor, UUID requestId, boolean enabled) {
		return view(change(request(tenantKey, actor, requestId, skill, enabled ? "ENABLED" : "DISABLED", Map.of()), null, locked -> {
			if (!locked.skill().status().equals(enabled ? "DISABLED" : "ACTIVE")) throw KnowledgeSkillException.stateConflict();
			return setStatus(locked, enabled);
		}).targetId());
	}

	private KnowledgeChange setStatus(Locked locked, boolean enabled) {
		Skill before = locked.skill();
		String to = enabled ? "ACTIVE" : "DISABLED";
		// 쓰지 않는 스킬은 노드를 끄는 것을 막지 않아, 그사이 노드가 꺼졌을 수 있다.
		if (enabled) requireAttachable(locked.node());
		jdbc.update("update knw_skl set status = ?, updated_at = now() where id = ?", to, before.id());
		return new KnowledgeChange(before.id(), before.node(), Map.of("status", before.status()), Map.of("status", to), null, null);
	}

	/** 목록과 답변에서 빠지고 되살릴 수 없다. 글과 기록은 남긴다. 초안은 이유를 남기고 반려해야 한다. */
	public void delete(String tenantKey, UUID skill, CurrentActor actor, UUID requestId) {
		change(request(tenantKey, actor, requestId, skill, "DELETED", Map.of()), null, locked -> {
			if (locked.skill().status().equals("DRAFT")) throw KnowledgeSkillException.stateConflict();
			return remove(locked.skill());
		});
	}

	private KnowledgeChange remove(Skill before) {
		// 이 스킬을 불러와 쓴 답변의 등급은 남아 있는 판정(knw_skl_tag)으로 정한다(DocumentGrades.skills).
		jdbc.update("update knw_skl set status = 'DELETED', deleted_at = now(), updated_at = now() where id = ?", before.id());
		return new KnowledgeChange(before.id(), before.node(), before.values(), null, before.text().hash(), null);
	}

	// ------------------------------------------------------------------ 되돌리기

	@Override
	public Map<Long, KnowledgeAuditView.Revert> revertStates(UUID tenant, List<RecordedChange> changes) {
		Map<Long, KnowledgeAuditView.Revert> states = new HashMap<>();
		UUID[] ids = changes.stream().map(change -> change.entry().targetId()).distinct().toArray(UUID[]::new);
		for (Skill skill : skills("s.tnn_id = ? and s.id = any(?)", tenant, ids))
			changes.stream().filter(change -> change.entry().targetId().equals(skill.id()))
					.forEach(change -> states.put(change.entry().seq(), revertState(change, skill)));
		return states;
	}

	/** 지금 상태가 기록의 "바뀐 뒤"와 같은지 본다. 앞 값이 지금의 규칙에 맞는지는 되돌릴 때 본다. */
	private static KnowledgeAuditView.Revert revertState(RecordedChange change, Skill skill) {
		if (Set.of("DRAFTED", APPROVED, REJECTED).contains(change.action())) return KnowledgeAuditView.Revert.DRAFT;
		if (skill.status().equals("DELETED")) return KnowledgeAuditView.Revert.DELETED;
		if (change.grade()) return change.gradeState(skill.grade(), skill.version());
		return switch (change.action()) {
			case "CREATED" -> KnowledgeAuditView.Revert.CREATED;
			case "SAVED", RESTORED -> RecordedChange.version(change.before()) == null ? KnowledgeAuditView.Revert.UNSUPPORTED
					: RecordedChange.state(Objects.equals(skill.version(), RecordedChange.version(change.after())));
			case "AGENTS_CHANGED" -> change.agentsState(skill.agents());
			case "NODE_MOVED" -> change.nodeState(skill.node());
			case "ENABLED", "DISABLED" -> RecordedChange.state(skill.status().equals(RecordedChange.text(change.after(), "status")));
			default -> KnowledgeAuditView.Revert.UNSUPPORTED;
		};
	}

	/** 글은 앞 버전의 글로 새 버전을 쌓고, 나머지는 앞 값으로 바꾼다. */
	@Override
	public void revert(KnowledgeRevert revert) {
		RecordedChange change = revert.change();
		if (change.grade()) {
			revert(revert, change.gradeAction(), null, locked -> setGrade(locked.skill(), revert.actor(),
					change.previousGrade(locked.skill().grade(), locked.skill().version()).orElseThrow(KnowledgeRevertException::changed)));
			return;
		}
		switch (change.action()) {
			case "SAVED", RESTORED -> revert(revert, RESTORED, null, locked -> {
				int version = RecordedChange.version(change.before());
				return setText(locked.skill(), textOf(locked.skill().id(), version), version, revert.actor());
			});
			case "AGENTS_CHANGED" -> revert(revert, "AGENTS_CHANGED", null,
					locked -> setAgents(locked.skill(), KnowledgeDocumentService.agents(RecordedChange.agents(change.before()))));
			case "NODE_MOVED" -> revert(revert, "NODE_MOVED", change.nodeBefore(), this::setNode);
			case "ENABLED" -> revert(revert, "DISABLED", null, locked -> setStatus(locked, false));
			case "DISABLED" -> revert(revert, "ENABLED", null, locked -> setStatus(locked, true));
			default -> throw KnowledgeRevertException.unavailable();
		}
	}

	private void revert(KnowledgeRevert revert, String action, UUID node, Function<Locked, KnowledgeChange> work) {
		change(revert.request(action), node, locked -> {
			KnowledgeRevert.require(revertState(revert.change(), locked.skill()));
			return revert.mark(work.apply(locked));
		});
	}

	// ------------------------------------------------------------------ 공통 길

	private KnowledgeSkillsView.Saved addVersion(KnowledgeRequest request, CurrentActor actor, int expectedVersion, Integer restoredFrom,
			Supplier<Text> next) {
		KnowledgeAuditEntry entry = change(request, null, locked -> {
			Skill before = locked.skill();
			if (before.version() != expectedVersion) throw KnowledgeSkillException.versionConflict();
			return setText(before, next.get(), restoredFrom, actor);
		});
		// 재전송이면 그사이 버전이 늘었어도 앞에서 만든 번호로 답한다. 스킬은 지금의 모습이다.
		return new KnowledgeSkillsView.Saved(json.readTree(entry.afterJson()).get("version").asInt(), view(entry.targetId()));
	}

	private KnowledgeChange setText(Skill before, Text text, Integer restoredFrom, CurrentActor actor) {
		int version = before.version() + 1;
		addVersion(before.id(), version, text, restoredFrom, actor);
		jdbc.update("update knw_skl set cur_ver = ?, updated_at = now() where id = ?", version, before.id());
		Map<String, Object> after = text.values(version);
		if (restoredFrom != null) after.put("restoredFrom", restoredFrom);
		return new KnowledgeChange(before.id(), before.node(), before.text().values(before.version()), after, before.text().hash(), text.hash());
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
				if (locked.node() == null) throw notFound();
				if (locked.skill() != null && locked.skill().status().equals("DELETED")) {
					// 다른 관리자가 먼저 반려한 초안이다. 없는 스킬이라고 하면 무슨 일인지 알 수 없다.
					throw Set.of(APPROVED, REJECTED).contains(request.action()) || request.values().containsKey(EXPECTED_STATUS)
							? KnowledgeSkillException.stateConflict() : notFound();
				}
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
			found = skills("s.id = ?", skill).get(0);
		}
		return new Locked(found, jdbc.query("select id, status = 'ACTIVE' and kind <> 'ROOT' as attachable, kind = 'COMMON' as common from wrk_node"
				+ " where id = ? and tnn_id = ? for no key update",
				(rs, row) -> new Node(rs.getObject("id", UUID.class), rs.getBoolean("attachable"), rs.getBoolean("common")),
				node == null ? found.node() : node, tenant).stream().findFirst().orElse(null));
	}

	private List<Skill> skills(String where, Object... values) {
		return jdbc.query(CURRENT + " where " + where, (rs, row) -> new Skill(rs.getObject("id", UUID.class), rs.getObject("wrk_node_id", UUID.class),
				rs.getString("name"), KnowledgeDocumentService.agents(rs), rs.getString("status"), rs.getInt("cur_ver"), text(rs),
				KnowledgeGrade.read(rs, grades.taggingEnabled())), values);
	}

	private static void requireAttachable(Node node) {
		if (!node.attachable()) throw KnowledgeSkillException.nodeNotAttachable();
	}

	private static void requireNotSecret(Node node, Grade grade) {
		if (node.common() && grade == Grade.SECRET) throw KnowledgeSkillException.secretInCommon();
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
				rs.getString("content"), KnowledgeDocumentView.Grading.of(rs, KnowledgeGrade.read(rs, grades.taggingEnabled()),
						KnowledgeGrade::skillBlocked), rs.getTimestamp("updated_at").toInstant()), id);
	}

	private static ResponseStatusException notFound() { return new ResponseStatusException(HttpStatus.NOT_FOUND); }
}
