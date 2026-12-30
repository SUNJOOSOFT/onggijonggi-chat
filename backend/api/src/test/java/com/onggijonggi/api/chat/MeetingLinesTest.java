package com.onggijonggi.api.chat;

import static com.onggijonggi.api.chat.MeetingLines.Kind.DECIDED;
import static com.onggijonggi.api.chat.MeetingLines.Kind.OPEN;
import static com.onggijonggi.api.chat.MeetingLines.Kind.TODO;
import static com.onggijonggi.api.chat.MeetingLines.Relation.CHANGED;
import static com.onggijonggi.api.chat.MeetingLines.Relation.CONTINUED;
import static com.onggijonggi.api.chat.MeetingLines.Relation.REOPENED;
import static com.onggijonggi.api.chat.MeetingLines.Relation.SETTLED;
import static org.assertj.core.api.Assertions.assertThat;

import com.onggijonggi.api.chat.MeetingLines.Compared;
import com.onggijonggi.api.chat.MeetingLines.DraftLine;
import com.onggijonggi.api.chat.MeetingLines.Kind;
import com.onggijonggi.api.chat.MeetingLines.Relation;
import com.onggijonggi.api.chat.MeetingLines.SavedLine;
import com.onggijonggi.api.chat.MeetingLines.Text;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

/**
 * Class Name : MeetingLinesTest.java
 * Description : 새 초안의 줄이 이미 남긴 것인지, 어느 지난 줄에 이어지는지(#619)와 지금 쓰이는 줄을 메시지 번호로 가리는 규칙을 확인한다.
 */
class MeetingLinesTest {

	private static final SeqSpans FIRST = SeqSpans.of(1, 23);

	// ------------------------------------------------------------------ 이미 남긴 것

	@Test void theSameMinutesMadeAgainAreAllSaved() {
		SavedLine decided = saved(DECIDED, "A사로 한다", 3, 4, 5);
		SavedLine open = saved(OPEN, "옮길 자료의 기간", 7, 8);
		SavedLine todo = saved(TODO, "계약서 받기", 9);

		List<Compared> compared = compare(FIRST, List.of(decided, open, todo), draft("d1", DECIDED, "A사로 한다.", 3, 4),
				draft("d2", OPEN, "옮길 자료의 기간", 8), draft("d3", TODO, "계약서를 받는다", 9));

		assertThat(compared).extracting(Compared::saved).containsExactly(decided, open, todo);
		assertThat(compared).extracting(Compared::changed).as("글이 달라진 것만 바꾸기를 보인다").containsExactly(false, false, true);
		assertThat(compared).extracting(Compared::previous).containsOnlyNulls();
	}

	@Test void theSameWordsWithAWiderRangeAreOneLine() {
		SavedLine past = saved(DECIDED, "1인당 40만 원", 20, 21);
		DraftLine wide = draft("d1", DECIDED, "1인당 40만 원", LongStream.rangeClosed(3, 21).toArray());
		assertThat(only(compare(FIRST, List.of(past), wide)).saved()).isEqualTo(past);
	}

	/** 넓게 댄 지난 줄 안에 있어도 말이 다르면 접지 않는다. 같은 대화에서 나왔다는 것만 알린다. */
	@Test void aMissedDecisionInsideAWideRangeStaysNew() {
		SavedLine wide = saved(DECIDED, "1인당 40만 원", LongStream.rangeClosed(3, 21).toArray());
		Compared missed = only(compare(FIRST, List.of(wide), draft("d1", DECIDED, "자격증 시험비는 복지비로 처리한다", 18)));
		assertThat(missed.saved()).isNull();
		assertThat(missed.previous()).isNull();
		assertThat(missed.near()).isEqualTo(wide);
		assertThat(only(compare(FIRST, List.of(wide), draft("d1", OPEN, "시험비", 18))).near()).as("종류가 다르면 알리지 않는다").isNull();
	}

	/** 한쪽이 번호를 넓게 대 비율이 낮아도, 말이 같은 줄이 다른 줄보다 먼저 짝을 얻는다. */
	@Test void theSameWordsPairBeforeACloserRange() {
		SavedLine past = saved(DECIDED, "1인당 40만 원", 20, 21);
		List<Compared> compared = compare(FIRST, List.of(past), draft("d1", DECIDED, "시험비는 따로 준다", 20),
				draft("d2", DECIDED, "1인당 40만 원", LongStream.rangeClosed(3, 21).toArray()));
		assertThat(compared).extracting(Compared::saved).containsExactly(null, past);
	}

