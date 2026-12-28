package com.onggijonggi.api.chat;

import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Class Name : ModelOutputFilter.java
 * Description : 모델이 답변 본문에 섞어 보내는 생각 글, 실행되지 않은 도구 호출문(이슈 #441), 흉내 낸 이름표(이슈 #530)를 걸러낸다. 거르지 않으면 화면에
 *               보이고, 정상 답변으로 저장되고, 다음 답변의 문맥에 실려 이후 답을 끌고 간다.
 *               - 생각 채널 구간(THOUGHT_START ~ THOUGHT_END)은 지운다. 끝 표지가 아직 오지 않았으면 그 뒤는 모두 생각으로 본다.
 *               - 본문에 {"name": …, "arguments": {…}} 꼴의 도구 호출문이 있으면(설명 글이 앞뒤에 붙어도, 코드 펜스 안은 제외) 실행되지 않은 호출이다.
 *                 이미 저장된 그런 답변은 다음 문맥에서 뺀다 — 문맥에 남으면 모델이 그 형식을 따라 하며 점점 늘어난다.
 *               - 흉내 낸 이름표(이슈 #530) — 협업방 문맥의 이름표(SpeakerLabels)를 따라 답변 첫머리에 `[12/21 14:05 @FIN]`을 붙인 것. 지운다. 자기 이름이면
 *                 시각 없이 날짜만 있는 `[12/21 @FIN]`도 지운다.
 *                 다른 전문가를 가리키는 `[@LAW의 답변]`과 `[12/21 @LAW]`는 답을 나눠 정리한 제목일 수 있고, 사람 이름의 이름표는 회의록 제목
 *                 (`[12/22 14:00 주간 회의]`)과 구별할 수 없어 건드리지 않는다.
 *                 이름표 아래에 붙는 기억 저장 표시(`[saveMemory로 저장: …]`, 이슈 #541)와 스킬 초안 표시(`[draftSkill로 만든 초안: …]`,
 *                 이슈 #540)도 첫머리에 있으면 지운다.
 *               - 대화 구간 읽기 도구를 쓴 답변의 메시지 번호 표시 `[[12]]`(이슈 #531). 지우고 번호는 출처로 바꾼다(ConversationMarks).
 *               스트리밍 조각 경계에 걸리지 않게 누적된 본문 전체를 보고 판정한다. 표지나 호출문일 수 있는 끝부분은 스트리밍 중에는 내보내지 않고
 *               기다린다 — 확정되면(또는 끝나면) 그때 판단한다. 판정이 앞으로만 늘어나므로(앞서 내보낸 글자를 되돌리지 않는다) 화면은 이어 붙이기만 한다.
 *               구분 표지 없이 "thought"로 시작하는 줄은 어디까지가 생각인지 알 수 없어 건드리지 않는다.
 */
final class ModelOutputFilter {

	static final String THOUGHT_START = "<|channel>";
	static final String THOUGHT_END = "<channel|>";
	/** 메시지 번호 표시를 지우지 않는다. */
	static final int NO_MARKS = -1;
	/** 도구 호출문일 수 있어 기다리는 최대 길이. 이보다 길어지면 일반 본문으로 본다. */
	private static final int MAX_HOLD = 4000;
	private static final String TOOL_CALL_OPEN = "<tool_call>";
	private static final String TOOL_CALL_CLOSE = "</tool_call>";
	private static final String NAME_KEY = "\"name\"";
	/** 도구 호출문의 시작({"name": "…", "arguments": {). 설명 글과 섞여 본문 어디에 있어도 찾는다. */
	private static final Pattern CALL_START = Pattern
			.compile("\\{\\s*\"name\"\\s*:\\s*\"[\\w.:-]{1,64}\"\\s*,\\s*\"arguments\"\\s*:\\s*\\{");
	/** 코드 펜스·인라인 코드 구간. 닫히지 않은 펜스는 끝까지다. 예시로 보여 주는 JSON은 호출문으로 보지 않는다. */
	private static final Pattern CODE = Pattern.compile("```[\\s\\S]*?(?:```|$)|`[^`\\r\\n]*`");
	/** SpeakerLabels가 AI 답에 붙이는 이름표(1 시각, 2 이름, 3 "의 답변"). 모델이 시각을 빼고 날짜만 넣은 꼴도 본다. 바로 뒤에 글이 붙은 `[…]에 따르면`은 본문이라 보지 않는다. */
	private static final Pattern AGENT_LABEL = Pattern.compile("\\[(?:(?:\\d{4}/)?\\d{2}/\\d{2} (\\d{2}:\\d{2} )?)?@("
			+ Stream.concat(Stream.of(SpeakerLabels.nameOf(null)), Arrays.stream(Agent.values()).map(SpeakerLabels::nameOf))
					.collect(Collectors.joining("|"))
			+ ")(의 답변)?](?=\\s|\\z)");
	/** SpeakerLabels.saved(이슈 #541)와 drafted(이슈 #540)가 이름표 아래에 붙이는 표시. */
	private static final Pattern TOOL_MARK = Pattern.compile("\\[(?:" + SpeakerLabels.SAVE_MARK + "로 저장|" + SpeakerLabels.DRAFT_MARK + ")[^\\[\\]\\r\\n]*](?=\\s|\\z)");
	private static final JsonMapper JSON = JsonMapper.builder().build();

	private ModelOutputFilter() {
	}

	/**
	 * 스트리밍 중에 화면에 내보낼 수 있는 본문. 아직 확정되지 않은 끝부분(표지의 앞부분, 호출문일 수 있는 글)은 뺀다.
	 * 반환값은 호출을 거듭할수록 앞부분이 변하지 않고 늘어나기만 한다.
	 */
	static String streaming(CharSequence raw) {
		return streaming(raw, null);
	}

	/** ownName: 지금 답하는 AI의 이름표 이름(SpeakerLabels.nameOf). 이름표를 붙이지 않은 턴(1:1)이면 null이고 아무것도 지우지 않는다. */
	static String streaming(CharSequence raw, String ownName) {
		return streaming(raw, ownName, NO_MARKS);
	}

	/**
	 * marksFrom: 메시지 번호 표시를 지우기 시작할 자리 — 대화를 읽기 전에 이미 내보낸 글의 길이다. 앞부분은 도구를 쓰기 전에 나간 글이라
	 * 건드리지 않는다. 대화를 읽지 않은 턴이면 NO_MARKS이고 아무것도 지우지 않는다.
	 */
	static String streaming(CharSequence raw, String ownName, int marksFrom) {
		String visible = withoutThought(raw.toString(), false);
		if (ownName != null) visible = withoutLeadingLabel(visible, false, ownName);
		if (marksFrom != NO_MARKS) visible = ConversationMarks.strip(visible, marksFrom, false);
		if (mayBecomeToolCall(visible)) return "";
		int hold = holdFrom(visible);
		return hold < 0 ? visible : visible.substring(0, hold);
	}

	/** 도구 호출문이 시작될 수 있는 첫 자리. 거기서부터는 확정될 때까지 내보내지 않는다. 없으면 -1. */
	private static int holdFrom(String visible) {
		int from = 0;
		while (true) {
			int brace = visible.indexOf('{', from);
			if (brace < 0) return -1;
			String rest = visible.substring(brace + 1).stripLeading();
			boolean candidate = rest.length() < NAME_KEY.length() ? NAME_KEY.startsWith(rest) : rest.startsWith(NAME_KEY);
			if (candidate) return brace;
			from = brace + 1;
		}
	}

	/** 끝난 본문. 생각 구간을 지운 전체이며, 기다리던 끝부분도 포함한다. 호출문 여부는 {@link #isUnexecutedToolCall}로 따로 본다. */
	static String finished(CharSequence raw) {
		return finished(raw, null);
	}

	/** ownName: {@link #streaming(CharSequence, String)}과 같다. */
	static String finished(CharSequence raw, String ownName) {
		String text = withoutThought(raw.toString(), true);
		return ownName == null ? text : withoutLeadingLabel(text, true, ownName);
	}

	/** marksFrom: {@link #streaming(CharSequence, String, int)}과 같다. */
	static String finished(CharSequence raw, String ownName, int marksFrom) {
		String text = finished(raw, ownName);
		return marksFrom == NO_MARKS ? text : ConversationMarks.strip(text, marksFrom, true);
	}

	/**
	 * 첫머리의 이름표와 도구 표시(잇달아 여럿이어도), 그리고 그 뒤 공백을 지운다. 스트리밍 중에 이름표가 될 수 있는 글은 확정될 때까지 내보내지 않는다.
	 * 이름표 앞의 공백은 이미 내보냈을 수 있어 그대로 둔다 — 지우면 내보낸 글이 되돌려진다.
	 */
	private static String withoutLeadingLabel(String text, boolean finished, String ownName) {
		int start = skipWhitespace(text, 0);
		int from = start;
		while (true) {
			Matcher label = AGENT_LABEL.matcher(text).region(from, text.length());
			boolean found = label.lookingAt();
			Matcher mark = TOOL_MARK.matcher(text).region(from, text.length());
			if (found && isMimicked(label, ownName)) {
				from = skipWhitespace(text, label.end());
			} else if (mark.lookingAt()) {
				from = skipWhitespace(text, mark.end());
			} else if (!found && !finished && (label.hitEnd() || mark.hitEnd())) {
				return text.substring(0, start);
			} else {
				return from == start ? text : text.substring(0, start) + text.substring(from);
			}
		}
	}

	/**
	 * 답하는 AI가 자기 답에 붙인 이름표인가. 자기 이름이면 어떤 꼴이든 그렇다 — 처음 불린 전문가는 문맥에 있는 "@…의 답변" 꼴을 따라 한다.
	 * 다른 이름이면 시각만 붙은 꼴(이름을 헷갈린 것)만이다. 문맥에서 남의 답은 늘 "의 답변"이 붙으므로 그 꼴은 남을 가리킨 말로 본다.
	 */
	private static boolean isMimicked(Matcher label, String ownName) {
		return ownName.equals(label.group(2)) || (label.group(1) != null && label.group(3) == null);
	}

	private static int skipWhitespace(String text, int from) {
		int i = from;
		while (i < text.length() && Character.isWhitespace(text.charAt(i))) i++;
		return i;
	}

	/** 본문에 실행되지 않은 도구 호출문이 들어 있다(코드 펜스 안은 제외). 설명 글이 앞뒤에 붙어도 해당한다. */
	static boolean isUnexecutedToolCall(String text) {
		if (text == null) return false;
		String plain = CODE.matcher(text).replaceAll(" ");
		Matcher start = CALL_START.matcher(plain);
		while (start.find()) {
			String object = balancedObject(plain, start.start());
			if (object == null) return true; // 닫히지 않고 잘렸다 — 호출문이 끊긴 것으로 본다
			if (isCallObject(object)) return true;
		}
		return false;
	}

	/** 키가 정확히 name·arguments뿐이고 arguments가 객체다. 다른 키가 붙은 JSON(데이터 예시)은 호출문이 아니다. */
	private static boolean isCallObject(String object) {
		try {
			JsonNode node = JSON.readTree(object);
			return node.size() == 2 && node.has("name") && node.has("arguments") && node.get("arguments").isObject();
		} catch (RuntimeException notJson) {
			return false;
		}
	}

	/** from의 {에서 짝이 맞는 }까지(문자열 안의 괄호는 세지 않는다). 닫히지 않았으면 null. */
	private static String balancedObject(String text, int from) {
		int depth = 0;
		boolean inString = false;
		for (int i = from; i < text.length(); i++) {
			char c = text.charAt(i);
			if (inString) {
				if (c == '\\') i++;
				else if (c == '"') inString = false;
			} else if (c == '"') {
				inString = true;
			} else if (c == '{') {
				depth++;
			} else if (c == '}' && --depth == 0) {
				return text.substring(from, i + 1);
			}
		}
		return null;
	}

	/**
	 * 다음 답변의 문맥에 실을 이전 답변. 생각 구간을 지우고, 본문 전체가 호출문이거나 비면 null(문맥에서 뺀다).
	 * 이미 저장된 오염된 답변도 이 경로로 걸러진다.
	 */
	static String forPrompt(String stored) {
		if (stored == null) return null;
		String text = finished(stored);
		return text.isBlank() || isUnexecutedToolCall(text) ? null : text;
	}

	private static String withoutThought(String raw, boolean finished) {
		StringBuilder out = new StringBuilder(raw.length());
		boolean removedAny = false;
		int from = 0;
		while (true) {
			int start = raw.indexOf(THOUGHT_START, from);
			if (start < 0) {
				String rest = raw.substring(from);
				out.append(finished ? rest : withoutPartialMarker(rest));
				break;
			}
			out.append(raw, from, start);
			removedAny = true;
			int end = raw.indexOf(THOUGHT_END, start + THOUGHT_START.length());
			if (end < 0) break; // 끝 표지가 아직 없다 — 이 뒤는 모두 생각이다
			from = end + THOUGHT_END.length();
		}
		String result = out.toString();
		// 생각을 지운 자리에 남는 앞쪽 공백·줄바꿈은 정리한다. 생각이 없던 본문은 그대로 둔다.
		return removedAny ? result.stripLeading() : result;
	}

	/** 끝이 표지의 앞부분("<|chan" 등)이면 그 부분은 아직 내보내지 않는다. */
	private static String withoutPartialMarker(String text) {
		int max = Math.min(THOUGHT_START.length() - 1, text.length());
		for (int length = max; length > 0; length--) {
			if (THOUGHT_START.startsWith(text.substring(text.length() - length))) {
				return text.substring(0, text.length() - length);
			}
		}
		return text;
	}

	/**
	 * 지금까지의 본문이 도구 호출문의 앞부분일 수 있다. 앞의 짧은 영문 낱말·&lt;tool_call&gt;을 건너뛴 뒤 {"name"으로 이어지는 동안만 기다린다.
	 * 한글이나 다른 글자가 나오면 그 순간 일반 본문이다. 너무 길어져도 일반 본문으로 본다.
	 */
	private static boolean mayBecomeToolCall(String visible) {
		String text = visible.stripLeading();
		if (text.isEmpty()) return false;
		if (text.length() > MAX_HOLD) return false;
		boolean tagged = text.startsWith(TOOL_CALL_OPEN);
		if (tagged) {
			text = text.substring(TOOL_CALL_OPEN.length()).stripLeading();
		} else if (TOOL_CALL_OPEN.startsWith(text)) {
			return true;
		}
		int i = 0;
		while (i < text.length() && i < 16 && isAsciiLetter(text.charAt(i))) i++;
		// 영문 낱말만 막 왔고 뒤에 공백도 없으면 일반 영어 답변의 첫 낱말일 수 있어 기다리지 않는다. 낱말 뒤에 공백·줄바꿈이 온 뒤에야 기다린다.
		if (i == text.length() && i > 0 && !tagged) return false;
		String rest = text.substring(i).stripLeading();
		if (rest.isEmpty()) return true; // 낱말 뒤 공백까지 왔다 — 다음 글자를 본다
		if (rest.charAt(0) != '{') return false;
		rest = rest.substring(1).stripLeading();
		if (rest.length() < NAME_KEY.length()) return NAME_KEY.startsWith(rest);
		return rest.startsWith(NAME_KEY);
	}

	private static boolean isAsciiLetter(char c) {
		return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
	}
}
