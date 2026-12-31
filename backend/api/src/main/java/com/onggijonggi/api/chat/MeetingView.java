package com.onggijonggi.api.chat;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.onggijonggi.api.chat.MeetingLines.Kind;
import com.onggijonggi.api.chat.MeetingLines.Relation;
import com.onggijonggi.api.chat.MeetingLines.Text;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Class Name : MeetingView.java
 * Description : 회의 기록 하나(#619). 초안이면 draft에, 남긴 기록이면 lines에 줄이 있다. 서비스는 사람 자리에 로그인 식별자를 채우고, 컨트롤러가
 *               이름으로 바꿔(named) 내보낸다.
 *
 * @param answerId 회의록 답변
 * @param version 고치거나 지울 때 돌려받아 그사이 바뀌었는지 본다
 * @param basis 초안을 남길 때 돌려받아 이 방의 다른 기록이 그사이 바뀌었는지 본다
 * @param progress 초안을 만드는 중일 때만 있다
 * @param skipped 너무 길어 초안에 담지 못한 앞부분의 메시지 수
 * @param grade NORMAL · INTERNAL · SECRET, 등급이 정해지지 않은 첨부가 있으면 PENDING
 * @param memorySavable 이 방에서 기억을 남길 수 있는가
 * @param deletable 보는 사람이 지울 수 있는가
 */
public record MeetingView(UUID id, UUID answerId, String status, int version, int basis, Progress progress, int skipped, Range range, String grade,
		boolean memorySavable, String savedBy, Instant savedAt, String updatedBy, Instant updatedAt, String deletedBy, Instant deletedAt,
		boolean deletable, List<Draft> draft, List<Line> lines) {

	/** total이 0이면 차례를 기다린다. */
	public record Progress(int done, int total) { }

	/** @param unread 회의록이 읽지 못했다고 밝힌 부분. 없으면 null이다 */
	public record Range(Instant firstAt, Instant lastAt, int messages, String unread) { }

	/** 이미 남긴 줄. @param meetingId 그 줄이 든 기록 @param memory Line과 같다 */
	public record Ref(UUID lineId, UUID meetingId, LocalDate date, @JsonUnwrapped Text line, Memory memory) { }

	public record Previous(@JsonUnwrapped Ref line, Relation relation, boolean overlap) { }

	/**
	 * 초안의 줄.
	 *
	 * @param match 이미 남긴 것이면 SAME, 아니면 NEW
	 * @param near 이어지지는 않지만 같은 대화에서 나온 지난 줄
	 */
	public record Draft(String key, @JsonUnwrapped Text line, String match, boolean changed, Ref saved, Previous previous, Ref near) { }

	/**
	 * 남긴 줄.
	 *
	 * @param date 그 이야기가 나온 날. 직접 쓴 줄은 회의 날이다
	 * @param written 사람이 직접 씀
	 * @param current 지금 쓰이는 줄
	 * @param memory 이 줄에서 보낸 기억의 지금 상태. 보낸 적이 없으면 null이다
	 */
	public record Line(UUID id, @JsonUnwrapped Text line, LocalDate date, boolean written, boolean current, Before previous, After later,
			Closed closed, Memory memory) { }

	public record Before(UUID lineId, LocalDate date, String topic, Kind kind, Relation relation, boolean overlap) { }

	public record After(UUID lineId, LocalDate date, Relation relation, boolean overlap) { }

	public record Closed(String by, Instant at) { }

	/**
	 * 승인을 기다림, 확정됨, 확정된 뒤 고치거나 옮기거나 대체됨, 이 방에서 볼 수 없는 조직으로 옮겨짐, 확정되기 전에 거둠, 승인 기한이 지남, 반려됨, 확정된 뒤
	 * 끝남.
	 */
	public enum MemoryState { WAITING, CONFIRMED, CHANGED, ELSEWHERE, WITHDRAWN, EXPIRED, REJECTED, CANCELLED }

	/**
	 * 줄에서 보낸 기억의 지금 상태.
	 *
	 * @param id 지금 쓰이는 기억. 대체됐으면 뒤를 이은 것이다. ELSEWHERE면 보낸 기억이다
	 * @param text 지금 문장. ELSEWHERE이거나 완전 삭제됐으면 null이다
	 * @param agents 지금 그 기억을 쓰는 전문가. 승인을 기다리면 부탁한 전문가다. ELSEWHERE면 비어 있다
	 * @param startsOn 아직 시작하지 않았으면 시작일
	 * @param status 취소할 때 보고 있던 상태로 보낸다
	 * @param share 있던 기억을 함께 쓰는 것이거나 그 요청
	 * @param cancellable 보는 사람이 거두거나 취소할 수 있는가. 함께 쓰는 남의 기억은 아니다
	 * @param replaceable 보낼 때 이 기억을 바꾸라고 할 수 있는가
	 * @param resendable 다시 보낼 수 있는가
	 */
	public record Memory(UUID id, MemoryState state, String text, List<String> agents, LocalDate startsOn, String status, boolean share, boolean cancellable,
			boolean replaceable, boolean resendable) { }

	/**
	 * 보내려는 문장과 비슷한, 이미 있는 기억.
	 *
	 * @param startsOn 아직 시작하지 않았으면 시작일
	 * @param together 함께 쓰거나 바꾸면 그 기억을 쓸 전문가
	 * @param waiting 승인을 기다려 함께 쓰거나 바꿀 수 없다
	 */
	public record Similar(UUID id, String text, LocalDate savedOn, LocalDate startsOn, List<String> agents, List<String> together, boolean waiting) { }

	/** 사람 자리에 있는 로그인 식별자. */
	Stream<String> people() {
		return Stream.concat(Stream.of(savedBy, updatedBy, deletedBy), lines.stream().map(Line::closed).map(closed -> closed == null ? null : closed.by()))
				.filter(Objects::nonNull);
	}

	/** 식별자를 이름으로 바꾼다. 이름을 찾지 못한 사람은 null이다. */
	MeetingView named(Map<String, String> names) {
		return new MeetingView(id, answerId, status, version, basis, progress, skipped, range, grade, memorySavable, names.get(savedBy), savedAt,
				names.get(updatedBy), updatedAt, names.get(deletedBy), deletedAt, deletable, draft,
				lines.stream().map(line -> line.closed() == null ? line : new Line(line.id(), line.line(), line.date(), line.written(), line.current(),
						line.previous(), line.later(), new Closed(names.get(line.closed().by()), line.closed().at()), line.memory())).toList());
	}
}
