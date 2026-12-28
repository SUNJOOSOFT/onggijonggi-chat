package com.onggijonggi.api.chat;

import com.onggijonggi.api.chat.ThreadSummary.Item;
import com.onggijonggi.api.chat.ThreadSummary.Kind;
import com.onggijonggi.api.chat.ThreadSummary.Topic;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : ThreadSummaryStore.java
 * Description : 협업방 배경 요약(이슈 #532)의 저장소. 방마다 어디까지 훑었는지(thr_smm)와 더하기만 하는 항목(thr_smm_item)을 다룬다.
 *               요약이 꺼진 배포에서는 부르지 않는다.
 */
@Component
class ThreadSummaryStore {

	private final JdbcTemplate jdbc;
	private final ObjectMapper json;

	ThreadSummaryStore(JdbcTemplate jdbc, ObjectMapper json) {
		this.jdbc = jdbc;
		this.json = json;
	}

	/**
	 * 요약할 방. lastSeq 뒤부터 settledSeq까지 요약한다.
	 *
	 * @param attempts 같은 이유(error)로 이어진 실패 수
	 */
	record Due(UUID threadId, long lastSeq, long settledSeq, int attempts, String error) { }

	/**
	 * 요약할 메시지가 every개 넘게 쌓인 방 하나. fresh 뒤에 생긴 메시지와 아직 답하는 중인 답변(open 뒤에 시작한 것) 앞까지만 센다 — 저장이
	 * 늦거나 끝나지 않은 메시지를 지나치면 다시 요약하지 않는다. 하루 안에 말이 오간 방이 먼저이고, 그 안에서는 요약한 지 오래된 방부터다.
	 *
	 * 번호를 볼 때는 사람·AI 메시지만 본다. 위험 발화 알림 같은 SYSTEM 줄은 방이 미리 잡아 둔 번호 뒤의 번호를 받기도 해서, 섞으면 그 사이에
	 * 올 대화를 지나친다.
	 */
	Optional<Due> nextDue(int every, Instant now, Instant fresh, Instant open) {
		return jdbc.query("""
				select t.id, coalesce(s.last_seq, -1) as last_seq, b.settled, coalesce(s.att_cnt, 0) as att_cnt, s.err
				from thr t
				left join thr_smm s on s.thr_id = t.id
				cross join lateral (
				    select min(m.seq) filter (where m.created_at > ? or (m.status = 'PENDING' and m.created_at > ?)) as seq,
				           max(m.created_at) as last_at
				    from msg m where m.thr_id = t.id and m.seq > coalesce(s.last_seq, -1) and m.ath_kind in ('HUMAN', 'AGENT')
				) waiting
				cross join lateral (
				    select max(n.seq) as settled, count(*) as total from (
				        select m.seq from msg m
				        where m.thr_id = t.id and m.seq > coalesce(s.last_seq, -1) and (waiting.seq is null or m.seq < waiting.seq)
				          and m.status = 'COMPLETE' and m.ath_kind in ('HUMAN', 'AGENT')
				    ) n
				) b
				where t.kind = 'COLLAB' and t.status = 'ACTIVE' and (s.next_at is null or s.next_at <= ?) and b.total >= ?
				order by (waiting.last_at > ?) desc, coalesce(s.updated_at, 'epoch'::timestamptz), t.id
				limit 1""",
				(rs, row) -> new Due(rs.getObject("id", UUID.class), rs.getLong("last_seq"), rs.getLong("settled"),
						rs.getInt("att_cnt"), rs.getString("err")),
				utc(fresh), utc(open), utc(now), every, utc(now.minusSeconds(24 * 60 * 60))).stream().findFirst();
	}

	/** 그 방의 최근 안건과 안건마다 마지막으로 정한 것. 업무 외와 요약하지 못한 구간은 안건이 아니라 뺀다. */
	List<Topic> recentTopics(UUID threadId, int limit) {
		return jdbc.query("""
				select i.tpc, (select d.content from thr_smm_item d
				               where d.thr_id = i.thr_id and d.tpc = i.tpc and d.kind in ('DECISION', 'CORRECTION', 'FIGURE')
				               order by d.last_seq desc, d.frs_seq desc limit 1) as latest
				from thr_smm_item i where i.thr_id = ? and i.kind not in ('OFF_WORK', 'SKIPPED')
				group by i.thr_id, i.tpc order by max(i.last_seq) desc, i.tpc limit ?""",
				(rs, row) -> new Topic(rs.getString("tpc"), rs.getString("latest")), threadId, limit);
	}

	/** 읽었던 자리(readSeq)가 그대로일 때만 항목을 넣고 newSeq로 옮긴다. 다른 실행이 먼저 옮겼거나 방이 지워졌으면 아무것도 남기지 않고 false다. */
	@Transactional
	public boolean append(UUID threadId, long readSeq, long newSeq, List<Item> items) {
		createRow(threadId);
		int moved = jdbc.update("""
				update thr_smm set last_seq = ?, att_cnt = 0, err = null, next_at = now(), updated_at = now()
				where thr_id = ? and last_seq = ?""", newSeq, threadId, readSeq);
		if (moved == 0) return false;
		jdbc.batchUpdate("insert into thr_smm_item(id, thr_id, kind, tpc, ctg, content, frs_seq, last_seq) values (?, ?, ?, ?, ?, ?, ?, ?)",
				items.stream().map(item -> new Object[] {UUID.randomUUID(), threadId, item.kind().name(), item.topic(), item.category(),
						item.content(), item.firstSeq(), item.lastSeq()}).toList());
		return true;
	}

	/** 이 방의 실패를 적고 nextAt까지 미룬다. 실패한 이유가 바뀌면 1부터 다시 센다. */
	@Transactional
	public void failed(UUID threadId, long readSeq, String error, Instant nextAt) {
		createRow(threadId);
		jdbc.update("""
				update thr_smm set att_cnt = case when err = ? then att_cnt + 1 else 1 end, err = ?, next_at = ?, updated_at = now()
				where thr_id = ? and last_seq = ?""", error, error, utc(nextAt), threadId, readSeq);
	}

	/** 이 방 탓이 아닌 실패(모델 서버에 닿지 않음 등). 실패로 세지 않고, 다음 차례를 다른 방에 넘기기만 한다. */
	@Transactional
	public void postpone(UUID threadId, Instant nextAt) {
		createRow(threadId);
		jdbc.update("update thr_smm set next_at = ?, updated_at = now() where thr_id = ?", utc(nextAt), threadId);
	}

	/** 방이 그 사이 지워졌으면 넣을 것이 없다. */
	private void createRow(UUID threadId) {
		jdbc.update("insert into thr_smm(thr_id) select id from thr where id = ? on conflict (thr_id) do nothing", threadId);
	}

	/** 방의 요약. 한 문장으로 읽어, 읽는 사이 새 묶음이 저장돼도 훑은 자리와 항목이 어긋나지 않는다. */
	Optional<ThreadSummary> find(UUID threadId) {
		List<Item> items = new ArrayList<>();
		List<Long> cursor = jdbc.query("""
				select s.last_seq as cursor_seq, i.kind, i.tpc, i.ctg, i.content, i.frs_seq, i.last_seq, m.created_at as last_at
				from thr_smm s
				left join thr_smm_item i on i.thr_id = s.thr_id
				left join msg m on m.thr_id = i.thr_id and m.seq = i.last_seq
				where s.thr_id = ? order by i.frs_seq, i.last_seq, i.id""",
				(rs, row) -> {
					if (rs.getString("kind") != null) {
						OffsetDateTime at = rs.getObject("last_at", OffsetDateTime.class);
						items.add(new Item(Kind.valueOf(rs.getString("kind")), rs.getString("tpc"), rs.getString("ctg"),
								rs.getString("content"), rs.getLong("frs_seq"), rs.getLong("last_seq"), at == null ? null : at.toInstant()));
					}
					return rs.getLong("cursor_seq");
				}, threadId);
		return cursor.isEmpty() || cursor.get(0) < 0 ? Optional.empty() : Optional.of(new ThreadSummary(cursor.get(0), List.copyOf(items)));
	}

	/** 원문 구간에 있는 AI 답변들이 물려주는 등급(이슈 #544). 끝난 메시지는 바뀌지 않으므로 요약할 때가 아니라 실을 때 읽어도 같다. */
	SeenGrade seenWithin(UUID threadId, SeqSpans spans) {
		if (spans.spans().isEmpty()) return SeenGrade.NONE;
		return jdbc.query("""
				select m.grd_json, case when m.grd_json is null then m.src_json end as old_src
				from unnest(?::bigint[], ?::bigint[]) as span(frs, last)
				join msg m on m.thr_id = ? and m.seq between span.frs and span.last
				where m.ath_kind = 'AGENT' and m.status = 'COMPLETE'""",
				statement -> {
					statement.setArray(1, statement.getConnection().createArrayOf("bigint",
							spans.spans().stream().map(SeqSpans.Span::from).toArray()));
					statement.setArray(2, statement.getConnection().createArrayOf("bigint",
							spans.spans().stream().map(SeqSpans.Span::to).toArray()));
					statement.setObject(3, threadId);
				},
				(rs, row) -> SeenGrade.of(json, rs.getString("grd_json"), rs.getString("old_src")))
				.stream().reduce(SeenGrade.NONE, SeenGrade::plus);
	}

	private static OffsetDateTime utc(Instant at) {
		return at.atOffset(ZoneOffset.UTC);
	}
}
