package com.onggijonggi.api.chat;

import java.text.Normalizer;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Class Name : WebSearchRequest.java
 * Description : 메시지가 웹에서 찾아 달라는 부탁인지 글로 가린다. 부탁받은 답변이 웹 검색을 하지 못했거나 하지 않았을 때 답변 아래에 한 줄로 알린다
 *               (WebNotice). 부탁하지 않은 답변에 그 문구가 붙으면 안 된다. 그래서 부탁의 흔한 모양만 받아들이고, 웹을 말할 뿐인 글과 헷갈리면
 *               부탁이 아니라고 본다 — "웹에서 환율 확인해줘"처럼 흔한 부탁도 놓친다. 검색할지는 여기서 정하지 않는다. 모델에 부탁이면 검색
 *               도구를 먼저 부르라고 알리는 데에는 더 넓게 보는 mayAsk를 쓴다 — 부탁인지는 모델이 가린다.
 */
final class WebSearchRequest {

	private static final String WEB = "(?<![가-힣A-Za-z])(?<!(?:사내|내부|회사)\\s?)(?:웹|인터넷|온라인|구글|네이버)";

	/** 이보다 긴 문장은 부탁으로 보지 않는다. 띄어쓰기나 마침표 없이 붙여 넣은 표·목록이다. 아래 식은 글이 길면 스택이 넘친다. */
	private static final int LONGEST_SENTENCE = 300;

	/**
	 * 한 메시지를 가리느라 글자를 읽는 횟수. 넘으면 부탁이 아니라고 본다. 짧은 글도 모양에 따라 아래 식이 몇 초씩 걸릴 수 있는데, 답변을 끝내는
	 * 길에서 부르므로 그러면 그 방의 답변이 늦게 끝난다. 보통 메시지는 수천 번이면 끝난다.
	 */
	private static final int MOST_READS = 200_000;

	private static final String SOFTLY = "(?:(?:좀|한\\s*번|먼저|다시|꼭|직접|빨리|얼른)\\s*)*";

	/** 부탁이 여기서 끝난다. 뒤에 다른 말이 이어지면("찾아줘 버튼", "찾아줘라고 쓰면") 부탁이 아닐 수 있다. */
	private static final String END = "(?=\\s*(?:$|[^\\s가-힣A-Za-z0-9\"'”’」』]|고마|감사|부탁|표로|짧게|간단|자세|\\d+\\s*줄))";

	private static final String PLEASE = "\\s*(?:(?:봐\\s*)?(?:줘(?:요|봐요?|라)?|주(?:세요|십시오|라|시겠어요|시겠습니까|시길|길|실래요?|실까요|실\\s*수\\s*있(?:나요|을까요|어요|습니까|으세요))"
			+ "|줄\\s*(?:래요?|수\\s*있(?:어요?|나요?|니|을까요?)))" + END + "|(?:봐\\s*)?주시?면\\s*(?:좋|고맙|감사|돼|됩)|봐(?:요|라)?" + END + "(?!\\s*\\?))";

	private static final String FIND = "(?:찾아|알아(?=\\s*(?:봐|보))|(?:검색|조사|서치)(?:을|를)?\\s*" + SOFTLY + "해)";

	/** 찾은 것으로 해 달라는 일. 다듬기·확인처럼 이미 있는 글을 두고 하는 부탁은 넣지 않는다. */
	private static final String THEN_DO = "(?<![가-힣])(?:알려|보여|말해|만들어|써|적어|뽑아|골라|가르쳐|넣어"
			+ "|(?:정리|비교|요약|설명|답|답변|대답|분석|추천|작성|계산|기억|저장|공유|보고)(?:을|를)?\\s*(?:좀\\s*)?해)";

	/** "찾아 줘"이거나 "찾아서 (무엇을) 알려 줘"다. */
	private static final String ASKED = "(?:" + PLEASE + "|(?:서|보고|봐서|주고)(?=[\\s,])(?<then>.{0,80}?)" + THEN_DO + PLEASE + ")";

