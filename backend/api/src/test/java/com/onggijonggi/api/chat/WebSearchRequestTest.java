package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.text.Normalizer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Class Name : WebSearchRequestTest.java
 * Description : 웹에서 찾아 달라는 메시지와, 웹을 말할 뿐인 메시지를 가르는지 확인한다. 부탁하지 않은 답변에 안내가 붙지 않게 하는 규칙이다.
 */
class WebSearchRequestTest {

	@ParameterizedTest
	@ValueSource(strings = { "웹 검색해줘", "웹에서 찾아줘", "인터넷에서 찾아서 비교해줘", "웹에서 조사해서 정리해 주세요", "구글에서 검색해 봐", "웹 검색해서 알려줘", "온라인에서 확인해줄래",
			"@FIN 웹에서 찾아서 요즘 국내 출장 일비 기준 알려줘", "@FIN 웹에서 요즘 사무실 임대료 시세 찾아줘", "@FIN 웹에서 출장비 한도를 찾아서 우리 기준이랑 비교해줘", "@LAW 웹에서 찾아서 2027년 최저임금이 얼마인지 알려줘",
			"@SOL 웹 검색해서 사무실 이전할 때 챙길 것 알려줘", "@AI 인터넷에서 재택근무 도입 사례를 찾아서 정리해줘", "웹에서 강남 3.3㎡당 임대료 찾아줘", "웹 검색 좀 해줘", "웹 검색을 해서 정리해 줄 수 있어?", "웹검색 해주세요",
			"웹 검색 부탁해", "웹 검색 부탁드려요", "구글링해줘", "인터넷에서 알아봐 줘", "웹에서 찾아보고 알려줘", "웹에서 검색하고 정리해줘", "웹 검색으로 확인해줘", "웹에서 계약 기한 찾아줘",
			"아까 답은 고마워. 이번에는 웹에서 찾아줘", "출장비 기준이 궁금해.\n웹에서 찾아서 알려주세요" })
	void requestsToSearchTheWeb(String message) {
		assertThat(WebSearchRequest.asks(message)).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = { "웹 검색 없이 답해줘", "웹 검색하지 말고 문서에서 찾아줘", "웹에서 찾지 마", "웹에서 찾지 말고 알려줘", "웹 검색 되나요?", "아까 웹 검색한 거 정리해줘", "웹에서 찾은 내용인데 맞는지 봐줘", "인터넷 요금 규정 찾아줘",
			"웹에서 신청하는 방법 알려줘", "웹에서 신청하는 방법 찾아줘", "웹에서 등록한 계약서 찾아줘", "웹 검색 기록 규정 찾아줘", "규정에 웹에서 검색하라고 되어 있어?", "@FIN이 웹에서 찾았다고 했어", "웹에서 찾아줘서 고마워",
			"웹에서 찾아봤는데 없더라. 문서에서 찾아줘", "웹에서 찾아서 정리했는데 맞는지 봐줘", "웹에서 찾아서 넣은 표를 다듬어줘", "웹에서 찾아서 답하지 말고 문서로 알려줘", "웹에서 찾아달라고 했는데 왜 문서만 봤어?", "'웹에서 찾아줘'라고 쓰면 되나요?",
			"문서에 없으면 웹에서 찾아줘", "필요하면 웹 검색해줘", "웹에서 찾아봐도 돼?", "웹 검색해야 할까?", "웹 검색 결과를 요약해줘", "웹 검색 부탁해서 미안해", "웹사이트 개편 계획 정리해줘", "온라인 교육 신청 방법 알려줘", "부가세가 뭔지 두 줄로 설명해줘",
			"서류철에서 예산 편성 기준 찾아서 알려줘", "이 링크 읽고 요약해줘 https://example.com/a", "" })
	void notRequests(String message) {
		assertThat(WebSearchRequest.asks(message)).isFalse();
	}

	@Test
	void decomposedHangulIsRead() {
		assertThat(WebSearchRequest.asks(Normalizer.normalize("웹에서 찾아줘", Normalizer.Form.NFD))).isTrue();
	}

	/** 긴 글을 붙여 넣어도 오래 걸리지 않는다. */
	@Test
	void longTextIsReadQuickly() {
		String pasted = "웹에서 찾아서 ".repeat(3000);
		org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(2), () -> WebSearchRequest.asks(pasted));
	}
}
