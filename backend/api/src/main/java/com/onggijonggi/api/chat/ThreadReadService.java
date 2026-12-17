package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.persistence.ThrRepository;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Class Name : ThreadReadService.java
 * Description : 협업방을 어디까지 읽었는지 남기고, 방마다 안 읽은 메시지 수를 센다(#236).
 *               읽은 위치는 참가 행(thr_mbr.last_read_seq)에 있어 다른 기기에서 읽어도 함께 사라진다.
 */
@Service
public class ThreadReadService {

	/**
	 * 내가 쓴 글과 입퇴장·승인 같은 시스템 줄은 세지 않는다. AI 답변은 끝까지 나온 것만 센다.
	 * 방을 연 적이 없으면(last_read_seq가 비어 있음) 참가하기 전의 대화는 안 읽음이 아니다.
	 */
	private static final String UNREAD = """
			select p.thr_id, count(*) as cnt
			from thr_mbr p
			join thr t on t.id = p.thr_id and t.kind = 'COLLAB' and t.status <> 'ARCHIVED'
			join msg m on m.thr_id = p.thr_id and m.seq > coalesce(p.last_read_seq, -1)
			  and (p.last_read_seq is not null or m.created_at > p.created_at)
			where p.user_id = ? and p.status = 'ACTIVE'
			  and ((m.ath_kind = 'HUMAN' and m.thr_mbr_id <> p.id) or (m.ath_kind = 'AGENT' and m.status = 'COMPLETE'))
			group by p.thr_id
			""";

	private final JdbcTemplate jdbc;
	private final ThrRepository threads;
	private final ThreadWorkspaceService workspaces;
	private final ThreadMembershipService memberships;

	public ThreadReadService(JdbcTemplate jdbc, ThrRepository threads, ThreadWorkspaceService workspaces,
			ThreadMembershipService memberships) {
		this.jdbc = jdbc;
		this.threads = threads;
		this.workspaces = workspaces;
		this.memberships = memberships;
	}

	/** 안 읽은 메시지가 있는 방만 돌려준다. 방 목록과 같은 기준으로, 워크스페이스를 볼 수 없는 방은 빠진다. */
	public Mono<List<UnreadCount>> unread(CurrentActor actor) {
		return Mono.fromCallable(() -> counts(actor.userId()))
				.subscribeOn(Schedulers.boundedElastic())
				.flatMap(counts -> {
					if (counts.isEmpty()) return Mono.just(List.<UnreadCount>of());
					return Mono.fromCallable(() -> threads.findAllById(counts.keySet()))
							.subscribeOn(Schedulers.boundedElastic())
							.flatMap(found -> workspaces.filterVisible(found, actor.subject()))
							.map(visible -> visible.stream().map(Thr::getId)
									.map(id -> new UnreadCount(id, counts.get(id))).toList());
				});
	}

	/** 읽은 위치는 앞으로만 간다. 여러 탭의 요청이 뒤바뀌어 와도 이미 읽은 메시지가 다시 안 읽음이 되지 않는다. */
	public Mono<Void> markRead(UUID threadId, long seq, CurrentActor actor) {
		return memberships.canEnterWorkspace(threadId, actor.subject())
				.flatMap(allowed -> Mono.fromCallable(() -> allowed && advance(threadId, actor.userId(), seq))
						.subscribeOn(Schedulers.boundedElastic()))
				.flatMap(done -> done ? Mono.<Void>empty()
						: Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND)));
	}

	private Map<UUID, Long> counts(UUID userId) {
		Map<UUID, Long> counts = new LinkedHashMap<>();
		jdbc.query(UNREAD, rs -> {
			counts.put(rs.getObject("thr_id", UUID.class), rs.getLong("cnt"));
		}, userId);
		return counts;
	}

	private boolean advance(UUID threadId, UUID userId, long seq) {
		return jdbc.update("""
				update thr_mbr set last_read_seq = greatest(coalesce(last_read_seq, -1), ?)
				where thr_id = ? and user_id = ? and status = 'ACTIVE'
				  and exists (select 1 from thr where id = ? and kind = 'COLLAB')""",
				seq, threadId, userId, threadId) == 1;
	}
}