	@Test void differentNumbersAreNotTheSameWords() {
		SavedLine past = saved(DECIDED, "인상률은 1.5%로 한다", 3);
		assertThat(only(compare(FIRST, List.of(past), draft("d1", DECIDED, "인상률은 15%로 한다", 3))).changed()).isTrue();
		SavedLine limit = saved(DECIDED, "한도는 3,000만 원", 3);
		assertThat(only(compare(FIRST, List.of(limit), draft("d1", DECIDED, "한도는 3000만 원", 3))).changed()).isFalse();
	}

	@Test void openThenDecidedFromTheSameMessagesIsOneItem() {
		SavedLine open = saved(OPEN, "3년과 5년으로 갈림", 7, 8, 9);
		Compared decided = only(compare(FIRST, List.of(open), draft("d1", DECIDED, "3년 치만 옮긴다", 8, 9)));
		linked(decided, open, SETTLED, true);
	}

	/** 결제 서버를 따로 점검하기로 한 줄에는 같은 종류의 짝이 있다. 점검 날짜(안 정함)에 붙으면 안 된다. */
	@Test void aLineWithItsOwnPartnerIsNotLinkedToAnotherKind() {
		SavedLine decided = saved(DECIDED, "결제 서버는 따로 점검한다", 10, 11);
		SavedLine open = saved(OPEN, "점검 날짜", 11, 12);
		List<Compared> compared = compare(FIRST, List.of(decided, open), draft("d1", DECIDED, "결제 서버를 따로 점검", 11, 12));
		assertThat(only(compared).saved()).isEqualTo(decided);
	}

	@Test void twoTopicsTalkedInTurnStayApart() {
		SavedLine erp = saved(DECIDED, "A사로 한다", 1, 3, 5);
		SavedLine meal = saved(DECIDED, "회식은 금요일", 2, 4, 6);
		List<Compared> compared = compare(SeqSpans.of(1, 6), List.of(erp, meal), draft("d1", DECIDED, "금요일에 회식", 2, 4, 6),
				draft("d2", DECIDED, "A사", 1, 3, 5));
		assertThat(compared).extracting(Compared::saved).containsExactly(meal, erp);
	}

	@Test void handwrittenAndDeletedLinesMatchNothing() {
		SavedLine written = saved(DECIDED, "A사로 한다");
		SavedLine deleted = deleted(saved(DECIDED, "A사로 한다", 3, 4));
		Compared line = only(compare(FIRST, List.of(written, deleted), draft("d1", DECIDED, "A사로 한다", 3, 4)));
		assertThat(line).isEqualTo(new Compared(line.draft(), null, false, null, null));
	}

	// ------------------------------------------------------------------ 새 대화가 섞임

	@Test void aLineThatWentOnTalkingIsLinked() {
		SavedLine past = saved(DECIDED, "2,000만 원부터 승인", 20, 21);
		linked(only(compare(FIRST, List.of(past), draft("d1", DECIDED, "3,000만 원부터 승인", 20, 21, 40, 41, 42, 43, 44))), past, CHANGED, true);
	}

	@Test void aTodoWhoseDueMovedInNewMessagesOffersToReplace() {
		SavedLine past = saved(todo("계약서 받기", "황정민 대리", "2027-01-08"), 20);
		Compared moved = only(compare(FIRST, List.of(past), draft("d1", todo("계약서 받기", "황정민 대리", "2027-01-15"), 20, 40)));
		assertThat(moved.saved()).isEqualTo(past);
		assertThat(moved.changed()).isTrue();
		assertThat(only(compare(FIRST, List.of(past), draft("d1", todo("계약서 받기", "이도윤 과장", "2027-01-08"), 20, 40))).changed()).isTrue();
		assertThat(only(compare(FIRST, List.of(past), draft("d1", todo("계약서 받기", "황정민 대리", "2027-01-08"), 20, 40))).changed()).isFalse();
	}

