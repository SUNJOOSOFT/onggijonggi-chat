package com.onggijonggi.api.chat;

import java.text.Normalizer;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Class Name : MinutesAnswer.java
 * Description : 답변이 회의록인지 가린다(#619). 회의록 스킬을 불렀거나, 부탁한 말에 "회의록"이 있거나, 대화를 정리하거나
 *               정한 것을 묻는 말에 회의록 꼴로 답했으면 그렇다. 문서를 줄인 답은 회의록 꼴로 시작하지 않아 걸리지 않는다.
 */
final class MinutesAnswer {

	private static final Pattern ASKED = Pattern.compile("정리|요약|회의|기록|결정|정해|정했|정한");

	/** 굵게, 제목, 목록 표시. "**일시:** …"처럼 꾸며 시작하는 답이 많다. */
	private static final Pattern MARKS = Pattern.compile("[*#_>|\\s-]+");

	/** 형식의 첫 줄인 일시와 참석자(ThreadConversationTool.MINUTES_GUIDE). 앞에 제목이나 인사 한 줄이 올 수 있다. */
	private static final Pattern HEAD = Pattern.compile("^.{0,80}?일시.{0,200}?참석자");

	private MinutesAnswer() {
	}

	/** @param skills 이 답변이 불러온 스킬의 이름 */
	static boolean of(String request, String answer, Set<String> skills) {
		if (skills.contains(SkillDefinitions.MEETING_MINUTES)) return true;
		String asked = Normalizer.normalize(request, Normalizer.Form.NFC);
		if (asked.contains("회의록")) return true;
		return ASKED.matcher(asked).find() && HEAD.matcher(MARKS.matcher(answer).replaceAll(" ").strip()).find();
	}
}
