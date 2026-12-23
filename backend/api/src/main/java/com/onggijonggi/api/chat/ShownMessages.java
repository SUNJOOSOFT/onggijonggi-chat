package com.onggijonggi.api.chat;

import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import reactor.core.scheduler.Scheduler;

/**
 * Class Name : ShownMessages.java
 * Description : 방금 방에 보인 협업방 메시지를 잠깐 기억해, 같은 메시지가 두 번 올라가지 않게 한다(이슈 #564).
 *
 *               연결이 끊기는 순간 보낸 메시지는 닿았는지 화면이 이력으로 가린다. 저장이 방송보다 늦거나 끊긴 연결에 남아 있던 것이
 *               뒤늦게 닿으면, 이력만으로는 이미 올라간 것을 다시 보내는 일을 막지 못한다. 1:1은 저장할 때 idempotency key가
 *               막지만(DirectChatTurnService), 협업방은 방송이 먼저라 방송하기 직전에 여기서 거른다.
 *
 *               메모리에만 든다 — 서버가 다시 뜨면 잊는다. 그때는 저장된 이력이 가린다.
 */
final class ShownMessages {

	/** 1:1의 idempotency key와 같은 기간. 다시 보내는 것은 보통 수초 안의 일이다. */
	static final Duration TTL = Duration.ofMinutes(5);

	private final Scheduler clock;

	/** 넣은 순서가 곧 시각 순서라, 오래된 것은 앞에서부터 지운다. */
	private final Map<Key, Entry> entries = new LinkedHashMap<>();

	ShownMessages(Scheduler clock) {
		this.clock = clock;
	}

	/** 방에 보일 메시지를 적는다. 이미 보인 메시지면 false. 임시 id를 싣지 않은 메시지는 가릴 수 없어 늘 true다. */
	synchronized boolean add(ChatMessageFrame message) {
		purge();
		return message.clientMsgId() == null
				|| entries.putIfAbsent(Key.of(message), new Entry(message, now())) == null;
	}

	/** 적었지만 방에 보이지 못했거나 저장하지 못했다. 다시 보내면 새 메시지로 받는다. */
	synchronized void remove(UUID threadId, String subject, String clientMsgId) {
		entries.remove(new Key(threadId, subject, clientMsgId));
	}

	synchronized Optional<ChatMessageFrame> find(UUID threadId, String subject, String clientMsgId) {
		purge();
		return Optional.ofNullable(entries.get(new Key(threadId, subject, clientMsgId))).map(Entry::message);
	}

	private void purge() {
		long oldest = now() - TTL.toMillis();
		Iterator<Entry> iterator = entries.values().iterator();
		while (iterator.hasNext() && iterator.next().at() <= oldest) {
			iterator.remove();
		}
	}

	private long now() {
		return clock.now(TimeUnit.MILLISECONDS);
	}

	/** 임시 id는 화면이 만든 값이라 사람까지 함께 본다 — 남의 메시지를 막거나 엿볼 수 없게. */
	private record Key(UUID threadId, String subject, String clientMsgId) {

		static Key of(ChatMessageFrame message) {
			return new Key(message.threadId(), message.from(), message.clientMsgId());
		}
	}

	private record Entry(ChatMessageFrame message, long at) {
	}
}
