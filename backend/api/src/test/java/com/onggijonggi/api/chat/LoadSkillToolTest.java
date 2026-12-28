package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : LoadSkillToolTest.java
 * Description : 스킬 불러오기 도구(이슈 #539)가 모델에 돌려주는 글과 턴에 남기는 기록을 검증한다.
 */
class LoadSkillToolTest {

	private final SkillDefinition minutes = skill("meeting-minutes", "회의록 작성");
	private final SkillDefinition budget = skill("budget-check", "예산 검토");
	private final LoadSkillTool tool = new LoadSkillTool(List.of(budget, minutes), new ObjectMapper());

	@Test
	void theDescriptionListsTheUsableSkills() {
		assertThat(tool.getToolDefinition().name()).isEqualTo("loadSkill");
		assertThat(tool.getToolDefinition().description()).contains("답을 쓰기 전에 먼저")
				.endsWith("쓸 수 있는 스킬:\n- budget-check: budget-check의 설명\n- meeting-minutes: meeting-minutes의 설명");
		assertThat(new ObjectMapper().readTree(tool.getToolDefinition().inputSchema()).at("/required/0").asString()).isEqualTo("name");
	}

	@Test
	void onlyTheFirstThirtySkillsAreDescribed() {
		List<SkillDefinition> many = IntStream.rangeClosed(1, 31).mapToObj(i -> skill("s" + i, "이름")).toList();

		assertThat(new LoadSkillTool(many, new ObjectMapper()).getToolDefinition().description())
				.contains("\n- s30: s30의 설명\n").endsWith("\n- s31");
	}

	@Test
	void returnsTheBodyAfterTheProductRulesFirstNotice() {
		assertThat(tool.call("{\"name\":\" meeting-minutes \"}")).isEqualTo(
				"다음은 업무 절차 안내다. 제품 규칙(근거, 출처, 웹, 발언자 형식)과 부딪히면 제품 규칙을 따른다.\n\nmeeting-minutes의 본문");
		assertThat(tool.loaded()).containsExactly(Map.entry("meeting-minutes", "v-meeting-minutes"));
	}

	@Test
	void theSecondCallOnlySaysItIsAlreadyLoaded() {
		tool.call("{\"name\":\"meeting-minutes\"}");

		assertThat(tool.call("{\"name\":\"meeting-minutes\"}")).contains("이미 불러왔다").doesNotContain("본문");
		tool.call("{\"name\":\"budget-check\"}");
		assertThat(tool.loaded().keySet()).as("부른 순서").containsExactly("meeting-minutes", "budget-check");
	}

	/** 다른 전문가의 스킬도 여기서는 없는 이름이다. 모델이 쓴 글은 결과에도 되풀이하지 않는다. */
	@ParameterizedTest
	@ValueSource(strings = { "{\"name\":\"law-only\"}", "{\"name\":\"\"}", "{\"name\":7}", "{\"name\":null}", "{}", "null", "[]", "", "{깨진" })
	void anUnknownNameGetsTheUsableNames(String input) {
		assertThat(tool.call(input)).contains("budget-check, meeting-minutes").doesNotContain("law-only").doesNotContain("본문");
		assertThat(tool.loaded()).isEmpty();
		assertThat(tool.labelOf(input)).isNull();
	}

	@Test
	void theLabelStaysTheSameBeforeAndAfterTheCall() {
		String input = "{\"name\":\"meeting-minutes\"}";
		assertThat(tool.labelOf(input)).isEqualTo("회의록 작성");
		tool.call(input);
		assertThat(tool.labelOf(input)).isEqualTo("회의록 작성");
	}

	/** 같은 스킬을 겹쳐 불러도 본문은 한 번만 나가고 기록도 하나다. */
	@Test
	void overlappingCallsLoadASkillOnce() throws Exception {
		int threads = 8;
		ExecutorService executor = Executors.newFixedThreadPool(threads);
		try {
			for (int round = 0; round < 50; round++) {
				LoadSkillTool shared = new LoadSkillTool(List.of(minutes), new ObjectMapper());
				CyclicBarrier together = new CyclicBarrier(threads);
				Callable<String> call = () -> {
					together.await();
					return shared.call("{\"name\":\"meeting-minutes\"}");
				};
				int bodies = 0;
				for (Future<String> result : executor.invokeAll(Collections.nCopies(threads, call))) {
					if (result.get().contains("본문")) bodies++;
				}
				assertThat(bodies).isEqualTo(1);
				assertThat(shared.loaded()).hasSize(1);
			}
		} finally {
			executor.shutdownNow();
		}
	}

	/** 조직 스킬(이슈 #540)은 부를 때 본문을 읽는다. 읽지 못하면 그렇다고만 돌려주고 추적에 남기지 않아, 다시 부르면 받을 수 있다. */
	@Test
	void aBodyThatCannotBeReadIsNotRecordedAndCanBeAskedAgain() {
		AtomicBoolean broken = new AtomicBoolean(true);
		LoadSkillTool organization = new LoadSkillTool(List.of(new SkillDefinition("purchase", "품의", "설명", true, Set.of(), () -> {
			if (broken.get()) throw new IllegalStateException("db down");
			return "품의 절차";
		}, "id:2")), new ObjectMapper());

		assertThat(organization.call("{\"name\":\"purchase\"}")).contains("지금은 이 스킬을 불러올 수 없다").doesNotContain("db down");
		assertThat(organization.loaded()).isEmpty();

		broken.set(false);
		assertThat(organization.call("{\"name\":\"purchase\"}")).startsWith(LoadSkillTool.PRODUCT_RULES_FIRST).endsWith("\n\n품의 절차");
		assertThat(organization.loaded()).containsExactly(Map.entry("purchase", "id:2"));
	}

	static SkillDefinition skill(String name, String label) {
		return new SkillDefinition(name, label, name + "의 설명", true, Set.of(), name + "의 본문", "v-" + name);
	}
}
