package com.onggijonggi.api.chat;

import com.onggijonggi.api.chat.KnowledgeAuditView.Revert;
import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.document.KnowledgeGrade;
import com.onggijonggi.common.knowledge.KnowledgeAuditEntry;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.MissingNode;

/**
 * Class Name : RecordedChange.java
 * Description : 되돌리려고 읽은 지식 변경 기록 한 줄(#546). 바뀌기 전과 뒤의 값에서 필요한 칸을 꺼낸다. 값이 없거나 모양이 다르면 null이나
 *               빈 값이다. 등급은 서류철과 스킬의 규칙이 같아 여기서 함께 정한다.
 */
record RecordedChange(KnowledgeAuditEntry entry, JsonNode before, JsonNode after) {

	static RecordedChange of(KnowledgeAuditEntry entry, ObjectMapper json) {
		return new RecordedChange(entry, tree(entry.beforeJson(), json), tree(entry.afterJson(), json));
	}

	private static JsonNode tree(String values, ObjectMapper json) {
		return values == null ? MissingNode.getInstance() : json.readTree(values);
	}

	String action() {
		return entry.action();
	}

	boolean grade() {
		return entry.targetKind().equals(KnowledgeTargetKind.GRADE.name());
	}

	static String text(JsonNode values, String field) {
		JsonNode value = values.path(field);
		return value.isString() ? value.asString() : null;
	}

	static Integer version(JsonNode values) {
		JsonNode value = values.path("version");
		return value.isInt() ? value.asInt() : null;
	}

	static Set<String> agents(JsonNode values) {
		Set<String> agents = new HashSet<>();
		values.path("agents").forEach(agent -> agents.add(agent.asString("")));
		return agents;
	}

	/** 옮기기 전의 노드. 읽을 수 없으면 null이다. */
	UUID nodeBefore() {
		try {
			return UUID.fromString(String.valueOf(text(before, "nodeId")));
		} catch (IllegalArgumentException damaged) {
			return null;
		}
	}

	/** 옮긴 기록. 지금도 옮긴 곳에 있어야 한다. */
	Revert nodeState(UUID now) {
		if (nodeBefore() == null) return Revert.UNSUPPORTED;
		return state(now.toString().equals(text(after, "nodeId")));
	}

	/** 전문가 표시를 바꾼 기록. */
	Revert agentsState(List<String> now) {
		return state(Set.copyOf(now).equals(agents(after)));
	}

	/** @param same 지금 상태가 기록의 "바뀐 뒤"와 같은가 */
	static Revert state(boolean same) {
		return same ? Revert.AVAILABLE : Revert.CHANGED;
	}

	// ------------------------------------------------------------------ 등급

	/** @param version 지금 쓰는 버전 번호. 없으면 null이다 */
	Revert gradeState(KnowledgeGrade now, Integer version) {
		if (picked(before) == null) return Revert.FIRST;
		if (version(after) == null) return Revert.VERSION_UNKNOWN;
		return previousGrade(now, version).isPresent() ? Revert.AVAILABLE : Revert.CHANGED;
	}

	/**
	 * 앞 등급으로 돌아간 모습. 지금 등급이 기록의 "바뀐 뒤"와 다르거나, 그사이 AI 판정이 달라져 앞 등급이 나오지 않으면 비어 있다.
	 * 앞에 고른 등급만 돌려놓고, AI 판정을 확인한 것으로는 남기지 않는다. 그 판정이 기록에 드러난 때만 다르다: 바뀐 뒤 등급이 고른 등급보다
	 * 높으면 그 등급이 판정이다(AI가 올렸거나, 판정보다 낮춘 것을 되돌린 기록). 그 밖에는 기록만으로 관리자가 판정을 보았는지 알 수 없다.
	 */
	Optional<KnowledgeGrade> previousGrade(KnowledgeGrade now, Integer version) {
		Grade picked = picked(before);
		if (picked == null || now.picked() != picked(after) || now.known() != known(after) || !Objects.equals(version(after), version))
			return Optional.empty();
		KnowledgeGrade next = new KnowledgeGrade(now.judged(), picked, null, now.tagging(), now.common());
		if (next.settled() != settled(before) && settled(after) != null && settled(after) != picked(after)) next = now.pick(picked);
		return next.settled() == settled(before) && !next.equals(now) ? Optional.of(next) : Optional.empty();
	}

	/** 되돌리면 등급이 어느 쪽으로 가는가. 지금 값이 아니라 기록으로 정해, 재전송 때 요청 지문이 달라지지 않는다. */
	String gradeAction() {
		Grade to = known(before);
		Grade from = known(after);
		if (Objects.equals(to, from) || to == null || from == null) return "PICKED";
		return to.compareTo(from) < 0 ? "LOWERED" : "RAISED";
	}

	/** 그때까지 알던 등급(KnowledgeGrade.known). 판정 전이면 고른 등급이다. */
	private static Grade known(JsonNode values) {
		Grade settled = settled(values);
		return settled == null ? picked(values) : settled;
	}

	/** 최종 등급. 판정 전이면 null이다. */
	private static Grade settled(JsonNode values) {
		return grade(text(values, "grade"));
	}

	private static Grade picked(JsonNode values) {
		return grade(text(values, "picked"));
	}

	private static Grade grade(String name) {
		return Arrays.stream(Grade.values()).filter(grade -> grade.name().equals(name)).findFirst().orElse(null);
	}
}
