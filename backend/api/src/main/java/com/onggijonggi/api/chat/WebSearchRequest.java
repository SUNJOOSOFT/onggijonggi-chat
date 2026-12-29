package com.onggijonggi.api.chat;

import java.text.Normalizer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Class Name : WebSearchRequest.java
 * Description : 메시지가 웹에서 찾아 달라는 부탁인지 글로 가린다. 부탁받은 답변이 웹 검색을 하지 못했거나 하지 않았을 때만 답변 아래에 한 줄로 알린다
 *               (WebNotice). 부탁하지 않은 답변에 그 문구가 붙으면 안 되므로, 헷갈리면 부탁이 아니라고 본다. 검색할지는 여기서 정하지
 *               않는다 — 도구를 부르는 것은 모델이다(MemoryRequest와 같다).
 */
final class WebSearchRequest {

	/** 부탁하는 끝말. "찾아줘서 고마워"(지난 일), "찾아달라고 했어"(옮긴 말), "'찾아줘'라고 쓰면"(인용)은 아니다. */
	private static final String PLEASE = "(?:" + MemoryRequest.GIVING + "|봐(?!서|도|야|요?\\s*\\?))(?!고|[\"'”’」』]?\\s*(?:라고|라는|하고))";

	/** 사이에 끼는 말의 한 글자. 문장을 넘지 않고("3.3㎡"의 점은 문장 끝이 아니다), 하지 말라는 말이나 지난 일("찾았는데")이 나오면 부탁이 아니다. */
	private static final String BETWEEN = "(?!지\\s*(?:말|마|않)|[았었했]|이미|아까)(?:[^.!?\\n]|\\.(?=\\d))";

	/** 찾는다는 말 뒤: "찾아 줘", "찾아봐 줘", "찾아서 우리 기준과 비교해 줘". "찾아서 넣은 표"처럼 이미 찾은 것을 말하면 부탁이 아니다. */
	private static final String THEN = "\\s*(?:(?:봐\\s*)?" + PLEASE
			+ "|(?:서|보고|봐서|본\\s*(?:뒤|다음|후))(?!\\s*(?:넣은|붙인|올린|만든|쓴|적은|가져온|정리한|보낸|저장한|작성한|복사한|모은|옮긴|뽑은))(?:" + BETWEEN + "){0,80}?" + PLEASE + ")";

	/** "웹에서 (무엇을) 찾아줘". "웹에서 신청하는 방법", "웹에서 등록한 계약서"처럼 다른 말을 꾸미면 부탁이 아니다. "인터넷 요금 규정 찾아줘"도 아니다. */
	private static final String FROM_WEB = "(?:웹(?:\\s*(?:사이트|검색))?|인터넷|온라인|구글|네이버)\\s*(?:에서|으로|로)"
			+ "(?:(?![는던된될할]\\s|(?<![기권제상하시])한\\s)" + BETWEEN + "){0,60}?(?:찾아|알아|(?:검색|조사|확인|조회)\\s*해)" + THEN;

	/** "웹 검색해줘", "웹 검색 좀 해서 알려줘", "구글링해줘". */
	private static final String WEB_SEARCH = "(?:(?:웹|인터넷|온라인|구글)\\s*(?:검색|서치|서칭)|구글링)(?:을|를|도)?\\s*(?:(?:좀|한\\s*번|먼저|다시|꼭)\\s*)*"
			+ "(?:해" + THEN + "|부탁\\s*(?:해(?!서|도|야|\\s*[놓둔])|드려|드립|드리|합니다))";

	private static final Pattern ASK = Pattern.compile(FROM_WEB + "|" + WEB_SEARCH);

	/** "문서에 없으면 웹에서 찾아줘"처럼 조건이 붙은 부탁. 조건에 맞지 않아 찾지 않았을 수 있어 부탁으로 보지 않는다. */
	private static final Pattern CONDITION = Pattern.compile("(?:필요하|모르|없으|부족하|모자라|나오|못\\s*찾으|안\\s*되)면");

	private static final Pattern AND_THEN = Pattern.compile("(검색|조사|확인|조회|구글링)\\s*하고");

	private WebSearchRequest() {
	}

	static boolean asks(String message) {
		String text = AND_THEN.matcher(Normalizer.normalize(message, Normalizer.Form.NFC)).replaceAll("$1해서");
		Matcher ask = ASK.matcher(text);
		while (ask.find()) {
			if (!CONDITION.matcher(text.substring(sentenceStart(text, ask.start()), ask.end())).find()) return true;
		}
		return false;
	}

	private static int sentenceStart(String text, int from) {
		int at = from;
		while (at > 0 && ".!?\n".indexOf(text.charAt(at - 1)) < 0) at--;
		return at;
	}
}
