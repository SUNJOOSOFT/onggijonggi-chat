package com.onggijonggi.api.chat;

import static com.onggijonggi.common.document.Grade.INTERNAL;
import static com.onggijonggi.common.document.Grade.NORMAL;
import static com.onggijonggi.common.document.Grade.SECRET;
import static org.assertj.core.api.Assertions.assertThat;

import com.onggijonggi.api.chat.SeenGrade.SkillRead;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.document.DocumentGrade;
import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.document.KnowledgeGrade;
import java.util.HashMap;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : SeenGradeTest.java
 * Description : 답변이 물려받는 등급(#544)의 저장 모양과 합치기·풀기 규칙.
 */
class SeenGradeTest {

	private static final UUID A = UUID.fromString("00000000-0000-4000-8000-00000000000a");
	private static final UUID B = UUID.fromString("00000000-0000-4000-8000-00000000000b");

	private final ObjectMapper json = new ObjectMapper();

	@Test
	void theStoredShapeKeepsEveryDocumentAndIsSecretWhileOneIsUnjudged() {
		assertThat(SeenGrade.NONE.toJson(json)).isEqualTo("{\"grade\":\"NORMAL\",\"docs\":{}}");
		assertThat(seen(NORMAL, A, NORMAL, B, INTERNAL).toJson(json))
				.isEqualTo("{\"grade\":\"INTERNAL\",\"docs\":{\"" + A + "\":\"NORMAL\",\"" + B + "\":\"INTERNAL\"}}");
		SeenGrade unjudged = seen(NORMAL, A, NORMAL, B, null);
		assertThat(unjudged.toJson(json)).isEqualTo("{\"grade\":\"SECRET\",\"docs\":{\"" + A + "\":\"NORMAL\",\"" + B + "\":null}}");
		assertThat(SeenGrade.fromJson(json, unjudged.toJson(json))).isEqualTo(unjudged);
	}

	/** 판정 전이라 기밀로 적혔던 답변은 판정이 끝나면 그 등급이 된다. */
	@Test
	void anUnjudgedDocumentIsResolvedLaterButARecordedGradeStays() {
		SeenGrade saved = SeenGrade.fromJson(json, seen(NORMAL, A, INTERNAL, B, null).toJson(json));

		SeenGrade resolved = saved.resolved(Map.of(A, row(NORMAL), B, row(NORMAL)));

		assertThat(resolved).isEqualTo(seen(NORMAL, A, INTERNAL, B, NORMAL));
		assertThat(resolved.effective()).isEqualTo(INTERNAL);
		assertThat(saved.resolved(Map.of(B, row(null))).effective()).as("아직 판정 전").isEqualTo(SECRET);
		assertThat(saved.resolved(Map.of()).docs()).as("방 문서가 아닌 id").containsOnlyKeys(A);
	}

	@Test
	void combiningNeverLowersWhatWasKnown() {
		assertThat(seen(NORMAL, A, NORMAL).plus(seen(NORMAL, A, INTERNAL, B, NORMAL))).isEqualTo(seen(NORMAL, A, INTERNAL, B, NORMAL));
		for (SeenGrade both : List.of(seen(NORMAL, A, INTERNAL).plus(SeenGrade.unjudged(List.of(A))),
				SeenGrade.unjudged(List.of(A)).plus(seen(NORMAL, A, INTERNAL)))) {
			assertThat(both.effective()).isEqualTo(SECRET);
			assertThat(both.resolved(Map.of(A, row(NORMAL))).effective()).isEqualTo(INTERNAL);
		}
		assertThat(seen(NORMAL, A, SECRET).plus(SeenGrade.unjudged(List.of(A)))).as("더 높아질 수 없다").isEqualTo(seen(SECRET, A, SECRET));
	}

	/** 판정 전 문서가 섞여 grade가 기밀로 적혀도, 앞 답변에서 이어받은 등급은 저장하고 다시 읽은 뒤에도 남는다. */
	@Test
	void theFloorSurvivesSavingWhileADocumentIsUnjudged() {
		for (Grade floor : List.of(INTERNAL, SECRET)) {
			SeenGrade saved = SeenGrade.fromJson(json, seen(floor, A, null).toJson(json));
			assertThat(saved).isEqualTo(seen(floor, A, null));
			assertThat(saved.resolved(Map.of(A, row(NORMAL))).effective()).isEqualTo(floor);
		}
		SeenGrade rebuilt = SeenGrade.fromJson(json, seen(NORMAL, A, INTERNAL).plus(SeenGrade.unjudged(List.of(A))).toJson(json));
		assertThat(rebuilt.resolved(Map.of(A, row(NORMAL))).effective()).as("앞 답변에서 대외비로 알던 문서가 다시 판정 중일 때").isEqualTo(INTERNAL);

		SeenGrade withKnowledge = seen(INTERNAL, A, NORMAL).plus(SeenGrade.knowledge(Collections.singletonMap(B, null)));
		assertThat(SeenGrade.fromJson(json, withKnowledge.toJson(json))).as("서류철만 판정 전이어도 남는다").isEqualTo(withKnowledge);
	}

	/** 답변에 넣은 기억(이슈 #541)도 서류철처럼 판정 전으로 따로 남고, 다음 답변이 물려받는다. */
	@Test
	void memoriesAreKeptApartAndStayUnjudged() {
		SeenGrade seen = seen(INTERNAL, A, INTERNAL).plus(SeenGrade.memories(Collections.singletonMap(B, null)));

		assertThat(seen.toJson(json)).isEqualTo("{\"grade\":\"SECRET\",\"floor\":\"INTERNAL\",\"docs\":{\"" + A + "\":\"INTERNAL\"},\"memories\":{\"" + B + "\":null}}");
		assertThat(SeenGrade.fromJson(json, seen.toJson(json))).isEqualTo(seen);
		assertThat(seen.effective()).isEqualTo(SECRET);
		assertThat(seen.known()).isEqualTo(INTERNAL);
		assertThat(seen.unjudged()).as("방 문서로 찾지 않는다").isEmpty();
		assertThat(seen(NORMAL, A, null).plus(seen).resolved(Map.of()).knowledgeResolved(Map.of()).memories()).containsOnlyKeys(B);
	}

	/** 저장할 때 등급이 정해진 기억(#545)은 그 등급으로 이어받고, 모르던 것만 지금 값으로 푼다. */
	@Test
	void theGradeOfAMemoryIsInheritedAndOnlyUnknownOnesAreResolved() {
		SeenGrade seen = SeenGrade.fromJson(json, SeenGrade.memories(Map.of(A, INTERNAL)).toJson(json));
		assertThat(seen.effective()).isEqualTo(INTERNAL);
		assertThat(seen.waiting()).isFalse();

		SeenGrade old = seen.plus(SeenGrade.memories(Collections.singletonMap(B, null)));
		assertThat(old.unjudgedMemories()).containsExactly(B);
		assertThat(old.effective()).isEqualTo(SECRET);
		assertThat(old.memoriesResolved(Map.of(A, SECRET, B, NORMAL)).memories()).containsExactlyInAnyOrderEntriesOf(Map.of(A, INTERNAL, B, NORMAL));
		assertThat(old.memoriesResolved(Map.of())).isEqualTo(old);
	}

	/** 서류철(이슈 #537)은 방 문서와 칸이 다르다. 방 문서 목록으로 푸는 때에 빠지지 않는다. 등급이 생기기 전(#545)에 남긴 null은 판정 전이다. */
	@Test
	void knowledgeIsKeptApartFromRoomDocumentsAndStaysUnjudged() {
		SeenGrade seen = seen(NORMAL, A, INTERNAL).plus(SeenGrade.knowledge(Collections.singletonMap(B, null)));

		assertThat(seen.toJson(json)).isEqualTo("{\"grade\":\"SECRET\",\"docs\":{\"" + A + "\":\"INTERNAL\"},\"knowledge\":{\"" + B + "\":null}}");
		SeenGrade read = SeenGrade.fromJson(json, seen.toJson(json));
		assertThat(read).isEqualTo(seen);
		assertThat(read.floor()).as("판정 전이라 기밀로 적힌 것이지 지켜야 할 등급이 아니다").isEqualTo(NORMAL);
		assertThat(seen.unjudged()).as("방 문서에서 찾을 id").isEmpty();
		assertThat(seen.resolved(Map.of())).isEqualTo(seen);
		assertThat(seen.known()).isEqualTo(INTERNAL);
		assertThat(seen.effective()).isEqualTo(SECRET);
		assertThat(SeenGrade.NONE.plus(seen).plus(SeenGrade.knowledge(Map.of(A, NORMAL))).knowledge()).containsOnlyKeys(A, B);
	}

	/** 서류철의 등급(#545)은 이어받는다. 모르던 것만 지금 등급으로 풀고, 아직 정해지지 않았으면 기밀인 채로 둔다. */
	@Test
	void theGradeOfKnowledgeIsInheritedAndOnlyUnknownOnesAreResolved() {
		SeenGrade seen = SeenGrade.fromJson(json, SeenGrade.knowledge(Map.of(A, INTERNAL)).toJson(json));
		assertThat(seen.effective()).isEqualTo(INTERNAL);
		assertThat(SeenGrade.NONE.plus(seen).effective()).isEqualTo(INTERNAL);
		assertThat(seen.waiting()).isFalse();

		SeenGrade old = seen.plus(SeenGrade.knowledge(Collections.singletonMap(B, null)));
		assertThat(old.unjudgedKnowledge()).containsExactly(B);
		assertThat(old.effective()).isEqualTo(SECRET);
		SeenGrade resolved = old.knowledgeResolved(Map.of(A, SECRET, B, NORMAL));
		assertThat(resolved.knowledge()).containsExactlyInAnyOrderEntriesOf(Map.of(A, INTERNAL, B, NORMAL));
		assertThat(resolved.effective()).isEqualTo(INTERNAL);
		assertThat(old.knowledgeResolved(Map.of())).isEqualTo(old);
	}

	/** 불러온 조직 스킬(이슈 #540)의 등급도 이어받는다. 방 문서와 서류철을 푸는 때에 빠지지 않고, 판정 전이면 나중에 푼다. */
	@Test
	void theGradeOfALoadedSkillIsInheritedAndResolvedLater() {
		SeenGrade seen = seen(NORMAL, A, null).plus(SeenGrade.knowledge(Collections.singletonMap(B, null))).plus(SeenGrade.skill(A, 1, skill(null, INTERNAL)));
		assertThat(seen.toJson(json)).isEqualTo("{\"grade\":\"SECRET\",\"floor\":\"INTERNAL\",\"docs\":{\"" + A + "\":null},\"knowledge\":{\"" + B
				+ "\":null},\"skills\":{\"" + A + ":1\":null}}");
		SeenGrade read = SeenGrade.fromJson(json, seen.toJson(json));
		assertThat(read).isEqualTo(seen);

		SeenGrade resolved = read.resolved(Map.of(A, row(NORMAL))).knowledgeResolved(Map.of(B, NORMAL));
		SkillRead first = new SkillRead(A, 1, true);
		assertThat(resolved.unjudgedSkills()).containsExactly(first);
		assertThat(resolved.effective()).isEqualTo(SECRET);
		assertThat(resolved.skillsResolved(Map.of())).isEqualTo(resolved);
		assertThat(resolved.skillsResolved(Map.of(new SkillRead(A, 2, true), NORMAL)).effective()).as("다른 버전의 등급").isEqualTo(SECRET);
		assertThat(resolved.skillsResolved(Map.of(first, NORMAL)).effective()).as("읽을 때 고른 등급보다 낮아지지 않는다").isEqualTo(INTERNAL);
		assertThat(resolved.skillsResolved(Map.of(first, SECRET)).effective()).isEqualTo(SECRET);

		SeenGrade known = SeenGrade.fromJson(json, SeenGrade.skill(A, 1, skill(INTERNAL, NORMAL)).toJson(json));
		assertThat(SeenGrade.NONE.plus(known).effective()).isEqualTo(INTERNAL);
		assertThat(known.skillsResolved(Map.of(first, SECRET)).effective()).as("이미 적힌 등급은 바꾸지 않는다").isEqualTo(INTERNAL);
		SeenGrade both = known.plus(SeenGrade.skill(A, 2, skill(null, NORMAL)));
		assertThat(both.skills()).as("버전마다 따로 남는다").hasSize(2);
		assertThat(both.skillsResolved(Map.of(new SkillRead(A, 2, true), NORMAL)).effective()).isEqualTo(INTERNAL);
	}

	/** 고르기 전에 읽은 것은 "일반을 골랐다"와 갈라 남긴다. */
	@Test
	void aSkillReadBeforeItsGradeWasPickedIsMarked() {
		SeenGrade seen = SeenGrade.skill(A, 3, skill(NORMAL, null));
		assertThat(seen.toJson(json)).isEqualTo("{\"grade\":\"SECRET\",\"docs\":{},\"skills\":{\"" + A + ":3:unpicked\":null}}");
		assertThat(SeenGrade.fromJson(json, seen.toJson(json)).unjudgedSkills()).containsExactly(new SkillRead(A, 3, false));
	}

	/** 스킬의 등급을 풀어도 함께 쓴 기억은 남아, 기억의 등급을 모르는 동안 기밀로 둔다. */
	@Test
	void resolvingASkillKeepsTheMemoriesOfTheAnswer() {
		SeenGrade seen = SeenGrade.memories(Collections.singletonMap(B, null)).plus(SeenGrade.skill(A, 1, skill(null, NORMAL)));
		SeenGrade resolved = SeenGrade.fromJson(json, seen.toJson(json)).skillsResolved(Map.of(new SeenGrade.SkillRead(A, 1, true), NORMAL));

		assertThat(resolved.unjudgedSkills()).isEmpty();
		assertThat(resolved.memories()).containsOnlyKeys(B);
		assertThat(resolved.waiting()).isTrue();
		assertThat(resolved.effective()).isEqualTo(SECRET);
	}

	private static KnowledgeGrade skill(Grade judged, Grade picked) {
		return new KnowledgeGrade(judged, picked, null, true, false);
	}

	@Test
	void aBrokenValueIsSecretAndStaysSecretWhenInherited() {
		for (String broken : List.of("{}", "[]", "{\"grade\":\"TOP\",\"docs\":{}}", "{\"grade\":\"NORMAL\",\"docs\":{\"x\":null}}",
				"{\"grade\":\"NORMAL\",\"docs\":{},\"skills\":{\"" + A + "\":\"NORMAL\"}}",
				"{\"grade\":\"NORMAL\",\"docs\":{},\"skills\":{\"" + A + ":1:x\":\"NORMAL\"}}")) {
			SeenGrade read = SeenGrade.fromJson(json, broken);
			assertThat(read.effective()).as(broken).isEqualTo(SECRET);
			assertThat(SeenGrade.fromJson(json, read.toJson(json)).effective()).isEqualTo(SECRET);
		}
	}

	/** 이력은 멈춘 답변에 저장한 등급이 기밀인지만 준다. 저장한 등급을 다시 풀지 않고, 읽을 수 없으면 기밀이다. 등급을 남기기 전의 답변과 끝까지 답한 답변에는 없다. */
	@Test
	void theHistorySaysOnlyWhetherAStoppedAnswerIsSecret() {
		assertThat(stoppedSecret(seen(NORMAL, A, SECRET).toJson(json))).isTrue();
		assertThat(stoppedSecret(seen(NORMAL, A, INTERNAL, B, null).toJson(json))).as("판정 전").isTrue();
		assertThat(stoppedSecret(seen(SECRET, A, NORMAL).toJson(json))).as("앞 답변에서 이어받음").isTrue();
		assertThat(stoppedSecret("{\"grade\":\"later\"}")).as("깨진 값").isTrue();
		assertThat(stoppedSecret(seen(NORMAL, A, INTERNAL).toJson(json))).isFalse();
		assertThat(stoppedSecret(SeenGrade.NONE.toJson(json))).isFalse();
		assertThat(stoppedSecret(null)).as("등급을 남기기 전의 답변").isFalse();

		Msg finished = Msg.pendingAgent(UUID.randomUUID(), UUID.randomUUID(), 1);
		finished.complete("답", null, null, seen(NORMAL, A, SECRET).toJson(json));
		assertThat(item(finished).stoppedSecret()).as("끝까지 답함").isFalse();
	}

	private boolean stoppedSecret(String gradeJson) {
		Msg stopped = Msg.pendingAgent(UUID.randomUUID(), UUID.randomUUID(), 1);
		stopped.cancel("쓰던 답", null, gradeJson);
		assertThat(json.writeValueAsString(item(stopped))).doesNotContain(A.toString()).doesNotContain("docs");
		return item(stopped).stoppedSecret();
	}

	private MsgItem item(Msg msg) {
		return MsgItem.from(msg, null, null, List.of(), List.of(), null, null, false, null, List.of(), null, List.of(), null, json);
	}

	private static SeenGrade seen(Grade floor, Object... documentsAndGrades) {
		Map<UUID, Grade> docs = new HashMap<>();
		for (int i = 0; i < documentsAndGrades.length; i += 2) docs.put((UUID) documentsAndGrades[i], (Grade) documentsAndGrades[i + 1]);
		return new SeenGrade(floor, docs);
	}

	private static DocumentGrades.Row row(Grade grade) {
		return new DocumentGrades.Row(new DocumentGrade(grade, null, null), null, null, null);
	}
}
