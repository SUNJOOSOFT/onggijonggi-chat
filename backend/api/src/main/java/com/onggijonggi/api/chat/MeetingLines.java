package com.onggijonggi.api.chat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Class Name : MeetingLines.java
 * Description : 회의 기록의 줄을 견준다(#619). 새 초안의 줄이 이미 남긴 것인지, 어느 지난 줄에 이어지는지, 남긴 줄 가운데 무엇이 지금 쓰이는지를
 *               정한다. 같은 이야기인지는 두 줄이 근거로 댄 메시지 번호로 가린다. 관계는 두 줄의 종류로 정해지므로 저장하지 않는다.
 */
final class MeetingLines {

	/** 정한 것, 아직 안 정함, 할 일. */
	enum Kind { DECIDED, OPEN, TODO }

	/** 지난 줄과의 관계: 정해짐, 바뀜, 이어짐, 다시 이야기함(지난 결정은 아직 유효). */
	enum Relation { SETTLED, CHANGED, CONTINUED, REOPENED }

	/** 이야기했지만 고르지 않은 안. */
	record Rejected(String text, String reason) { }

	/** @param agents 맡은 전문가의 키. null은 아직 고르지 않음(초안에만 있다), 비어 있으면 맡을 전문가 없음 */
	record Text(String topic, Kind kind, String text, String reason, List<Rejected> rejected, LocalDate since, String owner, LocalDate due,
			List<String> agents) { }

	/**
	 * 초안의 줄.
	 *
	 * @param messages 근거로 댄 메시지 번호
	 * @param at 그 가운데 마지막 메시지의 때
	 * @param before 이 줄이 잇는다고 모델이 댄, 이미 남긴 줄
	 */
	record DraftLine(String key, Text line, Set<Long> messages, Instant at, UUID before) { }

	/**
	 * 남긴 줄.
	 *
	 * @param messages 근거로 댄 메시지 번호. 사람이 직접 쓴 줄은 비어 있다
	 * @param previous 이어지는 지난 줄
	 * @param deleted 글을 지운 줄. 종류와 이어짐은 남아 있다
	 */
	record SavedLine(UUID id, UUID meeting, Text line, Set<Long> messages, Instant at, UUID previous, String closer, Instant closedAt, boolean deleted) {

		Kind kind() {
			return line.kind();
		}
	}

	/** 다른 줄로의 이어짐. overlap은 두 줄이 같은 메시지를 근거로 댐 — 같은 이야기를 다시 적은 것일 수 있다. */
	record Link(SavedLine line, Relation relation, boolean overlap) { }

	/**
	 * 초안의 줄을 남긴 줄과 견준 결과.
	 *
	 * @param saved 이미 남긴 줄. 없으면 새 줄이다
	 * @param changed 이미 남겼지만 글이 달라졌다
	 * @param previous 새 줄이 잇는 지난 줄
	 * @param near 이어지지 않은 새 줄과 같은 메시지를 근거로 댄 지난 줄
	 */
	record Compared(DraftLine draft, SavedLine saved, boolean changed, Link previous, SavedLine near) { }

	/** @param current 지금 쓰이는 줄. 뒤의 줄이 대신했거나 닫혔거나 지워졌으면 false다 */
	record Standing(boolean current, Link previous, Link later) { }

	private static final Pattern IGNORED = Pattern.compile(
			"(?<=\\p{N}),(?=\\p{N})|(?<!\\p{N})[\\s\\p{Z}\\p{P}&&[^%]]+|[\\s\\p{Z}\\p{P}&&[^%]]+(?!\\p{N})");

	/** 수를 이어 쓰는 단위. "1만 5천", "1년 6개월"처럼 앞에 수가 있으면 뒤의 수와 한 값이 된다. */
	private static final String NUMBER_UNITS = "십백천만억조년월주일시간분";

	/** 수와 단위로 끝나는 글. */
	private static final Pattern VALUE_END = Pattern.compile("\\p{N}[십백천만억조]*(?:개월|시간|[" + NUMBER_UNITS + "])$");

	/** 수. 아는 단위가 바로 뒤에 있을 때만 함께 적는다. 조사나 다음 낱말은 단위가 아니다. */
	private static final Pattern NUMBER = Pattern.compile(
			"\\p{N}+(?:[.,]\\p{N}+)*[십백천만억조]*(?:\\s?(?:개월|시간|분기|달러|[원명개년월일주시분회번건대배%]))?");

	private MeetingLines() {
	}

	/**
	 * @param saved 볼 수 있는 기록의 줄 모두. 이어짐이 지운 줄을 지나가므로 지운 줄도 넣는다
	 * @param covered 이미 남긴 기록들이 본 대화
	 * @param until 이 회의의 마지막 메시지의 때. 그 뒤에 나온 줄에는 잇지 않는다 — 옛 회의를 나중에 남겨도 새 결정을 대신하지 않는다
	 */
	static List<Compared> compare(List<DraftLine> draft, List<SavedLine> saved, SeqSpans covered, Instant until) {
		Map<UUID, Standing> standing = standing(saved);
		List<SavedLine> live = saved.stream().filter(line -> !line.deleted()).toList();
		Map<DraftLine, SavedLine> pairs = pairs(draft, live, covered, (line, past) -> line.kind() == past.kind());
		Set<SavedLine> paired = new HashSet<>(pairs.values());
		Map<DraftLine, SavedLine> across = pairs(draft.stream().filter(line -> !pairs.containsKey(line)).toList(),
				live.stream().filter(past -> !paired.contains(past)).toList(), covered,
				(line, past) -> line.kind() != past.kind() && line.kind() != Kind.TODO && past.kind() != Kind.TODO);

		List<Compared> compared = new ArrayList<>();
		for (DraftLine line : draft) {
			SavedLine past = pairs.get(line);
			if (past != null && same(line, past, covered, standing)) {
				// 이 회의보다 뒤에 고쳐 말한 줄에는 옛 글을 권하지 않는다.
				compared.add(new Compared(line, past, !past.at().isAfter(until) && changed(line.line(), past.line()), null, null));
				continue;
			}
			if (past == null) past = across.get(line);
			boolean named = past == null && line.before() != null && line.line().kind() != Kind.TODO;
			if (named) past = live.stream().filter(each -> each.id().equals(line.before()) && each.kind() != Kind.TODO).findFirst().orElse(null);
			SavedLine last = past == null ? null : lastOf(past, saved, standing);
			// 모델이 댄 줄은 사람이 닫았으면 잇지 않는다.
			if (last != null && (last.at().isAfter(until) || named && !standing.get(last.id()).current())) last = null;
			if (last != null && standing.get(last.id()).current() && repeats(line.line(), last.line())) {
				compared.add(new Compared(line, last, false, null, null));
			} else if (last != null) {
				compared.add(new Compared(line, null, false, new Link(last, relation(last.kind(), line.line().kind()), overlap(last.messages(), line.messages())),
						null));
			} else {
				compared.add(new Compared(line, null, false, null, near(line, live)));
			}
		}
		return compared;
	}

	private record Pair(DraftLine draft, SavedLine past, boolean sameWords, boolean sameTopic, int common, int all) { }

	/** 근거로 댄 번호가 닮은 것끼리 하나씩 짝짓는다. 이미 남긴 대화와 새 대화에 걸친 줄은 남긴 대화 쪽 번호만 견준다. */
	private static Map<DraftLine, SavedLine> pairs(List<DraftLine> draft, List<SavedLine> past, SeqSpans covered, BiPredicate<Text, SavedLine> comparable) {
		List<Pair> found = new ArrayList<>();
		for (DraftLine line : draft) {
			Set<Long> cited = line.messages().stream().filter(covered::contains).collect(Collectors.toSet());
			for (SavedLine each : past) {
				if (!comparable.test(line.line(), each)) continue;
				int common = (int) cited.stream().filter(each.messages()::contains).count();
				if (common == 0) continue;
				int all = cited.size() + each.messages().size() - common;
				boolean sameWords = line.line().kind() == each.kind() && words(line.line().text()).equals(words(each.line().text()));
				// 글까지 같으면 한쪽이 번호를 넓게 댔어도 같은 줄이다.
				if (!sameWords && 3 * common < all) continue;
				found.add(new Pair(line, each, sameWords, words(line.line().topic()).equals(words(each.line().topic())), common, all));
			}
		}
		// 정렬이 안정적이라 모두 같으면 초안의 순서대로다.
		found.sort(Comparator.comparing(Pair::sameWords).reversed()
				.thenComparing((a, b) -> Long.compare((long) b.common() * a.all(), (long) a.common() * b.all()))
				.thenComparing(Comparator.comparing(Pair::sameTopic).reversed()));
		Map<DraftLine, SavedLine> pairs = new HashMap<>();
		Set<SavedLine> taken = new HashSet<>();
		for (Pair pair : found) {
			if (!pairs.containsKey(pair.draft()) && taken.add(pair.past())) pairs.put(pair.draft(), pair.past());
		}
		return pairs;
	}

	/** 종류가 같은 짝이 이미 남긴 것인가. 새 대화가 섞였으면 할 일이거나 지금 쓰이는 줄과 같은 말일 때만 그렇고, 나머지는 지난 줄에 이어지는 새 줄이다. */
	private static boolean same(DraftLine line, SavedLine past, SeqSpans covered, Map<UUID, Standing> standing) {
		if (line.messages().stream().allMatch(covered::contains) || line.line().kind() == Kind.TODO) return true;
		return standing.get(past.id()).current() && words(line.line().text()).equals(words(past.line().text()))
				&& (line.line().kind() != Kind.DECIDED || Objects.equals(line.line().since(), past.line().since()));
	}

	/** 지난 결정을 바꾸지 않고 그대로 다시 말했는가. 일부만 같은 글은 값이나 뜻이 다를 수 있어 바뀐 것으로 둔다. */
	private static boolean repeats(Text line, Text past) {
		return line.kind() == Kind.DECIDED && past.kind() == Kind.DECIDED && (line.since() == null || line.since().equals(past.since()))
				&& words(line.text()).equals(words(past.text()));
	}

	/** 고르지 않은 안이 정한 글에 들어 있는가. "1만 5천 원" 안의 "5천 원"이나 "비공개" 안의 "공개"처럼 수나 낱말의 일부인 것은 아니다. */
	private static boolean within(String option, String text) {
		String part = words(option);
		if (part.isEmpty()) return false;
		StringBuilder whole = new StringBuilder();
		Set<Integer> starts = new HashSet<>(Set.of(0));
		Matcher gap = IGNORED.matcher(text);
		int from = 0;
		while (gap.find()) {
			whole.append(text, from, gap.start());
			starts.add(whole.length());
			from = gap.end();
		}
		whole.append(text, from, text.length());

		boolean number = Character.isDigit(part.charAt(0));
		String before = number ? "(?<![\\p{N}\\p{P}\\p{S}])(?<!\\p{N}[" + NUMBER_UNITS + "개]{1,3})" : "";
		String after = Character.isDigit(part.charAt(part.length() - 1)) ? "(?![\\p{N}\\p{P}\\p{S}" + NUMBER_UNITS + "])"
				: VALUE_END.matcher(part).find() ? "(?!\\p{N})" : "";
		Matcher found = Pattern.compile(before + Pattern.quote(part) + after).matcher(whole);
		for (int at = 0; found.find(at); at = found.start() + 1) {
			if (number || starts.contains(found.start())) return true;
		}
		return false;
	}

	/**
	 * 같은 초안의 뒤 조각에서 다시 적은 줄에, 앞 조각에서만 나온 것을 물려준다. 까닭과 시작일은 앞 글에 수가 있으면 두 글의 수가 단위까지 같을 때만
	 * 맞는 것으로 본다. 안 정한 것을 정했으면 앞의 까닭은 정한 까닭이 아니라 그 안을 고르지 않은 까닭이다.
	 */
	static Text inherited(Text line, Text past, int maxRejected) {
		Map<String, Rejected> rejected = new LinkedHashMap<>();
		line.rejected().forEach(each -> rejected.putIfAbsent(words(each.text()), each));
		// 앞에서 고르지 않았다가 뒤에 고른 안은 뺀다.
		past.rejected().stream().filter(each -> !within(each.text(), line.text())).forEach(each -> rejected.putIfAbsent(words(each.text()), each));
		boolean settled = past.kind() == Kind.OPEN && line.kind() == Kind.DECIDED;
		if (settled && past.reason() != null && !within(past.text(), line.text()))
			rejected.putIfAbsent(words(past.text()), new Rejected(past.text(), past.reason()));
		Set<String> values = numbers(past.text());
		boolean same = values.isEmpty() || values.equals(numbers(line.text()));
		// 날짜로 읽지 못한 시작일은 글 뒤에 붙어 있다.
		boolean since = line.since() == null && same && line.kind() == Kind.DECIDED && !line.text().contains(MeetingDraftPrompt.SINCE_SAID);
		return new Text(line.topic(), line.kind(), line.text(), line.reason() == null && same && !settled ? past.reason() : line.reason(),
				rejected.values().stream().limit(maxRejected).toList(), since ? past.since() : line.since(), line.owner(), line.due(),
				line.agents() == null || line.agents().isEmpty() ? past.agents() : line.agents());
	}

	/** 글에 나온 수. 단위까지 적는다 — 3개월과 3년, 5만 원과 5천 원은 다른 값이다. 뒤에 붙인 시작일은 값이 아니라 뺀다. */
	private static Set<String> numbers(String text) {
		int said = text.indexOf(MeetingDraftPrompt.SINCE_SAID);
		return NUMBER.matcher(said < 0 ? text : text.substring(0, said)).results().map(found -> found.group().replaceAll("[,\\s]", "")).collect(Collectors.toSet());
	}

	private static boolean changed(Text line, Text past) {
		return !words(line.text()).equals(words(past.text())) || !Objects.equals(line.since(), past.since())
				|| !Objects.equals(line.owner(), past.owner()) || !Objects.equals(line.due(), past.due());
	}

	private static SavedLine near(DraftLine line, List<SavedLine> live) {
		return live.stream().filter(past -> past.kind() == line.line().kind() && overlap(past.messages(), line.messages()))
				.max(Comparator.comparingLong(past -> past.messages().stream().filter(line.messages()::contains).count())).orElse(null);
	}

	/** 이미 대신한 줄이 있으면 그 가운데 지금 쓰이는 마지막 줄. */
	private static SavedLine lastOf(SavedLine past, List<SavedLine> saved, Map<UUID, Standing> standing) {
		return after(past, saved).stream().filter(line -> replaces(line, past) && standing.get(line.id()).current())
				.max(Comparator.comparing(SavedLine::at)).orElse(past);
	}

	/** 줄마다 지금 쓰이는지와 앞뒤의 이어짐. 지운 줄은 결과에 없다. */
	static Map<UUID, Standing> standing(List<SavedLine> saved) {
		Map<UUID, SavedLine> byId = saved.stream().collect(Collectors.toMap(SavedLine::id, Function.identity()));
		Map<UUID, Standing> standing = new HashMap<>();
		for (SavedLine line : saved) {
			if (line.deleted()) continue;
			List<SavedLine> after = after(line, saved);
			SavedLine previous = line.previous() == null ? null : byId.get(line.previous());
			boolean linked = previous != null && !previous.deleted() && linkable(previous, line);
			SavedLine later = after.stream().filter(each -> next(each, byId).equals(line.id()))
					.max(Comparator.comparing((SavedLine each) -> replaces(each, line)).thenComparing(SavedLine::at)).orElse(null);
			standing.put(line.id(), new Standing(line.closedAt() == null && after.stream().noneMatch(each -> replaces(each, line)),
					linked ? link(previous, previous, line) : null, later == null ? null : link(later, line, later)));
		}
		return standing;
	}

	/** 이 줄의 뒤를 이은, 지우지 않은 줄 모두. 가운데가 지워졌어도 지나간다. */
	private static List<SavedLine> after(SavedLine line, List<SavedLine> saved) {
		List<SavedLine> found = new ArrayList<>();
		for (SavedLine each : saved) {
			if (line.id().equals(each.previous()) && linkable(line, each)) {
				if (!each.deleted()) found.add(each);
				found.addAll(after(each, saved));
			}
		}
		return found;
	}

	/** 거슬러 올라가 처음 만나는, 지우지 않은 줄. */
	private static UUID next(SavedLine line, Map<UUID, SavedLine> byId) {
		SavedLine previous = byId.get(line.previous());
		return previous.deleted() && previous.previous() != null && byId.containsKey(previous.previous()) ? next(previous, byId) : previous.id();
	}

	/** 할 일은 이어지지 않는다. 남긴 뒤에 할 일로 바꾼 줄도 그렇다. */
	private static boolean linkable(SavedLine past, SavedLine line) {
		return past.kind() != Kind.TODO && line.kind() != Kind.TODO;
	}

	/** 정한 것은 새로 정할 때까지 맞다. 안 정한 것은 다시 이야기하면 그쪽이 지금 것이다. */
	private static boolean replaces(SavedLine line, SavedLine past) {
		return past.kind() == Kind.OPEN || line.kind() == Kind.DECIDED;
	}

	private static Link link(SavedLine other, SavedLine past, SavedLine line) {
		return new Link(other, relation(past.kind(), line.kind()), overlap(past.messages(), line.messages()));
	}

	private static Relation relation(Kind past, Kind line) {
		if (past == Kind.OPEN) return line == Kind.DECIDED ? Relation.SETTLED : Relation.CONTINUED;
		return line == Kind.DECIDED ? Relation.CHANGED : Relation.REOPENED;
	}

	private static boolean overlap(Set<Long> some, Set<Long> others) {
		return some.stream().anyMatch(others::contains);
	}

	/** 공백과 문장부호를 뺀 글. 숫자 사이의 것은 자릿수 쉼표만 뺀다 — 1.5와 15, 3~5와 35는 다른 값이다. */
	private static String words(String text) {
		return IGNORED.matcher(text).replaceAll("");
	}
}
