package com.onggijonggi.api.chat;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Class Name : SeqSpans.java
 * Description : 메시지 번호 구간의 모음(이슈 #531). 한 턴에서 읽은 구간과 읽지 못한 구간을 셈할 때 쓴다. 양끝을 포함하고,
 *               겹치거나 맞붙은 구간은 하나로 합쳐 번호 순으로 둔다. 바꾸지 않고 새로 만든다.
 */
record SeqSpans(List<Span> spans) {

	record Span(long from, long to) { }

	static final SeqSpans EMPTY = new SeqSpans(List.of());

	static SeqSpans of(long from, long to) {
		return from > to ? EMPTY : new SeqSpans(List.of(new Span(from, to)));
	}

	SeqSpans plus(SeqSpans other) {
		List<Span> sorted = new ArrayList<>(spans);
		sorted.addAll(other.spans);
		sorted.sort(Comparator.comparingLong(Span::from));
		List<Span> merged = new ArrayList<>();
		for (Span span : sorted) {
			Span last = merged.isEmpty() ? null : merged.get(merged.size() - 1);
			if (last != null && span.from() <= last.to() + 1) {
				merged.set(merged.size() - 1, new Span(last.from(), Math.max(last.to(), span.to())));
			} else {
				merged.add(span);
			}
		}
		return new SeqSpans(List.copyOf(merged));
	}

	SeqSpans minus(SeqSpans other) {
		List<Span> left = new ArrayList<>();
		for (Span span : spans) {
			long from = span.from();
			for (Span cut : other.spans) {
				if (cut.to() < from || cut.from() > span.to()) continue;
				if (cut.from() > from) left.add(new Span(from, cut.from() - 1));
				from = cut.to() + 1;
			}
			if (from <= span.to()) left.add(new Span(from, span.to()));
		}
		return new SeqSpans(List.copyOf(left));
	}

	boolean contains(long seq) {
		return spans.stream().anyMatch(span -> span.from() <= seq && seq <= span.to());
	}
}