	private static final String ASK_FOR_IT = "\\s*" + SOFTLY + "부탁\\s*(?:해요?|드려요?|드립니다|드리겠습니다|드릴게요|합니다|할게요?)" + END;

	/** 부탁의 모양: "웹에서 (무엇을) 찾아줘", "인터넷 찾아봐 줘", "웹 검색해서 (무엇을) 알려줘", "웹 검색 부탁해", "웹 검색으로 (무엇을) 알려줘". */
	private static final List<Pattern> ASKS = Stream.of(
			WEB + "에서(?:만|도)?\\s+(?<what>(?:\\S+\\s+){1,8}?)" + SOFTLY + "(?:" + FIND + ASKED + "|(?:검색|조사)" + ASK_FOR_IT + ")",
			WEB + "\\s*(?:에서|에|으로|로|검색으로)?(?:만|도)?\\s*" + SOFTLY + "(?:(?:" + FIND + "|(?:확인|조회)\\s*해)" + ASKED + "|(?:검색|서치|조사)" + ASK_FOR_IT + ")",
			"구글링(?:을|를)?\\s*" + SOFTLY + "(?:해" + ASKED + "|" + ASK_FOR_IT + ")",
			WEB + "\\s*검색으로(?=\\s)(?<then>.{0,80}?)" + THEN_DO + PLEASE).map(Pattern::compile).toList();

	/** "찾고 정리해줘", "찾은 다음 알려줘"를 "찾아서"로 읽는다. */
	private static final Pattern AND_THEN = Pattern.compile("(찾)(?:고|은\\s*(?:다음|뒤|후)에?)(?=[\\s,])|(검색|조사|확인|조회|구글링)\\s*(?:하고|한\\s*(?:다음|뒤|후)에?)(?=[\\s,])");

	private static final Pattern QUOTED = Pattern.compile("\"[^\"\\n]*\"|'[^'\\n]*'|“[^“”]*”|‘[^‘’]*’|「[^「」]*」|『[^『』]*』");

	/** 글이나 화면의 문구를 다듬어 달라는 메시지는 그 글 안에 "웹에서 찾아 주세요"가 들어 있을 수 있다. */
	private static final Pattern ABOUT_WORDING = Pattern.compile("다듬|교정|윤문|맞춤법|오타|번역|문구|안내문|답장|버튼|프롬프트");

	/** "없으면", "없을 때만"처럼 조건을 거는 말. */
	private static final String IF = "(?<![화측도서지전표])면(?:은)?(?=[\\s,])|거든|경우|때만|때에만|[을를할될]\\s*시(?:에|에만|엔)?\\s|필요\\s*시";

	/** "문서에 없으면", "없을 때만", "모르는 건"처럼 조건이 붙은 부탁. 조건에 맞지 않아 찾지 않았을 수 있다. */
	private static final Pattern CONDITION = Pattern.compile(IF
			+ "|(?:없|모르|모를|모자|부족|애매|필요|막히|막힐|않|못|안)\\S*(?:\\s*\\S+[을를할될될올])?\\s*(?:때|건|것|거|게|내용|부분|정보|자료|점)");

	/** 하지 말라는 말, 다른 곳에서 찾으라는 말, 이어지는 절. 이름에 나와도("좋은 식당", "몇 군데") 헷갈려 부탁으로 보지 않는다. */
	private static final Pattern NOT_A_NAME = Pattern.compile("말고|말|아니\\S*|아닌|대신|빼고|없\\S*|필요\\S*|이미|아까|안|못|\\S+에서|\\S*(?:데|지만|니까|면서|거나|든지|려고|다가"
			+ "|[아어여해러]서|하고|되고|[아어해되봐가]도|(?:는|은|한|을|할|될|린|운)지|은|는)");

	/** "찾아서" 뒤에서 이미 끝난 일이나 하지 말라는 말. "한도는", "있는지"는 괜찮다. */
	private static final Pattern NOT_NEXT = Pattern.compile("말고|아니\\S*|대신|이미|아까|\\S*(?:데|지만|니까|(?:하|되|있|없|받|찾|주|오|쓰|맞|같|만드|모르|나오|쓰이|들어가)는|[받찾넣적모뽑담읽묶붙]은)");

