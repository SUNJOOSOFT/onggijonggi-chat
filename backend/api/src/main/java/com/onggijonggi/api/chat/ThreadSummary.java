package com.onggijonggi.api.chat;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Class Name : ThreadSummary.java
 * Description : 협업방 하나의 배경 요약(이슈 #532). lastSeq까지의 대화를 훑었고, 항목은 원문 번호 순서다.
 *
 * @param lastSeq 요약하려고 훑은 마지막 메시지 번호. 아직 없으면 -1이다
 */
record ThreadSummary(long lastSeq, List<Item> items) {

	/** 항목의 종류. label은 모델이 쓰고 프롬프트에 보이는 이름이다. */
	enum Kind {
		DECISION("결정"), CORRECTION("정정"), FIGURE("수치"), TASK("할 일"), POINT("논의"), UNCLEAR("애매함"),
		OFF_WORK("업무 외"),
		/** 요약하지 못한 구간. 서버만 만든다. */
		SKIPPED("요약하지 못함");

		final String label;

		Kind(String label) {
			this.label = label;
		}

		/** 모델이 적은 종류. "할일"처럼 띄어 쓰지 않은 것도 받는다. SKIPPED는 모델이 고를 수 없다. */
		static Optional<Kind> of(String label) {
			String wanted = label.replaceAll("\\s", "");
			return Arrays.stream(values()).filter(kind -> kind != SKIPPED && kind.label.replace(" ", "").equals(wanted)).findFirst();
		}
	}

	/**
	 * 요약 항목 하나.
	 *
	 * @param category 분야. 고르지 못했으면 null이다
	 * @param firstSeq 원문의 첫 메시지 번호. lastSeq와 함께 양끝을 포함한다
	 * @param lastAt 마지막 원문의 시각. 읽을 때만 채우고 저장할 때는 null이다
	 */
	record Item(Kind kind, String topic, String category, String content, long firstSeq, long lastSeq, Instant lastAt) {

		/** 요약하지 못한 구간의 표시. */
		static Item skipped(String content, long firstSeq, long lastSeq) {
			return new Item(Kind.SKIPPED, "요약하지 못한 대화", null, content, firstSeq, lastSeq, null);
		}
	}

	/** 다음 묶음을 요약할 때 알려 주는 최근 안건. latest는 그 안건의 마지막 결정·수치이고 없으면 null이다. */
	record Topic(String name, String latest) { }

}
