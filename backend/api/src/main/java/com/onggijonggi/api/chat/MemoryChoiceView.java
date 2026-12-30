package com.onggijonggi.api.chat;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Class Name : MemoryChoiceView.java
 * Description : 답변 아래에서 고르게 하는 것 하나(#617). 뜻은 MemoryChoice와 같고 비슷한 기억의 지금 문장이 있다. WS chat.answer의 끝 프레임과
 *               이력(MsgItem)이 같은 모양을 쓴다.
 * @param startsOn 부탁한 사람이 말한 적용 시작일. 말하지 않았으면 null이다
 * @param memories 고를 수 있는 비슷한 기억. shared면 비어 있다
 * @param shared 이미 함께 쓰기로 해서 고를 것이 없는가
 * @param choosable 받는 사람이 고를 수 있는가. 저장을 부탁한 사람뿐이다. 고를 때 서버가 다시 확인한다
 */
public record MemoryChoiceView(int ordinal, String fact, List<String> marks, LocalDate startsOn, List<Memory> memories, boolean shared, boolean choosable) {

	/** @param agents 지금 쓰는 전문가 @param startsOn 아직 시작하지 않았으면 그 시작일 @param together 함께 쓰거나 바꾸면 쓸 전문가 */
	public record Memory(UUID id, String fact, List<String> agents, LocalDate savedOn, LocalDate startsOn, List<String> together) {
	}

	MemoryChoiceView notChoosable() {
		return new MemoryChoiceView(ordinal, fact, marks, startsOn, memories, shared, false);
	}
}
