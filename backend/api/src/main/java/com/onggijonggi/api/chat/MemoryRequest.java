package com.onggijonggi.api.chat;

import java.text.Normalizer;
import java.util.regex.Pattern;

/**
 * Class Name : MemoryRequest.java
 * Description : 메시지가 기억 저장을 부탁하는지 글로 가린다(#541). 모델이 도구를 부르지 않고 저장했다고 말하는 일을 막는 안내와, 저장한 것이
 *               없다는 화면 문구가 이 규칙을 함께 쓴다. 저장 부탁이면 기억과 견줄 문서를 미리 찾지 않는다(ThreadMessageDispatcher). 저장할지는 여기서 정하지 않는다 — 도구를 부르는 것은 모델이다.
 */
final class MemoryRequest {

	/** 해 달라는 말: "줘", "주세요", "줄래", "달라". 웹 검색 부탁(WebSearchRequest)과 함께 쓴다. */
	static final String GIVING = "줘(?!서|도|야)"
			+ "|주(?:세요|셔|십시오|시겠|시면|시고|실|라|겠|면|길|고(?!\\s*있))|줄\\s*(?:래|수)|달라";

	/** "기억해", "만들어" 뒤에 와서 부탁이 되는 말. 스킬 만들기(SkillRequest, #540)와 함께 쓴다. */
	static final String ASKING = "(?:" + GIVING + "|둬(?!서|도|야)|두(?:세요|셔|십시오|라|자|고(?!\\s*있))|놔(?!서|도|야)|놓(?:으세요|아)|라"
			+ "|(?=[.!~,…]|\\R|\\z))";

	/**
	 * "기억해"로 이어지는 부탁. "기억해?"(묻기), "기억해야"·"기억해서"·"기억해 낸"(다른 말), "기억해 줘서 고마워"(지난 일)는 부탁이 아니다.
	 */
	private static final Pattern ASK = Pattern.compile("기억\\s*해\\s*" + ASKING);

	/** 비슷한 기억을 어떻게 할지 물은 뒤의 답. */
	private static final Pattern DECISION = Pattern.compile("대체|바꿔|바꾸|교체|따로|둘\\s*다|남겨|저장");

	private MemoryRequest() {
	}

	static boolean asks(String message) {
		return ASK.matcher(text(message)).find();
	}

	/** 앞 답변이 대체할지 물었을 때, 그 답으로 읽히는가. 물은 적이 없는 방에서는 쓰지 않는다. */
	static boolean decides(String message) {
		return DECISION.matcher(text(message)).find();
	}

	private static String text(String message) {
		return Normalizer.normalize(message, Normalizer.Form.NFC).strip();
	}
}
