package com.onggijonggi.api.web;

import java.net.URLDecoder;
import java.text.Normalizer;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Class Name : WebLeakGuard.java
 * Description : 웹 검색어·웹 읽기 주소로 사내 문서 내용이 밖으로 나가기 직전의 규칙 검사(이슈 #445 1단계). 턴마다 새로 만든다 —
 *               그 턴 프롬프트에 들어간 문서 근거가 턴마다 다르다. 근거는 넷으로 모은다: 모델이 방 문서와 서류철(이슈 #537)을 검색해 받은 청크 원문,
 *               턴 처음부터 프롬프트에 있는 고정 문서의 파일명·요약과 서류철의 이름, 회사 지침(이슈 #534), 조직 스킬(이슈 #540)이다.
 *               막는 것은 네 가지다. ① 문서 근거 글귀가 OVERLAP_CHARS자 이상 이어서 검색어·주소에 들어 있다. ② 주민등록번호·전화번호·
 *               이메일 형태가 있다. ③ 고정 문서의 파일명(확장자 뺀 이름)이나 서류철의 이름이 들어 있다. ④ 문서 근거의 짧은 문장(MIN_SENTENCE_CHARS자 이상,
 *               OVERLAP_CHARS자 미만) 하나가 통째로 들어 있다 — 짧은 조항은 문장 전체가 ①의 길이에 못 미쳐, 그대로 옮겨도 통과했다
 *               (#468 화면 확인). 조항 제목("제2조(회원)")·근거 머리표("[파일 제2조]")·앞머리 번호는 떼고 본다.
 *               사용자가 직접 쓴 글은 사내 정보가 아니다 — 사용자 발화에도 있는 글귀·번호·이름은 막지 않는다(사용자가 방 문서 용어로
 *               웹 검색을 부탁한 경우를 오탐하지 않으려고).
 *               이 턴의 웹 검색 결과로 받은 주소는 개인정보 형태 검사에서 뺀다 — 밖에서 받은 주소라, 기사 번호·타임스탬프 같은 숫자가
 *               전화번호·주민등록번호 형태와 맞아도 사내 정보가 아니다(#468 리뷰). 문서 겹침·파일명 검사는 그대로 한다.
 *               비교는 유니코드를 NFKC로 맞춘 뒤 글자·숫자만 남기고 소문자로 맞춘 글로 한다(공백·구두점 차이와, 맥에서 올린 파일명처럼
 *               자모가 나뉜 글, 전각 숫자·영문을 같은 글로 본다). 개인정보 형태도 NFKC로 맞춘 글에서 찾고, 전화번호는 +82 형식과
 *               구분자 앞뒤 공백도 잡는다(#468 독립 리뷰). 웹 읽기 주소는 퍼센트 인코딩을 풀어 비교한다.
 *               막으면 사유 문장을 돌려준다. 사유에는 검색어·주소·근거를 싣지 않고, 로그에는 규칙 이름만 남긴다.
 *               다루지 않는 것(2단계 이후): 의미상 사내 정보인지 보는 LLM 가드, 이전 턴 AI 답변과의 겹침.
 */
public final class WebLeakGuard {

	/** 문서 근거와 이만큼(글자·숫자 기준) 이어서 겹치면 막는다. 한글로 대략 한 문장이라, 붙여 넣은 조항을 잡는 보수적인 값이다. */
	public static final int OVERLAP_CHARS = 20;
	/** 파일명은 이보다 짧으면 비교하지 않는다("규정.docx"가 있다고 "규정"이 든 검색을 모두 막지 않게). */
	static final int MIN_NAME_CHARS = 4;
	/** 문서 근거의 문장이 이만큼 이상이면, 검색어에 통째로 들어 있을 때 OVERLAP_CHARS보다 짧아도 막는다. 짧은 일반 표현까지 막지 않을 만큼 둔다. */
	static final int MIN_SENTENCE_CHARS = 10;
	/** 문장 경계 — 마침표·물음표·느낌표 뒤 공백, 또는 줄바꿈. "1.5"·"규정.docx"처럼 뒤에 공백이 없는 점은 나누지 않는다. */
	private static final Pattern SENTENCE_BREAK = Pattern.compile("(?<=[.!?。])\\s+|\\R+");
	/** 문장 앞의 근거 머리표("[휴가규정.docx 제12조]")와 조항 제목("제2조(회원)", "제3조의2") — 문장 비교에서 뗀다. */
	private static final Pattern LEADING_LABEL = Pattern.compile(
			"^\\s*(?:\\[[^\\]]*]\\s*)*(?:제\\s*\\d+\\s*조(?:\\s*의\\s*\\d+)?\\s*(?:\\([^)]*\\))?)?");
	/** 문장 앞머리의 번호 하나(항·호, 번호 매기기, 원 문자). 문장 비교에서 한 겹씩 뗀다. */
	private static final Pattern LEADING_NUMBER = Pattern.compile("^[^\\p{L}\\p{N}]*(?:[\\u2160-\\u217F\\u2460-\\u24FF\\u2776-\\u2793\\u3200-\\u32BF]"
			+ "|제?\\s*\\d+\\s*[편장절관조항호목](?:\\s*의\\s*\\d+)?\\s*(?:\\([^)]*\\))?|\\d{1,3}(?:[-.]\\d{1,3})+(?=\\s)"
			+ "|(?:\\d{1,3}(?:[-.]\\d{1,3})*|\\p{L}|[ivxIVX]{2,4})\\s*[.)\\]>:](?!\\d))");
	/** 앞머리 번호를 떼는 최대 겹 수("1) 가) …"). */
	private static final int MAX_NUMBERS = 4;

	private static final Pattern RESIDENT_ID = Pattern.compile("(?<!\\d)\\d{6}\\s*-?\\s*[1-4]\\d{6}(?!\\d)");
	private static final Pattern PHONE = Pattern.compile(
			"(?<![\\d+])(?:\\+82[-. ]*0?|0)\\d{1,2}\\s*[-.]?\\s*\\d{3,4}\\s*[-.]?\\s*\\d{4}(?!\\d)");
	private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");

	private static final String SEARCH_REFUSAL = "이 검색어에는 이 방의 사내 문서 내용이나 개인정보가 들어 있는 것으로 보여 웹으로 보내지 않았다. "
			+ "사내 내용을 빼고 누구나 알 수 있는 일반적인 말로 검색어를 다시 쓰거나, 웹 검색 없이 방 문서 근거로 답한다. "
			+ "사용자에게는 사내 정보를 지키려고 그 내용은 웹에서 검색하지 않았다고 알린다.";
	private static final String FETCH_REFUSAL = "이 주소에는 이 방의 사내 문서 내용이나 개인정보가 들어 있는 것으로 보여 읽지 않았다. "
			+ "사내 내용이 든 주소는 읽지 않는다. 사용자에게는 사내 정보를 지키려고 그 주소는 열지 않았다고 알린다.";

	private static final JsonMapper JSON = JsonMapper.builder().build();

	/** 막은 이유. category는 로그에 남기는 규칙 이름이고, message는 모델에 돌려줄 사유 문장이다. */
	public record Refusal(String category, String message) { }

	/** 방 문서 근거(청크 원문·요약). 글자·숫자만 남긴 글이다. 도구 실행 스레드가 쓰고 다른 스레드가 읽는다. */
	private final List<String> evidence = new CopyOnWriteArrayList<>();
	/** 방 문서 근거의 짧은 문장(글자·숫자만, MIN_SENTENCE_CHARS자 이상 OVERLAP_CHARS자 미만). 긴 문장은 evidence의 겹침 검사가 잡는다. */
	private final Set<String> sentences = ConcurrentHashMap.newKeySet();
	/** 고정 문서 파일명에서 확장자를 뺀 이름과 서류철의 이름(글자·숫자만). */
	private final List<String> names = new CopyOnWriteArrayList<>();
	/** 사용자가 직접 쓴 글(글자·숫자만). */
	private volatile List<String> userTexts = List.of();
	/** 이 턴의 웹 검색 결과로 받은 주소인지(WebTools.key로 맞춘 값을 받는다). 웹 도구가 허락 목록에 넣는 값과 같은 것을 본다. */
	private final Predicate<String> searchedUrl;

	/** 웹 검색 결과 주소를 따로 빼지 않는 가드. */
	public WebLeakGuard() {
		this(key -> false);
	}

	/** searchedUrl: 이 턴의 웹 검색 결과 주소인지 — 보통 그 턴의 WebSources::searchedUrl이다. */
	public WebLeakGuard(Predicate<String> searchedUrl) {
		this.searchedUrl = searchedUrl;
	}

	/** 사내 글을 더한다 — 모델이 받은 검색 청크, 프롬프트에 실은 문서 요약과 회사 지침, 조직 스킬. */
	public void addEvidence(String text) {
		if (text == null) return;
		String squashed = squash(text);
		if (squashed.length() >= OVERLAP_CHARS) evidence.add(squashed);
		for (String sentence : SENTENCE_BREAK.split(text)) {
			String body = LEADING_LABEL.matcher(sentence).replaceFirst("");
			addSentence(body);
			// 번호처럼 보여도 본문일 수 있어, 떼기 전의 글도 그대로 두고 뗀 글을 더한다.
			for (int i = 0; i < MAX_NUMBERS; i++) {
				Matcher number = LEADING_NUMBER.matcher(body);
				if (!number.find()) break;
				body = body.substring(number.end());
				addSentence(body);
			}
		}
	}

	private void addSentence(String sentence) {
		String squashed = squash(sentence);
		if (squashed.length() >= MIN_SENTENCE_CHARS && squashed.length() < OVERLAP_CHARS) sentences.add(squashed);
	}

	/** 고정 문서의 파일명을 더한다. */
	public void addFileName(String fileName) {
		if (fileName == null) return;
		int dot = fileName.lastIndexOf('.');
		addTitle(dot > 0 ? fileName.substring(0, dot) : fileName);
	}

	/** 서류철의 이름을 더한다. 파일명이 아니라 점 뒤를 떼지 않는다 — 떼면 "2026.1 급여 규정"이 "2026"이 되어 상관없는 검색까지 막는다. */
	public void addTitle(String title) {
		String squashed = squash(title);
		if (squashed.length() >= MIN_NAME_CHARS && !names.contains(squashed)) names.add(squashed);
	}

	/** 이 요청의 사용자 발화들. 여기 있는 글귀·번호·이름은 사용자가 직접 쓴 것이라 막지 않는다. */
	public void userTexts(List<String> texts) {
		userTexts = texts.stream().map(WebLeakGuard::squash).filter(text -> !text.isEmpty()).toList();
	}

	/**
	 * 웹 도구 호출 하나를 검사한다. 웹 검색은 검색어(query), 웹 읽기는 주소(url)를 본다. 다른 도구는 검사하지 않는다.
	 * 막으면 사유를, 통과하면 빈 값을 돌려준다.
	 */
	public Optional<Refusal> check(String toolName, String input) {
		boolean search = WebTools.SEARCH_NAME.equals(toolName);
		if (!search && !WebTools.FETCH_NAME.equals(toolName)) return Optional.empty();
		String text = argument(input, search ? "query" : "url");
		boolean fromSearch = !search && fromSearchResults(text);
		if (!search) text = decode(text);
		String reason = reasonToBlock(text, !fromSearch);
		return reason == null ? Optional.empty()
				: Optional.of(new Refusal(reason, search ? SEARCH_REFUSAL : FETCH_REFUSAL));
	}

	private boolean fromSearchResults(String url) {
		String key = WebTools.key(url.strip());
		return key != null && searchedUrl.test(key);
	}

	private String reasonToBlock(String text, boolean checkPersonalData) {
		if (text.isBlank()) return null;
		if (checkPersonalData && hasPersonalData(text)) return "personal-data";
		String squashed = squash(text);
		if (overlapsEvidence(squashed)) return "document-overlap";
		if (containsSentence(squashed)) return "document-sentence";
		if (containsFileName(squashed)) return "file-name";
		return null;
	}

	/** 주민등록번호·전화번호·이메일 형태가 있고, 그 값이 사용자 발화에는 없다. */
	private boolean hasPersonalData(String text) {
		String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC);
		for (Pattern pattern : List.of(RESIDENT_ID, PHONE, EMAIL)) {
			Matcher matcher = pattern.matcher(normalized);
			while (matcher.find()) {
				if (!typedByUser(squash(matcher.group()))) return true;
			}
		}
		return false;
	}

	/** 사용자 발화에는 없는 문서 근거 글귀가 OVERLAP_CHARS자 이상 이어서 들어 있다. */
	private boolean overlapsEvidence(String squashed) {
		if (evidence.isEmpty() || squashed.length() < OVERLAP_CHARS) return false;
		Set<String> grams = new HashSet<>();
		for (int i = 0; i + OVERLAP_CHARS <= squashed.length(); i++) {
			String gram = squashed.substring(i, i + OVERLAP_CHARS);
			if (!typedByUser(gram)) grams.add(gram);
		}
		if (grams.isEmpty()) return false;
		for (String chunk : evidence) {
			for (int i = 0; i + OVERLAP_CHARS <= chunk.length(); i++) {
				if (grams.contains(chunk.substring(i, i + OVERLAP_CHARS))) return true;
			}
		}
		return false;
	}

	/** 사용자 발화에는 없는 문서 근거의 짧은 문장 하나가 통째로 들어 있다. */
	private boolean containsSentence(String squashed) {
		for (String sentence : sentences) {
			if (squashed.contains(sentence) && !typedByUser(sentence)) return true;
		}
		return false;
	}

	private boolean containsFileName(String squashed) {
		for (String name : names) {
			if (squashed.contains(name) && !typedByUser(name)) return true;
		}
		return false;
	}

	private boolean typedByUser(String squashed) {
		for (String user : userTexts) {
			if (user.contains(squashed)) return true;
		}
		return false;
	}

	/** 도구 인자(JSON)에서 값을 꺼낸다. JSON으로 읽지 못하면 인자 전체를 검사 대상으로 삼는다 — 읽지 못했다고 그냥 보내지 않는다. */
	private static String argument(String input, String key) {
		if (input == null) return "";
		try {
			JsonNode node = JSON.readTree(input).path(key);
			if (node.isMissingNode() || node.isNull()) return "";
			// 문자열이 아니면(배열·객체·숫자) 인자 전체를 검사한다 — 꺼내지 못했다고 빈 값으로 통과시키지 않는다.
			return node.isString() ? node.asString("") : input;
		} catch (RuntimeException unreadable) {
			return input;
		}
	}

	/** 주소의 퍼센트 인코딩을 푼다(한글 쿼리는 %EC… 로 온다). 이중 인코딩까지 풀고, 풀 수 없으면 그대로 둔다. */
	private static String decode(String url) {
		String current = url;
		for (int i = 0; i < 2; i++) {
			try {
				String next = URLDecoder.decode(current, StandardCharsets.UTF_8);
				if (next.equals(current)) break;
				current = next;
			} catch (IllegalArgumentException malformed) {
				break;
			}
		}
		return current;
	}

	/**
	* NFKC로 맞춘 뒤 글자·숫자만 남기고 소문자로 맞춘다 — 공백·구두점·줄바꿈 차이와, 자모가 나뉜 글(NFD, 맥에서 올린 파일명 등),
	* 전각 숫자·영문을 무시하고 비교하려는 것이다.
	*/
	static String squash(String text) {
		StringBuilder out = new StringBuilder(text.length());
		Normalizer.normalize(text, Normalizer.Form.NFKC).codePoints().filter(Character::isLetterOrDigit)
				.forEach(codePoint -> out.appendCodePoint(Character.toLowerCase(codePoint)));
		return out.toString().toLowerCase(Locale.ROOT);
	}
}
