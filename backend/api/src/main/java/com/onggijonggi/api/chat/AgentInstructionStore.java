package com.onggijonggi.api.chat;

import com.onggijonggi.common.knowledge.KnowledgeActor;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import com.onggijonggi.common.knowledge.KnowledgeChange;
import com.onggijonggi.common.knowledge.KnowledgeRequest;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Class Name : AgentInstructionStore.java
 * Description : 회사 지침(agn_ins, agn_ins_ver)을 읽고 저장한다(이슈 #534). 칸은 공통 칸과 전문가별 칸이고, 저장할 때마다 버전이
 *               하나씩 쌓인다. 저장은 칸 행을 잠가 줄을 세우고, 지식 변경 기록(#543)은 회사의 사슬 끝을 잠그므로 맨 마지막에 남긴다.
 *               칸을 가리키는 Agent가 null이면 공통 칸이다.
 */
@Component
class AgentInstructionStore {

	/** 칸마다의 글자 수 상한. 이모지도 한 글자로 센다(코드 포인트). */
	static final int MAX_LENGTH = 2000;

	private static final String COMMON = "common";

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

	/** 저장할 모양으로 다듬는다. 상한을 넘으면 IllegalArgumentException이고, 문구에 본문을 싣지 않는다. */
	static String normalize(String key, String content) {
		String text = content.replace("\r\n", "\n").strip();
		int length = text.codePointCount(0, text.length());
		if (length > MAX_LENGTH)
			throw new IllegalArgumentException("지침은 칸마다 " + MAX_LENGTH + "자까지다: " + key + " " + length + "자");
		return text;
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
	 * 칸 하나를 저장한다. 빈 글이면 비운 것이다. 글이 같아도 새 버전을 남긴다 — 바뀐 기본판을 확인하고 그대로 두겠다는 저장이다.
	 * 같은 요청이 다시 오면 아무것도 하지 않고, 같은 키에 내용이 다르면 KnowledgeRequestConflictException이다.
	 */
	void saveBlocking(UUID tenantId, Agent agent, String content, KnowledgeActor actor, UUID requestKey) {
		String text = normalize(keyOf(agent), content);
		transactions.executeWithoutResult(tx -> {
			UUID slot = lockSlot(tenantId, agent);
			KnowledgeRequest request = request(tenantId, requestKey, actor, slot, text);
			// 칸을 잠근 뒤에 본다. 동시에 온 같은 요청은 여기서 앞 기록을 만난다.
			if (audits.replayed(request).isPresent()) return;
			audits.record(request, addVersion(slot, agent, text, actor));
		});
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
				KnowledgeChange change = addVersion(slot, agent, text, actor);
				records.add(() -> audits.record(request(tenantId, UUID.randomUUID(), actor, slot, text), change));
			});
			records.forEach(Runnable::run);
			return true;
		});
	}

	private static String keyOf(Agent agent) {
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

	/** 잠근 칸에 다음 버전을 넣고, 기록에 남길 전후 값을 돌려준다. */
	private KnowledgeChange addVersion(UUID slot, Agent agent, String text, KnowledgeActor actor) {
		Version before = jdbc.query("select ver, base_ver, content from agn_ins_ver where agn_ins_id = ? order by ver desc limit 1",
				(rs, rowNum) -> new Version(rs.getInt("ver"), rs.getString("base_ver"), rs.getString("content")), slot)
				.stream().findFirst().orElse(null);
		Version after = new Version(before == null ? 1 : before.number() + 1,
				agent == null ? null : definitions.get(agent).version(), text);
		jdbc.update("insert into agn_ins_ver (agn_ins_id, ver, content, base_ver, act_user_id) values (?, ?, ?, ?, ?)", slot,
				after.number(), after.content(), after.baseVersion(), actor.userId());
		return new KnowledgeChange(slot, null, before == null ? null : before.values(agent), after.values(agent),
				before == null ? null : AgentDefinitions.sha256(before.content()), AgentDefinitions.sha256(text));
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
