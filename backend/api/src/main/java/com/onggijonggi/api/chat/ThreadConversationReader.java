package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.common.chat.domain.AthKind;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.persistence.MsgFileRepository;
import com.onggijonggi.common.chat.persistence.MsgFileRepository.AttachedName;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import com.onggijonggi.common.chat.persistence.MsgRepository.ConversationExtent;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : ThreadConversationReader.java
 * Description : 협업방 대화 구간 읽기(이슈 #531)의 조회. 끝난 사람·AI 메시지를 DB에서 바로 읽어 번호·이름표·본문으로 돌려준다.
 *               입퇴장·승인 줄과 실패·중지된 답변은 조회 조건에서 빠지고, 실행되지 않은 도구 호출문만 남은 옛 답변도 뺀다(#441).
 *               첨부는 이름만 붙인다 — 내용은 방 문서 검색이 맡는다. 어느 방을 읽는지는 부르는 쪽(턴)이 정하고 모델은 고르지 못한다.
 *               구간·횟수·모델에 돌려줄 글은 ThreadConversationTool이 만든다. 전부 블로킹이라 도구 실행 스레드(boundedElastic)에서 부른다.
 */
@Component
public class ThreadConversationReader {

	/** 한 번에 DB에서 읽는 메시지 수. 보통은 글자 상한에 먼저 걸리고, 짧은 말이 이어진 방에서만 이 수에 걸린다. */
	static final int MAX_ROWS = 300;

	/** 접근 확인을 기다리는 상한. */
	private static final Duration ACCESS_TIMEOUT = Duration.ofSeconds(5);

	/** 이름 조회를 기다리는 상한. 늦는 사람만 빼는 상한(ThreadMessageQueryService)보다 길어야 한다. */
	private static final Duration NAMES_TIMEOUT = Duration.ofSeconds(3);

	private static final Logger log = LoggerFactory.getLogger(ThreadConversationReader.class);

	private final MsgRepository messages;
	private final MsgFileRepository files;
	private final SpeakerNames speakerNames;
	private final ThreadMembershipService membership;
	private final ObjectMapper json;
	private final int maxChars;
	private final int maxCalls;

	public ThreadConversationReader(MsgRepository messages, MsgFileRepository files, SpeakerNames speakerNames,
			ThreadMembershipService membership, ObjectMapper json,
			@Value("${app.thread.ai.conversation-read.max-chars:12000}") int maxChars,
			@Value("${app.thread.ai.conversation-read.max-calls:5}") int maxCalls) {
		if (maxChars < 1 || maxCalls < 1) {
			throw new IllegalArgumentException("app.thread.ai.conversation-read.* must be positive");
		}
		this.messages = messages;
		this.files = files;
		this.speakerNames = speakerNames;
		this.membership = membership;
		this.json = json;
		this.maxChars = maxChars;
		this.maxCalls = maxCalls;
	}

	/** 읽을 구간. 번호는 양끝을 포함하고, 시각은 from을 포함하고 to는 포함하지 않는다. */
	record Range(long fromSeq, long toSeq, Instant from, Instant to) {

		/** PostgreSQL timestamptz에 그대로 넘길 수 있는 양끝. */
		static final Instant EARLIEST = Instant.EPOCH;
		static final Instant LATEST = Instant.parse("9999-01-01T00:00:00Z");

		static Range seqs(long fromSeq, long toSeq) {
			return new Range(fromSeq, toSeq, EARLIEST, LATEST);
		}
	}

	/** 메시지 하나. label은 이름표의 대괄호 안 글(`12/21 14:03 황정민 대리`)이고, partial은 길어서 앞부분만 읽었는지, seen은 AI
	 * 답변이 답할 때 본 방 문서들의 등급(이슈 #544)이다. */
	record Entry(long seq, UUID msgId, Instant at, String label, String body, boolean partial, SeenGrade seen) { }

	/** 구간의 크기와 양끝. */
	record Extent(long total, long firstSeq, long lastSeq, Instant firstAt, Instant lastAt) { }

	/**
	 * 읽은 메시지(번호 순)와 훑은 번호 구간(firstSeq~lastSeq), 같은 구간에서 아직 읽지 않은 부분(다 읽었으면 null). 돌려줄 글이 없어 건너뛴
	 * 옛 답변도 훑은 구간에는 든다. 훑은 메시지가 없으면 firstSeq가 lastSeq보다 크다.
	 */
	record Slice(List<Entry> entries, long firstSeq, long lastSeq, Extent rest) { }

	int maxChars() {
		return maxChars;
	}

	int maxCalls() {
		return maxCalls;
	}

	/** 지금 이 방에서 AI를 부를 수 있는 사람인지 — 메시지를 보낼 때(ThreadWebSocketHandler)와 같은 판정이다. */
	boolean mayRead(UUID threadId, CurrentActor actor) {
		return Boolean.TRUE.equals(membership.isActiveParticipant(threadId, actor.userId())
				.flatMap(participant -> participant ? membership.canEnterWorkspace(threadId, actor.subject()) : Mono.just(false))
				.block(ACCESS_TIMEOUT));
	}

	/** 구간에 읽을 메시지가 얼마나 있는지. 없으면 null이다. exceptId는 빼고 볼 메시지(지금 답하는 요청)이고 없으면 null이다. */
	Extent extent(UUID threadId, Range range, UUID exceptId) {
		ConversationExtent found = messages.findConversationExtent(threadId, range.fromSeq(), range.toSeq(), range.from(),
				range.to(), excepting(exceptId));
		return found == null || found.getTotal() == 0 ? null
				: new Extent(found.getTotal(), found.getFirstSeq(), found.getLastSeq(), found.getFirstAt(), found.getLastAt());
	}

	/**
	 * 구간을 글자 상한까지 읽는다. fromEnd면 구간의 끝(최근)부터 거슬러 고르지만 돌려주는 순서는 늘 번호 순이다.
	 * 상한에 걸리면 메시지 단위로 끊는다 — 첫 메시지 하나가 상한보다 길 때만 그 메시지를 자른다. 자르지 않고 멈추면 이어 읽을
	 * 위치가 나아가지 않는다.
	 */
	Slice read(UUID threadId, Range range, UUID exceptId, boolean fromEnd, SpeakerLabels labels) {
		Sort order = Sort.by(fromEnd ? Sort.Direction.DESC : Sort.Direction.ASC, "seq");
		List<Msg> found = messages.findConversation(threadId, range.fromSeq(), range.toSeq(), range.from(), range.to(),
				excepting(exceptId), PageRequest.of(0, MAX_ROWS, order));
		Map<UUID, Entry> readable = entries(found, labels);

		List<Entry> entries = new ArrayList<>();
		int used = 0;
		Msg last = null;
		for (Msg msg : found) {
			Entry entry = readable.get(msg.getId());
			if (entry != null) {
				int size = entry.label().length() + entry.body().length();
				if (!entries.isEmpty() && used + size > maxChars) break;
				entries.add(size > maxChars ? shortened(entry, maxChars) : entry);
				used += size;
			}
			last = msg;
		}
		if (fromEnd) Collections.reverse(entries);
		if (last == null) return new Slice(List.of(), 1, 0, null);
		Range rest = fromEnd ? new Range(range.fromSeq(), last.getSeq() - 1, range.from(), range.to())
				: new Range(last.getSeq() + 1, range.toSeq(), range.from(), range.to());
		long first = found.get(0).getSeq();
		return new Slice(List.copyOf(entries), Math.min(first, last.getSeq()), Math.max(first, last.getSeq()),
				extent(threadId, rest, exceptId));
	}

	/** 메시지마다 이름표와 본문을 만든다. 돌려줄 글이 없는 메시지는 결과에 없다. 배경 요약(이슈 #532)도 같은 모양으로 읽는다. */
	Map<UUID, Entry> entries(List<Msg> found, SpeakerLabels labels) {
		if (found.isEmpty()) return Map.of();
		Map<UUID, List<String>> attached = files.findNamesByMsgIds(found.stream().map(Msg::getId).toList()).stream()
				.collect(Collectors.groupingBy(AttachedName::getMsgId, Collectors.mapping(AttachedName::getFileName, Collectors.toList())));
		Map<UUID, String> names = names(found.stream().map(Msg::getThrMbrId).filter(Objects::nonNull).distinct().toList());
		Map<UUID, Entry> entries = new HashMap<>();
		for (Msg msg : found) {
			Entry entry = entry(msg, names, attached.get(msg.getId()), labels);
			if (entry != null) entries.put(msg.getId(), entry);
		}
		return entries;
	}

	/** 조회 조건의 `<>`는 null과 견주면 아무것도 고르지 않으므로, 뺄 메시지가 없으면 있을 수 없는 id를 넘긴다. */
	private static UUID excepting(UUID exceptId) {
		return exceptId == null ? new UUID(0, 0) : exceptId;
	}

	/** 돌려줄 글이 없는 메시지(실행되지 않은 도구 호출문만 남은 옛 답변)면 null이다. */
	private Entry entry(Msg msg, Map<UUID, String> names, List<String> attached, SpeakerLabels labels) {
		boolean human = msg.getAthKind() == AthKind.HUMAN;
		String body = human ? msg.getContent() : ModelOutputFilter.forPrompt(msg.getContent());
		if (body == null) return null;
		if (attached != null) {
			body = (body.isBlank() ? "" : body + "\n") + "(첨부 파일: " + String.join(", ", attached) + ")";
		}
		String label = human ? labels.humanLabel(names.get(msg.getThrMbrId()), msg.getCreatedAt())
				: labels.answerLabel(Agent.fromPylJson(json, msg.getPylJson()), msg.getCreatedAt());
		return new Entry(msg.getSeq(), msg.getId(), msg.getCreatedAt(), label, body, false, SeenGrade.of(json, msg));
	}

	/** 이름표까지 maxChars자가 되게 앞부분만 남긴다. */
	static Entry shortened(Entry entry, int maxChars) {
		String body = entry.body();
		int end = Math.max(1, Math.min(body.length(), maxChars - entry.label().length()));
		if (end < body.length() && Character.isHighSurrogate(body.charAt(end - 1))) end--;
		return new Entry(entry.seq(), entry.msgId(), entry.at(), entry.label(),
				body.substring(0, end) + "\n(메시지가 길어 전체 " + body.length() + "자 가운데 앞 " + end + "자만 읽었다. 뒷부분은 읽을 수 없다.)", true, entry.seen());
	}

	/** 이름을 못 찾아도 대화는 읽는다 — 이름표에 "알 수 없는 참여자"로 적힌다. */
	private Map<UUID, String> names(Collection<UUID> authors) {
		if (authors.isEmpty()) return Map.of();
		try {
			Map<UUID, String> names = speakerNames.namesOf(authors).block(NAMES_TIMEOUT);
			return names == null ? Map.of() : names;
		} catch (RuntimeException error) {
			log.warn("발언자 이름 조회 실패 — 이름 없이 대화를 읽는다", error);
			return Map.of();
		}
	}
}
