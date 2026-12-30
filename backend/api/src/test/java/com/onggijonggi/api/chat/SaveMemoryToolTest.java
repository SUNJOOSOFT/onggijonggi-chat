package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.common.document.Grade;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Class Name : SaveMemoryToolTest.java
 * Description : 기억 저장 도구(#541)가 한 턴에서 지키는 것 — 3개까지, 같은 문장은 한 번, 사용자가 답하기 전에는 대체하지 않음, 끝난 턴에는
 *               저장하지 않음 — 과 모델에 돌려주는 말을 확인한다.
 */
class SaveMemoryToolTest {

	private final ThreadMemoryService memories = mock(ThreadMemoryService.class);
	private final UUID answer = UUID.randomUUID();
	private final UUID origin = UUID.randomUUID();
	private final AtomicBoolean ended = new AtomicBoolean();
	private final List<ThreadMemoryService.Similar> readByModel = new ArrayList<>();
	private SeenGrade seen = SeenGrade.NONE;
	private SaveMemoryTool tool;

	@BeforeEach
	void setUp() {
		tool = tool();
		when(memories.save(any())).thenAnswer(call -> saved(call.getArgument(0), "CONFIRMED", true));
	}

	private SaveMemoryTool tool() {
		return new SaveMemoryTool(memories, UUID.randomUUID(), new CurrentActor(UUID.randomUUID(), "kc-1", "황정민"), origin, answer, Agent.FIN, ended::get,
				text -> text == null ? null : text.replace("[[12]]", ""), readByModel::addAll, () -> seen);
	}

	private static ThreadMemoryService.Outcome saved(ThreadMemoryService.Save command, String status, boolean checked) {
		return new ThreadMemoryService.Outcome(new MemoryView(UUID.randomUUID(), List.of(command.mark()), "재무팀", command.fact(), status, false, true, false), List.of(), checked);
	}

	@Test
	void theRequestCarriesTheMessageTheAnswerAndTheArguments() {
		assertThat(tool.saveMemory(" 기준은  500만 원이다 ", true, "2026-07-01", null, null, null)).isEqualTo("저장했습니다: 기준은 500만 원이다" + SaveMemoryTool.AFTER_ANSWER);

		ThreadMemoryService.Save command = commands().get(0);
		assertThat(command.originMsg()).isEqualTo(origin);
		assertThat(command.answerMsg()).isEqualTo(answer);
		assertThat(command.called()).isEqualTo(Agent.FIN);
		assertThat(command.mark()).isEqualTo("common");
		assertThat(command.validFrom()).isEqualTo(LocalDate.of(2026, 7, 1));
		assertThat(command.replaces()).isNull();
		assertThat(tool.saved()).singleElement().satisfies(memory -> assertThat(memory.fact()).isEqualTo("기준은 500만 원이다"));
	}

	@Test
	void atMostThreeAreSavedInOneTurn() {
		for (String fact : List.of("하나", "둘", "셋")) assertThat(save(fact)).startsWith("저장했습니다");
		assertThat(save("넷")).startsWith("저장하지 못했습니다").contains("3개까지만");
		assertThat(tool.saved()).hasSize(3);
		verify(memories, times(3)).save(any());
	}

	/** 도구가 겹쳐 불려도 같은 문장은 한 번만 저장한다. 다른 문장은 요청 키가 다르고, 같은 답변의 같은 차례는 늘 같은 키다. */
	@Test
	void theSameSentenceIsSavedOncePerTurnEvenWhenCallsOverlap() throws Exception {
		var threads = Executors.newFixedThreadPool(4);
		try {
			List<Callable<String>> calls = new ArrayList<>();
			for (int i = 0; i < 4; i++) calls.add(() -> save(" 하나 "));
			for (var result : threads.invokeAll(calls)) assertThat(result.get()).isEqualTo("저장했습니다: 하나" + SaveMemoryTool.AFTER_ANSWER);
		} finally {
			threads.shutdownNow();
		}
		save("둘");
		assertThat(commands()).extracting(ThreadMemoryService.Save::fact).containsExactly("하나", "둘");
		UUID first = commands().get(0).key();
		assertThat(commands().get(1).key()).isNotEqualTo(first);

		tool = tool();
		save("하나");
		assertThat(commands().get(2).key()).as("같은 답변의 첫 문장").isEqualTo(first);
	}

	@Test
	void aSimilarMemoryIsShownAndTheUserMustAnswerBeforeReplacing() {
		UUID old = UUID.randomUUID();
		doReturn(new ThreadMemoryService.Outcome(null,
				List.of(new ThreadMemoryService.Similar(old, "기준은 300만 원이다", LocalDate.of(2026, 7, 2), null, false, Grade.NORMAL, List.of("fin"), false),
						new ThreadMemoryService.Similar(UUID.randomUUID(), "기준은 400만 원이다", LocalDate.of(2026, 7, 3), null, true, Grade.NORMAL, List.of("fin"), false)), true)).when(memories).save(any());

		assertThat(save("기준은 500만 원이다")).startsWith("비슷한 기억이 있습니다. 저장하지 않았습니다.")
				.contains("- 기준은 300만 원이다 (2026-07-02 저장)", "2026-07-03 저장, 관리자 승인을 기다리는 중", "대체할지 따로 남길지 사용자에게 묻습니다")
				.as("모델이 답에 옮겨 적으므로 id를 주지 않는다").doesNotContain(old.toString());
		assertThat(tool.saved()).isEmpty();
		assertThat(tool.saveMemory("기준은 500만 원이다", null, null, old.toString(), null, null)).contains("사용자가 아직 답하지 않았습니다");
		assertThat(tool.saveMemory("기준은 오백만 원이다", null, null, null, true, null)).contains("사용자가 아직 답하지 않았습니다");
		verify(memories, times(1)).save(any());

		tool = tool();
		tool.saveMemory("기준은 500만 원이다", null, null, "기준은 300만 원이다", null, null);
		assertThat(commands().get(1).replaces()).as("다음 메시지에서는 대체한다").isEqualTo("기준은 300만 원이다");
	}

	/** 앞 답변에서 이미 물었으면 사용자가 답한 뒤다. 모델이 id를 몰라 한 번 더 불러 받아 와도, 같은 턴에서 대체할 수 있다. */
	@Test
	void aMemoryAskedAboutInTheLastAnswerCanBeReplacedInThisTurn() {
		var old = new ThreadMemoryService.Similar(UUID.randomUUID(), "기준은 300만 원이다", LocalDate.of(2026, 7, 2), null, false, Grade.NORMAL, List.of("fin"), false);
		var other = new ThreadMemoryService.Similar(UUID.randomUUID(), "출장비는 월말에 낸다", LocalDate.of(2026, 7, 2), null, false, Grade.NORMAL, List.of("fin"), false);
		doReturn(Map.of(old.id(), old.fact())).when(memories).takeAsked(any());
		doReturn(new ThreadMemoryService.Outcome(null, List.of(old), true)).doReturn(new ThreadMemoryService.Outcome(null, List.of(other), true))
				.doAnswer(call -> saved(call.getArgument(0), "CONFIRMED", true)).when(memories).save(any());

		assertThat(save("기준은 500만 원이다")).contains("앞 답변에서 이미 물은 기억입니다", old.id().toString());
		assertThat(save("출장비는 월초에 낸다")).contains("대체할지 따로 남길지 사용자에게 묻습니다");
		assertThat(tool.saveMemory("출장비는 월초에 낸다", null, null, other.fact(), null, null)).as("이번에 처음 물은 것").contains("아직 답하지 않았습니다");
		assertThat(tool.saveMemory("기준은 500만 원이다", null, null, "기준은  300만 원이다", null, null)).startsWith("저장했습니다");
		verify(memories).ask(any(), eq(Map.of(old.id(), old.fact(), other.id(), other.fact())));
	}

	/** 모델은 답변에 쓰는 기억을 이미 보고 있어, 묻지 않고 대체나 따로 남기기를 고를 수 있다. 무엇을 물었는지 넘겨 서버가 먼저 묻게 한다. */
	@Test
	void replacingOrKeepingBothNeedsAQuestionTheUserHasSeen() {
		UUID old = UUID.randomUUID();
		tool.saveMemory("기준은 500만 원이다", null, null, old.toString(), true, "FACT");
		assertThat(commands().get(0).asked().test(old)).isFalse();
		assertThat(commands().get(0).keepBoth()).isFalse();

		doReturn(Map.of(old, "기준은 300만 원이다")).when(memories).takeAsked(any());
		tool = tool();
		tool.saveMemory("기준은 500만 원이다", null, null, null, true, "FACT");
		assertThat(commands().get(1).asked().test(old)).isTrue();
		assertThat(commands().get(1).keepBoth()).isTrue();
	}

	private static ThreadMemoryService.Similar similar(String fact, boolean hidden, String... agents) {
		return new ThreadMemoryService.Similar(UUID.randomUUID(), fact, LocalDate.of(2026, 7, 2), null, false, Grade.NORMAL, List.of(agents), hidden);
	}

	private void found(ThreadMemoryService.Similar... similar) {
		doReturn(new ThreadMemoryService.Outcome(null, List.of(similar), true)).when(memories).save(any());
	}

	/** 다른 전문가의 기억이 걸리면 모델에는 누구의 것인지만 가고, 문장과 고를 것은 화면으로만 간다. 함께 걸린 보이는 기억도 화면에서 고른다. */
	@Test
	void aHiddenSimilarMemoryIsNamedWithoutItsSentenceOrId() {
		var law = similar("기준은 300만 원이다", true, "sol", "law");
		var common = similar("기준은 부서마다 다르다", false, "common");
		found(law, common);

		String told = tool.saveMemory("기준은 500만 원이다", null, "2026-07-01", null, null, null);

		assertThat(told).startsWith("저장하지 못했습니다. SOL · LAW에게 비슷한 기억이 있습니다.").contains("\"SOL · LAW에게 비슷한 기억이 있어요. 아래에서 어떻게 할지 골라 주세요.\"")
				.endsWith(SaveMemoryTool.AFTER_ANSWER).doesNotContain("300만", "부서마다", law.id().toString(), common.id().toString());
		assertThat(readByModel).as("모델이 읽지 않은 문장은 근거와 등급에 세지 않는다").isEmpty();
		assertThat(tool.saved()).isEmpty();
		assertThat(tool.choices()).containsExactly(new MemoryChoice(1, "기준은 500만 원이다", List.of("fin"), LocalDate.of(2026, 7, 1), List.of(law.id(), common.id())));
		assertThat(tool.choiceViews()).containsExactly(new MemoryChoiceView(1, "기준은 500만 원이다", List.of("fin"), LocalDate.of(2026, 7, 1), List.of(
				new MemoryChoiceView.Memory(law.id(), law.fact(), law.agents(), law.savedOn(), null, List.of("sol", "fin", "law")),
				new MemoryChoiceView.Memory(common.id(), common.fact(), common.agents(), common.savedOn(), null, List.of("common"))), false, true));
	}

	/** 다음 메시지에서 말로 따로 남기라고 해도 된다. 같은 턴에서는 사용자가 아직 답하지 않았다. */
	@Test
	void sayingKeepBothAfterAHiddenMemorySavesSeparately() {
		var law = similar("기준은 300만 원이다", true, "law");
		found(law);
		save("기준은 500만 원이다");
		assertThat(tool.saveMemory("기준은 500만 원이다", null, null, null, true, null)).contains("사용자가 아직 답하지 않았습니다");
		ArgumentCaptor<Map<UUID, String>> asked = ArgumentCaptor.captor();
		verify(memories).ask(any(), asked.capture());

		doReturn(asked.getValue()).when(memories).takeAsked(any());
		doAnswer(call -> saved(call.getArgument(0), "CONFIRMED", true)).when(memories).save(any());
		tool = tool();
		assertThat(tool.saveMemory("기준은 500만 원이다", null, null, null, true, null)).startsWith("저장했습니다");
		assertThat(commands().get(1).keepBoth()).isTrue();
		assertThat(tool.choices()).isEmpty();
	}

	/** 화면에만 보인 기억은 답변에 적히지 않았다. 함께 걸린 보이는 기억까지 물은 것으로 치면, 말로 바꿔 달라고 했을 때 듣지 못한 기억이 바뀐다. */
	@Test
	void replacingByWordAfterACardNeverTakesAMemoryTheAnswerDidNotName() {
		var law = similar("기준은 300만 원이다", true, "law");
		var common = similar("기준은 부서마다 다르다", false, "common");
		found(law, common);
		save("기준은 500만 원이다");
		verify(memories).ask(any(), eq(Map.of(law.id(), law.fact())));
	}

	/** 문장마다 하나씩, 세 개까지만 고르게 한다. 뒤늦게 저장된 문장은 고를 것이 없다. */
	@Test
	void choicesAreLimitedAndEndWhenTheSentenceIsSaved() {
		found(similar("옛 기준", true, "law"));
		for (String fact : List.of("하나", "둘", "하나", "셋")) assertThat(save(fact)).contains("골라 주세요");
		assertThat(save("넷")).contains("3개까지만");
		assertThat(tool.choices()).extracting(MemoryChoice::fact).containsExactlyInAnyOrder("하나", "둘", "셋");

		doAnswer(call -> saved(call.getArgument(0), "CONFIRMED", true)).when(memories).save(any());
		save("둘");
		assertThat(tool.choices()).extracting(MemoryChoice::fact).containsExactlyInAnyOrder("하나", "셋");
		assertThat(tool.choiceViews()).extracting(MemoryChoiceView::fact).containsExactlyInAnyOrder("하나", "셋");
	}

	@Test
	void aRequestAlreadyWaitingForApprovalIsNotOfferedForReplacement() {
		doReturn(new ThreadMemoryService.Outcome(null,
				List.of(new ThreadMemoryService.Similar(UUID.randomUUID(), "하나", LocalDate.of(2026, 7, 2), null, true, Grade.NORMAL, List.of("fin"), false)), true)).when(memories).save(any());
		assertThat(save("하나")).isEqualTo("저장하지 못했습니다. 비슷한 기억이 이미 관리자의 승인을 기다리고 있습니다: 하나" + SaveMemoryTool.AFTER_ANSWER);
	}

	/** 대화를 읽은 턴에서는 모델이 문장 끝에 메시지 번호를 붙인다. 다른 방에서는 뜻이 없는 표시다. */
	@Test
	void messageNumberMarksAreNotStored() {
		assertThat(tool.saveMemory("기준은 500만 원이다 [[12]]", null, null, "기준은 300만 원이다 [[12]]", null, null)).startsWith("저장했습니다: 기준은 500만 원이다\n");
		assertThat(commands().get(0).replaces().strip()).isEqualTo("기준은 300만 원이다");
	}

	@Test
	void theModelIsToldWhatReallyHappened() {
		doAnswer(call -> saved(call.getArgument(0), "CANDIDATE", false)).when(memories).save(any());
		assertThat(save("하나")).startsWith("승인 요청을 남겼습니다").contains("비슷한 기억이 이미 있는지는 확인하지 못했습니다");

		doThrow(new ThreadMemoryService.Refused("이 방은 회사 공용입니다.")).when(memories).save(any());
		assertThat(save("둘")).isEqualTo("저장하지 못했습니다. 이 방은 회사 공용입니다.");
		doThrow(new IllegalStateException("비밀 문장")).when(memories).save(any());
		assertThat(save("셋")).startsWith("저장하지 못했습니다").contains("저장했다고 말하지 말고").doesNotContain("비밀");
		assertThat(tool.saved()).hasSize(1);
	}

	@Test
	void badArgumentsAndFinishedTurnsNeverReachTheService() {
		for (String date : List.of("내년", "2026-13-01", "+99999-01-01"))
			assertThat(tool.saveMemory("하나", null, date, null, null, null)).contains("날짜로 넣어야 합니다");
		assertThat(save(" ")).contains("비어 있습니다");
		ended.set(true);
		assertThat(save("하나")).contains("답변이 이미 끝났습니다");
		verify(memories, never()).save(any());
	}

	/** 물려받는 등급은 저장을 부른 순간의 것이다(#545). 저장한 뒤에 본 것은 앞서 저장한 기억에 세지 않는다. */
	@Test
	void eachMemoryCarriesWhatTheAnswerHadSeenWhenItWasSaved() {
		save("하나");
		SeenGrade secret = SeenGrade.knowledge(Map.of(UUID.randomUUID(), Grade.SECRET));
		seen = secret;
		save("둘");
		assertThat(commands()).extracting(ThreadMemoryService.Save::seen).containsExactly(SeenGrade.NONE, secret);
	}

	/** 권한이 없어서가 아니라 기밀 근거 때문에 요청이 됐으면 모델이 그렇게 알리게 한다. */
	@Test
	void aSecretCandidateIsExplainedByItsGrounds() {
		doAnswer(call -> new ThreadMemoryService.Outcome(new MemoryView(UUID.randomUUID(), List.of("fin"), "재무팀", "하나", "CANDIDATE", true, true, false), List.of(), true))
				.when(memories).save(any());
		assertThat(save("하나")).contains("기밀 근거가 쓰인 대화라");
		doAnswer(call -> saved(call.getArgument(0), "CANDIDATE", true)).when(memories).save(any());
		assertThat(save("둘")).startsWith("승인 요청을 남겼습니다").doesNotContain("기밀");
	}

	/** 저장하지 않는 부탁도 도구가 받아 거절한다. 문구가 앞 답변에만 남으면 모델이 사실 앞에서도 따라 쓴다. */
	@Test
	void answerStyleAndPersonalDetailsAreRefusedByTheTool() {
		assertThat(tool.saveMemory("앞으로 짧게 답한다", null, null, null, null, "STYLE")).startsWith("저장하지 못했습니다")
				.contains("답변 방식에 대한 요청은 기억으로 남기지 않아요").contains("전문가 지침 변경을 요청해 주세요");
		assertThat(tool.saveMemory("김 대리 번호는 010이다", null, null, null, null, " personal ")).startsWith("저장하지 못했습니다").contains("개인정보");
		verify(memories, never()).save(any());

		doAnswer(call -> saved(call.getArgument(0), "CONFIRMED", true)).when(memories).save(any());
		assertThat(tool.saveMemory("택시비는 밤 10시 뒤에만 낸다", null, null, null, null, "FACT")).startsWith("저장했습니다");
	}

	/** 규정을 개인정보로 잘못 골랐을 때 사용자가 다시 부탁할 길을 알린다. 같은 문장이라도 다음 부름에서는 저장된다. */
	@Test
	void aRuleMistakenForPersonalDetailsCanBeAskedForAgain() {
		doAnswer(call -> saved(call.getArgument(0), "CONFIRMED", true)).when(memories).save(any());

		assertThat(tool.saveMemory("휴가 신청은 사흘 전까지 한다", null, null, null, null, "PERSONAL")).startsWith("저장하지 못했습니다")
				.contains("'업무 규칙'이라고 적어 다시 부탁해 주세요");
		assertThat(tool.saved()).isEmpty();
		assertThat(tool.saveMemory("휴가 신청은 사흘 전까지 한다", null, null, null, null, "FACT")).startsWith("저장했습니다");
		assertThat(tool.saved()).hasSize(1);
	}

	private String save(String fact) {
		return tool.saveMemory(fact, null, null, null, null, null);
	}

	private List<ThreadMemoryService.Save> commands() {
		ArgumentCaptor<ThreadMemoryService.Save> commands = ArgumentCaptor.forClass(ThreadMemoryService.Save.class);
		verify(memories, atLeastOnce()).save(commands.capture());
		return commands.getAllValues();
	}
}
