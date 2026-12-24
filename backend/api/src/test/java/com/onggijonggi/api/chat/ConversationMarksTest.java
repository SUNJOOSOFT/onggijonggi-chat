package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Class Name : ConversationMarksTest.java
 * Description : 답변에 적힌 메시지 번호 표시를 지우고 번호를 뽑는 규칙, 읽은 구간의 셈을 검증한다(이슈 #531).
 */
class ConversationMarksTest {

	@ParameterizedTest
	@CsvSource(delimiter = '|', value = {
			"A사로 결정함 [[8]]|A사로 결정함",
			"A사로 결정함[[8]].|A사로 결정함.",
			"협상 [[9, 11]] 예정|협상 예정",
			"협상 [[#9~11, 15-18]].|협상.",
			"둘 다 [[3]], [[4]] 확인|둘 다 확인",
			"둘 다 [[3]][[4]]|둘 다",
			"A사로 결정 [[8]](12/24 황정민)|A사로 결정(12/24 황정민)",
			"A사로 결정 ([[8]]).|A사로 결정.",
			"A사로 결정 (근거: [[8]], [[9]])|A사로 결정",
			"A사로 결정 ([[8]] 황정민)|A사로 결정 ( 황정민)"})
	void removesTheMarksWithTheSpaceBeforeThem(String text, String expected) {
		assertThat(ConversationMarks.strip(text, 0, true)).isEqualTo(expected);
	}

	@Test
	void removesTheMarksInsideTablesAndOnTheirOwnLine() {
		assertThat(ConversationMarks.strip("| 결정 [[3]] | 담당 [[4]] |\n[[5]]\n끝", 0, true)).isEqualTo("| 결정 | 담당 |\n\n끝");
	}

	@ParameterizedTest
	@ValueSource(strings = {"[[회의 규정]] 참고", "[8]번 항목", "[[12 그리고", "[[", "배열 [[1, 2], [3, 4]]", "  - 들여쓴 줄", "[[]]", "끝 공백 "})
	void leavesEverythingElseAlone(String text) {
		assertThat(ConversationMarks.strip(text, 0, true)).isEqualTo(text);
	}

	/** 코드·링크·날짜는 표시가 아니다. 지우면 옮겨 적은 코드가 망가지고 엉뚱한 메시지가 출처가 된다. */
	@ParameterizedTest
	@ValueSource(strings = {"```r\nx[[1]] <- 3 [[2]]\n```", "이렇게 `np.array([[1, 2]])` 씁니다", "``df[[1]] ` [[2]]``", "[[1]](https://a.com) 참고", "[[1]](/docs/1) [[2]](#둘째)",
			"오늘 [[2026-12-24]] 노트", "````\n```\n[[3]]\n````"})
	void leavesCodeLinksAndDatesAlone(String text) {
		assertThat(ConversationMarks.strip(text, 0, true)).isEqualTo(text);
		assertThat(ConversationMarks.numbers(text, 0)).isEmpty();
	}

	/** 코드가 끝나면 다시 표시로 본다. 읽기 전에 열린 코드도 처음부터 센다. */
	@Test
	void readsMarksAgainAfterTheCodeEnds() {
		String text = "```\na[[1]]\n```\n결정 [[2]], `b[[3]]` 확인 [[4]]\n닫지 않은 ` 뒤 [[5]]\n다음 줄 [[6]]";

		assertThat(ConversationMarks.strip(text, 0, true))
				.isEqualTo("```\na[[1]]\n```\n결정, `b[[3]]` 확인\n닫지 않은 ` 뒤 [[5]]\n다음 줄");
		assertThat(ConversationMarks.numbers(text, 0)).extracting(SeqSpans.Span::from).containsExactly(2L, 4L, 6L);
		assertThat(ConversationMarks.strip("```\na[[1]]", 4, true)).isEqualTo("```\na[[1]]");
	}

	/** 모델은 읽은 번호를 수백 개 늘어놓기도 한다. 한 글자도 보이지 않아야 하고, 쓰다가 잘려도 마찬가지다. */
	@Test
	void aMarkMayListAnyNumberOfMessages() {
		String many = LongStream.rangeClosed(1, 5000).mapToObj(Long::toString).collect(Collectors.joining(", "));

		assertThat(ConversationMarks.strip("앞 [[" + many + "]] 뒤", 0, true)).isEqualTo("앞 뒤");
		assertThat(ConversationMarks.numbers("앞 [[" + many + "]]", 0)).hasSize(5000);
		assertThat(ConversationMarks.strip("앞 [[" + many, 0, false)).isEqualTo("앞");
		assertThat(ConversationMarks.strip("앞 [[" + many + ", ", 0, true)).isEqualTo("앞");
		assertThat(ConversationMarks.strip("앞 [[12]", 0, true)).isEqualTo("앞");
		String apart = LongStream.rangeClosed(1, 3000).mapToObj(number -> "[[" + number + "]]").collect(Collectors.joining(", "));
		assertThat(ConversationMarks.strip("앞 " + apart + ". 뒤 (근거: " + apart + ")", 0, true)).isEqualTo("앞. 뒤");
	}

	/** 도구를 쓰기 전에 이미 내보낸 글은 지우지 않는다 — 지우면 화면에 이어 붙일 수 없다. */
	@Test
	void doesNotTouchWhatWasAlreadySent() {
		String sent = "확인해 볼게요 [[1]] ";

		assertThat(ConversationMarks.strip(sent + "결정 [[2]]", sent.length(), true)).isEqualTo(sent + "결정");
		assertThat(ConversationMarks.numbers(sent + "결정 [[2]]", sent.length())).containsExactly(new SeqSpans.Span(2, 2));
		// 다음 글이 아직 오지 않아 자리가 끝과 같아도 된다.
		assertThat(ConversationMarks.strip(sent, sent.length(), false)).isEqualTo(sent);
		assertThat(ConversationMarks.numbers(sent, sent.length())).isEmpty();
	}

	/** 어디서 끊겨 와도 표시가 한 글자도 새어 나가지 않고, 내보낸 글은 늘어나기만 한다. */
	@ParameterizedTest
	@ValueSource(strings = {
			"**결정** A사 [[8]]\n- 협상 [[9, 11]], [[12]] 예정.\n\n| 표 [[3~5]] |  끝 [[7]]",
			"배열 [[1, 2], [3]] 과 [[회의]] 와 [ 하나 ] \t[[ 4 ]]",
			"닫히지 않은 [[12, 13 그리고 이어지는 글",
			"코드 `a[[1]]` 뒤 [[2]] ```\nb[[3]]\n``` [[4]](https://a.com) [[2026-12-24]] [[5]]",
			"협의 ([[8]]) 뒤 (근거: [[9]], [[10]]) 와 [[11]](황정민) (참고 자료) ([[12]] 확인)",
			"쓰다 만 [[12,,", "쓰다 만 [[12 #", "쓰다 만 [[12~15~", "쓰다 만 [[12, 13~", "쓰다 만 [[12]"})
	void neverShowsPartOfAMarkWhileStreaming(String raw) {
		String whole = ConversationMarks.strip(raw, 0, true);
		String previous = "";
		for (int end = 0; end <= raw.length(); end++) {
			String now = ConversationMarks.strip(raw.substring(0, end), 0, false);
			assertThat(now).startsWith(previous);
			assertThat(whole).startsWith(now);
			previous = now;
		}
	}

	/** 닫히지 않은 표시가 뒤에 오는 글까지 붙잡지 않는다. */
	@Test
	void anUnclosedMarkDoesNotHoldTheRest() {
		assertThat(ConversationMarks.strip("앞 [[12, 13", 0, false)).isEqualTo("앞");
		assertThat(ConversationMarks.strip("앞 [[12, 13 그리고", 0, false)).isEqualTo("앞 [[12, 13 그리고");
	}

	@Test
	void readsTheNumbersInTheOrderTheyWereWritten() {
		assertThat(ConversationMarks.numbers("나 [[9, #11]] 가 [[3~5]] 다 [[8-6]] [[회의]] [2]", 0)).containsExactly(
				new SeqSpans.Span(9, 9), new SeqSpans.Span(11, 11), new SeqSpans.Span(3, 5), new SeqSpans.Span(6, 8));
	}

	/** 대화를 읽지 않은 턴은 표시처럼 생긴 글도 그대로 둔다. 읽은 턴은 생각 글·이름표를 거른 뒤의 글에서 지운다. */
	@Test
	void theOutputFilterRemovesMarksOnlyWhenTold() {
		String raw = "<|channel>[[1]] 생각<channel|>[12/24 14:05 @SOL] 결정 [[8]]";

		assertThat(ModelOutputFilter.finished(raw, "SOL", ModelOutputFilter.NO_MARKS)).isEqualTo("결정 [[8]]");
		assertThat(ModelOutputFilter.finished(raw, "SOL", 0)).isEqualTo("결정");
		assertThat(ModelOutputFilter.streaming(raw, "SOL", 0)).isEqualTo("결정");
		assertThat(ModelOutputFilter.streaming(raw, "SOL", ModelOutputFilter.NO_MARKS)).isEqualTo("결정 [[8]]");
	}

	@Test
	void spansMergeWhenTheyTouchAndSubtractPieceByPiece() {
		SeqSpans read = SeqSpans.of(3, 21).plus(SeqSpans.of(30, 40)).plus(SeqSpans.of(22, 25)).plus(SeqSpans.of(35, 38));

		assertThat(read.spans()).containsExactly(new SeqSpans.Span(3, 25), new SeqSpans.Span(30, 40));
		assertThat(SeqSpans.of(0, 50).minus(read).spans()).containsExactly(new SeqSpans.Span(0, 2),
				new SeqSpans.Span(26, 29), new SeqSpans.Span(41, 50));
		assertThat(SeqSpans.of(5, 10).minus(read).spans()).isEmpty();
		assertThat(SeqSpans.of(5, 4)).isEqualTo(SeqSpans.EMPTY);
		assertThat(List.of(read.contains(25), read.contains(26), read.contains(30))).containsExactly(true, false, true);
	}
}
