package com.onggijonggi.api.chat;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Class Name : ConversationMarks.java
 * Description : 대화 구간 읽기 도구(이슈 #531)를 쓴 답변에서 모델이 근거로 밝힌 메시지 번호 표시 — 문장 끝의 `[[12]]`, `[[12, 15~18]]`.
 *               화면과 저장에는 남기지 않고(strip) 번호만 출처로 바꾼다(numbers). 숫자가 아닌 `[[문서 이름]]`, 날짜, 링크 `[[1]](https://…)`와
 *               코드(``` 블록과 백틱 사이) 안의 `df[[1]]`은 건드리지 않고 번호로도 세지 않는다.
 *               스트리밍 중에는 표시가 될 수 있는 끝부분(앞의 공백 포함)을 확정될 때까지 내보내지 않는다. 앞에서부터 차례로 보고 뒤의
 *               글자가 앞의 판정을 바꾸지 않으므로(코드 안인지도 앞 글자만으로 정한다), 내보낸 글은 늘어나기만 한다.
 */
final class ConversationMarks {

	private static final String NUMBER = "#?\\d{1,18}";

	private static final String ITEM = NUMBER + "(?:\\s{0,3}[~\\-–]\\s{0,3}" + NUMBER + ")?+";

	/**
	 * 번호 수에는 상한을 두지 않는다 — 모델은 번호를 수백 개 늘어놓기도 하고, 번호와 구분자만 이어지는 동안만 붙잡으므로 다른 글이 오면
	 * 바로 풀린다. 반복은 되돌아보지 않게(*+) 적어 번호가 많아도 스택이 깊어지지 않는다.
	 */
	private static final String MARK = "\\[\\[\\s{0,3}" + ITEM + "(?:\\s{0,3},\\s{0,3}" + ITEM + ")*+\\s{0,3}]](?!\\((?:https?:|mailto:|[/#.]))";

	private static final String RUN = MARK + "(?:[ \\t]{0,3},?[ \\t]{0,3}" + MARK + ")*+";

	/** 잇단 표시와 그 앞의 공백. 괄호 안에 표시뿐이면 빈 괄호가 남지 않게 괄호까지 든다. */
	private static final Pattern MARKS = Pattern.compile("[ \\t]{0,20}(?:" + RUN + "|\\((?:(?:근거|출처|참고)[ \\t]?:?[ \\t]?)?" + RUN + "[ \\t]?\\))");

	/** 번호까지 적기 시작한 표시. 다 끝난 글이 이렇게 붙잡힌 채로 끝나면 쓰다 만 표시다. */
	private static final Pattern STARTED = Pattern.compile("[ \\t]{0,20}\\[\\[\\s{0,3}#?\\d");

	private static final Pattern RANGE = Pattern.compile("(\\d{1,18})(?:\\s*[~\\-–]\\s*#?(\\d{1,18}))?");

	private ConversationMarks() {
	}

	/**
	 * from부터 뒤의 표시와 그 앞 공백을 지운다. 다 끝난 글이면 맨 끝의 쓰다 만 표시도 지운다. from 앞은 도구를 쓰기 전에 이미 내보낸
	 * 글이라 그대로 둔다.
	 */
	static String strip(String text, int from, boolean finished) {
		return scan(text, from, finished, new ArrayList<>());
	}

	/** from부터 뒤에 적힌 번호 구간을 적힌 순서대로. 번호 하나는 양끝이 같은 구간이고, 거꾸로 쓴 구간은 바로잡는다. */
	static List<SeqSpans.Span> numbers(String text, int from) {
		List<SeqSpans.Span> numbers = new ArrayList<>();
		scan(text, from, true, numbers);
		return numbers;
	}

	private static String scan(String text, int from, boolean finished, List<SeqSpans.Span> numbers) {
		if (from >= text.length()) return text;
		StringBuilder out = new StringBuilder(text.length()).append(text, 0, from);
		Matcher marks = MARKS.matcher(text);
		// 열려 있는 코드의 백틱 수. 블록은 같은 수 이상으로, 줄 안의 코드는 같은 수로 닫히거나 줄이 끝나면 닫힌다.
		int block = 0;
		int inline = 0;
		int i = 0;
		while (i < text.length()) {
			char c = text.charAt(i);
			int end = i + 1;
			if (c == '`') {
				while (end < text.length() && text.charAt(end) == '`') end++;
				int ticks = end - i;
				if (block > 0) {
					if (ticks >= block) block = 0;
				} else if (inline > 0) {
					if (ticks == inline) inline = 0;
				} else if (ticks >= 3) {
					block = ticks;
				} else {
					inline = ticks;
				}
			} else if (c == '\n') {
				inline = 0;
			} else if (i >= from && block == 0 && inline == 0 && (c == '[' || c == '(' || c == ' ' || c == '\t')) {
				boolean found = marks.region(i, text.length()).lookingAt();
				boolean open = marks.hitEnd();
				// 뒤에 글자가 더 오면 표시가 되거나 더 길어질 수 있다 — 지금은 여기까지만 내보낸다.
				if (open && !finished) return out.toString();
				if (found) {
					addNumbers(marks.group(), numbers);
					i = marks.end();
					continue;
				}
				if (open && STARTED.matcher(text).region(i, text.length()).lookingAt()) return out.toString();
			}
			if (end > from) out.append(text, Math.max(i, from), end);
			i = end;
		}
		return out.toString();
	}

	private static void addNumbers(String marks, List<SeqSpans.Span> numbers) {
		Matcher range = RANGE.matcher(marks);
		while (range.find()) {
			long first = Long.parseLong(range.group(1));
			long last = range.group(2) == null ? first : Long.parseLong(range.group(2));
			numbers.add(new SeqSpans.Span(Math.min(first, last), Math.max(first, last)));
		}
	}
}
