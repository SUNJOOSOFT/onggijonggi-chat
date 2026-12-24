package com.onggijonggi.common.document;

/**
 * Class Name : DocumentGrade.java
 * Description : 방 문서 하나의 등급(#544). 최종 등급은 AI 판정과 사람이 정한 등급 중 높은 쪽이다. 그 규칙만으로는 권한자가 AI 판정보다
 *               낮출 수 없어, 낮출 때 확인한 판정(checked)을 함께 둔다. AI가 그보다 높게 다시 판정하면 낮추기가 풀린다.
 * @param judged  AI 판정(태깅이 꺼진 배포에서는 기본 등급). null이면 판정 전이다.
 * @param human   사람이 정한 등급. 없으면 null.
 * @param checked AI 판정보다 낮출 때 확인한 판정의 이름, 판정 전에 낮췄으면 PENDING. 낮춘 것이 아니면 null.
 */
public record DocumentGrade(Grade judged, Grade human, String checked) {

	/** 판정 전. 화면·API·chc_grd가 함께 쓰는 글자다. */
	public static final String PENDING = "PENDING";

	/** 최종 등급. 판정 전이면 null이다. 방 밖 용도에서는 null을 기밀로 다룬다. */
	public Grade settled() {
		if (lowered()) return human;
		// 판정 전에 사람이 기밀로 정했으면 판정이 무엇이든 기밀이다. 그 밖의 값은 판정이 더 높을 수 있어 아직 정할 수 없다.
		if (judged == null) return human == Grade.SECRET ? human : null;
		return human == null ? judged : Grade.max(judged, human);
	}

	/** 이보다 낮추려면 manage 권한이 필요하다. 판정 전이면 기밀로 본다. */
	public Grade floor() {
		return judged == null ? Grade.SECRET : judged;
	}

	/** target으로 바꾼 뒤의 등급. AI 판정과 같은 값이어도 남긴다 — 다음 판정이 더 낮아도 사람이 정한 값을 지킨다. */
	public DocumentGrade changedTo(Grade target) {
		return new DocumentGrade(judged, target, target.compareTo(floor()) < 0 ? name(judged) : null);
	}

	/** 등급의 이름. null이면 PENDING이다. */
	public static String name(Grade grade) {
		return grade == null ? PENDING : grade.name();
	}

	private boolean lowered() {
		if (checked == null) return false;
		if (checked.equals(PENDING)) return judged == null;
		return floor().compareTo(Grade.valueOf(checked)) <= 0;
	}
}
