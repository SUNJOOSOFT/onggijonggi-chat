package com.onggijonggi.api.chat;

import java.text.Normalizer;
import java.util.regex.Pattern;

/**
 * Class Name : SkillRequest.java
 * Description : 메시지가 스킬을 만들어 달라는 부탁인지 글로 가린다(#540). 모델이 도구를 부르지 않고 만들었다고 말하는 일을 막는 안내와, 만든 것이
 *               없다는 화면 문구가 이 규칙을 함께 쓴다. 만들지는 여기서 정하지 않는다 — 도구를 부르는 것은 모델이다(MemoryRequest와 같다).
 */
final class SkillRequest {

	/**
	 * "스킬로 만들어줘"처럼 스킬 바로 뒤에 만들라는 말이 오는 부탁. "스킬을 만들 수 있어?"(묻기), "스킬로 만들어줘서 고마워"(지난 일)는 부탁이
	 * 아니다. "스킬 정리해줘"는 있는 스킬을 정리해 달라는 말일 수 있어, 만들다·작성하다가 아니면 "스킬로"일 때만 본다.
	 */
	private static final Pattern ASK = Pattern.compile("스킬\\s*(?:(?:(?:초안\\s*)?(?:으로|로|을|를)?\\s*(?:(?:하나|한\\s*개|좀|바로|다시|새로)\\s*)*(?:만들어|작성\\s*해))"
			+ "|(?:(?:초안\\s*으)?로\\s*(?:(?:하나|좀|바로|다시|새로)\\s*)*(?:정리|등록|저장)\\s*해))\\s*" + MemoryRequest.ASKING);

	private SkillRequest() {
	}

	static boolean asks(String message) {
		return ASK.matcher(Normalizer.normalize(message, Normalizer.Form.NFC)).find();
	}
}
