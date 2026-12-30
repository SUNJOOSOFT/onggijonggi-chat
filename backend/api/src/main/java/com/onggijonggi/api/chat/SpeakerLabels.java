package com.onggijonggi.api.chat;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Class Name : SpeakerLabels.java
 * Description : 협업방 대화를 모델에 넘길 때 메시지 앞에 붙이는 이름표(이슈 #530) — `[12/21 14:03 황정민 대리]`.
 *               누가 말했는지가 없으면 모델이 다른 전문가의 답과 멘션에 끌려 자기 역할을 착각한다.
 *               모델이 답변 첫머리에 이름표를 흉내 내면 ModelOutputFilter가 지운다.
 *
 * @param zone 시각을 적을 시간대 — AI를 부른 사람의 브라우저 시간대(CurrentTimeTool.zoneOf)
 * @param now 턴을 부른 시각. 올해가 아닌 메시지에만 연도를 붙이는 기준이다
 */
record SpeakerLabels(ZoneId zone, Instant now) {

	/** 시스템 메시지 맨 앞에 두는 형식 안내. */
	static final String GUIDE = "메시지 앞 [ ]는 보낸 사람과 시각 표시이며, 답변에는 붙이지 않는다.";

	/** 저장 표시의 첫머리. */
	static final String SAVE_MARK = SaveMemoryTool.NAME;

	/** 스킬 초안 표시의 첫머리. */
	static final String DRAFT_MARK = DraftSkillTool.NAME + "로 만든 초안";

	static final String UNKNOWN = "알 수 없는 참여자";

	private static final DateTimeFormatter THIS_YEAR = DateTimeFormatter.ofPattern("MM/dd HH:mm");

	private static final DateTimeFormatter OTHER_YEAR = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm");

	/** 사람이 쓴 메시지. name이 없으면 "알 수 없는 참여자"로 적는다. 여러 줄인 첨부는 이름표 아래 줄부터 온다. */
	String human(String name, Instant at, String body, boolean withFiles) {
		return "[" + humanLabel(name, at) + "]" + (withFiles ? "\n" : " ") + body;
	}

	/** 사람 이름표의 대괄호 안 글(`12/21 14:03 황정민 대리`). 대화 출처의 제목으로도 쓴다(이슈 #531). */
	String humanLabel(String name, Instant at) {
		// 이름은 사용자가 바꿀 수 있는 값이라 이름표를 닫거나 줄을 바꾸는 글자, 전문가로 보이게 하는 앞머리 @를 뺀다.
		String shown = name == null ? ""
				: name.replaceAll("[\\[\\]\\p{C}\\p{Zl}\\p{Zp}]", " ").replaceFirst("^[@\\s]+", "").strip();
		return time(at) + " " + (shown.isEmpty() ? UNKNOWN : shown);
	}

	/** 지금 부른 쪽이 예전에 한 답. */
	String own(Agent agent, Instant at, String body) {
		return "[" + time(at) + " " + mention(agent) + "]\n" + body;
	}

	/** 지금 부르지 않은 다른 전문가(또는 `@AI`)가 한 답. */
	String other(Agent agent, Instant at, String body) {
		return "[" + answerLabel(agent, at) + "]\n" + body;
	}

	/** 다른 전문가 답 이름표의 대괄호 안 글(`12/21 14:05 @FIN의 답변`). */
	String answerLabel(Agent agent, Instant at) {
		return time(at) + " " + mention(agent) + "의 답변";
	}

	/** 이름표에 적는 시각. 올해가 아니면 연도를 붙인다. */
	String time(Instant at) {
		ZonedDateTime time = at.atZone(zone);
		boolean thisYear = time.getYear() == now.atZone(zone).getYear();
		return (thisYear ? THIS_YEAR : OTHER_YEAR).format(time);
	}

	private static String mention(Agent agent) {
		return "@" + nameOf(agent);
	}

	/** 이름표에 적는 AI의 이름. agent가 null이면 역할 없는 `@AI`다. */
	static String nameOf(Agent agent) {
		return agent == null ? "AI" : agent.name();
	}

	/**
	 * 앞 답변이 기억을 저장했는지(이슈 #541) 이름표 아래 줄에 적는 표시. 도구로 저장한 것과 말만 한 것을 모델이 가릴 수 있게 한다. 적을 것이 없으면
	 * null이다. 모델이 흉내 내면 이름표처럼 ModelOutputFilter가 지운다.
	 * @param offered 화면에서 고르게 한 답변인가(이슈 #617). 바로 함께 쓰게 됐으면 이 답변이 저장한 기억이 없어, 저장한 것이 없다고 하면 틀린 말이 된다
	 */
	static String saved(List<MemoryView> memories, boolean nothingSaved, boolean offered) {
		if (memories.isEmpty() && offered) return "[" + SAVE_MARK + "로 저장하지 않고 화면에서 고르게 함. 고른 결과는 여기에 없음]";
		if (memories.isEmpty()) return nothingSaved ? "[" + SAVE_MARK + "로 저장한 기억 없음]" : null;
		return memories.stream().map(SpeakerLabels::saved).collect(Collectors.joining("; ", "[" + SAVE_MARK + "로 저장: ", "]"));
	}

	private static String saved(MemoryView memory) {
		// 문장은 다른 전문가의 기억이라 적지 않는다.
		if (memory.share() && memory.status().equals("CONFIRMED")) return "(다른 전문가의 기억을 함께 쓰기로 함)";
		if (memory.share() && memory.status().equals("CANDIDATE")) return "(다른 전문가의 기억을 함께 쓰게 해 달라고 승인 요청함)";
		// 취소·반려·만료된 문장은 다시 보이지 않는다 — 맞는 사실로 읽힐 수 있다.
		String state = switch (memory.status()) {
			case "CONFIRMED" -> "확정";
			case "CANDIDATE" -> "승인 요청";
			case "REPLACED" -> "새 기억으로 대체됨";
			default -> null;
		};
		if (state == null) return memory.status().equals("CANCELLED") ? "(취소된 기억)" : "(쓰지 않는 기억)";
		return quoted(memory.fact()) + " (" + state + ")";
	}

	/** 앞 답변이 스킬 초안을 만들었는지(이슈 #540) 적는 표시. saved와 같은 까닭으로 붙이고, 적을 것이 없으면 null이다. */
	static String drafted(SkillDraftView draft, boolean nothingDrafted) {
		if (draft == null) return nothingDrafted ? "[" + DRAFT_MARK + " 없음]" : null;
		return "[" + DRAFT_MARK + ": " + quoted(draft.label()) + (draft.waiting() ? " (승인 대기)]" : " (관리자 확인을 마침)]");
	}

	/** 표시를 닫거나 줄을 바꾸는 글자를 뺀다. */
	private static String quoted(String text) {
		return "\"" + text.replaceAll("[\\[\\]\\p{C}\\p{Zl}\\p{Zp}]", " ").replace('"', '\'') + "\"";
	}
}