	@Test void theSameDecisionWithANewStartDateIsLinked() {
		SavedLine past = saved(decidedFrom("3,000만 원부터 승인", null), 20);
		linked(only(compare(FIRST, List.of(past), draft("d1", decidedFrom("3,000만 원부터 승인", "2027-01-01"), 20, 40))), past, CHANGED, true);
		assertThat(only(compare(FIRST, List.of(past), draft("d1", decidedFrom("3,000만 원부터 승인", null), 20, 40))).saved()).isEqualTo(past);
		Compared again = only(compare(FIRST, List.of(past), draft("d1", decidedFrom("3,000만 원부터 승인", "2027-01-01"), 20)));
		assertThat(again.saved()).as("새 대화가 없으면 바꾸기로 보인다").isEqualTo(past);
		assertThat(again.changed()).isTrue();
	}

	/** 새 번호만 댄 줄은 번호로 이을 수 없어 모델이 댄 줄에 잇는다. */
	@Test void aLineCitingOnlyNewMessagesFollowsTheModel() {
		SavedLine past = saved(DECIDED, "2,000만 원부터 승인", 20, 21);
		linked(only(compare(FIRST, List.of(past), before(draft("d1", DECIDED, "3,000만 원부터 승인", 40, 45), past))), past, CHANGED, false);
		linked(only(compare(FIRST, List.of(past), before(draft("d1", OPEN, "금액을 다시 볼지", 40, 45), past))), past, REOPENED, false);
		assertThat(only(compare(FIRST, List.of(past), before(draft("d1", TODO, "금액 알아보기", 40), past))).previous()).isNull();
		assertThat(only(compare(FIRST, List.of(closed(past)), before(draft("d1", DECIDED, "3,000만 원", 40), past))).previous()).as("닫힌 줄").isNull();
	}

	/** 지난 줄을 이미 대신한 줄이 있으면 그 줄에 잇는다. 그러지 않으면 둘이 함께 지금 것이 된다. */
	@Test void aLineIsLinkedToTheOneInUseNow() {
		SavedLine first = saved(OPEN, "승인 기준", 20, 21);
		SavedLine second = after(first, saved(DECIDED, "2,000만 원부터 승인", 30));
		linked(only(compare(SeqSpans.of(1, 30), List.of(first, second), draft("d1", OPEN, "승인 기준을 다시 봄", 20, 21, 40))), second, REOPENED, false);
	}

	// ------------------------------------------------------------------ 지금 쓰이는 줄

	@Test void anOpenItemIsSettledByALaterDecision() {
		SavedLine open = saved(OPEN, "기간", 1);
		SavedLine decided = after(open, saved(DECIDED, "3년", 30));
		var standing = MeetingLines.standing(List.of(open, decided));
		assertThat(standing.get(open.id()).current()).isFalse();
		assertThat(standing.get(open.id()).later()).isEqualTo(new MeetingLines.Link(decided, SETTLED, false));
		assertThat(standing.get(decided.id())).isEqualTo(new MeetingLines.Standing(true, new MeetingLines.Link(open, SETTLED, false), null));
	}

	@Test void onlyTheNewDecisionIsCurrentAfterAChange() {
		SavedLine first = saved(DECIDED, "2,000만 원", 1);
		SavedLine second = after(first, saved(DECIDED, "3,000만 원", 30));
		SavedLine third = after(second, saved(DECIDED, "4,000만 원", 50));
		assertThat(current(first, second, third)).containsExactly(third);
		assertThat(current(saved(OPEN, "기간", 1))).hasSize(1);
		SavedLine open = saved(OPEN, "기간", 1);
		SavedLine again = after(open, saved(OPEN, "기간을 다시 봄", 30));
		assertThat(current(open, again)).containsExactly(again);
		assertThat(MeetingLines.standing(List.of(open, again)).get(open.id()).later().relation()).isEqualTo(CONTINUED);
	}

	@Test void reopeningKeepsTheOldDecision() {
		SavedLine decided = saved(DECIDED, "2,000만 원", 1);
		SavedLine open = after(decided, saved(OPEN, "금액을 다시 볼지", 30));
		assertThat(current(decided, open)).containsExactly(decided, open);
		SavedLine settled = after(open, saved(DECIDED, "3,000만 원", 50));
		assertThat(current(decided, open, settled)).as("다시 정하면 앞의 둘이 모두 끝난다").containsExactly(settled);
	}

