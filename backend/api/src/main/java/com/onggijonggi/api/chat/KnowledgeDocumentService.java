package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.document.KnowledgeGrade;
import com.onggijonggi.common.knowledge.KnowledgeActor;
import com.onggijonggi.common.knowledge.KnowledgeAuditEntry;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import com.onggijonggi.common.knowledge.KnowledgeChange;
import com.onggijonggi.common.knowledge.KnowledgeChangeReplayedException;
import com.onggijonggi.common.knowledge.KnowledgeRequest;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.unit.DataSize;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : KnowledgeDocumentService.java
 * Description : 노드에 붙는 서류철 문서의 등록·버전 교체·다시 처리·전문가 표시와 보안 등급(#545) 변경·이동·삭제와 조회(#536). 플랫폼 관리자 인가는
 *               SecurityConfig가 경로로 한다. 호출부는 boundedElastic에서 실행한다.
 *               모든 변경은 고객사 → 문서 → 노드 → (이미 끝난 요청인지) → 버전·회차 → 기록 순서로 잠근다. 노드를 끝난 요청인지 보기 전에
 *               잠가야, 동시에 온 같은 등록 요청의 진 쪽이 '같은 파일' 거절이 아니라 앞 결과를 받는다. 노드·문서의 상태는 그 뒤에 봐서,
 *               응답만 유실된 요청의 재전송이 그사이 바뀐 상태 때문에 실패하지 않게 한다.
 *               ThreadDocumentService의 파일 규칙과 Agent의 키를 함께 쓰려고 chat 패키지에 둔다.
 */
@Service
public class KnowledgeDocumentService implements KnowledgeReverter {

	private static final String RESTORED = "RESTORED";
	/** 전문가 표시의 허용 값과 저장 순서. 공통이 먼저고 나머지는 Agent의 키다. */
	private static final List<String> AGENTS = Stream.concat(Stream.of("common"), Arrays.stream(Agent.values()).map(Agent::key)).toList();
	/** 처리가 끝난 실패 회차는 청크를 정리하면 PURGED가 되고 err는 남는다. 진행 중 회차의 err는 재시도 사유라 보이지 않는다. */
	private static final String VERSIONS = """
			select v.*, (select case when r.status in ('FAILED', 'PURGED') then r.err end from knw_doc_run r
			    where r.doc_id = v.doc_id and r.ver_id = v.id order by r.run_seq desc limit 1) as err
			from knw_doc_ver v where v.doc_id = any(?) order by v.ver_seq desc""";

	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final KnowledgeAuditWriter audits;
	private final KnowledgeSources sources;
	private final ObjectMapper json;
	private final GradeProperties grades;
	private final long maxFileBytes;

	KnowledgeDocumentService(JdbcTemplate jdbc, PlatformTransactionManager manager, KnowledgeAuditWriter audits, KnowledgeSources sources,
			ObjectMapper json, GradeProperties grades, @Value("${app.knowledge.max-file-size}") DataSize maxFileSize) {
		this.jdbc = jdbc;
		this.transactions = new TransactionTemplate(manager);
		this.audits = audits;
		this.sources = sources;
		this.json = json;
		this.grades = grades;
		this.maxFileBytes = maxFileSize.toBytes();
	}

	private record Document(UUID id, UUID node, String title, List<String> agents, UUID currentVersion, boolean deleted, KnowledgeGrade grade) { }
	private record Listed(UUID id, UUID node, String title, List<String> agents, String category, KnowledgeDocumentView.Grading grading,
			UUID currentVersion, UUID user, Instant createdAt, Instant updatedAt) { }
	private record Node(UUID id, boolean attachable, boolean common) { }
	/** lastRun은 이 버전을 처리한 마지막 회차 번호, used는 처리를 마쳐 쓰인 적이 있는지다. */
	private record Version(UUID id, int seq, String hash, String status, int lastRun, boolean used) {
		boolean processing() { return status.equals("PROCESSING"); }
	}
	/** 잠근 문서(등록이면 null)와 노드(없거나 다른 회사 것이면 null). */
	private record Locked(Document document, Node node) { }
	/** 이미 끝난 요청이면 done, 아니면 reserved만 있다. */
	private record Reservation(KnowledgeDocumentView done, KnowledgeSources.Reserved reserved) { }

	// ------------------------------------------------------------------ 조회

	public List<KnowledgeDocumentView> list(String tenantKey, UUID node) {
		UUID tenant = tenant(tenantKey);
		if (jdbc.queryForList("select 1 from wrk_node where id = ? and tnn_id = ?", node, tenant).isEmpty()) throw notFound();
		return views("d.wrk_node_id = ? and d.status = 'ACTIVE'", node);
	}

	/** 서류철과 스킬을 붙일 수 있는 노드. COMMON이 먼저고 나머지는 이름순이다. ROOT 바로 아래가 맨 위라 parentId가 없다. */
	public KnowledgeNodesView nodes(String tenantKey) {
		UUID tenant = tenant(tenantKey);
		return new KnowledgeNodesView(maxFileBytes, grades.displayNames(), jdbc.query("""
				select n.id, p.id as parent, n.name, n.kind = 'COMMON' as common,
				    (select count(*) from knw_doc d where d.wrk_node_id = n.id and d.status = 'ACTIVE') as documents,
				    (select count(*) from knw_skl s where s.wrk_node_id = n.id and s.status in ('ACTIVE', 'DISABLED')) as skills
				from wrk_node n left join wrk_node p on p.id = n.prn_id and p.kind <> 'ROOT'
				where n.tnn_id = ? and n.status = 'ACTIVE' and n.kind <> 'ROOT'
				order by common desc, n.name, n.id""", (rs, row) -> new KnowledgeNodesView.Node(rs.getObject("id", UUID.class),
				rs.getObject("parent", UUID.class), rs.getString("name"), rs.getBoolean("common"), rs.getInt("documents"),
				rs.getInt("skills")), tenant), attention(tenant));
	}

	/** 관리자가 확인할 서류철. 받아들이거나 낮추거나 옮기면 사라지므로 읽음 표시를 두지 않는다. */
	private List<KnowledgeNodesView.Attention> attention(UUID tenant) {
		return jdbc.query("select " + KnowledgeGrade.COLUMNS + ", d.id, d.wrk_node_id, d.title from knw_doc d"
				+ " left join knw_doc_tag t on t.ver_id = d.cur_ver_id where d.tnn_id = ? and d.status = 'ACTIVE' order by d.created_at, d.id",
				(rs, row) -> {
					KnowledgeGrade grade = KnowledgeGrade.read(rs, grades.taggingEnabled());
					KnowledgeNodesView.Kind kind = KnowledgeNodesView.Kind.of(grade);
					return kind == null ? null : new KnowledgeNodesView.Attention(rs.getObject("id", UUID.class),
							rs.getObject("wrk_node_id", UUID.class), rs.getString("title"), kind);
				}, tenant).stream().filter(Objects::nonNull).toList();
	}

	/** 새 버전부터. 삭제된 문서도 볼 수 있다. */
	public List<KnowledgeDocumentView.Version> versions(String tenantKey, UUID document) {
		requireDocument(tenant(tenantKey), document);
		return versionViews(List.of(document)).get(document);
	}

	/** 새 변경부터. 삭제된 문서도 볼 수 있다. */
	public List<KnowledgeDocumentView.Event> history(String tenantKey, UUID document) {
		UUID tenant = tenant(tenantKey);
		requireDocument(tenant, document);
		return jdbc.query("select " + KnowledgeAuditEntry.COLUMNS
				+ " from knw_adt where tnn_id = ? and trg_kind in (?, ?) and trg_id = ? order by seq desc", KnowledgeAuditEntry.MAPPER,
				tenant, KnowledgeTargetKind.FOLDER.name(), KnowledgeTargetKind.GRADE.name(), document).stream()
				.map(entry -> KnowledgeDocumentView.Event.of(entry, json))
				.toList();
	}

	// ------------------------------------------------------------------ 변경

	public KnowledgeDocumentView register(String tenantKey, CurrentActor actor, UUID requestId, UUID node, String title, Set<String> agents,
			Grade grade, String fileName, byte[] content) {
		String name = title(title);
		List<String> marks = agents(agents);
		ThreadDocumentService.validate(fileName, content, maxFileBytes);
		String hash = ThreadDocumentService.digest(content);
		UUID document = UUID.randomUUID();
		KnowledgeRequest request = request(tenantKey, actor, requestId, null, "REGISTERED", Map.of("nodeId", node.toString(), "title", name,
				"agents", Set.copyOf(marks), "grade", grade.name(), "fileName", fileName, "contentHash", hash));
		return upload(request, node, grade, document, hash, content, (locked, version) -> {
			jdbc.update("insert into knw_doc(id, tnn_id, wrk_node_id, title, agn, user_id, hmn_grd, hmn_grd_user_id)"
					+ " values (?, ?, ?, ?, ?, ?, ?, ?)", document, request.tenantId(), node, name, marks.toArray(String[]::new), actor.userId(),
					grade.name(), actor.userId());
			addVersion(document, version, 1, fileName, content.length, hash, actor);
			return new KnowledgeChange(document, node, null,
					Map.of("nodeId", node.toString(), "title", name, "agents", Set.copyOf(marks), "grade", grade.name(), "version", 1), null, hash);
		});
	}

	public KnowledgeDocumentView replace(String tenantKey, UUID document, CurrentActor actor, UUID requestId, String fileName, byte[] content) {
		ThreadDocumentService.validate(fileName, content, maxFileBytes);
		String hash = ThreadDocumentService.digest(content);
		KnowledgeRequest request = request(tenantKey, actor, requestId, document, "VERSION_REPLACED",
				Map.of("fileName", fileName, "contentHash", hash));
		return upload(request, null, null, document, hash, content, (locked, version) -> {
			List<Version> versions = versionsOf(document);
			Version latest = versions.get(0);
			Version before = versions.stream().filter(value -> value.id().equals(locked.document().currentVersion())).findFirst().orElse(latest);
			int seq = latest.seq() + 1;
			addVersion(document, version, seq, fileName, content.length, hash, actor);
			return new KnowledgeChange(document, locked.node().id(), Map.of("version", before.seq()), Map.of("version", seq), before.hash(), hash);
		});
	}

	/**
	 * 보관된 원본으로 다시 처리한다. 현재 버전(색인이 지워졌거나 임베딩 모델이 바뀐 경우)이나 실패한 최신 버전만 받는다. 현재 버전 표시와
	 * 이전 청크는 처리가 끝날 때까지 그대로다. 변경 기록 대상이 아니라 요청 키를 받지 않는다 — 두 번 누르면 두 번째는 처리 중(409)이다.
	 */
	public void reprocess(String tenantKey, UUID document, UUID version) {
		UUID tenant = tenant(tenantKey);
		transactions.executeWithoutResult(tx -> {
			Locked locked = requireLive(lock(tenant, document, null));
			List<Version> versions = versionsOf(document);
			Version target = versions.stream().filter(value -> value.id().equals(version)).findFirst()
					.orElseThrow(KnowledgeDocumentService::notFound);
			requireIdle(document);
			boolean failedLatest = target == latest(versions, locked.document().currentVersion()) && target.status().equals("FAILED");
			if (!target.id().equals(locked.document().currentVersion()) && !failedLatest) throw ThreadDocumentException.conflict();
			processAgain(locked, target);
		});
	}

	private void processAgain(Locked locked, Version version) {
		// 실패한 버전과 이전 버전은 같은 파일 검사에서 빠져 있었다. 그사이 다른 문서가 같은 파일을 올렸을 수 있다.
		requireUnique(locked.node().id(), List.of(version.hash()), locked.document().id());
		jdbc.update("update knw_doc_ver set status = 'PROCESSING' where id = ?", version.id());
		addRun(locked.document().id(), version.id());
	}

	public KnowledgeDocumentView changeAgents(String tenantKey, UUID document, CurrentActor actor, UUID requestId, Set<String> agents) {
		List<String> marks = agents(agents);
		KnowledgeRequest request = request(tenantKey, actor, requestId, document, "AGENTS_CHANGED", Map.of("agents", Set.copyOf(marks)));
		return apply(request, null, locked -> {
			// 기록 없는 성공으로 답하면 늦게 온 재전송이 나중 변경을 되돌릴 수 있다. 이동도 같다.
			if (Set.copyOf(locked.document().agents()).equals(Set.copyOf(marks))) throw ThreadDocumentException.conflict();
			return setAgents(locked, marks);
		});
	}

	private KnowledgeChange setAgents(Locked locked, List<String> marks) {
		Document document = locked.document();
		jdbc.update("update knw_doc set agn = ?, updated_at = now() where id = ?", marks.toArray(String[]::new), document.id());
		return new KnowledgeChange(document.id(), locked.node().id(), Map.of("agents", Set.copyOf(document.agents())),
				Map.of("agents", Set.copyOf(marks)), null, null);
	}

	public KnowledgeDocumentView move(String tenantKey, UUID document, CurrentActor actor, UUID requestId, UUID node) {
		KnowledgeRequest request = request(tenantKey, actor, requestId, document, "NODE_MOVED", Map.of("nodeId", node.toString()));
		return apply(request, node, locked -> {
			if (locked.document().node().equals(node)) throw ThreadDocumentException.conflict();
			return setNode(locked);
		});
	}

	/** 잠근 노드로 옮긴다. */
	private KnowledgeChange setNode(Locked locked) {
		Document document = locked.document();
		UUID node = locked.node().id();
		requireAttachable(locked.node());
		// 판정 전이면 옮길 수 있다. 판정이 기밀로 나오면 검색에서 빠진다(KnowledgeGrade.blocked).
		requireNotSecret(locked.node(), document.grade().known());
		requireUnique(node, versionsOf(document.id()).stream()
				.filter(version -> version.processing() || version.id().equals(document.currentVersion()))
				.map(Version::hash).toList(), document.id());
		jdbc.update("update knw_doc set wrk_node_id = ?, updated_at = now() where id = ?", node, document.id());
		return new KnowledgeChange(document.id(), node, Map.of("nodeId", document.node().toString()), Map.of("nodeId", node.toString()), null, null);
	}

	/**
	 * 관리자가 등급을 고른다. 최종 등급이 낮아지면 이유가 필요하고, 낮춘 것은 지금 버전에만 통한다. AI 판정과 같은 등급을 고르면 판정을 받아들인
	 * 것이라 최종 등급은 그대로여도 바뀐 것이다. COMMON의 문서를 기밀로 올리는 것은 막지 않는다 — 바로 검색에서 빠진다.
	 */
	KnowledgeDocumentView changeGrade(String tenantKey, UUID document, CurrentActor actor, KnowledgeGradeChange change) {
		return apply(change.request(tenant(tenantKey), actor, KnowledgeGrade.DOCUMENT, document), null, locked -> {
			KnowledgeGrade now = locked.document().grade();
			UUID version = locked.document().currentVersion();
			return setGrade(locked, actor, change.next(version == null ? null : version.toString(), now).orElseThrow(ThreadDocumentException::conflict));
		});
	}

	private KnowledgeChange setGrade(Locked locked, CurrentActor actor, KnowledgeGrade next) {
		Document document = locked.document();
		KnowledgeGrade now = document.grade();
		jdbc.update("update knw_doc set hmn_grd = ?, hmn_grd_user_id = ?, chc_grd = ?, chc_ver_id = ?, updated_at = now() where id = ?",
				next.picked().name(), actor.userId(), next.checked() == null ? null : next.checked().name(),
				next.checked() == null ? null : document.currentVersion(), document.id());
		Integer seq = currentSeq(document, versionsOf(document.id()));
		return new KnowledgeChange(document.id(), locked.node().id(),
				KnowledgeGrade.recorded(KnowledgeGrade.DOCUMENT, now.settled(), now.picked(), seq),
				KnowledgeGrade.recorded(KnowledgeGrade.DOCUMENT, next.settled(), next.picked(), seq), null, null);
	}

	/** 기록은 남기고 모든 버전의 원본을 지운다. 진행 중 회차는 건드리지 않는다 — ETL이 문서 상태를 보고 스스로 멈춘 뒤 청크를 지운다. */
	public void delete(String tenantKey, UUID document, CurrentActor actor, UUID requestId) {
		apply(request(tenantKey, actor, requestId, document, "DELETED", Map.of()), null, locked -> {
			Document before = locked.document();
			String hash = versionsOf(document).stream().filter(version -> version.id().equals(before.currentVersion()))
					.map(Version::hash).findFirst().orElse(null);
			// 이 문서를 쓴 답변의 등급을 나중에도 알 수 있게 지금 최종 등급을 남긴다.
			Grade last = before.grade().settled();
			jdbc.update("update knw_doc set status = 'DELETED', deleted_at = now(), updated_at = now(), last_grd = ? where id = ?",
					last == null ? null : last.name(), document);
			jdbc.update("update knw_doc_ver set status = 'CANCELLED' where doc_id = ? and status = 'PROCESSING'", document);
			sources.discard(document);
			return new KnowledgeChange(document, before.node(),
					Map.of("nodeId", before.node().toString(), "title", before.title(), "agents", Set.copyOf(before.agents())), null, hash, null);
		});
	}

	// ------------------------------------------------------------------ 되돌리기

	@Override
	public Map<Long, KnowledgeAuditView.Revert> revertStates(UUID tenant, List<RecordedChange> changes) {
		UUID[] ids = changes.stream().map(change -> change.entry().targetId()).distinct().toArray(UUID[]::new);
		Map<UUID, List<Version>> versions = versionsOf(ids);
		Map<Long, KnowledgeAuditView.Revert> states = new HashMap<>();
		for (Document document : documents(tenant, ids)) changes.stream().filter(change -> change.entry().targetId().equals(document.id()))
				.forEach(change -> states.put(change.entry().seq(), revertState(change, document, versions.getOrDefault(document.id(), List.of()))));
		return states;
	}

	/** 지금 상태가 기록의 "바뀐 뒤"와 같은지 본다. 앞 값이 지금의 규칙에 맞는지는 되돌릴 때 본다. */
	private static KnowledgeAuditView.Revert revertState(RecordedChange change, Document document, List<Version> versions) {
		if (document.deleted()) return KnowledgeAuditView.Revert.DELETED;
		Integer current = currentSeq(document, versions);
		if (change.grade()) return change.gradeState(document.grade(), current);
		return switch (change.action()) {
			case "REGISTERED" -> KnowledgeAuditView.Revert.CREATED;
			case "VERSION_REPLACED", RESTORED -> versionState(change, document, versions);
			case "AGENTS_CHANGED" -> change.agentsState(document.agents());
			case "NODE_MOVED" -> change.nodeState(document.node());
			default -> KnowledgeAuditView.Revert.UNSUPPORTED;
		};
	}

	private static KnowledgeAuditView.Revert versionState(RecordedChange change, Document document, List<Version> versions) {
		Integer after = RecordedChange.version(change.after());
		boolean used = Objects.equals(currentSeq(document, versions), after);
		if (!used && !Objects.equals(latest(versions, document.currentVersion()).seq(), after)) return KnowledgeAuditView.Revert.CHANGED;
		if (versions.stream().anyMatch(Version::processing)) return KnowledgeAuditView.Revert.PROCESSING;
		if (!used) return KnowledgeAuditView.Revert.UNUSED;
		Version before = versions.stream().filter(version -> isBefore(change, version)).findFirst().orElse(null);
		if (before == null || !before.used()) return KnowledgeAuditView.Revert.PREVIOUS_UNUSED;
		return before.status().equals("READY") ? KnowledgeAuditView.Revert.AVAILABLE : KnowledgeAuditView.Revert.PREVIOUS_FAILED;
	}

	/** 이 기록에서 바꾸기 전에 쓰던 버전인가. */
	private static boolean isBefore(RecordedChange change, Version version) {
		return Objects.equals(version.seq(), RecordedChange.version(change.before()));
	}

	/** 버전 교체를 되돌리면 앞 버전을 보관된 원본으로 다시 처리한다. 끝나면 ETL이 그 버전을 현재로 바꾸고, 그때까지 지금 버전이 쓰인다. */
	@Override
	public void revert(KnowledgeRevert revert) {
		RecordedChange change = revert.change();
		if (change.grade()) {
			revert(revert, change.gradeAction(), null, (locked, versions) -> setGrade(locked, revert.actor(),
					change.previousGrade(locked.document().grade(), currentSeq(locked.document(), versions)).orElseThrow(KnowledgeRevertException::changed)));
			return;
		}
		switch (change.action()) {
			case "VERSION_REPLACED", RESTORED -> revert(revert, RESTORED, null, (locked, versions) -> {
				Version target = versions.stream().filter(version -> isBefore(change, version)).findFirst().orElseThrow();
				Version now = versions.stream().filter(version -> version.id().equals(locked.document().currentVersion())).findFirst().orElseThrow();
				requireNotSecret(locked.node(), gradeOn(locked.document().id(), target.id()).known());
				processAgain(locked, target);
				// 앞 버전은 올린 때가 옛날이라, 남기지 않으면 방금 바꾼 서류철이 오래된 것으로 보인다.
				jdbc.update("update knw_doc set updated_at = now() where id = ?", locked.document().id());
				return new KnowledgeChange(locked.document().id(), locked.node().id(), Map.of("version", now.seq()), Map.of("version", target.seq()),
						now.hash(), target.hash());
			});
			case "AGENTS_CHANGED" -> revert(revert, "AGENTS_CHANGED", null,
					(locked, versions) -> setAgents(locked, agents(RecordedChange.agents(change.before()))));
			case "NODE_MOVED" -> revert(revert, "NODE_MOVED", change.nodeBefore(), (locked, versions) -> setNode(locked));
			default -> throw KnowledgeRevertException.unavailable();
		}
	}

	private void revert(KnowledgeRevert revert, String action, UUID node, BiFunction<Locked, List<Version>, KnowledgeChange> work) {
		apply(revert.request(action), node, locked -> {
			List<Version> versions = versionsOf(locked.document().id());
			KnowledgeRevert.require(revertState(revert.change(), locked.document(), versions));
			return revert.mark(work.apply(locked, versions));
		});
	}

	/** 그 버전이 현재 버전이면 될 등급. */
	private KnowledgeGrade gradeOn(UUID document, UUID version) {
		return jdbc.queryForObject("select " + KnowledgeGrade.COLUMNS + " from (select wrk_node_id, hmn_grd, chc_grd, chc_ver_id, ?::uuid as cur_ver_id"
				+ " from knw_doc where id = ?) d left join knw_doc_tag t on t.ver_id = d.cur_ver_id",
				(rs, row) -> KnowledgeGrade.read(rs, grades.taggingEnabled()), version, document);
	}

	// ------------------------------------------------------------------ 공통 길

	private interface NewVersion {
		KnowledgeChange apply(Locked locked, UUID version);
	}

	/** 등록과 버전 교체. grade는 등록할 때 고른 등급이고 교체면 null이다. 예약 → 원본 저장(트랜잭션 밖) → 확정. 저장하는 동안 상태가 바뀔 수 있어 확정할 때 같은 검사를 다시 한다. */
	private KnowledgeDocumentView upload(KnowledgeRequest request, UUID node, Grade grade, UUID document, String hash, byte[] content,
			NewVersion work) {
		UUID version = UUID.randomUUID();
		Reservation first = transactions.execute(tx -> {
			Locked locked = lock(request.tenantId(), request.targetId(), node);
			var done = audits.replayed(request);
			if (done.isPresent()) return new Reservation(view(done.get().targetId()), null);
			requireUploadable(requireLive(locked), hash, grade);
			return new Reservation(null, sources.reserve(request.tenantId(), document, version, hash));
		});
		if (first.done() != null) return first.done();
		sources.save(first.reserved(), content);
		return apply(request, node, locked -> {
			requireUploadable(locked, hash, grade);
			sources.confirm(first.reserved());
			return work.apply(locked, version);
		});
	}

	/** 기록을 남기는 변경은 모두 여기로 온다. work는 상태 검사와 변경을 하고 기록할 내용을 돌려준다. */
	private KnowledgeDocumentView apply(KnowledgeRequest request, UUID node, Function<Locked, KnowledgeChange> work) {
		try {
			return transactions.execute(tx -> {
				Locked locked = lock(request.tenantId(), request.targetId(), node);
				var done = audits.replayed(request);
				if (done.isPresent()) return view(done.get().targetId());
				KnowledgeChange change = work.apply(requireLive(locked));
				audits.record(request, change);
				return view(change.targetId());
			});
		} catch (KnowledgeChangeReplayedException | DataIntegrityViolationException lost) {
			// 동시에 온 같은 요청에 졌을 수 있다(KnowledgeAuditWriter 머리말). 내 변경은 되돌려졌다.
			return transactions.execute(tx -> view(audits.replayed(request).orElseThrow(() -> lost).targetId()));
		}
	}

	private KnowledgeRequest request(String tenantKey, CurrentActor actor, UUID requestId, UUID document, String action,
			Map<String, Object> values) {
		return new KnowledgeRequest(tenant(tenantKey), requestId, KnowledgeActor.user(actor.userId()), KnowledgeTargetKind.FOLDER, document,
				action, null, values);
	}

	/**
	 * 고객사 → 문서 → 노드 순서로 잠근다. node가 null이면 문서가 지금 붙어 있는 노드를 잠근다 — 문서를 잠근 뒤에 읽어야 그사이의 이동을
	 * 놓치지 않는다. 고객사 행의 FOR SHARE는 노드를 끄는 두 길(FOR UPDATE)과, 노드 행은 같은 노드의 같은 파일 검사끼리 줄을 세운다.
	 */
	private Locked lock(UUID tenant, UUID document, UUID node) {
		if (jdbc.queryForList("select id from tnn where id = ? and status = 'ACTIVE' for share", tenant).isEmpty()) throw notFound();
		if (document != null) jdbc.queryForList("select id from knw_doc where id = ? and tnn_id = ? for update", document, tenant);
		// 잠근 뒤에 따로 읽는다. 잠그면서 함께 읽으면 기다리는 동안 ETL이 저장한 AI 판정을 놓친다.
		Document found = document == null ? null : documents(tenant, document).stream().findFirst().orElseThrow(KnowledgeDocumentService::notFound);
		return new Locked(found, jdbc.query("select id, status = 'ACTIVE' and kind <> 'ROOT' as attachable, kind = 'COMMON' as common from wrk_node"
				+ " where id = ? and tnn_id = ? for no key update",
				(rs, row) -> new Node(rs.getObject("id", UUID.class), rs.getBoolean("attachable"), rs.getBoolean("common")),
				node == null ? found.node() : node, tenant).stream().findFirst().orElse(null));
	}

	private List<Document> documents(UUID tenant, UUID... ids) {
		return jdbc.query("select " + KnowledgeGrade.COLUMNS + ", d.id, d.wrk_node_id, d.title, d.agn,"
				+ " d.cur_ver_id, d.status from knw_doc d left join knw_doc_tag t on t.ver_id = d.cur_ver_id where d.tnn_id = ? and d.id = any(?)",
				(rs, row) -> new Document(rs.getObject("id", UUID.class), rs.getObject("wrk_node_id", UUID.class), rs.getString("title"),
						agents(rs), rs.getObject("cur_ver_id", UUID.class), rs.getString("status").equals("DELETED"),
						KnowledgeGrade.read(rs, grades.taggingEnabled())), tenant, ids);
	}

	private static Locked requireLive(Locked locked) {
		if (locked.node() == null || (locked.document() != null && locked.document().deleted())) throw notFound();
		return locked;
	}

	private void requireUploadable(Locked locked, String hash, Grade grade) {
		requireAttachable(locked.node());
		requireNotSecret(locked.node(), grade);
		if (locked.document() != null) requireIdle(locked.document().id());
		// 버전 교체도 자기 문서를 빼지 않는다. 현재 버전과 같은 파일로 바꾸는 것도 거절한다.
		requireUnique(locked.node().id(), List.of(hash), null);
	}

	/** 문서당 진행 중 회차는 하나다(uq_knw_doc_run_active). 어느 버전이든 처리 중이면 끝날 때까지 새 처리를 받지 않는다. */
	private void requireIdle(UUID document) {
		if (!jdbc.queryForList("select 1 from knw_doc_run where doc_id = ? and status in ('PENDING', 'RUNNING')", document).isEmpty())
			throw ThreadDocumentException.processing();
	}

	private static void requireAttachable(Node node) {
		if (!node.attachable()) throw ThreadDocumentException.nodeNotAttachable();
	}

	private static void requireNotSecret(Node node, Grade grade) {
		if (node.common() && grade == Grade.SECRET) throw ThreadDocumentException.secretInCommon();
	}

	/** 그 노드의 활성 문서 가운데 현재 버전이나 처리 중 버전이 같은 파일이면 거절한다. 예전 버전과 실패한 버전은 보지 않는다. */
	private void requireUnique(UUID node, List<String> hashes, UUID except) {
		if (Boolean.TRUE.equals(jdbc.queryForObject("""
				select exists(select 1 from knw_doc d join knw_doc_ver v on v.doc_id = d.id
				where d.wrk_node_id = ? and d.status = 'ACTIVE' and v.content_hash = any(?)
				  and (v.id = d.cur_ver_id or v.status = 'PROCESSING') and d.id is distinct from ?::uuid)""",
				Boolean.class, node, hashes.toArray(String[]::new), except))) throw ThreadDocumentException.duplicateFile();
	}

	/** 새 버전부터. 문서에는 버전이 늘 하나 이상 있다. */
	private List<Version> versionsOf(UUID document) {
		return versionsOf(new UUID[] { document }).get(document);
	}

	/** 문서마다 새 버전부터. */
	private Map<UUID, List<Version>> versionsOf(UUID[] documents) {
		Map<UUID, List<Version>> versions = new HashMap<>();
		jdbc.query("select v.doc_id, v.id, v.ver_seq, v.content_hash, v.status, (select coalesce(max(r.run_seq), 0) from knw_doc_run r"
				// 마친 회차만 모델을 남긴다. 정리된 회차는 마친 것도 실패한 것도 PURGED라 상태로는 가릴 수 없다.
				+ " where r.doc_id = v.doc_id and r.ver_id = v.id) as last_run, exists (select 1 from knw_doc_run r"
				+ " where r.doc_id = v.doc_id and r.ver_id = v.id and r.emb_mdl is not null) as used from knw_doc_ver v where v.doc_id = any(?) order by v.ver_seq desc",
				(ResultSet rs) -> {
					versions.computeIfAbsent(rs.getObject("doc_id", UUID.class), key -> new ArrayList<>()).add(new Version(
							rs.getObject("id", UUID.class), rs.getInt("ver_seq"), rs.getString("content_hash"), rs.getString("status"),
							rs.getInt("last_run"), rs.getBoolean("used")));
				}, (Object) documents);
		return versions;
	}

	/**
	 * 마지막으로 처리한 버전. 보통 가장 최근에 올린 버전이지만, 교체를 되돌리면 앞 버전이다. 올린 버전이 실패한 뒤 쓰던 버전을 다시 처리했으면
	 * 실패한 버전이다 — 아니면 그 실패가 화면에서 사라지고 다시 시도할 수 없다.
	 */
	private static Version latest(List<Version> versions, UUID current) {
		Version newest = versions.get(0);
		Version last = versions.stream().max(Comparator.comparingInt(Version::lastRun)).orElse(newest);
		return last.id().equals(current) && newest.status().equals("FAILED") ? newest : last;
	}

	/** 지금 쓰는 버전 번호. 첫 처리가 끝나기 전이면 null이다. */
	private static Integer currentSeq(Document document, List<Version> versions) {
		return versions.stream().filter(version -> version.id().equals(document.currentVersion())).map(Version::seq).findFirst().orElse(null);
	}

	private void addVersion(UUID document, UUID version, int seq, String fileName, long size, String hash, CurrentActor actor) {
		jdbc.update("insert into knw_doc_ver(id, doc_id, ver_seq, file_name, file_size, content_hash, user_id) values (?, ?, ?, ?, ?, ?, ?)",
				version, document, seq, fileName, size, hash, actor.userId());
		addRun(document, version);
	}

	/** 처리 대기열에 넣는다. 회차 번호는 버전이 아니라 문서 안에서 늘어난다. */
	private void addRun(UUID document, UUID version) {
		jdbc.update("""
				insert into knw_doc_run(id, doc_id, ver_id, run_seq)
				select ?, ?, ?, coalesce(max(run_seq), 0) + 1 from knw_doc_run where doc_id = ?""", UUID.randomUUID(), document, version, document);
	}

	// ------------------------------------------------------------------ 입력·응답

	private static String title(String title) {
		String name = title == null ? "" : title.strip();
		// 공백 판정은 DB(knw_doc_title_value)가 더 넓다. 끊김 없는 공백만 있는 제목도 여기서 막는다.
		if (name.length() > 255 || name.chars().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c))
				|| name.chars().anyMatch(Character::isISOControl)) throw badRequest();
		return name;
	}

	/** 순서와 상관없이 같은 표시는 같은 목록이 되게 정해진 순서로 돌려준다. */
	static List<String> agents(Set<String> agents) {
		if (agents == null || agents.isEmpty() || !AGENTS.containsAll(agents)) throw badRequest();
		return AGENTS.stream().filter(agents::contains).toList();
	}

	static List<String> agents(ResultSet rs) throws SQLException {
		return List.of((String[]) rs.getArray("agn").getArray());
	}

	private UUID tenant(String key) {
		return jdbc.queryForList("select id from tnn where tnn_key = ? and status = 'ACTIVE'", UUID.class, key).stream().findFirst()
				.orElseThrow(KnowledgeDocumentService::notFound);
	}

	private void requireDocument(UUID tenant, UUID document) {
		if (jdbc.queryForList("select 1 from knw_doc where id = ? and tnn_id = ?", document, tenant).isEmpty()) throw notFound();
	}

	/** 삭제된 문서도 돌려준다. 삭제된 뒤에 온 재전송에도 앞 결과로 답한다. */
	private KnowledgeDocumentView view(UUID document) {
		return views("d.id = ?", document).get(0);
	}

	private List<KnowledgeDocumentView> views(String where, UUID id) {
		List<Listed> documents = jdbc.query("select " + KnowledgeGrade.COLUMNS + ", d.id, d.wrk_node_id, d.title, d.agn, d.cur_ver_id,"
				+ " d.user_id, d.created_at, d.updated_at, t.ctg, t.grd_rsn, t.err, t.next_at from knw_doc d"
				+ " left join knw_doc_tag t on t.ver_id = d.cur_ver_id where " + where + " order by d.created_at, d.id", (rs, row) -> new Listed(
				rs.getObject("id", UUID.class), rs.getObject("wrk_node_id", UUID.class), rs.getString("title"), agents(rs), rs.getString("ctg"),
				KnowledgeDocumentView.Grading.of(rs, KnowledgeGrade.read(rs, grades.taggingEnabled()), KnowledgeGrade::blocked),
				rs.getObject("cur_ver_id", UUID.class), rs.getObject("user_id", UUID.class), rs.getTimestamp("created_at").toInstant(),
				rs.getTimestamp("updated_at").toInstant()), id);
		// 문서를 먼저 읽고 그 id로 버전을 찾는다. 같은 조건으로 따로 찾으면 그사이 옮긴 문서의 버전을 놓친다.
		List<UUID> ids = documents.stream().map(Listed::id).toList();
		Map<UUID, List<Version>> processed = versionsOf(ids.toArray(UUID[]::new));
		Map<UUID, List<KnowledgeDocumentView.Version>> versions = versionViews(ids);
		return documents.stream().map(document -> {
			List<KnowledgeDocumentView.Version> own = versions.get(document.id());
			UUID latest = latest(processed.get(document.id()), document.currentVersion()).id();
			return new KnowledgeDocumentView(document.id(), document.node(), document.title(), document.agents(), document.category(), document.grading(),
					own.stream().filter(version -> version.id().equals(document.currentVersion())).findFirst().orElse(null),
					own.stream().filter(version -> version.id().equals(latest)).findFirst().orElseThrow(),
					document.user(), document.createdAt(), document.updatedAt());
		}).toList();
	}

	/** 문서마다 새 버전부터. */
	private Map<UUID, List<KnowledgeDocumentView.Version>> versionViews(List<UUID> documents) {
		Map<UUID, List<KnowledgeDocumentView.Version>> versions = new HashMap<>();
		jdbc.query(VERSIONS, (ResultSet rs) -> {
			versions.computeIfAbsent(rs.getObject("doc_id", UUID.class), key -> new ArrayList<>()).add(new KnowledgeDocumentView.Version(
					rs.getObject("id", UUID.class), rs.getInt("ver_seq"), rs.getString("file_name"), rs.getLong("file_size"),
					rs.getString("status"), rs.getString("err"), rs.getObject("user_id", UUID.class), null, rs.getTimestamp("created_at").toInstant()));
		}, (Object) documents.toArray(UUID[]::new));
		return versions;
	}

	private static ResponseStatusException notFound() { return new ResponseStatusException(HttpStatus.NOT_FOUND); }
	private static ResponseStatusException badRequest() { return new ResponseStatusException(HttpStatus.BAD_REQUEST); }
}
