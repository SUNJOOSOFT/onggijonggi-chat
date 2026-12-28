package com.onggijonggi.api.chat;

import com.onggijonggi.common.chat.domain.AthKind;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.document.Grade;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Class Name : SeenGrade.java
 * Description : 모델이 답하면서 본 방 문서들의 등급(#544). 답변과 AI가 만든 문서가 이것을 물려받아 grd_json에 남긴다.
 *               저장하는 모양은 {"grade":"SECRET","docs":{"<id>":"INTERNAL","<id>":null}}이다. 모델이 봤지만 인용하지 않은 문서도 들어가므로
 *               화면·로그·프레임에 싣지 않는다. 판정 전 문서가 있어 grade로 알 수 없을 때만 "floor":"INTERNAL"을 함께 적는다.
 *               서류철(#537)을 봤으면 "knowledge":{"<id>":"INTERNAL"}이 더 있다 — id로 찾는 곳이 달라 칸을 나눈다. 서류철은 등급이 정해져야 검색되므로(#545)
 *               늘 등급이 있다. null은 그 전에 남긴 값이고, 읽을 때 지금 등급으로 푼다.
 *               저장된 기억(#541)을 썼으면 같은 까닭으로 "memories" 칸이 있다. 기억에는 아직 등급이 없어 늘 null이다.
 * @param floor 문서로 설명되지 않아도 지켜야 하는 등급. 깨진 저장값(기밀)과, 앞 답변이 이어 준 뒤 다시 판정 중이 된 문서의 앞 등급이 남는다
 * @param docs  본 방 문서와 그 등급. null이면 아직 판정 전이다
 * @param knowledge 본 서류철 문서와 그 등급
 * @param memories 답변에 넣은 기억과 그 등급
 */
record SeenGrade(Grade floor, Map<UUID, Grade> docs, Map<UUID, Grade> knowledge, Map<UUID, Grade> memories) {

	static final SeenGrade NONE = new SeenGrade(Grade.NORMAL, Map.of());

	private static final SeenGrade UNREADABLE = new SeenGrade(Grade.SECRET, Map.of());

	private static final Logger log = LoggerFactory.getLogger(SeenGrade.class);

	SeenGrade {
		// 판정 전을 null로 두므로 Map.copyOf를 쓸 수 없다.
		docs = Collections.unmodifiableMap(new TreeMap<>(docs));
		knowledge = Collections.unmodifiableMap(new TreeMap<>(knowledge));
		memories = Collections.unmodifiableMap(new TreeMap<>(memories));
	}

	SeenGrade(Grade floor, Map<UUID, Grade> docs) {
		this(floor, docs, Map.of(), Map.of());
	}

	/** 등급을 아직 모르는 문서들. 방 문서가 아닌 id(채팅에만 올린 첨부)가 섞여 있어도 된다 — 풀 때(resolved) 빠진다. */
	static SeenGrade unjudged(Collection<UUID> documents) {
		Map<UUID, Grade> grades = new TreeMap<>();
		documents.forEach(id -> grades.put(id, null));
		return new SeenGrade(Grade.NORMAL, grades);
	}

	/** 모델이 본 서류철 문서들과 그때의 등급. */
	static SeenGrade knowledge(Map<UUID, Grade> documents) {
		return new SeenGrade(Grade.NORMAL, Map.of(), documents, Map.of());
	}

	/** 답변에 쓰거나 모델에 보인 기억들. */
	static SeenGrade memories(Collection<UUID> memories) {
		Map<UUID, Grade> grades = new TreeMap<>();
		memories.forEach(id -> grades.put(id, null));
		return new SeenGrade(Grade.NORMAL, Map.of(), Map.of(), grades);
	}

	/** 이 메시지를 읽은 모델이 물려받을 등급. AI 답변에만 있다. */
	static SeenGrade of(ObjectMapper json, Msg msg) {
		return msg.getAthKind() == AthKind.AGENT ? of(json, msg.getGrdJson(), msg.getSrcJson()) : NONE;
	}

	/** gradeJson이 없는 옛 답변은 근거로 남은 방 문서로 계산한다. 그 답변이 다시 앞 답변에서 이어받은 몫은 남은 것이 없어 알 수 없다. */
	static SeenGrade of(ObjectMapper json, String gradeJson, String citationsJson) {
		if (gradeJson != null) return fromJson(json, gradeJson);
		return unjudged(Citation.fromSrcJson(json, citationsJson).stream()
				.filter(citation -> Citation.DOCUMENT.equals(citation.kind())).map(citation -> uuid(citation.docId()))
				.filter(Objects::nonNull).toList());
	}

	/** 읽을 수 없는 값은 기밀로 본다. */
	static SeenGrade fromJson(ObjectMapper json, String gradeJson) {
		try {
			JsonNode saved = json.readTree(gradeJson);
			Map<UUID, Grade> docs = grades(saved.path("docs"));
			Map<UUID, Grade> knowledge = grades(saved.path("knowledge"));
			Map<UUID, Grade> memories = grades(saved.path("memories"));
			Grade grade = Grade.valueOf(saved.path("grade").asString());
			// 판정 전 문서가 있으면 grade는 그 때문에 기밀이라, 문서들과 floor로 다시 계산한다.
			boolean waiting = docs.containsValue(null) || knowledge.containsValue(null) || memories.containsValue(null);
			return new SeenGrade(waiting ? Grade.valueOf(saved.path("floor").asString(Grade.NORMAL.name())) : grade, docs, knowledge, memories);
		} catch (RuntimeException e) {
			log.error("저장된 등급 역직렬화 실패 — 기밀로 본다", e);
			return UNREADABLE;
		}
	}

	private static Map<UUID, Grade> grades(JsonNode saved) {
		Map<UUID, Grade> grades = new TreeMap<>();
		saved.properties().forEach(doc -> grades.put(UUID.fromString(doc.getKey()),
				doc.getValue().isNull() ? null : Grade.valueOf(doc.getValue().asString())));
		return grades;
	}

	/** 답변을 끝내는 길에서 부르므로 예외를 던지지 않는다. null은 옛 답변이라는 뜻이라, 실패하면 기밀로 적는다. */
	String toJson(ObjectMapper json) {
		try {
			ObjectNode saved = json.createObjectNode().put("grade", effective().name());
			if (waiting() && floor != Grade.NORMAL) saved.put("floor", floor.name());
			write(saved.putObject("docs"), docs);
			if (!knowledge.isEmpty()) write(saved.putObject("knowledge"), knowledge);
			if (!memories.isEmpty()) write(saved.putObject("memories"), memories);
			return json.writeValueAsString(saved);
		} catch (RuntimeException e) {
			log.error("등급 직렬화 실패 — 기밀로 적는다", e);
			return "{\"grade\":\"SECRET\",\"docs\":{}}";
		}
	}

	private static void write(ObjectNode saved, Map<UUID, Grade> grades) {
		grades.forEach((id, grade) -> saved.put(id.toString(), grade == null ? null : grade.name()));
	}

	/** 같은 문서를 등급을 아는 채로도 모르는 채로도 봤으면 모르는 것으로 두고, 알던 등급은 floor로 지킨다. 기밀이면 더 높아질 수 없으니 그대로 둔다. */
	SeenGrade plus(SeenGrade other) {
		Grade floor = Grade.max(this.floor, other.floor);
		Map<UUID, Grade> docs = new TreeMap<>(this.docs);
		floor = merge(docs, other.docs, floor);
		Map<UUID, Grade> knowledge = new TreeMap<>(this.knowledge);
		floor = merge(knowledge, other.knowledge, floor);
		Map<UUID, Grade> memories = new TreeMap<>(this.memories);
		floor = merge(memories, other.memories, floor);
		return new SeenGrade(floor, docs, knowledge, memories);
	}

	/** other를 merged에 더하고, 그러면서 높아진 floor를 돌려준다. */
	private static Grade merge(Map<UUID, Grade> merged, Map<UUID, Grade> other, Grade floor) {
		for (Map.Entry<UUID, Grade> doc : other.entrySet()) {
			UUID id = doc.getKey();
			Grade theirs = doc.getValue();
			if (!merged.containsKey(id)) {
				merged.put(id, theirs);
				continue;
			}
			Grade ours = merged.get(id);
			if (ours != null && theirs != null) {
				merged.put(id, Grade.max(ours, theirs));
			} else {
				Grade known = ours == null ? theirs : ours;
				if (known != null) floor = Grade.max(floor, known);
				merged.put(id, known == Grade.SECRET ? known : null);
			}
		}
		return floor;
	}

	/** 아직 등급을 모르는 방 문서. */
	Set<UUID> unjudged() {
		return unjudged(docs);
	}

	/** 아직 등급을 모르는 서류철. */
	Set<UUID> unjudgedKnowledge() {
		return unjudged(knowledge);
	}

	private static Set<UUID> unjudged(Map<UUID, Grade> grades) {
		return grades.entrySet().stream().filter(doc -> doc.getValue() == null).map(Map.Entry::getKey).collect(Collectors.toSet());
	}

	/** 모르던 방 문서를 지금 등급으로 푼다. 이미 적힌 등급은 바꾸지 않고(등급 변경은 그 뒤의 사용에만 적용한다), 방 문서가 아닌 id는 뺀다. */
	SeenGrade resolved(Map<UUID, DocumentGrades.Row> now) {
		Map<UUID, Grade> resolved = new TreeMap<>(docs);
		for (UUID id : unjudged()) {
			DocumentGrades.Row row = now.get(id);
			if (row == null) resolved.remove(id);
			else resolved.put(id, row.grade().settled());
		}
		return new SeenGrade(floor, resolved, knowledge, memories);
	}

	/** 모르던 서류철을 지금 등급으로 푼다. 서류철은 지워도 행이 남으므로, now에 없으면 아직 정해지지 않은 것이라 모르는 채로 둔다. */
	SeenGrade knowledgeResolved(Map<UUID, Grade> now) {
		Map<UUID, Grade> resolved = new TreeMap<>(knowledge);
		for (UUID id : unjudgedKnowledge()) resolved.put(id, now.get(id));
		return new SeenGrade(floor, docs, resolved, memories);
	}

	/** 확정된 것만 본 최고 등급. */
	Grade known() {
		return Stream.of(docs, knowledge, memories).flatMap(grades -> grades.values().stream()).filter(Objects::nonNull).reduce(floor, Grade::max);
	}

	/** 판정 전 문서가 하나라도 있으면 기밀이다. */
	Grade effective() {
		return waiting() ? Grade.SECRET : known();
	}

	/** 등급을 모르는 문서가 남아 있는가. */
	boolean waiting() {
		return docs.containsValue(null) || knowledge.containsValue(null) || memories.containsValue(null);
	}

	private static UUID uuid(String id) {
		try {
			return id == null ? null : UUID.fromString(id);
		} catch (IllegalArgumentException notDocument) {
			return null;
		}
	}
}
