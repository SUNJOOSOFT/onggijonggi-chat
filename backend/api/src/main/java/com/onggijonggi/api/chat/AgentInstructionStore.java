package com.onggijonggi.api.chat;

import com.onggijonggi.common.knowledge.KnowledgeActor;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import com.onggijonggi.common.knowledge.KnowledgeChange;
import com.onggijonggi.common.knowledge.KnowledgeRequest;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * Class Name : AgentInstructionStore.java
 * Description : 회사 지침(agn_ins, agn_ins_ver)을 읽고 저장하고 되돌린다(이슈 #534·#535). 칸은 공통 칸과 전문가별 칸이고, 저장할 때마다 버전이
 *               하나씩 쌓인다. 저장은 칸 행을 잠가 줄을 세우고, 지식 변경 기록(#543)은 회사의 사슬 끝을 잠그므로 맨 마지막에 남긴다.
 *               칸을 가리키는 Agent가 null이면 공통 칸이다.
 */
@Component
class AgentInstructionStore implements KnowledgeReverter {

	/** 칸마다의 글자 수 상한. 이모지도 한 글자로 센다(코드 포인트). */
	static final int MAX_LENGTH = 2000;

	private static final String COMMON = "common";
	private static final String RESTORED = "RESTORED";
	private static final String ROLE_CHANGED = "ROLE_CHANGED";

	/** 모든 칸. 여러 칸을 잠글 때는 이 순서로 잠근다. */
	private static final List<Agent> SLOTS = Stream.concat(Stream.of((Agent) null), Arrays.stream(Agent.values())).toList();

	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final AgentDefinitions definitions;
	private final KnowledgeAuditWriter audits;

	AgentInstructionStore(JdbcTemplate jdbc, PlatformTransactionManager manager, AgentDefinitions definitions,
			KnowledgeAuditWriter audits) {
		this.jdbc = jdbc;
		this.transactions = new TransactionTemplate(manager);
		this.definitions = definitions;
		this.audits = audits;
	}

	/** 모든 칸의 이름(`common`, `sol`, …). */
	static List<String> keys() {
		return SLOTS.stream().map(AgentInstructionStore::keyOf).toList();
	}

	/**
	 * 저장할 모양으로 다듬는다. DB가 받지 못하는 NUL이 있거나 상한을 넘으면 IllegalArgumentException이고, 문구에 본문을 싣지 않는다. YAML은
	 * 큰따옴표 안의 \0을 NUL로 읽으므로 파일에서도 들어올 수 있다.
	 */
	static String normalize(String key, String content) {
		if (content.indexOf('\0') >= 0) throw new IllegalArgumentException("지침에 저장할 수 없는 문자(NUL)가 있다: " + key);
		String text = trim(content.replace("\r\n", "\n"));
		int length = text.codePointCount(0, text.length());
		if (length > MAX_LENGTH)
			throw new IllegalArgumentException("지침은 칸마다 " + MAX_LENGTH + "자까지다: " + key + " " + length + "자");
		return text;
	}

	/**
	 * 앞뒤의 공백을 뗀다. 관리 화면(JS의 trim)과 같은 문자를 떼야 화면이 센 글자 수와 어긋나지 않는다 — String.strip()은 복사한 글에
	 * 붙어 오는 줄바꿈 없는 공백(U+00A0)과 BOM(U+FEFF)을 남긴다.
	 */
	static String trim(String text) {
		int start = 0;
		int end = text.length();
		while (start < end && blank(text.charAt(start))) start++;
		while (start < end && blank(text.charAt(end - 1))) end--;
		return text.substring(start, end);
	}

	private static boolean blank(char c) {
		return (c >= '\t' && c <= '\r') || Character.isSpaceChar(c) || c == 0xFEFF;
	}

	/**
	 * 이 방의 답변에 들어갈 지금 지침. 회사는 방에서 정해 다른 회사의 지침이 섞이지 않고, 글과 버전은 한 문장으로 읽어 어긋나지 않는다.
	 */
	AgentInstructions currentBlocking(UUID threadId, Agent agent) {
		Map<String, AgentInstructions.Text> found = new HashMap<>();
		jdbc.query("""
				select i.agn_key, v.ver, v.content
				  from thr t
				  join agn_ins i on i.tnn_id = t.tnn_id and i.agn_key in (?, ?)
				  join lateral (select ver, content from agn_ins_ver where agn_ins_id = i.id order by ver desc limit 1) v on true
				 where t.id = ? and v.content <> ''
				""", rs -> {
			found.put(rs.getString("agn_key"), new AgentInstructions.Text(rs.getInt("ver"), rs.getString("content")));
		}, COMMON, keyOf(agent), threadId);
		return new AgentInstructions(found.get(COMMON), agent == null ? null : found.get(keyOf(agent)));
	}

	/**
	 * 칸 하나를 저장하고 새 버전 번호를 돌려준다. 빈 글이면 비운 것이다. 글이 같아도 새 버전을 남긴다 — 바뀐 기본판을 확인하고 그대로
	 * 두겠다는 저장이다. 같은 요청이 다시 오면 그사이 버전이 늘었어도 앞에서 만든 번호로 답하고, 같은 키에 내용이 다르면
	 * KnowledgeRequestConflictException이다.
	 *
	 * @param expectedVersion 저장하는 사람이 보고 고친 버전(저장한 적이 없으면 0). 지금 버전과 다르면 저장하지 않는다.
	 */
	int saveBlocking(UUID tenantId, Agent agent, String content, KnowledgeActor actor, UUID requestKey, int expectedVersion) {
		String text = normalize(keyOf(agent), content);
		return change(tenantId, agent, expectedVersion, AgentInstructionException::versionConflict,
				slot -> request(tenantId, requestKey, actor, slot, text), slot -> new Text(text, null), UnaryOperator.identity());
	}

	/**
	 * 이전 버전의 글로 새 버전을 쌓고 그 번호를 돌려준다. 옛 버전은 그대로 둔다. 기본판 버전은 되돌리는 지금의 것을 적는다.
	 * 재전송과 expectedVersion은 saveBlocking과 같다.
	 */
	int restoreBlocking(UUID tenantId, Agent agent, int version, KnowledgeActor actor, UUID requestKey, int expectedVersion) {
		return change(tenantId, agent, expectedVersion, AgentInstructionException::versionConflict,
				slot -> new KnowledgeRequest(tenantId, requestKey, actor, KnowledgeTargetKind.INSTRUCTION, slot, RESTORED, null,
						Map.of("version", version)),
				slot -> restored(slot, version), UnaryOperator.identity());
	}

	private Text restored(UUID slot, int version) {
		return new Text(jdbc.queryForList("select content from agn_ins_ver where agn_ins_id = ? and ver = ?", String.class, slot, version)
				.stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND)), version);
	}

	/**
	 * @param conflict 지금 버전이 expectedVersion이 아닐 때 낼 예외
	 * @param marked 기록하기 전에 전후 값에 더할 것
	 */
	private int change(UUID tenantId, Agent agent, int expectedVersion, Supplier<RuntimeException> conflict,
			Function<UUID, KnowledgeRequest> requestOf, Function<UUID, Text> textOf, UnaryOperator<KnowledgeChange> marked) {
		return transactions.execute(tx -> {
			UUID slot = lockSlot(tenantId, agent);
			KnowledgeRequest request = requestOf.apply(slot);
			// 칸을 잠근 뒤, 버전을 비교하기 전에 본다. 동시에 온 같은 요청은 여기서 앞 기록을 만나고, 재전송이 충돌로 보이지 않는다.
			var done = audits.replayed(request);
			if (done.isPresent()) return jdbc.queryForObject("select (?::json ->> 'version')::int", Integer.class, done.get().afterJson());
			int current = jdbc.queryForObject("select coalesce(max(ver), 0) from agn_ins_ver where agn_ins_id = ?", Integer.class, slot);
			if (current != expectedVersion) throw conflict.get();
			audits.record(request, marked.apply(addVersion(slot, agent, textOf.apply(slot), request.actor())));
			return current + 1;
		});
	}

	/**
	 * 화면에 보일 역할 설명을 바꾼다. null이면 기본 설명으로 돌아간다. 모두에게 보이는 글이라 기록에 전후 글을 그대로 남긴다.
	 * 지침 버전은 만들지 않으므로, 이것만 바꾼 회사에도 설치 파일의 지침은 들어온다.
	 */
	void changeRoleBlocking(UUID tenantId, Agent agent, String role, KnowledgeActor actor, UUID requestKey) {
		transactions.executeWithoutResult(tx -> {
			UUID slot = lockSlot(tenantId, agent);
			KnowledgeRequest request = new KnowledgeRequest(tenantId, requestKey, actor, KnowledgeTargetKind.INSTRUCTION, slot,
					ROLE_CHANGED, null, roleValues(agent, role));
			if (audits.replayed(request).isPresent()) return;
			audits.record(request, setRole(slot, agent, role(slot), role));
		});
	}

	private String role(UUID slot) {
		return jdbc.queryForObject("select role from agn_ins where id = ?", String.class, slot);
	}

	private KnowledgeChange setRole(UUID slot, Agent agent, String before, String role) {
		jdbc.update("update agn_ins set role = ? where id = ?", role, slot);
		return new KnowledgeChange(slot, null, roleValues(agent, before), roleValues(agent, role), null, null);
	}

	/** 지금 버전(저장한 적이 없으면 0)과 역할 설명으로 되돌릴 수 있는지 본다. */
	private static KnowledgeAuditView.Revert revertState(RecordedChange change, int version, String role) {
		return switch (change.action()) {
			case ROLE_CHANGED -> RecordedChange.state(Objects.equals(role, RecordedChange.text(change.after(), "role")));
			case "SAVED", RESTORED -> RecordedChange.version(change.before()) == null ? KnowledgeAuditView.Revert.FIRST
					: RecordedChange.state(Objects.equals(version, RecordedChange.version(change.after())));
			default -> KnowledgeAuditView.Revert.UNSUPPORTED;
		};
	}

	@Override
	public Map<Long, KnowledgeAuditView.Revert> revertStates(UUID tenant, List<RecordedChange> changes) {
		Map<Long, KnowledgeAuditView.Revert> states = new HashMap<>();
		jdbc.query("""
				select i.id, i.role, (select coalesce(max(ver), 0) from agn_ins_ver where agn_ins_id = i.id) as ver
				  from agn_ins i where i.tnn_id = ? and i.id = any(?)
				""", rs -> {
			UUID slot = rs.getObject("id", UUID.class);
			int version = rs.getInt("ver");
			String role = rs.getString("role");
			changes.stream().filter(change -> change.entry().targetId().equals(slot))
					.forEach(change -> states.put(change.entry().seq(), revertState(change, version, role)));
		}, tenant, changes.stream().map(change -> change.entry().targetId()).distinct().toArray(UUID[]::new));
		return states;
	}

	/** 글은 앞 버전의 글로 새 버전을 쌓고, 역할 설명은 앞의 글로 바꾼다. */
	@Override
	public void revert(KnowledgeRevert revert) {
		RecordedChange change = revert.change();
		UUID tenant = change.entry().tenantId();
		Agent agent = agentOf(change.entry().targetId());
		Integer before = RecordedChange.version(change.before());
		Integer after = RecordedChange.version(change.after());
		if (change.action().equals(ROLE_CHANGED)) {
			transactions.executeWithoutResult(tx -> {
				UUID slot = lockSlot(tenant, agent);
				KnowledgeRequest request = revert.request(ROLE_CHANGED);
				if (audits.replayed(request).isPresent()) return;
				String now = role(slot);
				KnowledgeRevert.require(revertState(change, 0, now));
				audits.record(request, revert.mark(setRole(slot, agent, now, RecordedChange.text(change.before(), "role"))));
			});
		} else if (List.of("SAVED", RESTORED).contains(change.action()) && before != null && after != null) {
			change(tenant, agent, after, KnowledgeRevertException::changed, slot -> revert.request(RESTORED), slot -> restored(slot, before),
					revert::mark);
		} else {
			throw KnowledgeRevertException.unavailable();
		}
	}

	/** 그 칸의 전문가. 공통 칸이면 null이고, 없어진 전문가의 칸이면 되돌릴 수 없다. */
	private Agent agentOf(UUID slot) {
		String key = jdbc.queryForObject("select agn_key from agn_ins where id = ?", String.class, slot);
		if (!keys().contains(key)) throw KnowledgeRevertException.unavailable();
		return Arrays.stream(Agent.values()).filter(agent -> agent.key().equals(key)).findFirst().orElse(null);
	}

	private static Map<String, Object> roleValues(Agent agent, String role) {
		Map<String, Object> values = new HashMap<>();
		values.put("agent", keyOf(agent));
		values.put("role", role);
		return values;
	}

	/** 관리 화면에 보일 네 칸. 저장한 적이 없는 칸도 current가 null인 채로 나온다. */
	List<Slot> slotsBlocking(UUID tenantId) {
		Map<String, Slot> found = new HashMap<>();
		jdbc.query("""
				select i.agn_key, i.role, v.ver, v.content, v.base_ver, v.src_ver, v.act_user_id, v.created_at, u.keycloak_subj
				  from agn_ins i
				  left join lateral (select * from agn_ins_ver where agn_ins_id = i.id order by ver desc limit 1) v on true
				  left join app_user u on u.id = v.act_user_id
				 where i.tnn_id = ?
				""", rs -> {
			String key = rs.getString("agn_key");
			found.put(key, new Slot(null, rs.getString("role"), rs.getObject("ver") == null ? null : saved(rs)));
		}, tenantId);
		return SLOTS.stream().map(agent -> {
			Slot slot = found.get(keyOf(agent));
			return slot == null ? new Slot(agent, null, null) : new Slot(agent, slot.role(), slot.current());
		}).toList();
	}

	/** 그 칸의 이력. 새 버전부터. */
	List<Saved> versionsBlocking(UUID tenantId, Agent agent) {
		return jdbc.query("""
				select v.ver, v.content, v.base_ver, v.src_ver, v.act_user_id, v.created_at, u.keycloak_subj
				  from agn_ins i
				  join agn_ins_ver v on v.agn_ins_id = i.id
				  left join app_user u on u.id = v.act_user_id
				 where i.tnn_id = ? and i.agn_key = ? order by v.ver desc
				""", (rs, rowNum) -> saved(rs), tenantId, keyOf(agent));
	}

	/** 바꾼 역할 설명만(전문가 키 → 글). 지침 글은 읽지 않는다. */
	Map<String, String> rolesBlocking(UUID tenantId) {
		Map<String, String> roles = new LinkedHashMap<>();
		jdbc.query("select agn_key, role from agn_ins where tnn_id = ? and role is not null order by agn_key", rs -> {
			roles.put(rs.getString("agn_key"), rs.getString("role"));
		}, tenantId);
		return roles;
	}

	private static Saved saved(ResultSet rs) throws SQLException {
		return new Saved(rs.getInt("ver"), rs.getString("content"), rs.getString("base_ver"), rs.getObject("src_ver", Integer.class),
				rs.getObject("act_user_id") == null, rs.getString("keycloak_subj"), rs.getTimestamp("created_at").toInstant());
	}

	/**
	 * 설치 파일의 지침을 들여온다. 그 회사의 이력이 한 줄이라도 있으면 아무것도 하지 않고 false를 돌려준다. 칸마다 따로 커밋하면 중간에
	 * 멈췄을 때 이력이 생겨 나머지 칸을 영영 들여오지 못하므로 한 트랜잭션으로 넣는다.
	 *
	 * @param contents 칸 이름별 글(normalize를 거친 것). 빈 칸은 이력을 만들지 않는다.
	 */
	boolean importBlocking(UUID tenantId, Map<String, String> contents) {
		KnowledgeActor actor = KnowledgeActor.system(KnowledgeActor.Source.IMPORT);
		return transactions.execute(tx -> {
			// 모든 칸을 잠근 뒤에 이력을 봐야, 커밋 직전인 사람의 저장이나 다른 들여오기를 놓치지 않는다.
			Map<Agent, UUID> slots = new LinkedHashMap<>();
			for (Agent agent : SLOTS) slots.put(agent, lockSlot(tenantId, agent));
			if (jdbc.queryForObject("select exists (select 1 from agn_ins i join agn_ins_ver v on v.agn_ins_id = i.id where i.tnn_id = ?)",
					Boolean.class, tenantId)) return false;
			List<Runnable> records = new ArrayList<>();
			slots.forEach((agent, slot) -> {
				String text = contents.getOrDefault(keyOf(agent), "");
				if (text.isEmpty()) return;
				KnowledgeChange change = addVersion(slot, agent, new Text(text, null), actor);
				records.add(() -> audits.record(request(tenantId, UUID.randomUUID(), actor, slot, text), change));
			});
			records.forEach(Runnable::run);
			return true;
		});
	}

	static String keyOf(Agent agent) {
		return agent == null ? COMMON : agent.key();
	}

	private UUID lockSlot(UUID tenantId, Agent agent) {
		jdbc.update("insert into agn_ins (id, tnn_id, agn_key) values (?, ?, ?) on conflict (tnn_id, agn_key) do nothing",
				UUID.randomUUID(), tenantId, keyOf(agent));
		return jdbc.queryForObject("select id from agn_ins where tnn_id = ? and agn_key = ? for update", UUID.class, tenantId,
				keyOf(agent));
	}

	/** 첫 저장에서도 칸 id를 대상으로 넣는다. 비워 두면 재전송 때는 칸이 있어 지문이 달라지고, 정상 재전송이 충돌이 된다. */
	private static KnowledgeRequest request(UUID tenantId, UUID key, KnowledgeActor actor, UUID slot, String text) {
		return new KnowledgeRequest(tenantId, key, actor, KnowledgeTargetKind.INSTRUCTION, slot, "SAVED", null,
				Map.of("contentHash", AgentDefinitions.sha256(text)));
	}

	/** 이 칸을 지금 저장하면 남길 기본판 버전. 공통 칸은 기본판이 없어 null이다. */
	private String baseVersion(Agent agent) {
		return agent == null ? null : definitions.get(agent).version();
	}

	/** 잠근 칸에 다음 버전을 넣고, 기록에 남길 전후 값을 돌려준다. */
	private KnowledgeChange addVersion(UUID slot, Agent agent, Text text, KnowledgeActor actor) {
		Version before = jdbc.query("select ver, base_ver, content from agn_ins_ver where agn_ins_id = ? order by ver desc limit 1",
				(rs, rowNum) -> new Version(rs.getInt("ver"), rs.getString("base_ver"), rs.getString("content")), slot)
				.stream().findFirst().orElse(null);
		Version after = new Version(before == null ? 1 : before.number() + 1, baseVersion(agent), text.content());
		jdbc.update("insert into agn_ins_ver (agn_ins_id, ver, content, base_ver, src_ver, act_user_id) values (?, ?, ?, ?, ?, ?)",
				slot, after.number(), after.content(), after.baseVersion(), text.restoredFrom(), actor.userId());
		Map<String, Object> values = after.values(agent);
		if (text.restoredFrom() != null) values.put("restoredFrom", text.restoredFrom());
		return new KnowledgeChange(slot, null, before == null ? null : before.values(agent), values,
				before == null ? null : AgentDefinitions.sha256(before.content()), AgentDefinitions.sha256(text.content()));
	}

	/** 관리 화면의 칸 하나. role은 바꾼 역할 설명이고, 한 번도 저장하지 않은 칸은 current가 null이다. */
	record Slot(Agent agent, String role, Saved current) {
	}

	/** 저장된 버전 하나. imported면 설치 파일에서 들여온 것이라 저장한 사람(subject)이 없다. */
	record Saved(int version, String content, String baseVersion, Integer restoredFrom, boolean imported, String subject, Instant savedAt) {
	}

	/** 새 버전에 넣을 글. 되돌리기면 restoredFrom이 글을 가져온 버전이다. */
	private record Text(String content, Integer restoredFrom) {
	}

	private record Version(int number, String baseVersion, String content) {

		Map<String, Object> values(Agent agent) {
			Map<String, Object> values = new HashMap<>();
			values.put("agent", keyOf(agent));
			values.put("version", number);
			values.put("baseVersion", baseVersion);
			return values;
		}
	}
}
