package com.onggijonggi.api.chat;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Class Name : ModelOutputFilter.java
 * Description : 모델이 답변 본문에 섞어 보내는 생각 글과 실행되지 않은 도구 호출문을 걸러낸다(이슈 #441). 거르지 않으면 화면에
 *               보이고, 정상 답변으로 저장되고, 다음 답변의 문맥에 실려 이후 답을 끌고 간다.
 *               - 생각 채널 구간(THOUGHT_START ~ THOUGHT_END)은 지운다. 끝 표지가 아직 오지 않았으면 그 뒤는 모두 생각으로 본다.
 *               - 본문에 {"name": …, "arguments": {…}} 꼴의 도구 호출문이 있으면(설명 글이 앞뒤에 붙어도, 코드 펜스 안은 제외) 실행되지 않은 호출이다.
 *                 이미 저장된 그런 답변은 다음 문맥에서 뺀다 — 문맥에 남으면 모델이 그 형식을 따라 하며 점점 늘어난다.
 *               스트리밍 조각 경계에 걸리지 않게 누적된 본문 전체를 보고 판정한다. 표지나 호출문일 수 있는 끝부분은 스트리밍 중에는 내보내지 않고
 *               기다린다 — 확정되면(또는 끝나면) 그때 판단한다. 판정이 앞으로만 늘어나므로(앞서 내보낸 글자를 되돌리지 않는다) 화면은 이어 붙이기만 한다.
 *               구분 표지 없이 "thought"로 시작하는 줄은 어디까지가 생각인지 알 수 없어 건드리지 않는다.
 */
final class ModelOutputFilter {

	static final String THOUGHT_START = "<|channel>";
	static final String THOUGHT_END = "<channel|>";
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
	private static final JsonMapper JSON = JsonMapper.builder().build();

	private ModelOutputFilter() {
	}

	/**
	 * 스트리밍 중에 화면에 내보낼 수 있는 본문. 아직 확정되지 않은 끝부분(표지의 앞부분, 호출문일 수 있는 글)은 뺀다.
	 * 반환값은 호출을 거듭할수록 앞부분이 변하지 않고 늘어나기만 한다.
	 */
	static String streaming(CharSequence raw) {
		String visible = withoutThought(raw.toString(), false);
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
		return withoutThought(raw.toString(), true);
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
