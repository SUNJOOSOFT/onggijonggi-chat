package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * Class Name : SaveMemoryTool.java
 * Description : "기억해줘"를 받아 사실 문장 하나를 저장하는 도구(#541). 턴마다 새로 만든다. 한 턴의 저장 수, 같은 문장의 재호출, 사용자에게
 *               묻지 않은 대체를 여기서 막는다 — 모델이 설명을 지킨다고 믿지 않는다. 저장 규칙은 ThreadMemoryService에 있다.
 */
public class SaveMemoryTool {

	static final String NAME = "saveMemory";
	static final int MAX_PER_TURN = 3;

	private static final Logger log = LoggerFactory.getLogger(SaveMemoryTool.class);
	private static final String NOT_SAVED = "저장하지 못했습니다. ";
	/** 답을 쓰고 나서 부른 모델이 결과를 알리면서 그 답을 다시 쓰지 않게 한다. 앞의 답은 이미 화면에 나갔다. */
	static final String AFTER_ANSWER = "\n이 도구를 부르기 전에 답을 이미 썼으면 그 답을 다시 쓰지 않습니다. 위 결과를 한 문장으로만 알리고 끝냅니다. 아직 답하지 않은 질문이 있으면 그 답은 씁니다.";
	/** 저장하지 않는 부탁의 종류. 거절하는 문구를 도구 설명에 적어 두면 모델이 도구를 부르지 않고 사실 앞에서도 그 문구를 따라 써서, 결과로만 준다. */
	private static final String STYLE = "STYLE";
	private static final String PERSONAL = "PERSONAL";

	private final ThreadMemoryService memories;
	private final UUID thread;
	private final CurrentActor actor;
	private final UUID originMsg;
	private final UUID answerMsg;
	private final Agent called;
	/** 턴이 끝났는가. 중지한 뒤에 늦게 도는 호출은 저장하지 않는다. 저장하기 직전에도 다시 본다(ThreadMemoryService). */
	private final BooleanSupplier ended;
	/** 대화를 읽은 턴의 글에 섞이는 메시지 번호 표시([[12]])를 지운다. */
	private final UnaryOperator<String> withoutMarks;
	/** 모델에 보일 비슷한 기억을 턴에 알린다. 다른 방에서 나온 문장일 수 있어, 답변에 쓴 기억과 똑같이 다룬다. */
	private final Consumer<List<ThreadMemoryService.Similar>> onSimilar;
	/** 이 답변이 지금까지 본 것의 등급(#545). */
	private final Supplier<SeenGrade> seen;

	/** 문장 → 이 턴에서 몇 번째 문장인가. 겹쳐 불리거나 다시 불려도 같은 문장은 요청 키가 같다. */
	private final Map<String, Integer> ordinals = new HashMap<>();
	private final Map<String, MemoryView> savedByFact = new HashMap<>();
	/** 이 턴에서 비슷한 기억이 있다고 처음 알렸는가. 그러면 사용자의 답을 받기 전이므로 대체·따로 저장을 받지 않는다. */
	private boolean asked;
	/** 앞 답변에서 이미 물은 기억(id → 문장). 사용자가 이번 메시지로 답했을 수 있어 이것만 대체를 받는다. 물은 적이 없으면 따로 남기기도 받지 않는다. 첫 호출 때 읽는다. */
	private Map<UUID, String> askedEarlier;
	/** 이 턴에서 보인 비슷한 기억. 다음 메시지가 답이 될 수 있어 방에 남긴다. */
	private final Map<UUID, String> shown = new HashMap<>();
	/** 끝 프레임을 만드는 스레드가 도구가 도는 동안에도 읽는다. */
	private volatile List<MemoryView> saved = List.of();
	/** 다른 전문가에게 비슷한 기억이 있어 사람에게 고르게 한 것(#617)과 그 화면 모양. saved처럼 다른 스레드가 읽는다. */
	private volatile List<MemoryChoice> choices = List.of();
	private volatile List<MemoryChoiceView> choiceViews = List.of();

	SaveMemoryTool(ThreadMemoryService memories, UUID thread, CurrentActor actor, UUID originMsg, UUID answerMsg, Agent called,
			BooleanSupplier ended, UnaryOperator<String> withoutMarks, Consumer<List<ThreadMemoryService.Similar>> onSimilar,
			Supplier<SeenGrade> seen) {
		this.memories = memories;
		this.thread = thread;
		this.actor = actor;
		this.originMsg = originMsg;
		this.answerMsg = answerMsg;
		this.called = called;
		this.ended = ended;
		this.withoutMarks = withoutMarks;
		this.onSimilar = onSimilar;
		this.seen = seen;
	}

	/** 이 턴에 저장한 기억. 저장한 순서다. */
	List<MemoryView> saved() {
		return saved;
	}

	List<MemoryChoice> choices() {
		return choices;
	}

	List<MemoryChoiceView> choiceViews() {
		return choiceViews;
	}

	@Tool(name = NAME, description = "정정이나 결정을 이 방의 워크스페이스 기억으로 저장해 다른 방의 답변에도 쓰이게 한다. "
			+ "사용자가 이번 메시지에서 '기억해줘'처럼 저장을 분명히 부탁했거나, 앞 답변에서 물은 대체 여부에 이번 메시지로 답했을 때만 부른다. 스스로 판단해 저장하지 않는다. "
			+ "저장을 부탁받았으면 저장하면 안 될 것 같은 내용이어도 늘 부른다. 저장할지는 이 도구가 kind를 보고 정해 알려 준다. "
			+ "한 번에 사실 문장 하나만 넘긴다. '이것', '아까 그 기준'처럼 이 대화를 봐야 아는 말 없이 다른 방에서 읽어도 뜻이 통하게 쓴다. "
			+ "'이 대화를 기억해줘'처럼 넓은 부탁이면 정정과 결정만 골라 3개까지 저장한다. "
			+ "결과가 '저장했습니다'나 '승인 요청을 남겼습니다'로 시작할 때만 그렇게 말한다. 저장한 문장과 범위는 화면이 답변 아래에 따로 보여 주므로 길게 되풀이하지 않는다. "
			+ "결과가 '비슷한 기억이 있습니다'로 시작하면 저장되지 않은 것이다. 답변에 그 기억의 문장을 그대로 적고, 대체할지 따로 남길지 사용자에게 묻는다.")
	public String saveMemory(
			@ToolParam(description = "저장할 사실 문장 하나. 300자 이내.") String fact,
			@ToolParam(required = false, description = "모든 전문가가 함께 쓸 내용이라고 사용자가 말했으면 true. 아니면 비운다.") Boolean common,
			@ToolParam(required = false, description = "사용자가 언제부터라고 시점을 말했을 때만 그 날짜(YYYY-MM-DD). 말하지 않았으면 비운다.") String validFrom,
			@ToolParam(required = false, description = "사용자가 있던 기억을 대체하라고 답했을 때만, 앞 답변에 적힌 그 기억의 문장을 그대로 넣는다. id를 알면 id를 넣어도 된다.") String replaces,
			@ToolParam(required = false, description = "비슷한 기억이 있어도 따로 남기라고 사용자가 답했을 때만 true.") Boolean keepBoth,
			@ToolParam(description = "내용의 종류. FACT(업무 사실·기준·결정. 휴가·급여·복지처럼 여러 사람에게 적용되는 규칙도 FACT), STYLE(AI의 답변 방식·말투·형식에 대한 요청), PERSONAL(특정한 한 사람의 연락처·건강·평가 같은 개인정보. 누구의 것인지 말하지 않았으면 PERSONAL이 아니다) 중 하나.") String kind) {
		// 이 뒤에 다른 도구가 읽은 것은 이 문장에 들어갈 수 없으므로 부른 순간의 등급을 쓴다. 다른 저장을 기다리기 전에 읽는다.
		SeenGrade inherited = seen.get();
		if (kind != null && kind.strip().equalsIgnoreCase(STYLE))
			return NOT_SAVED + "답변에는 다음 문장만 적습니다: 답변 방식에 대한 요청은 기억으로 남기지 않아요. 바꾸려면 회사 관리자에게 전문가 지침 변경을 요청해 주세요.";
		if (kind != null && kind.strip().equalsIgnoreCase(PERSONAL))
			// 건강검진 같은 규정도 모델이 개인정보로 잘못 고를 때가 있어, 사용자가 다시 부탁할 길을 알린다.
			return NOT_SAVED + "답변에는 다음 문장만 적습니다: 특정한 사람의 개인정보는 기억으로 남기지 않아요. "
					+ "여러 사람에게 적용되는 규칙이면 '업무 규칙'이라고 적어 다시 부탁해 주세요.";
		try {
			return save(withoutMarks.apply(fact), Boolean.TRUE.equals(common), date(validFrom),
					replaces == null || replaces.isBlank() ? null : withoutMarks.apply(replaces), Boolean.TRUE.equals(keepBoth), inherited);
		} catch (ThreadMemoryService.Refused refused) {
			return NOT_SAVED + refused.getMessage();
		} catch (RuntimeException error) {
			// DB 오류 문구에는 저장하려던 문장이 실릴 수 있어 종류만 남긴다.
			log.warn("기억 저장 실패 threadId={} cause={}", thread, error.getClass().getSimpleName());
			return NOT_SAVED + "서버 문제이거나 이 방에서 저장할 권한이 없습니다. 저장했다고 말하지 말고 잠시 뒤 다시 부탁해 달라고 알립니다.";
		}
	}

	private synchronized String save(String text, boolean common, LocalDate validFrom, String replaces, boolean keepBoth, SeenGrade inherited) {
		if (ended.getAsBoolean()) return NOT_SAVED + "답변이 이미 끝났습니다.";
		String fact = ThreadMemoryService.clean(text);
		MemoryView before = savedByFact.get(fact);
		if (before != null) return message(before, true);
		if (saved.size() >= MAX_PER_TURN) return tooMany();
		if (askedEarlier == null) askedEarlier = memories.takeAsked(thread);
		if (asked && (replaces != null ? !askedEarlier(replaces) : keepBoth))
			return NOT_SAVED + "비슷한 기억을 어떻게 할지 사용자가 아직 답하지 않았습니다. 먼저 사용자에게 묻고 다음 메시지를 기다립니다.";
		Integer ordinal = ordinals.computeIfAbsent(fact, added -> ordinals.size() + 1);
		UUID key = UUID.nameUUIDFromBytes(("memory:" + answerMsg + ":" + ordinal).getBytes(StandardCharsets.UTF_8));
		// 전문가를 고르지 않은 호출(@AI)은 늘 공통으로 저장한다.
		List<String> marks = List.of(common || called == null ? ThreadMemoryService.COMMON : called.key());
		ThreadMemoryService.Outcome outcome = memories.save(new ThreadMemoryService.Save(thread, actor, key, originMsg, answerMsg, called, marks,
				fact, validFrom, replaces, keepBoth && !askedEarlier.isEmpty(), askedEarlier::containsKey, ended, inherited, null));
		if (outcome.saved() == null) {
			List<ThreadMemoryService.Similar> hidden = outcome.similar().stream().filter(ThreadMemoryService.Similar::hidden).toList();
			if (!hidden.isEmpty()) return offer(new MemoryChoice(ordinal, fact, marks, validFrom,
					outcome.similar().stream().map(ThreadMemoryService.Similar::id).toList()), outcome.similar(), hidden);
			onSimilar.accept(outcome.similar());
			List<ThreadMemoryService.Similar> replaceable = outcome.similar().stream().filter(memory -> !memory.waiting()).toList();
			boolean answered = !replaceable.isEmpty() && replaceable.stream().allMatch(memory -> askedEarlier.containsKey(memory.id()));
			asked |= !replaceable.isEmpty() && !answered;
			replaceable.forEach(memory -> shown.put(memory.id(), memory.fact()));
			memories.ask(thread, Map.copyOf(shown));
			return similarMessage(outcome.similar(), replaceable.isEmpty(), answered);
		}
		savedByFact.put(fact, outcome.saved());
		saved = added(saved, outcome.saved());
		withdraw(ordinal);
		return message(outcome.saved(), outcome.similarityChecked());
	}

	/**
	 * 다른 전문가의 기억이 걸렸으면 문장은 화면에만 보이고 답변 아래에서 고르게 한다(#617). 모델에는 누구의 것인지만 알린다. 모델이 읽지 않은 문장이라
	 * onSimilar로 알리지 않는다. 물은 기억으로는 숨긴 것만 남긴다 — 함께 걸린 보이는 기억은 답변에 적히지 않으므로, 말로 대체하라고 하면 먼저 물어야 한다.
	 */
	private String offer(MemoryChoice choice, List<ThreadMemoryService.Similar> similar, List<ThreadMemoryService.Similar> hidden) {
		withdraw(choice.ordinal());
		if (choices.size() >= MAX_PER_TURN) return tooMany();
		choices = added(choices, choice);
		choiceViews = added(choiceViews, new MemoryChoiceView(choice.ordinal(), choice.fact(), choice.marks(), choice.validFrom(), similar.stream()
				.map(memory -> new MemoryChoiceView.Memory(memory.id(), memory.fact(), memory.agents(), memory.savedOn(), memory.startsOn(),
						ThreadMemoryService.together(memory.agents(), choice.marks()))).toList(), false, true));
		asked = true;
		hidden.forEach(memory -> shown.put(memory.id(), memory.fact()));
		memories.ask(thread, Map.copyOf(shown));
		String owners = hidden.stream().flatMap(memory -> memory.agents().stream()).distinct().map(mark -> mark.toUpperCase(Locale.ROOT))
				.collect(Collectors.joining(" · "));
		return NOT_SAVED + owners + "에게 비슷한 기억이 있습니다. 그 내용은 알려 주지 않습니다. 사용자가 이 답변 아래 화면에서 함께 쓸지, 바꿀지, 따로 남길지 고릅니다. "
				+ "답변에는 \"" + owners + "에게 비슷한 기억이 있어요. 아래에서 어떻게 할지 골라 주세요.\"라고만 적고, 내용을 짐작하거나 저장했다고 말하지 않습니다." + AFTER_ANSWER;
	}

	private void withdraw(int ordinal) {
		choices = choices.stream().filter(choice -> choice.ordinal() != ordinal).toList();
		choiceViews = choiceViews.stream().filter(choice -> choice.ordinal() != ordinal).toList();
	}

	private static <T> List<T> added(List<T> all, T one) {
		return Stream.concat(all.stream(), Stream.of(one)).toList();
	}

	private static String tooMany() {
		return NOT_SAVED + "한 번에 " + MAX_PER_TURN + "개까지만 저장합니다. 나머지는 따로 부탁해 달라고 알립니다.";
	}

	private boolean askedEarlier(String target) {
		String wanted = target.strip();
		return askedEarlier.entrySet().stream().anyMatch(memory -> memory.getKey().toString().equalsIgnoreCase(wanted)
				|| memory.getValue().equals(ThreadMemoryService.collapse(wanted)));
	}

	private static String message(MemoryView memory, boolean similarityChecked) {
		String result = memory.status().equals("CONFIRMED") ? "저장했습니다: " + memory.fact()
				: "승인 요청을 남겼습니다. " + (memory.secret() ? "기밀 근거가 쓰인 대화라 회사 관리자가" : "워크스페이스 관리자가")
						+ " 확인하기 전에는 답변에 쓰이지 않습니다: " + memory.fact();
		return result + (similarityChecked ? "" : "\n비슷한 기억이 이미 있는지는 확인하지 못했습니다. 이 사실도 사용자에게 알립니다.") + AFTER_ANSWER;
	}

	/** @param allWaiting 모두 승인을 기다리는 중이라 대체할 것이 없는가. @param answered 앞 답변에서 이미 물은 기억뿐인가 */
	private static String similarMessage(List<ThreadMemoryService.Similar> similar, boolean allWaiting, boolean answered) {
		if (allWaiting) return NOT_SAVED + "비슷한 기억이 이미 관리자의 승인을 기다리고 있습니다: "
				+ similar.stream().map(ThreadMemoryService.Similar::fact).collect(Collectors.joining(" / ")) + AFTER_ANSWER;
		StringBuilder message = new StringBuilder("비슷한 기억이 있습니다. 저장하지 않았습니다.");
		// 물을 때는 id를 주지 않는다 — 모델이 답에 옮겨 적는다. 사용자가 답하면 문장으로 찾는다.
		for (ThreadMemoryService.Similar memory : similar)
			message.append("\n- ").append(memory.fact()).append(" (").append(answered ? "id " + memory.id() + ", " : "").append(memory.savedOn()).append(" 저장")
					.append(memory.waiting() ? ", 관리자 승인을 기다리는 중이라 대체할 수 없음" : "").append(')');
		if (answered) return message.append("\n앞 답변에서 이미 물은 기억입니다. 사용자가 이번 메시지에서 대체하라고 했으면 replaces에 위 id를, 따로 남기라고 했으면 ")
				.append("keepBoth를 넣어 다시 부릅니다. 답하지 않았으면 한 번 더 묻습니다.").toString();
		return message.append("\n답변에 위 문장을 그대로 적고, 대체할지 따로 남길지 사용자에게 묻습니다. 이번 답변에서는 다시 저장하지 않습니다.")
				.append(" 이 도구를 부르기 전에 답을 이미 썼으면 그 답은 다시 쓰지 않고 이 물음만 이어 씁니다.").toString();
	}

	private static LocalDate date(String text) {
		if (text == null || text.isBlank()) return null;
		try {
			if (text.strip().matches("\\d{4}-\\d{2}-\\d{2}")) return LocalDate.parse(text.strip());
		} catch (DateTimeParseException invalid) {
			// 아래에서 같은 안내를 준다.
		}
		throw new ThreadMemoryService.Refused("적용 시작일은 2026-07-01처럼 날짜로 넣어야 합니다.");
	}
}
