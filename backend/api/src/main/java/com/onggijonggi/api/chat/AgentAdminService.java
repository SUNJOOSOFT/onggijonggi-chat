package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.common.knowledge.KnowledgeActor;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.stream.Stream;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Class Name : AgentAdminService.java
 * Description : 전문가 지침 관리 화면(이슈 #535)이 쓰는 조회와 변경. 회사와 칸을 찾고 입력을 검사한 뒤 AgentInstructionStore에 넘긴다.
 *               플랫폼 관리자 인가는 SecurityConfig가 경로로 한다. DB는 boundedElastic에서 읽고, 저장한 사람의 이름은 그 뒤에 붙인다.
 */
@Service
public class AgentAdminService {

	/** 역할 설명의 글자 수 상한(agn_ins.role과 같다). */
	static final int ROLE_MAX_LENGTH = 40;

	private static final int NAME_LOOKUP_CONCURRENCY = 8;

	/** 이름을 모으는 상한. 그때까지 찾은 이름만 보인다 — Keycloak이 느려도 지침은 고칠 수 있어야 한다. */
	private static final Duration NAME_LOOKUP_LIMIT = Duration.ofSeconds(2);

	private final JdbcTemplate jdbc;
	private final AgentInstructionStore store;
	private final AgentDefinitions definitions;
	private final RankedDisplayNames names;
	private final ThreadWorkspaceService workspaces;

	AgentAdminService(JdbcTemplate jdbc, AgentInstructionStore store, AgentDefinitions definitions, RankedDisplayNames names,
			ThreadWorkspaceService workspaces) {
		this.jdbc = jdbc;
		this.store = store;
		this.definitions = definitions;
		this.names = names;
		this.workspaces = workspaces;
	}

	/** 권한 관리의 회사 목록은 권한 판정이 켜진 배포에만 있어 따로 둔다. */
	public Mono<List<AgentAdminView.Tenant>> tenants() {
		return blocking(() -> jdbc.query("select tnn_key, name from tnn where status = 'ACTIVE' order by tnn_key",
				(rs, rowNum) -> new AgentAdminView.Tenant(rs.getString("tnn_key"), rs.getString("name"))));
	}

	public Mono<AgentAdminView> overview(String tenantKey) {
		return blocking(() -> store.slotsBlocking(tenant(tenantKey)))
				.flatMap(slots -> namesOf(slots.stream().map(AgentInstructionStore.Slot::current).filter(Objects::nonNull))
						.map(found -> new AgentAdminView(AgentInstructionStore.MAX_LENGTH, ROLE_MAX_LENGTH,
								slots.stream().map(slot -> view(slot, found)).toList())));
	}

	public Mono<List<AgentAdminView.Version>> versions(String tenantKey, String key) {
		return blocking(() -> store.versionsBlocking(tenant(tenantKey), agent(key)))
				.flatMap(versions -> namesOf(versions.stream()).map(found -> versions.stream()
						.map(saved -> new AgentAdminView.Version(saved.version(), saved.content(), nameOf(saved, found), saved.imported(),
								saved.savedAt(), saved.restoredFrom()))
						.toList()));
	}

	public Mono<AgentAdminView.Saved> save(String tenantKey, String key, CurrentActor actor, UUID requestId, int expectedVersion,
			String content) {
		return blocking(() -> {
			Agent agent = agent(key);
			if (content.indexOf('\0') >= 0) throw AgentInstructionException.invalidCharacter();
			String text;
			try {
				text = AgentInstructionStore.normalize(key, content);
			} catch (IllegalArgumentException tooLong) {
				throw AgentInstructionException.tooLong();
			}
			return new AgentAdminView.Saved(store.saveBlocking(tenant(tenantKey), agent, text, KnowledgeActor.user(actor.userId()), requestId,
					expectedVersion));
		});
	}

	public Mono<AgentAdminView.Saved> restore(String tenantKey, String key, CurrentActor actor, UUID requestId, int expectedVersion,
			int version) {
		return blocking(() -> new AgentAdminView.Saved(store.restoreBlocking(tenant(tenantKey), agent(key), version,
				KnowledgeActor.user(actor.userId()), requestId, expectedVersion)));
	}

	public Mono<Void> changeRole(String tenantKey, String key, CurrentActor actor, UUID requestId, String role) {
		return Mono.<Void>fromRunnable(() -> {
			Agent agent = agent(key);
			// 공통 칸은 부를 수 있는 전문가가 아니라 보일 설명이 없다.
			if (agent == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
			store.changeRoleBlocking(tenant(tenantKey), agent, role(role), KnowledgeActor.user(actor.userId()), requestId);
		}).subscribeOn(Schedulers.boundedElastic());
	}

	/**
	 * 이 사람의 회사가 바꾼 역할 설명(전문가 키 → 글). 회사는 새 1:1을 둘 때와 같은 기준으로 정한다. 정할 수 없으면(배정이 없거나 회사가
	 * 여럿) 빈 값이고 화면은 기본 설명을 보인다.
	 */
	public Mono<Map<String, String>> rolesFor(UUID userId) {
		return blocking(() -> {
			UUID tenant;
			try {
				tenant = workspaces.directPlacementBlocking(userId).getTenantId();
			} catch (ResponseStatusException undecided) {
				return Map.of();
			}
			return store.rolesBlocking(tenant);
		});
	}

	private AgentAdminView.Slot view(AgentInstructionStore.Slot slot, Map<String, String> found) {
		AgentDefinition definition = slot.agent() == null ? null : definitions.get(slot.agent());
		String key = AgentInstructionStore.keyOf(slot.agent());
		String defaultRole = definition == null ? null : definition.description();
		AgentInstructionStore.Saved current = slot.current();
		if (current == null) return new AgentAdminView.Slot(key, "", 0, null, false, null, false, slot.role(), defaultRole);
		boolean baseChanged = definition != null && !current.content().isEmpty() && !definition.version().equals(current.baseVersion());
		return new AgentAdminView.Slot(key, current.content(), current.version(), nameOf(current, found), current.imported(),
				current.savedAt(), baseChanged, slot.role(), defaultRole);
	}

	private static String nameOf(AgentInstructionStore.Saved saved, Map<String, String> found) {
		return saved.subject() == null ? null : found.get(saved.subject());
	}

	/** 저장한 사람의 이름(subject → 이름). 못 찾거나 늦는 사람은 뺀다. cache()를 두는 이유는 ThreadMessageQueryService.namesOf와 같다. */
	private Mono<Map<String, String>> namesOf(Stream<AgentInstructionStore.Saved> saved) {
		return Flux.fromStream(saved.map(AgentInstructionStore.Saved::subject).filter(Objects::nonNull).distinct())
				.flatMap(subject -> names.displayName(subject)
						.flatMap(Mono::justOrEmpty)
						.map(name -> Map.entry(subject, name))
						.onErrorComplete()
						.cache(), NAME_LOOKUP_CONCURRENCY)
				.take(NAME_LOOKUP_LIMIT)
				.collectMap(Map.Entry::getKey, Map.Entry::getValue);
	}

	/** 다듬은 역할 설명. 보이는 글자가 없으면 null(기본 설명)이다. */
	private static String role(String role) {
		String text = AgentInstructionStore.trim(role);
		// 폭 없는 공백(U+200B) 같은 서식 문자만 있어도 화면에는 빈 설명으로 보인다.
		if (text.codePoints().allMatch(c -> Character.isSpaceChar(c) || Character.getType(c) == Character.FORMAT)) return null;
		// 줄·문단 구분 문자(U+2028·2029)는 제어 문자가 아니지만 화면에서 줄이 바뀌고, 방향 문자는 모두에게 보이는 글을 뒤집는다.
		boolean oneLine = text.codePoints().noneMatch(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029
				|| ThreadDocumentService.bidiControl(c));
		if (!oneLine || text.codePointCount(0, text.length()) > ROLE_MAX_LENGTH) throw AgentInstructionException.invalidRole();
		return text;
	}

	private UUID tenant(String key) {
		return jdbc.queryForList("select id from tnn where tnn_key = ? and status = 'ACTIVE'", UUID.class, key).stream().findFirst()
				.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
	}

	/** 칸 이름이 가리키는 전문가. 공통 칸이면 null이고, 없는 칸이면 404다. */
	private static Agent agent(String key) {
		if (!AgentInstructionStore.keys().contains(key)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
		return Arrays.stream(Agent.values()).filter(agent -> agent.key().equals(key)).findFirst().orElse(null);
	}

	private static <T> Mono<T> blocking(Callable<T> work) {
		return Mono.fromCallable(work).subscribeOn(Schedulers.boundedElastic());
	}
}
