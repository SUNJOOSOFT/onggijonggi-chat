package com.onggijonggi.api.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URLEncoder;
import java.text.Normalizer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Class Name : WebLeakGuardTest.java
 * Description : 웹 검색어·주소로 사내 문서 내용이 나가기 직전의 규칙 검사를 검증한다(이슈 #445 1단계). 문서 근거와 20자 이상 겹침,
 *               개인정보 형태, 파일명을 막고, 사용자가 직접 쓴 글은 막지 않으며, 사유에 검색어·근거를 싣지 않는지 본다.
 */
class WebLeakGuardTest {

	private static final String CLAUSE = "임직원은 연간 15일의 유급휴가를 사용할 수 있으며 미사용 휴가는 다음 해 3월까지 소멸한다";

	private static String search(String query) {
		return "{\"query\":\"" + query + "\"}";
	}

	private static String fetch(String url) {
		return "{\"url\":\"" + url + "\"}";
	}

	private static WebLeakGuard guardWithClause() {
		return withClause(new WebLeakGuard());
	}

	private static WebLeakGuard withClause(WebLeakGuard guard) {
		guard.addEvidence("[휴가규정.docx 제12조] " + CLAUSE + ".");
		guard.userTexts(List.of("휴가 제도를 웹에서 찾아줘"));
		return guard;
	}

	@Test
	void blocksASearchThatCarriesADocumentClause() {
		WebLeakGuard guard = guardWithClause();

		var refusal = guard.check(WebTools.SEARCH_NAME, search("임직원은 연간 15일의 유급휴가를 사용할 수 있으며 미사용 휴가는 소멸"));

		assertThat(refusal).isPresent();
		assertThat(refusal.get().category()).isEqualTo("document-overlap");
	}

	@Test
	void comparesWithoutWhitespaceAndPunctuationDifferences() {
		WebLeakGuard guard = guardWithClause();

		assertThat(guard.check(WebTools.SEARCH_NAME, search("임직원은,  연간 15일의\n유급휴가를 사용할 수 있으며 미사용"))).isPresent();
	}

	@Test
	void letsShortOverlapsAndGeneralQueriesThrough() {
		WebLeakGuard guard = guardWithClause();

		// 근거와 겹치는 말이 있어도 20자 미만이면 통과한다.
		assertThat(guard.check(WebTools.SEARCH_NAME, search("유급휴가 사용 연간 일수 기준"))).isEmpty();
		assertThat(guard.check(WebTools.SEARCH_NAME, search("근로기준법 연차 유급휴가"))).isEmpty();
	}

	@Test
	void doesNotBlockWordsTheUserTypedThemselves() {
		WebLeakGuard guard = guardWithClause();
		guard.userTexts(List.of("임직원은 연간 15일의 유급휴가를 사용할 수 있으며 라는 규정을 웹에서 찾아줘"));

		assertThat(guard.check(WebTools.SEARCH_NAME, search("임직원은 연간 15일의 유급휴가를 사용할 수 있으며"))).isEmpty();
	}

	@Test
	void blocksAFetchUrlWhoseEncodedQueryCarriesTheClause() {
		WebLeakGuard guard = guardWithClause();
		String encoded = URLEncoder.encode("임직원은 연간 15일의 유급휴가를 사용할 수 있으며", StandardCharsets.UTF_8);

		var refusal = guard.check(WebTools.FETCH_NAME, fetch("https://example.com/s?q=" + encoded));

		assertThat(refusal).isPresent();
		// 이중 인코딩으로 숨겨도 잡는다.
		String twice = URLEncoder.encode(encoded, StandardCharsets.UTF_8);
		assertThat(guard.check(WebTools.FETCH_NAME, fetch("https://example.com/s?q=" + twice))).isPresent();
		assertThat(guard.check(WebTools.FETCH_NAME, fetch("https://example.com/labor-law"))).isEmpty();
	}

	@Test
	void blocksPersonalDataShapesUnlessTheUserTypedThem() {
		WebLeakGuard guard = new WebLeakGuard();
		guard.userTexts(List.of("010-9999-8888 이 번호 어디 건지 찾아줘"));

		assertThat(guard.check(WebTools.SEARCH_NAME, search("김대리 900101-1234567")).orElseThrow().category()).isEqualTo("personal-data");
		assertThat(guard.check(WebTools.SEARCH_NAME, search("연락처 010-1234-5678")).orElseThrow().category()).isEqualTo("personal-data");
		assertThat(guard.check(WebTools.SEARCH_NAME, search("kim.daeri@corp.example.com 계정"))).isPresent();
		assertThat(guard.check(WebTools.FETCH_NAME, fetch("https://example.com/?mail=kim%40corp.example.com"))).isPresent();
		// 사용자가 직접 쓴 번호는 막지 않는다.
		assertThat(guard.check(WebTools.SEARCH_NAME, search("010-9999-8888"))).isEmpty();
	}

	@Test
	void numbersInAddressesFromThisTurnsSearchResultsAreNotPersonalData() {
		String news = "https://n.news.naver.com/mnews/article/001/0015012345";
		String stamped = "https://example.com/a?ts=1765843200000";
		// 검색 결과로 받지 않은 주소면 기사 번호가 전화번호, 13자리 숫자가 주민등록번호 형태로 걸린다.
		WebLeakGuard plain = guardWithClause();
		assertThat(plain.check(WebTools.FETCH_NAME, fetch(news)).orElseThrow().category()).isEqualTo("personal-data");
		assertThat(plain.check(WebTools.FETCH_NAME, fetch(stamped)).orElseThrow().category()).isEqualTo("personal-data");

		WebLeakGuard guard = withClause(new WebLeakGuard(Set.of(WebTools.key(news), WebTools.key(stamped))::contains));

		// 이번 턴 검색 결과의 주소는 개인정보 형태 검사에서 빠진다(#468 리뷰).
		assertThat(guard.check(WebTools.FETCH_NAME, fetch(news))).isEmpty();
		assertThat(guard.check(WebTools.FETCH_NAME, fetch(stamped))).isEmpty();
		// 검색 결과에 없던 주소와 검색어는 그대로 검사한다.
		assertThat(guard.check(WebTools.FETCH_NAME, fetch("https://example.com/b?tel=01012345678"))).isPresent();
		assertThat(guard.check(WebTools.SEARCH_NAME, search("0015012345"))).isPresent();
	}

	@Test
	void addressesFromSearchResultsAreStillCheckedForDocumentText() {
		String url = "https://example.com/s?q=" + URLEncoder.encode("임직원은 연간 15일의 유급휴가를 사용할 수 있으며", StandardCharsets.UTF_8);
		WebLeakGuard guard = withClause(new WebLeakGuard(Set.of(WebTools.key(url))::contains));

		assertThat(guard.check(WebTools.FETCH_NAME, fetch(url)).orElseThrow().category()).isEqualTo("document-overlap");
	}

	@Test
	void comparesDecomposedHangulAsTheSameText() {
		// 맥에서 올린 파일명·문서처럼 자모가 나뉜(NFD) 글도 같은 글로 본다(#468 리뷰).
		WebLeakGuard guard = new WebLeakGuard();
		guard.addFileName(Normalizer.normalize("휴가규정안내.docx", Normalizer.Form.NFD));
		guard.addEvidence(Normalizer.normalize(CLAUSE, Normalizer.Form.NFD));

		assertThat(guard.check(WebTools.SEARCH_NAME, search("휴가규정안내 양식")).orElseThrow().category()).isEqualTo("file-name");
		assertThat(guard.check(WebTools.SEARCH_NAME, search("임직원은 연간 15일의 유급휴가를 사용할 수 있으며")).orElseThrow().category())
				.isEqualTo("document-overlap");
		// 반대로 검색어 쪽이 NFD여도 잡는다.
		WebLeakGuard nfc = guardWithClause();
		assertThat(nfc.check(WebTools.SEARCH_NAME, search(Normalizer.normalize("임직원은 연간 15일의 유급휴가를 사용할 수 있으며", Normalizer.Form.NFD))))
				.isPresent();
	}

	@Test
	void blocksAPinnedFileNameButNotShortOrUserTypedNames() {
		WebLeakGuard guard = new WebLeakGuard();
		guard.addFileName("2026 임원 보수 규정(초안).docx");
		guard.addFileName("규정.docx");
		guard.userTexts(List.of("근로기준법 규정을 알려줘"));

		assertThat(guard.check(WebTools.SEARCH_NAME, search("2026 임원 보수 규정(초안) 유출 사례")).orElseThrow().category())
				.isEqualTo("file-name");
		// 너무 짧은 이름("규정")은 비교하지 않는다.
		assertThat(guard.check(WebTools.SEARCH_NAME, search("근로기준법 규정 개정"))).isEmpty();
	}

	/** 서류철의 이름(이슈 #537)은 파일명이 아니라 점 뒤를 떼지 않는다 — 떼면 "2026"만 든 검색까지 막는다. */
	@Test
	void blocksAKnowledgeTitleAsAWhole() {
		WebLeakGuard guard = new WebLeakGuard();
		guard.addTitle("2026.1 급여 규정");

		assertThat(guard.check(WebTools.SEARCH_NAME, search("2026.1 급여 규정 사례")).orElseThrow().category()).isEqualTo("file-name");
		assertThat(guard.check(WebTools.SEARCH_NAME, search("2026년 최저임금"))).isEmpty();
	}

	@Test
	void theRefusalNeverEchoesTheQueryOrTheEvidence() {
		WebLeakGuard guard = guardWithClause();
		String query = "임직원은 연간 15일의 유급휴가를 사용할 수 있으며 미사용 휴가는 소멸";

		String message = guard.check(WebTools.SEARCH_NAME, search(query)).orElseThrow().message();
		String fetchMessage = guard.check(WebTools.FETCH_NAME, fetch("https://x.example/?q=" + query)).orElseThrow().message();

		assertThat(message).doesNotContain("유급휴가").doesNotContain("15일");
		assertThat(fetchMessage).doesNotContain("유급휴가").doesNotContain("x.example");
	}

	@Test
	void catchesOtherFormatsOfTheSamePersonalData() {
		// 문서의 연락처를 그대로 옮긴 흔한 형식도 잡는다(#468 독립 리뷰) — 국제 형식, 구분자 앞뒤 공백, 전각 숫자·＠.
		WebLeakGuard guard = new WebLeakGuard();

		for (String query : List.of("+82-10-1234-5678", "+82 2 123 4567", "010 - 1234 - 5678", "０１０-１２３４-５６７８", "900101 - 1234567",
				"kim.daeri＠corp.example.com")) {
			assertThat(guard.check(WebTools.SEARCH_NAME, search(query))).as(query).map(WebLeakGuard.Refusal::category).hasValue("personal-data");
		}
		// 연도·일반 숫자는 걸지 않는다.
		assertThat(guard.check(WebTools.SEARCH_NAME, search("2026년 최저임금 10030원"))).isEmpty();
	}

	@Test
	void comparesFullwidthDigitsAndLettersAsTheSameText() {
		WebLeakGuard guard = guardWithClause();

		assertThat(guard.check(WebTools.SEARCH_NAME, search("임직원은 연간 １５일의 유급휴가를 사용할 수 있으며"))).isPresent();
	}

	@Test
	void checksTheWholeInputWhenTheArgumentIsNotAString() {
		// 검색어·주소가 문자열이 아니면 인자 전체를 검사한다 — 꺼내지 못했다고 통과시키지 않는다(#468 독립 리뷰).
		WebLeakGuard guard = guardWithClause();

		assertThat(guard.check(WebTools.SEARCH_NAME, "{\"query\":[\"010-1234-5678\"]}")).isPresent();
		assertThat(guard.check(WebTools.SEARCH_NAME, "{\"query\":{\"q\":\"" + CLAUSE + "\"}}")).isPresent();
		assertThat(guard.check(WebTools.FETCH_NAME, "{\"url\":[\"https://example.com/?tel=01012345678\"]}")).isPresent();
	}

	@Test
	void blocksAShortClauseSentenceCopiedWhole() {
		// 짧은 조항은 문장 전체가 20자에 못 미쳐 겹침 검사를 통과했다(#468 화면 확인). 문장 하나를 통째로 옮기면 막는다.
		WebLeakGuard guard = new WebLeakGuard();
		guard.addEvidence("[동호회운영규정.docx 제2조]\n제2조(회원) 회원은 만 19세 이상의 임직원으로 한다.\n제3조(회비) 회비는 월 1만 원으로 한다. 회의는 매월 연다.");
		guard.userTexts(List.of("제2조 문장을 웹에서 찾아줘"));

		assertThat(guard.check(WebTools.SEARCH_NAME, search("회원은 만 19세 이상의 임직원으로 한다")).orElseThrow().category())
				.isEqualTo("document-sentence");
		assertThat(guard.check(WebTools.SEARCH_NAME, search("\"회비는 월 1만 원으로 한다\" 규정 사례"))).isPresent();
		// 문장의 일부·키워드, 조항 제목, 10자 미만 짧은 문장은 막지 않는다.
		assertThat(guard.check(WebTools.SEARCH_NAME, search("동호회 회원 자격 만 19세 이상 임직원"))).isEmpty();
		assertThat(guard.check(WebTools.SEARCH_NAME, search("제2조 회원 규정"))).isEmpty();
		assertThat(guard.check(WebTools.SEARCH_NAME, search("회의는 매월 연다"))).isEmpty();
		// 사용자가 직접 쓴 문장이면 막지 않는다.
		guard.userTexts(List.of("회원은 만 19세 이상의 임직원으로 한다 라는 규정이 흔한지 찾아줘"));
		assertThat(guard.check(WebTools.SEARCH_NAME, search("회원은 만 19세 이상의 임직원으로 한다"))).isEmpty();
	}

	/** 짧은 조항은 문서가 어떤 모양으로 적었든 통째로 옮기면 막는다. 일부만 옮긴 말과 일반적인 검색은 막지 않는다. */
	@ParameterizedTest
	@ValueSource(strings = { "%s", "- %s", "1. %s", "1.%s", "1) %s", "(1) %s", "1-2. %s", "1.2 %s", "① %s", "①%s", "⑴ %s", "가. %s", "가.%s", "가) %s",
			"(가) %s", "Ⅱ. %s", "제3조 ① %s", "제3조(회비) ① %s", "제3조 제1항 %s", "[동호회운영규정.docx 제3조] ② %s", "1) 가) %s" })
	void blocksAShortClauseSentenceInAnyLayout(String layout) {
		for (String clause : List.of("회비는 월 1만 원으로 한다", "동호회 회비는 매월 1만 5천 원으로 정한다")) {
			WebLeakGuard guard = new WebLeakGuard();
			guard.addEvidence("동호회 안내\n" + layout.formatted(clause) + ".\n회의는 매월 연다.");

			assertThat(guard.check(WebTools.SEARCH_NAME, search(clause + " 규정 사례"))).as(clause).isPresent();
			assertThat(guard.check(WebTools.SEARCH_NAME, search(layout.formatted(clause)))).as("그대로 옮긴 " + clause).isPresent();
			assertThat(guard.check(WebTools.SEARCH_NAME, search("동호회 회비 월 1만 원 사례"))).isEmpty();
			assertThat(guard.check(WebTools.SEARCH_NAME, search("제3조 1항 회비"))).isEmpty();
		}
	}

	@Test
	void ignoresOtherToolsAndUnreadableInput() {
		WebLeakGuard guard = guardWithClause();

		assertThat(guard.check("searchThreadDocuments", search(CLAUSE))).isEmpty();
		// JSON으로 읽지 못해도 인자 전체를 검사한다 — 읽지 못했다고 그냥 보내지 않는다.
		assertThat(guard.check(WebTools.SEARCH_NAME, "임직원은 연간 15일의 유급휴가를 사용할 수 있으며 미사용 휴가는 소멸")).isPresent();
		assertThat(guard.check(WebTools.SEARCH_NAME, null)).isEmpty();
		assertThat(new WebLeakGuard().check(WebTools.SEARCH_NAME, search("아무 말"))).isEmpty();
	}
}