	/** 끝소리가 ㄴ·ㄹ이지만 뒷말을 꾸미는 동사("산", "받은", "보낼")가 아닌 말. 여기 없으면 동사로 본다. */
	private static final Pattern NOT_A_VERB = Pattern.compile("[^가-힣].*|전|연|월|일|달|타|한|올|물|술|쌀|현|원|단|총|돈|모든|지난|어떤|이런|그런|다른|새로운|비슷한|적절한|적당한|중요한"
			+ "|간단한|유명한|저렴한|대한|관한|위한|쉬운|서울|\\S*겨울|(?:\\S\\S+)?(?:기|권|시)한|제한|상한|하한|북한|(?:역|분)할|재난|도난"
			+ "|\\S+(?:적인|국민|[년건원안관견문권번편단반판분선련천민론헌현환군근균연언순윤존션턴폰톤율률월술물발설출결절철델텔널글필털활별열벌달말얼셀룰툴몰])"
			+ "|\\S+(?<![아어라나려]|져)간|\\S+(?<![아어해라여]|져)[진질]|\\S+(?<![하내오가])신|\\S+(?<![아어려해내여])준|\\S+(?<![아어해써려와봐])본|\\S+(?<!비)산|\\S+(?<!른)전"
			+ "|\\S+(?<![보쓰붙높줄들늘모먹쌓])일|\\S+(?<![하보가오주으드계])실|\\S+(?<![려내해어아])줄|\\S+(?<![보쓰붙높줄들늘모먹쌓직중섞녹])인");

	/** 웹을 찾을 곳으로 말하는가. "온라인 교육비", "인터넷 회선"처럼 뒷말을 꾸미기만 하면 아니다. */
	private static final Pattern PLACE = Pattern.compile(WEB + "(?:에서|서|에|이?든|으로|로|을|를|도|만|\\s*(?:좀\\s*)?(?:검색|서치|조사|조회|찾|뒤져|뒤지|알아|확인|자료|정보|뉴스|쇼핑몰))|구글링");

	private static final Pattern CONDITIONAL = Pattern.compile(IF);

	/** 나중에 할 일을 적어 달라는 말. "웹에서 뉴스를 찾아 요약하는 절차를 문서로 정리해줘"는 지금 찾아 달라는 말이 아니다. */
	private static final Pattern STEPS = Pattern.compile("절차(?:서|(?:를|로)\\s*(?:문서|정리|만들|작성|써|적))");

	private static final Pattern LOOK_FOR = Pattern.compile("찾|검색|서치|구글링|조사|조회|뒤져|뒤지|알아\\s*(?:봐|보)|확인\\s*(?:좀\\s*)?(?:해|부탁)");

	private WebSearchRequest() {
	}

	/**
	 * 웹에서 찾아 달라는 부탁일 수 있는가. 웹을 찾을 곳으로 말하고 찾는다는 말이 있으면 참이라, 부탁이 아닌 글도 들어온다. 웹을 말하기만 하는
	 * 글("웹으로 배포하기 전에 볼 점검표", "취업규칙에서 인터넷 사용 조항 찾아줘")이나 조건을 붙인 글("모르겠으면 구글에서 찾아봐도 돼")까지 넣으면
	 * 모델이 필요 없는 검색을 한다.
	 */
	static boolean mayAsk(String message) {
		String text = Normalizer.normalize(message, Normalizer.Form.NFC);
		Matcher place = PLACE.matcher(text);
		return place.find() && LOOK_FOR.matcher(text).find() && !STEPS.matcher(text).find()
				&& !CONDITIONAL.matcher(sentenceBefore(text, place.start())).find();
	}

	private static String sentenceBefore(String text, int end) {
		int start = end;
		while (start > 0 && ".!?\n".indexOf(text.charAt(start - 1)) < 0) start--;
		return text.substring(start, end);
	}