	@Test void aDeletedLaterLineGivesTheEarlierOneBack() {
		SavedLine first = saved(DECIDED, "2,000만 원", 1);
		SavedLine second = after(first, saved(DECIDED, "3,000만 원", 30));
		assertThat(current(first, deleted(second))).containsExactly(first);

		SavedLine third = after(second, saved(DECIDED, "4,000만 원", 50));
		assertThat(current(first, deleted(second), third)).as("가운데가 지워져도 지나간다").containsExactly(third);
		var standing = MeetingLines.standing(List.of(first, deleted(second), third));
		assertThat(standing.get(third.id()).previous()).isNull();
		assertThat(standing.get(first.id()).later().line()).isEqualTo(third);
	}

	@Test void aClosedLineIsNotCurrent() {
		assertThat(current(closed(saved(OPEN, "기간", 1)))).isEmpty();
	}

	/** 남긴 뒤에 종류가 할 일로 바뀐 줄은 앞뒤의 이어짐이 없는 것으로 본다. */
	@Test void aLinkToATodoCountsForNothing() {
		SavedLine open = saved(OPEN, "기간", 1);
		SavedLine todo = after(open, saved(TODO, "기간 알아보기", 30));
		var standing = MeetingLines.standing(List.of(open, todo));
		assertThat(standing.get(open.id())).isEqualTo(new MeetingLines.Standing(true, null, null));
		assertThat(standing.get(todo.id())).isEqualTo(new MeetingLines.Standing(true, null, null));
	}

	// ------------------------------------------------------------------ 도우미

	private static List<Compared> compare(SeqSpans covered, List<SavedLine> saved, DraftLine... draft) {
		return MeetingLines.compare(List.of(draft), saved, covered);
	}

	private static Compared only(List<Compared> compared) {
		assertThat(compared).hasSize(1);
		return compared.get(0);
	}

	private static void linked(Compared line, SavedLine past, Relation relation, boolean overlap) {
		assertThat(line.saved()).isNull();
		assertThat(line.previous()).isEqualTo(new MeetingLines.Link(past, relation, overlap));
	}

	private static List<SavedLine> current(SavedLine... lines) {
		var standing = MeetingLines.standing(List.of(lines));
		return Arrays.stream(lines).filter(line -> !line.deleted() && standing.get(line.id()).current()).toList();
	}

	private static DraftLine draft(String key, Kind kind, String text, long... messages) {
		return draft(key, text(kind, text), messages);
	}

	private static DraftLine draft(String key, Text text, long... messages) {
		return new DraftLine(key, text, seqs(messages), Instant.EPOCH, null);
	}

	private static DraftLine before(DraftLine line, SavedLine past) {
		return new DraftLine(line.key(), line.line(), line.messages(), line.at(), past.id());
	}

	private static SavedLine saved(Kind kind, String text, long... messages) {
		return saved(text(kind, text), messages);
	}

	private static SavedLine saved(Text text, long... messages) {
		return new SavedLine(UUID.randomUUID(), UUID.randomUUID(), text, seqs(messages), Instant.EPOCH.plusSeconds(messages.length == 0 ? 0 : messages[0]),
				null, null, null, false);
	}

	private static SavedLine after(SavedLine past, SavedLine line) {
		return new SavedLine(line.id(), line.meeting(), line.line(), line.messages(), line.at(), past.id(), null, null, false);
	}

	private static SavedLine closed(SavedLine line) {
		return new SavedLine(line.id(), line.meeting(), line.line(), line.messages(), line.at(), line.previous(), "누구", Instant.EPOCH, false);
	}

	private static SavedLine deleted(SavedLine line) {
		return new SavedLine(line.id(), line.meeting(), new Text(null, line.kind(), null, null, List.of(), null, null, null, List.of()), line.messages(),
				line.at(), line.previous(), null, null, true);
	}

	private static Text text(Kind kind, String text) {
		return new Text("안건", kind, text, null, List.of(), null, null, null, List.of());
	}

	private static Text todo(String text, String owner, String due) {
		return new Text("안건", TODO, text, null, List.of(), null, owner, LocalDate.parse(due), List.of());
	}

	private static Text decidedFrom(String text, String since) {
		return new Text("안건", DECIDED, text, null, List.of(), since == null ? null : LocalDate.parse(since), null, null, List.of());
	}

	private static Set<Long> seqs(long... messages) {
		return LongStream.of(messages).boxed().collect(Collectors.toCollection(TreeSet::new));
	}
}
