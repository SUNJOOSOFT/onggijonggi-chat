package com.onggijonggi.api.chat;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Class Name : MemoryChoice.java
 * Description : 다른 전문가에게 비슷한 기억이 있어 저장을 멈추고 사람에게 고르게 한 것(#617). 답변의 AnswerTrace에 남는다. 있던 기억의 문장은 남기지 않고, 보일
 *               때마다 지금 것을 읽는다.
 * @param ordinal 그 답변에서 몇 번째로 저장하려던 문장인가. 고를 때 이 값으로 가리킨다
 * @param fact 저장하려던 문장
 * @param marks 이 문장을 쓸 전문가 표시. 공통이면 common 하나다
 * @param validFrom 사용자가 말한 적용 시작일. 없으면 null이다
 * @param similar 비슷한 기억의 id
 */
record MemoryChoice(int ordinal, String fact, List<String> marks, LocalDate validFrom, List<UUID> similar) {

	/** 칸이 빠진 기록은 여기서 실패해 고를 것이 없는 답변으로 읽힌다(AnswerTrace). 그대로 두면 방의 이력이 통째로 열리지 않는다. */
	MemoryChoice {
		Objects.requireNonNull(marks);
		Objects.requireNonNull(similar);
	}
}