	static boolean asks(String message) {
		String text = QUOTED.matcher(Normalizer.normalize(message, Normalizer.Form.NFC)).replaceAll("인용");
		if (ABOUT_WORDING.matcher(text).find()) return false;
		List<String> sentences = Stream.of(AND_THEN.matcher(text).replaceAll(found -> found.group(1) != null ? "찾아서" : found.group(2) + "해서")
				.split("(?<=[!?\\n])|(?<=\\.)(?!\\d)")).map(String::strip).filter(sentence -> !sentence.isEmpty()).toList();
		// 긴 글을 붙여 넣은 메시지에서는 부탁이 앞이나 뒤에 있다. 가운데는 붙여 넣은 글이다.
		int[] reads = { 0 };
		try {
			return Stream.concat(sentences.stream().limit(2), sentences.stream().skip(Math.max(2, sentences.size() - 2)))
					.filter(sentence -> sentence.length() <= LONGEST_SENTENCE).anyMatch(sentence -> asksIn(new Counted(sentence, reads)));
		} catch (TooManyReads e) {
			return false;
		}
	}

	/** 식이 읽은 횟수를 세는 글. 자바의 정규식은 시간을 제한할 수 없어 글자를 주는 쪽에서 멈춘다. */
	private record Counted(String text, int[] reads) implements CharSequence {

		@Override
		public char charAt(int index) {
			if (++reads[0] > MOST_READS) throw new TooManyReads();
			return text.charAt(index);
		}

		@Override
		public int length() {
			return text.length();
		}

		@Override
		public Counted subSequence(int start, int end) {
			return new Counted(text.substring(start, end), reads);
		}

		@Override
		public String toString() {
			return text;
		}
	}

	private static final class TooManyReads extends RuntimeException {

		private TooManyReads() {
			super(null, null, false, false);
		}
	}

	private static boolean asksIn(Counted sentence) {
		for (Pattern ask : ASKS) {
			Matcher found = ask.matcher(sentence);
			while (found.find()) {
				if (!CONDITION.matcher(sentence.subSequence(0, found.start())).find()
						&& words(found, "what").noneMatch(word -> NOT_A_NAME.matcher(word).matches() || past(word) || verb(word, true))
						&& words(found, "then").noneMatch(word -> NOT_NEXT.matcher(word).matches() || past(word) || verb(word, false))) return true;
			}
		}
		return false;
	}

	private static Stream<String> words(Matcher found, String group) {
		if (!found.pattern().pattern().contains("(?<" + group + ">") || found.group(group) == null) return Stream.empty();
		return Stream.of(found.group(group).split("[\\s,·/()~]+")).filter(word -> !word.isEmpty());
	}

	/** "샀는데", "보냈던"처럼 지난 일을 말하는가. "있는지", "하겠다"는 아니다. */
	private static boolean past(String word) {
		return word.chars().anyMatch(letter -> lastSound(letter) == 20 && letter != '있' && letter != '겠');
	}

	/** 뒷말을 꾸미는 동사인가: "산 비품", "받은 계약서", "보낼 메일". 앞날("챙길 것")은 withFuture일 때만 본다. */
	private static boolean verb(String word, boolean withFuture) {
		char letter = word.charAt(word.length() - 1);
		boolean object = letter == '을' && !word.matches("[받찾있없적넣읽먹남같많작잡얻묻믿닫입앉않싫맞]을") || letter == '를';
		boolean topic = letter == '은' || letter == '는';
		int sound = lastSound(letter);
		return !object && !topic && (sound == 4 || withFuture && sound == 8) && !NOT_A_VERB.matcher(word).matches() || word.matches("\\S*던");
	}

	/** 한글 글자의 끝소리 번호(ㄴ 4, ㄹ 8, ㅆ 20). 한글이 아니면 -1이다. */
	private static int lastSound(int letter) {
		return letter < '가' || letter > '힣' ? -1 : (letter - '가') % 28;
	}
}
