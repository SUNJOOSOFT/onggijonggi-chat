package com.onggijonggi.api.chat;

import com.onggijonggi.api.chat.ThreadConversationReader.Entry;
import com.onggijonggi.api.chat.ThreadConversationReader.Range;
import com.onggijonggi.common.chat.domain.AthKind;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.persistence.MsgFileRepository;
import com.onggijonggi.common.chat.persistence.MsgFileRepository.AttachedName;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : ThreadSummarySource.java
 * Description : 배경 요약(이슈 #532)이 읽을 대화 묶음을 고른다. 구간 읽기 도구와 같은 조회·이름표를 쓰고, 요약에 다시 들어가면 안 되는
 *               글을 가린다 — AI가 대화를 정리한 답을 또 요약하면 한 번 틀린 값이 원래 결정을 덮는다. 전부 블로킹이다.
 */
@Component
class ThreadSummarySource {

	/** 묶음 앞의 대화를 몇 개 보여 줄지와 하나의 길이. 제안과 확정이 묶음 경계에서 갈려도 무엇을 정했는지 알게 한다. */
	private static final int BEFORE_MESSAGES = 10;
	private static final int BEFORE_CHARS = 400;

	private final MsgRepository messages;
	private final MsgFileRepository files;
	private final MsgPersistenceService persistence;
	private final ThreadConversationReader reader;
	private final ObjectMapper json;

	ThreadSummarySource(MsgRepository messages, MsgFileRepository files, MsgPersistenceService persistence,
			ThreadConversationReader reader, ObjectMapper json) {
		this.messages = messages;
		this.files = files;
		this.persistence = persistence;
		this.reader = reader;
		this.json = json;
	}

	/** 묶음의 메시지 하나. evidence가 아니면 앞뒤 말의 뜻을 알려고 보여 주기만 하고 항목의 근거로 쓰지 않는다. */
	record Line(Entry entry, boolean evidence) { }

	/**
	 * @param before 묶음 바로 앞의 대화
	 * @param lastSeq 실제로 훑은 마지막 메시지의 번호. 뺀 메시지도 훑은 것이다. 훑은 것이 없으면 -1이다
	 * @param nameless 사람이 쓴 메시지가 있는데 이름을 하나도 찾지 못했다
	 */
	record Batch(List<Line> before, List<Line> lines, long lastSeq, boolean nameless) {

		List<Entry> evidence() {
			return lines.stream().filter(Line::evidence).map(Line::entry).toList();
		}
	}

	/**
	 * afterSeq 뒤부터 toSeq까지를 maxChars만큼 읽는다. 메시지 하나는 maxChars가 아니라 maxMessageChars까지 자르지 않는다 — 실패해서
	 * 묶음을 줄여도 긴 메시지의 뒷부분을 잃지 않는다.
	 */
	Batch read(UUID threadId, long afterSeq, long toSeq, int maxChars, int maxMessageChars, SpeakerLabels labels) {
		List<Msg> found = find(threadId, afterSeq + 1, toSeq, ThreadConversationReader.MAX_ROWS, Sort.Direction.ASC);
		Map<UUID, Line> usable = usable(threadId, found, labels);
		List<Line> lines = new ArrayList<>();
		int used = 0;
		long lastSeq = -1;
		for (Msg msg : found) {
			Line line = usable.get(msg.getId());
			if (line != null) {
				int size = size(line.entry());
				if (!lines.isEmpty() && used + size > maxChars) break;
				lines.add(shortened(line, maxMessageChars));
				used += size;
			}
			lastSeq = msg.getSeq();
		}
		List<Msg> earlier = new ArrayList<>(afterSeq < 0 ? List.of()
				: find(threadId, 0, afterSeq, BEFORE_MESSAGES, Sort.Direction.DESC));
		Collections.reverse(earlier);
		Map<UUID, Line> usableEarlier = usable(threadId, earlier, labels);
		List<Line> before = earlier.stream().map(msg -> usableEarlier.get(msg.getId())).filter(Objects::nonNull)
				.map(line -> shortened(line, BEFORE_CHARS)).toList();
		Set<Long> humans = found.stream().filter(msg -> msg.getAthKind() == AthKind.HUMAN).map(Msg::getSeq).collect(Collectors.toSet());
		List<Entry> spoken = lines.stream().map(Line::entry).filter(entry -> humans.contains(entry.seq())).toList();
		boolean nameless = !spoken.isEmpty() && spoken.stream().allMatch(entry -> entry.label().endsWith(SpeakerLabels.UNKNOWN));
		return new Batch(before, List.copyOf(lines), lastSeq, nameless);
	}

	private List<Msg> find(UUID threadId, long fromSeq, long toSeq, int limit, Sort.Direction direction) {
		Range range = Range.seqs(fromSeq, toSeq);
		return messages.findConversation(threadId, range.fromSeq(), range.toSeq(), range.from(), range.to(), new UUID(0, 0),
				PageRequest.of(0, limit, Sort.by(direction, "seq")));
	}

	/**
	 * 요약에 보여 줄 메시지. 다음은 뺀다.
	 * - 답을 받지 못하고 끝난 요청 — 답할 때의 문맥(#482)과 같다.
	 * - 대화를 읽고 쓴 답(대화 출처가 있다)과 회의록을 부탁받은 답.
	 * 남은 AI 답은 문서·웹 출처가 있거나 첨부를 받고 쓴 것만 새 내용으로 보고 근거로 쓴다. 저장된 기억(#541)만 인용한 답은 이미 남긴 사실의 되풀이라
	 * 근거가 아니다 — 취소한 기억이 요약에 남지 않게 한다. 기억과 문서를 함께 인용한 답도 근거가 아니다. 기억이 있으면 서버가 문서를 먼저 찾아 답에 쓰지
	 * 않아도 인용이 붙고, 둘이 다르면 기억의 값도 답에 적힌다. 나머지는 요약이나 문맥을 되풀이한 말일 수 있다.
	 */
	private Map<UUID, Line> usable(UUID threadId, List<Msg> found, SpeakerLabels labels) {
		Map<UUID, Entry> entries = reader.entries(found, labels);
		Set<UUID> unanswered = persistence.unansweredRequestIdsBlocking(threadId,
				found.stream().filter(msg -> msg.getAthKind() == AthKind.HUMAN).map(Msg::getId).toList());
		Set<UUID> requestIds = found.stream().map(Msg::getRplMsgId).filter(Objects::nonNull).collect(Collectors.toSet());
		// 요청은 이 묶음보다 앞에 있을 수 있어 답이 가리키는 id로 따로 읽는다.
		Map<UUID, Msg> requests = requestIds.isEmpty() ? Map.of()
				: messages.findAllById(requestIds).stream().collect(Collectors.toMap(Msg::getId, Function.identity()));
		Set<UUID> withFiles = requestIds.isEmpty() ? Set.of()
				: files.findNamesByMsgIds(requestIds).stream().map(AttachedName::getMsgId).collect(Collectors.toSet());
		Map<UUID, Line> usable = new HashMap<>();
		for (Msg msg : found) {
			Entry entry = entries.get(msg.getId());
			if (entry == null || unanswered.contains(msg.getId())) continue;
			if (msg.getAthKind() == AthKind.HUMAN) {
				usable.put(msg.getId(), new Line(entry, true));
				continue;
			}
			List<String> sources = Citation.fromSrcJson(json, msg.getSrcJson()).stream().map(Citation::kind).toList();
			Msg request = msg.getRplMsgId() == null ? null : requests.get(msg.getRplMsgId());
			if (sources.contains(Citation.CONVERSATION) || (request != null && request.getContent().contains("회의록"))) continue;
			boolean remembered = sources.contains(Citation.MEMORY);
			boolean evidence = sources.stream().anyMatch(kind -> !Citation.MEMORY.equals(kind)
					&& !(remembered && (Citation.DOCUMENT.equals(kind) || Citation.KNOWLEDGE.equals(kind))));
			usable.put(msg.getId(), new Line(entry, evidence || withFiles.contains(msg.getRplMsgId())));
		}
		return usable;
	}

	private static Line shortened(Line line, int maxChars) {
		return size(line.entry()) > maxChars ? new Line(ThreadConversationReader.shortened(line.entry(), maxChars), line.evidence()) : line;
	}

	private static int size(Entry entry) {
		return entry.label().length() + entry.body().length();
	}
}
