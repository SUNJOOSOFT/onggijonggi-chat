package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.authz.DirectManageAuthorizer;
import com.onggijonggi.api.authz.ThreadScopeFilter;
import com.onggijonggi.api.authz.WorkspaceAuthorizer;
import com.onggijonggi.common.authz.WorkspaceNodeRepository;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.domain.ThrKind;
import com.onggijonggi.common.chat.domain.ThrMbrRole;
import com.onggijonggi.common.chat.domain.ThrMbrStatus;
import com.onggijonggi.common.chat.domain.ThrStatus;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import com.onggijonggi.common.chat.persistence.ThrRepository;
import com.onggijonggi.common.document.DocumentGrade;
import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.document.TagIndexContract;
import com.onggijonggi.common.document.TagPrompt;
import com.onggijonggi.common.document.ThreadDocumentStates;
import com.onggijonggi.common.knowledge.KnowledgeActor;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import com.onggijonggi.common.knowledge.KnowledgeChange;
import com.onggijonggi.common.knowledge.KnowledgeChangeReplayedException;
import com.onggijonggi.common.knowledge.KnowledgeRequest;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import com.onggijonggi.common.user.AppUserRepository;
import com.onggijonggi.common.user.AppUserStatus;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * Class Name : ThreadDocumentService.java
 * Description : Thread 문서의 원본 예약·등록·고정·삭제·업무 이력을 처리한다. 호출부는 boundedElastic에서 실행한다.
 *               원본 통신은 DB 예약 뒤에 수행하고, 늦은 업로드·방 삭제에도 정리 참조를 잃지 않는다.
 *               이 방에 보낸 채팅 첨부(msg_file)도 같은 방 접근 규칙으로 목록·원본을 내주고, 방 문서로 등록한다.
 *               문서의 보안 등급(#544)을 사람이 바꾸는 길도 여기다. 등급은 방 안의 검색·프롬프트에는 쓰지 않는다.
 */
@Service
public class ThreadDocumentService {
	public static final int MAX_FILE_BYTES = 10 * 1024 * 1024;
	private static final Logger log = LoggerFactory.getLogger(ThreadDocumentService.class);
	/**
	 * 원본 저장 시간 경계(설계 11.4). 예약은 DB 예약 변경 시각부터 RESERVATION_SECONDS 동안만 유효하고, 워커는 그보다
	 * 5초 넘게 먼 만료를 거부한다(워커 source_files.py의 125). 정리 유예는 예약에 워커 호출 대기(ThreadSourceStorage의
	 * 60초)를 더한 값이라 진행 중인 정상 저장을 정리가 앞지르지 않는다. 선점은 삭제 대기(60초)보다 길어야 같은 작업을
	 * 두 번 집지 않는다. 하나를 바꾸면 이 관계를 함께 맞춘다. 서류철 원본(KnowledgeSources)도 같은 값을 쓴다.
	 */
	static final int RESERVATION_SECONDS = 120;
	static final int CLEANUP_GRACE_SECONDS = 180;
	static final int CLEANUP_LEASE_SECONDS = 90;
	static final int CLEANUP_RETRY_SECONDS = 30;
	/** 이 횟수부터 정리 실패를 error로 올린다(30초 간격이라 약 5분). */
	static final int CLEANUP_ALERT_ATTEMPTS = 10;
	/** 원본이 아직 없거나(업로드 중) 이미 지운 문서. 고정·열람·관리 대상이 아니다. */
	private static final Set<String> UNSETTLED = Set.of("UPLOADING", "DELETED");
	/** 사용자 변경 종류. REPROCESSED는 처리 실패(FAILED) 문서를 보관된 원본으로 다시 처리하는 요청이다(#340). */
	private static final Set<String> CHANGES = Set.of("PINNED", "UNPINNED", "DELETED", "REPROCESSED");
	/** 등급 변경 이유의 최대 길이(knw_adt.rsn). */
	private static final int GRADE_REASON_MAX_CHARS = 500;
	/** 공통 기록에 남기는 등급의 주인. 방이 지워지면 문서 행도 사라져, 기록만으로 무엇의 등급이었는지 알 수 있어야 한다. */
	private static final String GRADE_OF = "THREAD_DOCUMENT";
	private static final Set<String> EXTENSIONS = Set.of("txt", "md", "csv", "pdf", "docx");
	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final ThrRepository threads;
	private final ThrMbrRepository memberships;
	private final AppUserRepository users;
	private final WorkspaceAuthorizer authorizer;
	private final ThreadSourceStorage storage;
	private final DocumentGrades grades;
	private final KnowledgeAuditWriter audits;
	private final DirectManageAuthorizer managers;
	private final WorkspaceNodeRepository nodes;
	@PersistenceContext private EntityManager entityManager;
	@Value("${app.document.cleanup-enabled:true}") private boolean cleanupEnabled;

	public ThreadDocumentService(JdbcTemplate jdbc, PlatformTransactionManager manager, ThrRepository threads,
			ThrMbrRepository memberships, AppUserRepository users, WorkspaceAuthorizer authorizer, ThreadSourceStorage storage,
			DocumentGrades grades, KnowledgeAuditWriter audits, DirectManageAuthorizer managers, WorkspaceNodeRepository nodes) {
		this.jdbc = jdbc;
		this.transactions = new TransactionTemplate(manager);
		this.threads = threads;
		this.memberships = memberships;
		this.users = users;
		this.authorizer = authorizer;
		this.storage = storage;
		this.grades = grades;
		this.audits = audits;
		this.managers = managers;
		this.nodes = nodes;
	}

	private record Access(Thr thread, boolean owner, UUID user) {
		boolean writable() { return thread.getStatus() == ThrStatus.ACTIVE; }
	}
	private record Document(UUID id, UUID tenant, UUID thread, UUID uploader, String name, long size,
			String digest, UUID attempt, String status, boolean pinned, Instant created, Instant updated) { }
	public record Original(String fileName, byte[] bytes) { }
	private record CleanupJob(UUID tenant, UUID thread, String digest, UUID attempt) { }
	private record Tag(String category, List<String> keywords, String summary) { }
	/** 등급 변경 요청. expected·expectedJudged는 화면이 보던 최종 등급과 AI 판정이고 판정 전이면 PENDING이다. */
	record GradeChange(UUID requestId, Grade grade, String expected, String expectedJudged, String reason) { }

	private Access access(UUID threadId, CurrentActor actor, boolean write) {
		// Tenant 범위 권한 변경과 동일한 잠금 순서다. 읽기·원본 전송도 최신 판정 뒤 진행한다.
		// 공유 잠금이라 권한 변경·방 상태 변경·참여 종료(배타 잠금·UPDATE)와는 직렬화되지만, 문서 요청끼리는
		// 서로 막지 않는다. 문서 변경끼리의 직렬화는 thr_doc 행 잠금이 맡는다. 배타 잠금이면 목록 폴링만으로
		// 같은 Tenant의 문서 요청·방 생성(FK key-share)·채팅 seq 예약이 한 줄로 밀린다.
		Thr thread = threads.findById(threadId).orElseThrow(ThreadDocumentService::notFound);
		if (thread.getTenantId() == null) throw notFound();
		jdbc.queryForList("select id from tnn where id = ? for share", thread.getTenantId());
		if (jdbc.queryForList("select id from thr where id = ? for share", threadId).isEmpty()) throw notFound();
		entityManager.refresh(thread);
		if (users.findById(actor.userId()).filter(user -> user.getStatus() == AppUserStatus.ACTIVE).isEmpty())
			throw notFound();
		// 같은 참여 행을 잠가 문서 인가와 참여 종료가 서로 앞서 확정되지 않게 한다.
		if (jdbc.queryForList("select id from thr_mbr where thr_id = ? and user_id = ? and status = 'ACTIVE' for share",
				threadId, actor.userId()).isEmpty()) throw notFound();
		var member = memberships.findByThrIdAndUserIdAndStatus(threadId, actor.userId(), ThrMbrStatus.ACTIVE)
				.orElseThrow(ThreadDocumentService::notFound);
		entityManager.refresh(member);
		boolean owner = member.getRole() == ThrMbrRole.OWNER;
		if (thread.getKind() == ThrKind.DIRECT && (!owner || !actor.userId().equals(thread.getDrcOwnUserId())))
			throw notFound();
		if (!authorizer.canViewBlocking(actor.subject(), thread.getWorkspaceNodeId())) throw notFound();
		if (write && thread.getStatus() != ThrStatus.ACTIVE) throw conflict();
		return new Access(thread, owner, actor.userId());
	}

	public ThreadDocumentView.Listing list(UUID thread, CurrentActor actor, boolean platformAdmin) {
		return transactions.execute(tx -> {
			Access access = access(thread, actor, false);
			Set<UUID> registered = Set.copyOf(jdbc.queryForList(
					"select doc_id from thr_doc_evt where thr_id = ? and evt_kind = 'REGISTERED'", UUID.class, thread));
			List<Document> docs = jdbc.query("select * from thr_doc where thr_id = ? and status <> 'DELETED' order by created_at, id",
					this::document, thread);
			Map<UUID, DocumentGrades.Row> graded = grades.find(docs.stream().map(Document::id).toList());
			boolean manager = !docs.isEmpty() && managesGrades(access, actor, platformAdmin);
			// 두 조회 사이에 방이 지워지면 등급이 없는 문서가 생길 수 있다. 사라진 문서이므로 뺀다.
			List<ThreadDocumentView> values = docs.stream().filter(doc -> graded.containsKey(doc.id()))
					.map(doc -> view(doc, access, registered.contains(doc.id()), graded.get(doc.id()), manager)).toList();
			List<ThreadDocumentView.Attachment> attachments = jdbc.query("""
					select f.id, f.file_name, f.user_id, u.keycloak_subj, f.created_at, octet_length(o.content)::bigint as file_size,
					  exists(select 1 from thr_doc d where d.id = f.id) as registered
					from msg_file f join msg m on m.id = f.msg_id
					join app_user u on u.id = f.user_id
					left join msg_file_org o on o.file_id = f.id
					where m.thr_id = ? order by f.created_at, f.id""",
					(rs, row) -> {
						Long size = rs.getObject("file_size", Long.class);
						boolean kept = size != null;
						boolean asDocument = rs.getBoolean("registered");
						return new ThreadDocumentView.Attachment(rs.getObject("id", UUID.class), rs.getString("file_name"),
								size, rs.getString("keycloak_subj"), access.user().equals(rs.getObject("user_id", UUID.class)), kept,
								kept && access.writable() && !asDocument, asDocument, rs.getTimestamp("created_at").toInstant());
					}, thread);
			return new ThreadDocumentView.Listing(access.thread().getStatus().name(), access.writable(), values, attachments,
					grades.displayNames());
		});
	}

	/** 이 방 메시지에 실린 채팅 첨부의 원본. 방 문서 원본과 같은 방 접근 확인을 거치고, 원본이 없거나 다른 방 첨부면 404다. */
	public Original attachmentOriginal(UUID thread, UUID file, CurrentActor actor) {
		return transactions.execute(tx -> {
			access(thread, actor, false);
			var rows = jdbc.query("""
					select f.file_name, o.content from msg_file f
					join msg m on m.id = f.msg_id
					join msg_file_org o on o.file_id = f.id
					where f.id = ? and m.thr_id = ?""",
					(rs, row) -> new Original(rs.getString("file_name"), rs.getBytes("content")), file, thread);
			if (rows.isEmpty()) throw notFound();
			return rows.get(0);
		});
	}

	/**
	 * 채팅 첨부를 요청한 사람 이름으로 방 문서로 등록한다(고정하지 않음). 첨부 id를 문서 id로 써서 같은 요청을 다시 보내도
	 * 문서가 하나만 생긴다. 쓰기 권한·파일 검사·원본 저장은 직접 올린 방 문서와 같다(upload).
	 */
	public ThreadDocumentView registerAttachment(UUID thread, UUID file, CurrentActor actor) {
		Original original = attachmentOriginal(thread, file, actor);
		return upload(thread, file, actor, original.fileName(), original.bytes());
	}

	/**
	 * 방 문서 검색(#344) 범위. 목록·원본과 같은 방 접근 확인(활성 참여·DIRECT 소유자·워크스페이스 열람)을 통과해야 하고,
	 * 실패는 같은 404다. 방 상태(LOCKED·ARCHIVED)와 무관하게 읽을 수 있다. 대상은 고정·READY 문서의 현재 완료 회차다.
	 */
	public ThreadDocumentScope searchScope(UUID thread, CurrentActor actor) {
		return transactions.execute(tx -> {
			Access access = access(thread, actor, false);
			// 문서마다 가장 최근 완료 회차 하나. 재처리·다시 만들기 직후에는 이전 완료 회차가 정리 전까지(유예 2분 이상) 함께 남아 있다.
			// ETL RebuildStore의 "현재 회차"(CANDIDATES)와 같은 정의다 — 한쪽을 바꾸면 다른 쪽도 맞춘다.
			List<ThreadDocumentScope.Target> targets = jdbc.query("""
					select * from (
					  select distinct on (d.id) d.id, d.file_name, d.created_at, r.run_seq, r.emb_mdl, r.emb_dim from thr_doc d
					  join thr_doc_run r on r.doc_id = d.id and r.status = 'DONE'
					  where d.thr_id = ? and d.pnn = true and d.status = 'READY'
					  order by d.id, r.run_seq desc) current
					order by created_at, id""",
					(rs, row) -> new ThreadDocumentScope.Target(rs.getObject("id", UUID.class), rs.getString("file_name"),
							rs.getInt("run_seq"), rs.getString("emb_mdl"), rs.getInt("emb_dim")),
					thread);
			return new ThreadDocumentScope(access.thread().getTenantId(), ThreadScopeFilter.of(List.of(thread)), targets);
		});
	}

	/**
	 * 검색 범위(searchScope)의 문서와 각 문서의 현재 회차 태그(#362). 답변 턴이 모델에 어떤 문서가 있는지 알릴 때 쓴다.
	 * 태그는 현재 회차의 DONE 행만 쓴다 — 태깅이 꺼졌거나 대기·실패인 문서, 이전 회차의 태그는 파일 이름만 남는다.
	 */
	public List<SearchableDocument> searchableDocuments(UUID thread, CurrentActor actor) {
		List<ThreadDocumentScope.Target> targets = searchScope(thread, actor).targets();
		if (targets.isEmpty()) return List.of();
		Map<String, Tag> tags = new HashMap<>();
		jdbc.query("select doc_id, run_seq, ctg, kyw, smm from thr_doc_tag where thr_id = ? and status = 'DONE'", (ResultSet rs) -> {
			String category = rs.getString("ctg");
			tags.put(TagIndexContract.tagId(rs.getObject("doc_id", UUID.class), rs.getInt("run_seq")), new Tag(TagPrompt.UNCLASSIFIED.equals(category) ? null : category,
					List.of((String[]) rs.getArray("kyw").getArray()), rs.getString("smm")));
		}, thread);
		return targets.stream().map(target -> {
			Tag tag = tags.get(TagIndexContract.tagId(target.document(), target.runSeq()));
			return tag == null ? SearchableDocument.untagged(target.fileName())
					: new SearchableDocument(target.fileName(), tag.category(), tag.keywords(), tag.summary());
		}).toList();
	}

	public ThreadDocumentView upload(UUID thread, UUID id, CurrentActor actor, String fileName, byte[] content) {
		return upload(thread, id, actor, fileName, content, null);
	}

	/** AI가 고친 개정본을 등록한다. inherited는 물려받은 등급이다(#545). AI가 판정하지 않는 배포에서 기본 등급 대신 쓰인다. */
	ThreadDocumentView uploadRevision(UUID thread, UUID id, CurrentActor actor, String fileName, byte[] content, Grade inherited) {
		return upload(thread, id, actor, fileName, content, inherited);
	}

	private ThreadDocumentView upload(UUID thread, UUID id, CurrentActor actor, String fileName, byte[] content, Grade inherited) {
		validate(fileName, content, MAX_FILE_BYTES);
		String digest = digest(content);
		Document reservation = reserve(thread, id, actor, fileName, content, digest, inherited);
		if (!reservation.status().equals("UPLOADING")) return transactions.execute(tx -> view(reservation, access(thread, actor, false)));
		boolean stored = false;
		try {
			storage.save(reservation.tenant(), thread, id, digest, content, reservation.updated().plusSeconds(RESERVATION_SECONDS), reservation.attempt());
			stored = true;
			return transactions.execute(tx -> {
				Access access = access(thread, actor, true);
				Document latest = findIn(thread, id);
				if (latest.status().equals("DELETED")) throw notFound();
				if (!latest.status().equals("UPLOADING") || !Objects.equals(latest.attempt(), reservation.attempt())) throw conflict();
				jdbc.update("update thr_doc set status = 'PENDING', updated_at = now(), err = null where id = ?", id);
				record(latest, actor.userId(), "REGISTERED", id);
				// 등록과 처리 작업을 한 트랜잭션에 둬, 등록됐는데 ETL 작업이 없는 문서가 생기지 않게 한다(#340).
				ThreadDocumentStates.createRun(jdbc, id, latest.tenant(), latest.thread());
				jdbc.update("delete from thr_doc_end where doc_id = ?", id);
				return view(find(id, true), access);
			});
		} catch (RuntimeException error) {
			// 저장이 끝난 뒤의 실패(등록 확정 거부 등)는 원본이 확실히 있으니 바로 지운다. 저장 실패·시간 초과는 워커가
			// 아직 쓰는 중일 수 있어 정리 유예를 둔다.
			int cleanupDelay = stored ? 0 : CLEANUP_GRACE_SECONDS;
			try {
				transactions.executeWithoutResult(tx -> {
					Document doc = find(id, true);
					if (doc == null || doc.status().equals("DELETED")
							|| (Objects.equals(doc.attempt(), reservation.attempt()) && doc.status().equals("UPLOADING"))) {
						if (doc != null && doc.status().equals("UPLOADING"))
							jdbc.update("update thr_doc set status = 'FAILED', err = 'SOURCE_UPLOAD_FAILED', updated_at = now() where id = ?", id);
						queue(reservation, cleanupDelay);
					}
				});
			} catch (RuntimeException compensationError) {
				log.error("문서 원본 실패 보상 기록 실패 — 예약 정리 작업이 재시도한다: {}", id, compensationError);
			}
			throw error;
		}
	}

	/** 원본을 보내기 전에 등록 행과 정리 참조를 먼저 남긴다. 같은 요청의 재시도면 기존 행을 돌려준다. */
	private Document reserve(UUID thread, UUID id, CurrentActor actor, String fileName, byte[] content, String digest, Grade inherited) {
		try {
			return transactions.execute(tx -> {
				Access access = access(thread, actor, true);
				// 방 잠금이 공유라 같은 문서의 재시도끼리는 이 행 잠금으로 줄을 세운다. 잠금 뒤 최신 상태를 다시 읽으므로 늦은
				// 쪽은 앞선 재시도의 UPLOADING(409)이나 그사이 삭제(404)를 보고, 앞선 저장 시도를 덮어써 원본을 고아로 만들지 않는다.
				Document old = find(id, true);
				if (old != null) {
					if (!old.thread().equals(thread) || !old.uploader().equals(actor.userId())) throw notFound();
					if (!old.digest().equals(digest)
							|| !old.name().equals(fileName) || old.size() != content.length) throw conflict();
					if (old.status().equals("DELETED")) throw notFound();
					if (old.status().equals("UPLOADING")) throw conflict();
					if (!old.status().equals("FAILED")) return old;
					// ETL 실패는 등록 완료 사건이 이미 있다. 같은 등록 재시도로 ETL을 자동 다시 시작하지 않는다.
					if (registered(id)) return old;
					if (!jdbc.queryForList("select doc_id from thr_doc_end where doc_id = ? for update", id).isEmpty()) throw conflict();
					jdbc.update("update thr_doc set status = 'UPLOADING', src_att_id = ?, err = null, updated_at = now() where id = ?", UUID.randomUUID(), id);
				} else {
					// 부모가 사라져도 이전 원본의 정리 참조는 살아 있다. 다른 방의 재등록으로 덮지 않는다.
					if (!jdbc.queryForList("select doc_id from thr_doc_end where doc_id = ? for update", id).isEmpty()) throw conflict();
					jdbc.update("insert into thr_doc(id, tnn_id, thr_id, user_id, file_name, file_size, src_key, src_att_id, status, ans_grd) values (?, ?, ?, ?, ?, ?, ?, ?, 'UPLOADING', ?)",
							id, access.thread().getTenantId(), thread, actor.userId(), fileName, content.length, digest, UUID.randomUUID(),
							inherited == null ? null : inherited.name());
				}
				queue(find(id, true), CLEANUP_GRACE_SECONDS);
				return find(id, true);
			});
		} catch (DuplicateKeyException collision) { throw conflict(); }
	}

	public void change(UUID thread, UUID id, CurrentActor actor, String action, UUID requestId) {
		if (!CHANGES.contains(action)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
		try {
			transactions.executeWithoutResult(tx -> applyChange(thread, id, actor, action, requestId));
		} catch (DuplicateKeyException activeRun) {
			// 이전 처리 회차가 아직 진행 중으로 남아 있다(ETL이 실패 확정 전). 상태가 정리된 뒤 다시 요청하면 된다.
			throw conflict();
		}
	}

	/** change()의 한 트랜잭션 본문. 진행 중 처리 회차와 충돌하면 DuplicateKeyException을 그대로 올린다. */
	private void applyChange(UUID thread, UUID id, CurrentActor actor, String action, UUID requestId) {
		// 방 상태(쓰기 가능)보다 재전송 여부를 먼저 본다. 이미 반영된 변경의 응답이 유실된 뒤 방이 잠겼어도
		// 재전송은 성공으로 끝나야 한다. 접근권 자체는 재전송에도 최신 기준으로 다시 확인한다.
		Access access = access(thread, actor, false);
		Document doc = findIn(thread, id);
		if (!action.equals("PINNED") && !access.owner() && !doc.uploader().equals(actor.userId()))
			throw new ResponseStatusException(HttpStatus.FORBIDDEN);
		var previous = jdbc.queryForList("select evt_kind, act_user_id from thr_doc_evt where doc_id = ? and req_key = ?", id, requestId);
		if (!previous.isEmpty()) {
			if (!action.equals(previous.get(0).get("evt_kind")) || !actor.userId().equals(previous.get(0).get("act_user_id"))) throw conflict();
			return;
		}
		if (!access.writable()) throw conflict();
		if (doc.status().equals("UPLOADING")) throw conflict();
		if (doc.status().equals("DELETED")) throw notFound();
		if (!action.equals("DELETED") && !registered(id)) throw conflict();
		// 기록되지 않은 no-op을 성공으로 수락하지 않는다. 늦은 재전송이 이후 반대 변경을 되돌리지 않게 한다.
		if ((action.equals("PINNED") && doc.pinned()) || (action.equals("UNPINNED") && !doc.pinned())) throw conflict();
		if (action.equals("REPROCESSED")) {
			// 처리 실패 문서만 다시 처리한다. 진행 중 회차가 이미 있으면 부분 유일 인덱스가 막는다.
			if (!ThreadDocumentStates.transition(jdbc, id, "FAILED", "PENDING")) throw conflict();
			ThreadDocumentStates.createRun(jdbc, id, doc.tenant(), doc.thread());
		} else if (action.equals("DELETED")) {
			// 태그는 곧 정리된다. 이 문서를 쓴 답변의 등급을 나중에도 알 수 있게 지금 등급을 남긴다. 판정 전이면 비워 둔다.
			Grade last = grades.find(List.of(id)).get(id).grade().settled();
			jdbc.update("update thr_doc set status = 'DELETED', pnn = false, deleted_at = now(), updated_at = now(), last_grd = ? where id = ?",
					last == null ? null : last.name(), id);
			queue(doc, 0);
		} else jdbc.update("update thr_doc set pnn = ?, updated_at = now() where id = ?", action.equals("PINNED"), id);
		record(doc, actor.userId(), action, requestId);
	}

	/**
	 * 문서의 보안 등급을 사람이 바꾼다(#544). 화면이 보던 최종 등급이나 AI 판정이 그사이 바뀌었으면 409다 — 보지 않은 판정을 확인한
	 * 것으로 남기지 않는다. 낮추려면 이유가 필요하다.
	 */
	void changeGrade(UUID thread, UUID id, CurrentActor actor, boolean platformAdmin, GradeChange change) {
		Grade seen = expectedGrade(change.expected());
		expectedGrade(change.expectedJudged());
		// 화면이 보던 값으로 정한다. 지금 값으로 정하면 재전송 때 요청 지문이 달라져 409가 된다.
		boolean lowering = change.grade().compareTo(seen == null ? Grade.SECRET : seen) < 0;
		String reason = gradeReason(change.reason(), lowering);
		String action = lowering ? "LOWERED" : "RAISED";
		try {
			transactions.executeWithoutResult(tx -> applyGrade(thread, id, actor, platformAdmin, change, action, reason));
		} catch (KnowledgeChangeReplayedException | DuplicateKeyException lost) {
			// 같은 요청 키가 이미 쓰였다. 같은 요청의 앞 결과면 성공이고, 고정 같은 다른 변경에 쓴 키면 409다.
			transactions.executeWithoutResult(tx -> {
				Access access = access(thread, actor, false);
				if (audits.replayed(gradeRequest(access, id, change, action, reason)).isEmpty()) throw conflict();
			});
		}
	}

	/** 등급을 바꾸는 이유. 비어 있으면 null이고, 낮추는데 비었거나 기록에 넣을 수 없으면 400이다. 서류철(#545)도 함께 쓴다. */
	static String gradeReason(String value, boolean required) {
		String reason = value == null || value.chars().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c)) ? null : value.strip();
		if ((required && reason == null) || (reason != null && (reason.length() > GRADE_REASON_MAX_CHARS || reason.indexOf('\0') >= 0)))
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
		return reason;
	}

	private void applyGrade(UUID thread, UUID id, CurrentActor actor, boolean platformAdmin, GradeChange change, String action, String reason) {
		Access access = access(thread, actor, false);
		Document doc = findIn(thread, id);
		// 이미 반영된 요청의 재전송은 방이 잠겼거나 등급이 달라졌어도 성공이다(applyChange와 같은 순서).
		KnowledgeRequest request = gradeRequest(access, id, change, action, reason);
		if (audits.replayed(request).isPresent()) return;
		if (doc.status().equals("DELETED")) throw notFound();
		if (!access.writable() || doc.status().equals("UPLOADING") || !registered(id)) throw conflict();
		// 문서 행을 잠근 뒤에 읽는다. AI 판정 저장(TagStore.saveDone)도 이 행을 잠그므로 판정과 변경이 서로 앞서지 않는다.
		DocumentGrades.Row row = grades.find(List.of(id)).get(id);
		DocumentGrade now = row.grade();
		String before = DocumentGrade.name(now.settled());
		if (!before.equals(change.expected()) || !DocumentGrade.name(now.judged()).equals(change.expectedJudged())
				|| change.grade() == now.settled()) throw conflict();
		boolean uploaderOrOwner = access.owner() || doc.uploader().equals(access.user());
		boolean setByMe = access.user().equals(row.setBy());
		if (!gradeTargets(now, uploaderOrOwner, setByMe, row.previous(), managesGrades(access, actor, platformAdmin))
				.contains(change.grade())) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
		DocumentGrade next = now.changedTo(change.grade());
		// 남이 정한 등급 위로 올리면 그 등급을 되돌리기의 바닥으로 남긴다. 되돌려도 지우지 않고, 권한자가 더 낮게 정했을 때만 비운다.
		Grade previous = action.equals("RAISED") && !setByMe ? now.human() : row.previous();
		if (previous != null && previous.compareTo(change.grade()) > 0) previous = null;
		jdbc.update("update thr_doc set hmn_grd = ?, hmn_grd_user_id = ?, chc_grd = ?, prv_grd = ?, updated_at = now() where id = ?",
				next.human().name(), access.user(), next.checked(), previous == null ? null : previous.name(), id);
		record(doc, access.user(), "GRADED", change.requestId());
		// 1:1 방은 모두 공용 노드에 놓인다. 그 노드를 적으면 혼자 쓰는 문서의 변경이 넓은 범위의 변경으로 보인다.
		UUID node = access.thread().getKind() == ThrKind.DIRECT ? null : access.thread().getWorkspaceNodeId();
		audits.record(request, new KnowledgeChange(id, node, Map.of("of", GRADE_OF, "grade", before),
				Map.of("of", GRADE_OF, "grade", next.human().name()), null, null));
	}

	private static KnowledgeRequest gradeRequest(Access access, UUID id, GradeChange change, String action, String reason) {
		return new KnowledgeRequest(access.thread().getTenantId(), change.requestId(), KnowledgeActor.user(access.user()),
				KnowledgeTargetKind.GRADE, id, action, reason, Map.of("of", GRADE_OF, "grade", change.grade().name(),
						"expected", change.expected(), "expectedJudged", change.expectedJudged()));
	}

	/** PENDING이면 null이다. 그 밖의 모르는 값은 400이다. */
	static Grade expectedGrade(String value) {
		if (DocumentGrade.PENDING.equals(value)) return null;
		try {
			return Grade.valueOf(value);
		} catch (IllegalArgumentException unknown) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
		}
	}

	/**
	 * 지금 고를 수 있는 등급. 목록(버튼)과 변경(403)이 같은 규칙을 쓴다. 올리기는 올린 사람·방장이, 되돌리기는 그 등급을 정한 본인이
	 * AI 판정과 그 전에 다른 사람이 정해 둔 등급(previous) 중 높은 쪽까지, 그보다 낮추기는 manager만 한다. 판정 전이면 기밀로만
	 * 올릴 수 있고 나머지는 낮추는 것으로 본다.
	 */
	static List<Grade> gradeTargets(DocumentGrade now, boolean uploaderOrOwner, boolean setByMe, Grade previous, boolean manager) {
		Grade settled = now.settled();
		Grade floor = previous == null ? now.floor() : Grade.max(now.floor(), previous);
		return Arrays.stream(Grade.values()).filter(target -> target != settled).filter(target -> {
			boolean raising = settled == null ? target == Grade.SECRET : target.compareTo(settled) > 0;
			if (raising) return uploaderOrOwner;
			return manager || (uploaderOrOwner && setByMe && target.compareTo(floor) >= 0);
		}).toList();
	}

	/**
	 * AI 판정보다 낮출 수 있는 사람인가: 1:1 방의 소유자, 회사 관리자, 방 노드에 직접 manage가 있는 사람.
	 * WorkspaceAuthorizer.canManage는 쓰지 않는다 — 권한 판정이 꺼진 배포에서 늘 허용이라 누구나 낮출 수 있게 된다.
	 */
	private boolean managesGrades(Access access, CurrentActor actor, boolean platformAdmin) {
		if (platformAdmin || access.thread().getKind() == ThrKind.DIRECT) return true;
		var node = nodes.findById(access.thread().getWorkspaceNodeId());
		if (node.isEmpty()) return false;
		try {
			managers.require(actor.subject(), node.get());
			return true;
		} catch (ResponseStatusException forbidden) {
			return false;
		}
	}

	public Original original(UUID thread, UUID id, CurrentActor actor) {
		Document doc = transactions.execute(tx -> {
			access(thread, actor, false);
			Document value = findIn(thread, id);
			if (value.status().equals("DELETED") || value.status().equals("UPLOADING") || !registered(id)) throw notFound();
			return value;
		});
		// 저장소에서 읽는 동안 방/문서 접근권이 사라졌으면 응답 본문을 전달하지 않는다. 읽기가 실패해도 먼저
		// 재검증한다 — 그사이 삭제·정리된 원본의 워커 404가 저장소 장애(503)로 보이지 않고 404가 되게 한다.
		Runnable recheck = () -> transactions.executeWithoutResult(tx -> {
			access(thread, actor, false);
			if (findIn(thread, id).status().equals("DELETED")) throw notFound();
		});
		byte[] bytes;
		try {
			bytes = storage.read(doc.tenant(), thread, id, doc.digest(), doc.attempt());
		} catch (ThreadDocumentException unavailable) {
			recheck.run();
			throw unavailable;
		}
		if (!digest(bytes).equals(doc.digest()))
			throw ThreadDocumentException.storageUnavailable(new IllegalStateException("원본 digest 불일치: " + id));
		recheck.run();
		return new Original(doc.name(), bytes);
	}

	/** ETL 처리 결과 전이. 규칙은 ETL 워커와 같은 ThreadDocumentStates를 쓴다. 사용자 설정 API는 제공하지 않는다. */
	public boolean processing(UUID id, String expected, String next) {
		// 재처리 전이(FAILED→PENDING)는 회차 생성·사건 기록과 한 트랜잭션이어야 해서 change(REPROCESSED)로만 연다.
		// 여기서 열면 회차 없는 PENDING 문서가 생겨 ETL이 영영 집지 않는다.
		if (next.equals("PENDING")) throw new IllegalArgumentException("재처리는 change(REPROCESSED)로만 연다");
		// READY→FAILED는 ETL 자동 복구(#348)만 쓴다 — 공용 전이표에 열려 있어도 BFF가 검색 중인 문서를 실패로 돌리지 않게 막는다.
		if (expected.equals("READY")) throw new IllegalArgumentException("READY 문서의 처리 상태는 BFF가 바꾸지 않는다");
		return transactions.execute(tx -> ThreadDocumentStates.transition(jdbc, id, expected, next));
	}

	@Scheduled(fixedDelayString = "${app.document.cleanup-delay-ms:10000}")
	public void cleanup() {
		if (!cleanupEnabled) return;
		cleanupDue();
	}

	/**
	 * 제어된 테스트와 운영 스케줄러가 같은 정리 루프를 사용한다. 원본 삭제(HTTP, 최대 60초) 동안 DB 잠금·커넥션을
	 * 쥐지 않도록 짧은 트랜잭션으로 작업을 선점하고, 잠금 밖에서 지운 뒤 다시 짧게 확정한다. 정리 행이 남아 있는 동안은
	 * 같은 문서의 재등록이 409로 막히고 시도 경로도 고정이라, 잠금을 놓아도 지울 원본이 다시 필요해지지 않는다.
	 */
	public void cleanupDue() {
		List<UUID> due = jdbc.query("select doc_id from thr_doc_end where next_at <= now() order by next_at limit 20",
				(rs, row) -> rs.getObject(1, UUID.class));
		for (UUID id : due) {
			try {
				var job = transactions.execute(tx -> claimCleanup(id));
				if (job == null) continue;
				try {
					storage.delete(job.tenant(), job.thread(), id, job.digest(), job.attempt());
					transactions.executeWithoutResult(tx -> jdbc.update("delete from thr_doc_end where doc_id = ?", id));
				} catch (RuntimeException failure) {
					List<Integer> attempts = transactions.execute(tx -> jdbc.queryForList(
							"update thr_doc_end set att_cnt = att_cnt + 1, err = 'SOURCE_DELETE_FAILED', next_at = now() + ? * interval '1 second' where doc_id = ? returning att_cnt",
							Integer.class, CLEANUP_RETRY_SECONDS, id));
					int count = attempts.isEmpty() ? 0 : attempts.get(0);
					if (count >= CLEANUP_ALERT_ATTEMPTS) log.error("원본 정리가 {}회 연속 실패했다 — 워커·저장소 확인 필요: {}", count, id, failure);
					else log.warn("원본 정리 재시도 대기({}회): {}", count, id, failure);
				}
			} catch (RuntimeException failure) { log.error("원본 정리 트랜잭션 실패: {}", id, failure); }
		}
	}

	/** 정리할 원본이면 다음 시각을 삭제 대기보다 길게 미뤄 선점하고 그 작업을 돌려준다. 이 BFF가 도중에 멈춰도 선점이 끝나면 다시 집힌다. */
	private CleanupJob claimCleanup(UUID id) {
		Document doc = find(id, true);
		var rows = jdbc.query("select tnn_id, thr_id, src_key, src_att_id from thr_doc_end where doc_id = ? and next_at <= now() for update",
				(rs, row) -> new CleanupJob(rs.getObject("tnn_id", UUID.class), rs.getObject("thr_id", UUID.class),
						rs.getString("src_key"), rs.getObject("src_att_id", UUID.class)), id);
		if (rows.isEmpty()) return null;
		if (doc != null && (!Set.of("UPLOADING", "DELETED", "FAILED").contains(doc.status())
				|| (doc.status().equals("FAILED") && registered(id)))) {
			jdbc.update("delete from thr_doc_end where doc_id = ?", id);
			return null;
		}
		if (doc != null && doc.status().equals("UPLOADING"))
			jdbc.update("update thr_doc set status = 'FAILED', err = 'SOURCE_UPLOAD_EXPIRED', updated_at = now() where id = ?", id);
		jdbc.update("update thr_doc_end set next_at = now() + ? * interval '1 second' where doc_id = ?", CLEANUP_LEASE_SECONDS, id);
		return rows.get(0);
	}

	private void queue(Document doc, int seconds) {
		jdbc.update("insert into thr_doc_end(doc_id, tnn_id, thr_id, src_key, src_att_id, next_at) values (?, ?, ?, ?, ?, ?) on conflict(doc_id) do update set next_at = excluded.next_at",
				doc.id(), doc.tenant(), doc.thread(), doc.digest(), doc.attempt(), Timestamp.from(Instant.now().plusSeconds(seconds)));
	}
	private boolean registered(UUID id) {
		return jdbc.queryForObject("select count(*) from thr_doc_evt where doc_id = ? and evt_kind = 'REGISTERED'", Integer.class, id) > 0;
	}
	private void record(Document doc, UUID actor, String action, UUID request) {
		jdbc.update("insert into thr_doc_evt(id, tnn_id, thr_id, doc_id, act_user_id, evt_kind, req_key) values (?, ?, ?, ?, ?, ?, ?)",
				UUID.randomUUID(), doc.tenant(), doc.thread(), doc.id(), actor, action, request);
	}
	private Document find(UUID id, boolean lock) {
		var rows = jdbc.query("select * from thr_doc where id = ?" + (lock ? " for update" : ""), this::document, id);
		return rows.isEmpty() ? null : rows.get(0);
	}
	private Document findIn(UUID thread, UUID id) {
		Document doc = find(id, true);
		if (doc == null || !doc.thread().equals(thread)) throw notFound();
		return doc;
	}
	private Document document(ResultSet rs, int row) throws SQLException {
		return new Document(rs.getObject("id", UUID.class), rs.getObject("tnn_id", UUID.class), rs.getObject("thr_id", UUID.class),
				rs.getObject("user_id", UUID.class), rs.getString("file_name"), rs.getLong("file_size"), rs.getString("src_key"),
				rs.getObject("src_att_id", UUID.class), rs.getString("status"), rs.getBoolean("pnn"), rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());
	}
	private ThreadDocumentView view(Document doc, Access access) {
		// 등록 응답이다. 화면은 이어서 목록을 다시 읽으므로 manager 권한까지 확인하지 않는다.
		return view(doc, access, registered(doc.id()), grades.find(List.of(doc.id())).get(doc.id()), false);
	}
	private ThreadDocumentView view(Document doc, Access access, boolean registered, DocumentGrades.Row graded, boolean manager) {
		boolean own = doc.uploader().equals(access.user());
		boolean writable = access.writable() && !UNSETTLED.contains(doc.status());
		boolean manageable = writable && (own || access.owner());
		return new ThreadDocumentView(doc.id(), doc.name(), doc.size(), doc.status(), doc.pinned(), own,
				writable && registered, manageable && registered, manageable,
				registered && !UNSETTLED.contains(doc.status()),
				manageable && registered && doc.status().equals("FAILED"),
				DocumentGrade.name(graded.grade().settled()), DocumentGrade.name(graded.grade().judged()), graded.reason(),
				writable && registered ? gradeTargets(graded.grade(), own || access.owner(), access.user().equals(graded.setBy()), graded.previous(), manager)
						: List.of(), doc.created());
	}
	/** 서류철도 같은 규칙을 쓰고 크기 상한만 다르다(#536). */
	static void validate(String name, byte[] content, long maxBytes) {
		// 방향 제어 문자는 목록·내려받은 이름의 확장자를 다르게 보이게 한다(예: 오른쪽→왼쪽 재정렬 문자로 .pdf가 .txt처럼 보임).
		if (name == null || name.isBlank() || name.length() > 255 || name.chars().anyMatch(Character::isISOControl)
				|| name.chars().anyMatch(ThreadDocumentService::bidiControl)
				|| name.contains("/") || name.contains("\\")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
		int dot = name.lastIndexOf('.');
		if (dot < 0 || !EXTENSIONS.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT)))
			throw ThreadDocumentException.unsupportedFile();
		if (content.length == 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
		if (content.length > maxBytes) throw ThreadDocumentException.tooLarge();
	}
	/** 글자 방향을 바꾸는 문자. 남에게 보이는 이름이나 설명을 다르게 읽히게 할 수 있다. */
	static boolean bidiControl(int c) {
		return c == 0x061C || c == 0x200E || c == 0x200F || (c >= 0x202A && c <= 0x202E) || (c >= 0x2066 && c <= 0x2069);
	}
	static String digest(byte[] bytes) {
		try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
		catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
	}
	private static ResponseStatusException notFound() { return new ResponseStatusException(HttpStatus.NOT_FOUND); }
	private static ThreadDocumentException conflict() { return ThreadDocumentException.conflict(); }
}
