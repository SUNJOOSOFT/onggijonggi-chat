package com.onggijonggi.api.chat;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Component;

/**
 * Class Name : ToolConfirmations.java
 * Description : 도구 실행 전 사용자 확인을 기다리는 자리(이슈 #435). 확인을 열면 도구 실행 스레드가 await로 막혀
 *               사람의 결정(확인 API)이나 시간 초과·취소를 기다린다. 결정은 확인을 연 사람(요청자) 본인만 할 수 있다.
 *               메모리에만 둔다 — 기다리는 스레드가 이 서버에 있으므로 서버가 내려가면 기다림도 함께 사라진다.
 */
@Component
public class ToolConfirmations {

	/** 기다림이 끝난 까닭. 실행하는 것은 CONFIRMED뿐이다. */
	public enum Decision {
		CONFIRMED, REJECTED, EXPIRED, CANCELLED
	}

	private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();

	/** 확인 하나를 연다. 연 쪽이 await로 결정을 기다린다. */
	Pending open(UUID threadId, String requesterSubject) {
		Pending opened = new Pending(UUID.randomUUID(), threadId, requesterSubject);
		pending.put(opened.id, opened);
		return opened;
	}

	/**
	 * 사람이 결정한다. 이미 끝났거나(결정·시간 초과·취소) 다른 방의 확인이면 없는 것으로 본다.
	 *
	 * @return 이 결정이 반영됐으면 true
	 * @throws ConfirmationNotFound 그런 확인이 없을 때
	 * @throws ConfirmationForbidden 요청자가 아닌 사람이 결정하려 할 때
	 */
	boolean decide(UUID threadId, UUID confirmationId, String subject, boolean confirmed) {
		Pending target = pending.get(confirmationId);
		if (target == null || !target.threadId.equals(threadId)) {
			throw new ConfirmationNotFound();
		}
		if (!Objects.equals(target.requesterSubject, subject)) {
			throw new ConfirmationForbidden();
		}
		return target.future.complete(confirmed ? Decision.CONFIRMED : Decision.REJECTED);
	}

	/** 기다리고 있는 확인 수. 테스트와 정리 확인용이다. */
	int size() {
		return pending.size();
	}

	final class Pending {

		private final UUID id;
		private final UUID threadId;
		private final String requesterSubject;
		private final CompletableFuture<Decision> future = new CompletableFuture<>();

		private Pending(UUID id, UUID threadId, String requesterSubject) {
			this.id = id;
			this.threadId = threadId;
			this.requesterSubject = requesterSubject;
		}

		UUID id() {
			return id;
		}

		/** 결정을 기다린다. 시간이 다 되면 EXPIRED, 기다리던 스레드가 끊기면 CANCELLED다. 끝나면 목록에서 뺀다. */
		Decision await(Duration timeout) {
			try {
				return future.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
			} catch (TimeoutException expired) {
				// 시간 초과와 결정이 겹치면 먼저 들어간 쪽이 남는다 — complete가 실패하면 결정이 이미 들어온 것이다.
				future.complete(Decision.EXPIRED);
				return future.join();
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
				future.complete(Decision.CANCELLED);
				return future.join();
			} catch (ExecutionException unexpected) {
				return Decision.CANCELLED;
			} finally {
				pending.remove(id, this);
			}
		}

		/** 턴이 끝나 더 기다릴 까닭이 없다. 이미 결정됐으면 그대로 둔다. */
		void cancel() {
			future.complete(Decision.CANCELLED);
		}
	}

	/** 그런 확인이 없다 — 이미 결정됐거나 시간이 지났거나 다른 방의 것이다. */
	static final class ConfirmationNotFound extends org.springframework.web.server.ResponseStatusException {
		ConfirmationNotFound() {
			super(org.springframework.http.HttpStatus.NOT_FOUND, "이미 끝났거나 없는 확인 요청입니다.");
		}
	}

	/** 확인을 요청받은 사람(이 턴을 부른 사람)이 아니다. */
	static final class ConfirmationForbidden extends org.springframework.web.server.ResponseStatusException {
		ConfirmationForbidden() {
			super(org.springframework.http.HttpStatus.FORBIDDEN, "이 확인 요청을 처리할 권한이 없습니다.");
		}
	}
}
