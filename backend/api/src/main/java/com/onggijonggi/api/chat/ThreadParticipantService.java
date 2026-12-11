package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.keycloak.KeycloakAdminClient;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.domain.ThrInv;
import com.onggijonggi.common.chat.domain.ThrInvStatus;
import com.onggijonggi.common.chat.domain.ThrKind;
import com.onggijonggi.common.chat.domain.ThrMbr;
import com.onggijonggi.common.chat.domain.ThrMbrRole;
import com.onggijonggi.common.chat.domain.ThrMbrStatus;
import com.onggijonggi.common.chat.domain.ThrStatus;
import com.onggijonggi.common.chat.persistence.ThrInvRepository;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import com.onggijonggi.common.chat.persistence.ThrRepository;
import com.onggijonggi.common.user.AppUser;
import com.onggijonggi.common.user.AppUserRepository;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Class Name : ThreadParticipantService.java
 * Description : 협업 Thread 참가자 명단을 바꾸는 도메인 연산(초대·제거·소유권 위임)과 조회.
 *               테이블 매핑은 04·DATA에 있고 여기엔 판정만 둔다 — 방 입장 인가만 다루는
 *               ThreadMembershipService와 같은 자리, 같은 이유다. JPA는 블로킹이라 전부
 *               boundedElastic으로 오프로딩한다.
 *
 *               세 가지를 서로 다른 상태로 답한다. 호출자가 그 방의 참가자가 아니면 방의 존재
 *               자체를 알리지 않으려고 404, 참가자인데 OWNER가 아니면 403, 자격은 되는데 지금
 *               상태로는 할 수 없는 일(소유자의 자진 탈퇴, 위임 경합)은 409다.
 */
@Service
public class ThreadParticipantService {

	private static final Logger log = LoggerFactory.getLogger(ThreadParticipantService.class);

	/** end_rsn은 고정 토큰만 쓴다 — 자유 입력을 받으면 나중에 집계·감사가 불가능해진다. */
	private static final String SELF_LEAVE = "SELF_LEAVE";

	private static final String OWNER_REVOKED = "OWNER_REVOKED";

	/** 명단의 워크스페이스 판정(Casbin)을 한 번에 이만큼만 내보낸다. */
	private static final int WORKSPACE_ACCESS_LOOKUP_CONCURRENCY = 8;

	/** 후보 검색 상한. 초대창은 좁혀서 고르는 자리라, 많이 주기보다 검색어를 좁히게 하는 편이 낫다. */
	private static final int CANDIDATE_SEARCH_MAX = 20;

	/** 짧은 검색어는 Keycloak realm 전체를 훑지 않고 빈 목록으로 끝낸다. */
	private static final int CANDIDATE_QUERY_MIN = 2;

	private final ThrMbrRepository thrMbrRepository;
	private final ThrRepository thrRepository;
	private final AppUserRepository appUserRepository;
	private final RoomSessionRegistry roomSessionRegistry;
	private final KeycloakAdminClient keycloakAdminClient;
	private final ThrInvRepository thrInvRepository;
	private final InvitationAcceptanceService invitationAcceptanceService;
	private final ThreadMembershipService threadMembershipService;
	private final RankedDisplayNames rankedDisplayNames;
	private final PeopleSearch peopleSearch;
	private final OwnerTransferAuditService ownerTransferAuditService;
	private final MembershipNoticeService membershipNoticeService;

	public ThreadParticipantService(ThrMbrRepository thrMbrRepository, ThrRepository thrRepository,
			AppUserRepository appUserRepository, RoomSessionRegistry roomSessionRegistry,
			KeycloakAdminClient keycloakAdminClient, ThrInvRepository thrInvRepository,
			InvitationAcceptanceService invitationAcceptanceService, ThreadMembershipService threadMembershipService,
			RankedDisplayNames rankedDisplayNames, PeopleSearch peopleSearch,
			OwnerTransferAuditService ownerTransferAuditService, MembershipNoticeService membershipNoticeService) {
		this.thrMbrRepository = thrMbrRepository;
		this.thrRepository = thrRepository;
		this.appUserRepository = appUserRepository;
		this.roomSessionRegistry = roomSessionRegistry;
		this.keycloakAdminClient = keycloakAdminClient;
		this.thrInvRepository = thrInvRepository;
		this.invitationAcceptanceService = invitationAcceptanceService;
		this.threadMembershipService = threadMembershipService;
		this.rankedDisplayNames = rankedDisplayNames;
		this.peopleSearch = peopleSearch;
		this.ownerTransferAuditService = ownerTransferAuditService;
		this.membershipNoticeService = membershipNoticeService;
	}

	/**
	* 참가자면 누구나 볼 수 있다 — 자기 방 구성원을 읽는 것뿐이라 OWNER로 좁히지 않는다.
	* 참가자마다 그 방의 워크스페이스를 지금 볼 수 있는지도 붙인다 — 권한은 저장된 상태가 아니라 판정이라
	* 읽을 때마다 묻는다.
	*/
	public Mono<List<ThreadParticipant>> list(UUID threadId, UUID actorUserId) {
		return Mono.fromCallable(() -> {
					requireActiveCollabParticipant(threadId, actorUserId);
					return activeParticipants(threadId, actorUserId);
				})
				.subscribeOn(Schedulers.boundedElastic())
				.flatMapMany(Flux::fromIterable)
				.flatMapSequential(participant -> participant.pending()
						? Mono.just(participant)
						: threadMembershipService.canEnterWorkspace(threadId, participant.subject())
								.map(participant::withWorkspaceAccess),
						WORKSPACE_ACCESS_LOOKUP_CONCURRENCY)
				.collectList();
	}

	/**
	* invite: OWNER가 subject로 지목한 사람을 MEMBER로 들인다. 이미 ACTIVE면 아무것도 하지 않고
	* 성공으로 답한다 — 초대가 이루려던 상태가 이미 성립해 있기 때문이다. 이미 ACTIVE였던 경우는
	* 명단이 실제로 바뀌지 않았으므로 통지하지 않는다(이슈 #129).
	* 그 방의 워크스페이스를 볼 수 없는 사람은 초대하지 않는다(InviteeOutsideWorkspaceException) — 들여도 들어올 수 없다.
	* 로그인 전인 사람도 팀·직급 배정이 subject 기준이라 같은 판정을 받는다.
	* @param inviteeSubject 초대 대상의 Keycloak subject. 조회만 하고 새 계정을 만들지 않는다
	*/
	public Mono<Void> invite(UUID threadId, UUID actorUserId, String inviteeSubject) {
		return Mono.fromCallable(() -> {
					requireOwnerRole(requireActiveCollabParticipant(threadId, actorUserId));
					requireWritableThread(threadId);
					return appUserRepository.findByKeycloakSubj(inviteeSubject).map(AppUser::getId);
				})
				.subscribeOn(Schedulers.boundedElastic())
				.flatMap(invitee -> threadMembershipService.canEnterWorkspace(threadId, inviteeSubject)
						.flatMap(inWorkspace -> inWorkspace
								? Mono.just(invitee)
								: Mono.error(new InviteeOutsideWorkspaceException())))
				.flatMap(invitee -> invitee
						.map(userId -> joinNow(threadId, actorUserId, userId, inviteeSubject))
						.orElseGet(() -> inviteForFirstLogin(threadId, actorUserId, inviteeSubject)));
	}

	/**
	* 초대할 사람을 이름·직급·팀으로 찾는다(이슈 #172, PeopleSearch). "대리", "인사팀", "인사팀 대리",
	* "황정민 대리"처럼 쓴다. OWNER만 부를 수 있다 — 초대할 수 없는 사람에게
	* 검색을 열어 주면 계정 목록만 노출되고 할 수 있는 일은 없다. 인가를 invite()와 같은 자리에
	* 걸어 두면, 나중에 "멤버도 초대 가능"으로 바뀌어도 검색이 저절로 따라온다.
	*
	* 스레드 스코프인 것은 그 인가를 재사용하기 위해서이자, 이미 그 방에 있는 사람과 이미 부른
	* 사람을 결과에서 뺄 수 있기 때문이다 — 고를 수 없는 항목을 보여줄 이유가 없다. 같은 이유로
	* 그 방의 워크스페이스를 볼 수 없는 사람도 뺀다.
	*
	* @param query 부분 일치 검색어. 인가 뒤 너무 짧으면 realm을 통째로 훑지 않고 빈 목록을 돌린다
	*/
	public Mono<List<InviteCandidate>> searchCandidates(UUID threadId, UUID actorUserId, String query) {
		return Mono.fromCallable(() -> {
					requireOwnerRole(requireActiveCollabParticipant(threadId, actorUserId));
					return query.length() < CANDIDATE_QUERY_MIN ? Optional.<Set<String>>empty()
							: Optional.of(excludedSubjects(threadId));
				})
				.subscribeOn(Schedulers.boundedElastic())
				.flatMap(excluded -> excluded.map(subjects -> peopleSearch.search(query, CANDIDATE_SEARCH_MAX)
						.filter(user -> !subjects.contains(user.subject()))
						.concatMap(user -> threadMembershipService.canEnterWorkspace(threadId, user.subject())
								.filter(Boolean::booleanValue)
								.flatMap(ignored -> rankedDisplayNames.withRank(user.subject(), user.displayName()))
								.map(displayName -> new InviteCandidate(user.subject(), displayName)))
						.take(CANDIDATE_SEARCH_MAX)
						.collectList())
						.orElseGet(() -> Mono.just(List.of())));
	}

	/** 이미 참가 중이거나 이미 대기 초대가 있는 사람 — 다시 부를 수 없으니 후보에서 뺀다. */
	private Set<String> excludedSubjects(UUID threadId) {
		Set<String> excluded = new HashSet<>();
		List<ThrMbr> members = thrMbrRepository.findByThrIdAndStatus(threadId, ThrMbrStatus.ACTIVE);
		appUserRepository.findAllById(members.stream().map(ThrMbr::getUserId).toList())
				.forEach(user -> excluded.add(user.getKeycloakSubj()));
		thrInvRepository.findByThrIdAndStatus(threadId, ThrInvStatus.PENDING)
				.forEach(invitation -> excluded.add(invitation.getSubj()));
		return excluded;
	}

	/**
	* 대기 초대를 거둔다(이슈 #172). 초대해 놓고 잊은 것을 되돌릴 유일한 경로다 —
	* ux_thr_inv_pending 때문에 재초대는 같은 행으로 흡수돼, 취소가 없으면 그 초대는 영영 남는다.
	*
	* 행은 지우지 않고 REVOKED로 남긴다 — 누가 누구를 불렀었는지가 사후에 확인되어야 한다(#127과
	* 같은 이유). 사유 토큰도 참가자 제거와 같은 OWNER_REVOKED를 쓴다.
	*/
	public Mono<Void> revokeInvitation(UUID threadId, UUID actorUserId, String inviteeSubject) {
		return Mono.<Void>fromCallable(() -> {
					requireOwnerRole(requireActiveCollabParticipant(threadId, actorUserId));
					ThrInv invitation = thrInvRepository
							.findByThrIdAndSubjAndStatus(threadId, inviteeSubject, ThrInvStatus.PENDING)
							.orElseThrow(ThreadParticipantService::notParticipant);
					invitation.end(ThrInvStatus.REVOKED, OWNER_REVOKED);
					thrInvRepository.save(invitation);
					return null;
				})
				.subscribeOn(Schedulers.boundedElastic())
				.then(Mono.defer(() -> notifyParticipantChanged(threadId,
						ParticipantChangeAction.INVITE_REVOKED, inviteeSubject)));
	}

	/** 이미 로그인한 적 있는 사람은 지금처럼 곧바로 참가시킨다 — 기존 동작 그대로다(이슈 #127 결정). */
	private Mono<Void> joinNow(UUID threadId, UUID actorUserId, UUID inviteeUserId, String inviteeSubject) {
		return Mono.fromCallable(() -> {
					if (thrMbrRepository.existsByThrIdAndUserIdAndStatus(threadId, inviteeUserId,
							ThrMbrStatus.ACTIVE)) {
						return Optional.<Msg>empty();
					}
					if (!saveIgnoringDuplicate(new ThrMbr(threadId, inviteeUserId, ThrMbrRole.MEMBER, actorUserId))) {
						// 동시에 같은 사람을 들인 쪽이 이미 입장 줄을 남긴다.
						return Optional.<Msg>empty();
					}
					return Optional.of(membershipNoticeService.recordBlocking(threadId, MembershipNotice.Event.JOINED,
							inviteeSubject));
				})
				.subscribeOn(Schedulers.boundedElastic())
				.flatMap(notice -> notice
						.map(msg -> notifyParticipantChanged(threadId, ParticipantChangeAction.INVITED, inviteeSubject, msg))
						.orElseGet(Mono::empty));
	}

	/**
	* 아직 로그인한 적 없는 사람은 대기 초대로 남겨, 그 사람의 첫 로그인 때 참가로 전환한다(이슈 #127).
	*
	* Keycloak에 실재하는 계정인지 먼저 확인한다. 확인 없이 받아주면 오타 하나가 영원히 발동하지 않는
	* 초대로 남는다. exists()는 404만 "없음"으로 보고 나머지 오류는 전파하므로, Admin API 장애가
	* 정상 초대를 조용히 거부하는 일은 없다. Keycloak 관리 클라이언트 설정 문제(#326)는 503
	* KEYCLOAK_ADMIN_UNAVAILABLE로 나가 화면이 관리자에게 문의하라고 안내한다.
	*/
	private Mono<Void> inviteForFirstLogin(UUID threadId, UUID actorUserId, String inviteeSubject) {
		return keycloakAdminClient.exists(inviteeSubject)
				.flatMap(exists -> exists
						? savePendingInvitation(threadId, actorUserId, inviteeSubject)
						: Mono.error(notParticipant()));
	}

	/**
	* 통지 액션이 둘로 갈린다. 초대 행을 남기는 사이에 대상이 첫 로그인을 마쳐 전환됐다면 그
	* 사람은 이미 참가자이므로 INVITED고, 대기로 남았으면 INVITE_PENDING이다. 이미 같은 대기
	* 초대가 있었고 전환도 없었다면 명단이 바뀌지 않았으므로 아무것도 보내지 않는다 — 멱등
	* 호출에 통지를 생략하는 joinNow와 같은 결이다.
	*/
	private Mono<Void> savePendingInvitation(UUID threadId, UUID actorUserId, String inviteeSubject) {
		return Mono.fromCallable(() -> {
					boolean created = thrInvRepository.findByThrIdAndSubjAndStatus(threadId,
							inviteeSubject, ThrInvStatus.PENDING).isEmpty();
					if (created) {
						saveIgnoringDuplicate(new ThrInv(threadId, inviteeSubject, actorUserId));
					}
					boolean joined = acceptIfAlreadyLoggedIn(threadId, inviteeSubject);
					if (joined) {
						return Optional.of(ParticipantChangeAction.INVITED);
					}
					return created ? Optional.of(ParticipantChangeAction.INVITE_PENDING)
							: Optional.<ParticipantChangeAction>empty();
				})
				.subscribeOn(Schedulers.boundedElastic())
				.flatMap(action -> action
						.map(value -> notifyParticipantChanged(threadId, value, inviteeSubject))
						.orElseGet(Mono::empty));
	}

	/**
	* 초대 행을 남긴 <b>뒤에</b> 대상의 app_user 행을 한 번 더 본다. 위쪽 findByKeycloakSubj가
	* 미스였는데 그 사이에 대상이 첫 로그인을 마쳤을 수 있고, 그 창은 좁지 않다 — 두 지점 사이에
	* exists()의 Keycloak HTTP 왕복이 그대로 들어간다.
	*
	* 전환은 app_user 행을 새로 만든 순간에만 도는데, 그쪽이 초대 테이블을 훑을 때 우리 초대 행이
	* 아직 커밋되지 않았다면 그쪽도 우리도 전환하지 않는다 — 전환 시도는 첫 로그인 한 번뿐이라
	* 그 초대는 영구히 대기한다. 각자 자기 쓰기를 커밋한 뒤에 상대를 보므로, 이 재확인이 있으면
	* 적어도 한쪽은 상대를 본다.
	* @return 여기서 실제 참가로 전환했으면 true
	*/
	private boolean acceptIfAlreadyLoggedIn(UUID threadId, String inviteeSubject) {
		Optional<UUID> inviteeUserId = appUserRepository.findByKeycloakSubj(inviteeSubject)
				.map(AppUser::getId);
		if (inviteeUserId.isEmpty()) {
			return false;
		}
		Optional<ThrInv> pending = thrInvRepository.findByThrIdAndSubjAndStatus(threadId,
				inviteeSubject, ThrInvStatus.PENDING);
		// 여기서 남긴 입장 줄은 통지에 싣지 않는다 — 좁은 경합 창이라, 보고 있던 사람은 방에 다시 들어올 때 이력에서 본다.
		pending.ifPresent(invitation -> invitationAcceptanceService.acceptOneBlocking(
				invitation.getId(), inviteeUserId.get()));
		return pending.isPresent();
	}

	/**
	* remove: 대상이 호출자 자신이면 자진 탈퇴, 아니면 OWNER의 제거다. 한 엔드포인트로 묶은 대신
	* 여기서 갈라, 끝난 이유(end_rsn)를 상황에 맞게 채운다.
	*
	* 자기 자신인지는 subject 문자열로 비교한다 — target을 내부 UUID로 미리 바꿔서 비교하면,
	* 그 조회가 권한 검사보다 먼저 실행돼 OWNER가 아닌 사람도 "이 subject가 가입한 적 있는지"를
	* 403/404 차이로 알아낼 수 있다(invite·transferOwner는 이미 권한 검사가 먼저였는데 이 메서드만
	* 순서가 반대였다). actorSubject는 호출자가 이미 아는 자기 값이라 이 비교에 DB 조회가 없다.
	*
	* DB 반영·통지 뒤 evict를 부르는 것은 자진 탈퇴·OWNER 제거 둘 다에 적용한다 — 어느 쪽이든
	* targetSubject의 ACTIVE 참가 행이 끝났다는 사실은 같고, 다른 탭으로 이미 연결돼 있으면 그
	* 연결의 이 방 구독도 같이 풀어야 한다(이슈 #135·#161). evict가 아무 연결도 못 찾아도(애초에 접속한 적 없음)
	* 조용히 false만 돌려주므로 별도 분기가 필요 없다.
	* @param actorSubject 호출자 자신의 Keycloak subject(자진 탈퇴 판정용, 조회하지 않는다)
	*/
	public Mono<Void> remove(UUID threadId, UUID actorUserId, String actorSubject, String targetSubject) {
		return Mono.fromCallable(() -> {
					ThrMbr actor = requireActiveCollabParticipant(threadId, actorUserId);
					if (targetSubject.equals(actorSubject)) {
						leaveSelf(actor);
					} else {
						requireOwnerRole(actor);
						UUID targetUserId = resolveUserId(targetSubject);
						ThrMbr target = thrMbrRepository
								.findByThrIdAndUserIdAndStatus(threadId, targetUserId, ThrMbrStatus.ACTIVE)
								.orElseThrow(ThreadParticipantService::notParticipant);
						target.end(ThrMbrStatus.REVOKED, OWNER_REVOKED);
						thrMbrRepository.save(target);
					}
					return membershipNoticeService.recordBlocking(threadId, MembershipNotice.Event.LEFT, targetSubject);
				})
				.subscribeOn(Schedulers.boundedElastic())
				.flatMap(notice -> notifyParticipantChanged(threadId, ParticipantChangeAction.REMOVED, targetSubject,
						notice))
				.doOnSuccess(ignored -> roomSessionRegistry.evict(threadId, targetSubject));
	}

	/**
	* transferOwner: OWNER 자리를 같은 방의 ACTIVE MEMBER에게 넘긴다. 두 행을 한 UPDATE로 바꾸고
	* 바뀐 행 수를 확인한다 — 2가 아니면 그 사이에 다른 위임·탈퇴가 끝난 것이므로 실패로 답한다.
	* 조용히 넘기면 역할이 반쪽만 바뀐 상태를 아무도 알아채지 못한다.
	*/
	public Mono<Void> transferOwner(UUID threadId, UUID actorUserId, String targetSubject) {
		return Mono.<Void>fromCallable(() -> {
					requireOwnerRole(requireActiveCollabParticipant(threadId, actorUserId));
					UUID targetUserId = resolveUserId(targetSubject);
					thrMbrRepository.findByThrIdAndUserIdAndRoleAndStatus(threadId, targetUserId,
									ThrMbrRole.MEMBER, ThrMbrStatus.ACTIVE)
							.orElseThrow(ThreadParticipantService::notParticipant);
					ownerTransferAuditService.transfer(threadId, actorUserId, targetUserId);
					return null;
				})
				.subscribeOn(Schedulers.boundedElastic())
				.then(Mono.defer(() -> notifyParticipantChanged(threadId, ParticipantChangeAction.OWNER_TRANSFERRED,
						targetSubject)));
	}

	/**
	* 참가 행을 먼저 읽고 그 사용자들의 subject를 한 번에 붙인다. 내부 app_user.id는 응답에 담지
	* 않는다 — WS 프레임이 쓰는 식별자와 어느 쪽으로 맞출지는 아직 정해지지 않았다.
	*
	* self는 이미 알고 있는 actorUserId와 각 행의 userId를 비교만 하면 되는 순수 판정이라
	* 추가 조회가 없다(이슈 #23) — requireActiveParticipant가 이미 호출자 자신의 행을 확인했으므로
	* 여기서 다시 DB를 보지 않아도 된다.
	*/
	private List<ThreadParticipant> activeParticipants(UUID threadId, UUID actorUserId) {
		List<ThrMbr> members = thrMbrRepository.findByThrIdAndStatus(threadId, ThrMbrStatus.ACTIVE);
		Map<UUID, String> subjectsByUserId = appUserRepository
				.findAllById(members.stream().map(ThrMbr::getUserId).toList())
				.stream()
				.collect(Collectors.toMap(AppUser::getId, AppUser::getKeycloakSubj));
		Stream<ThreadParticipant> joined = members.stream()
				.map(member -> new ThreadParticipant(subjectsByUserId.get(member.getUserId()), member.getRole(),
						member.getUserId().equals(actorUserId), false, true));
		Stream<ThreadParticipant> pending = thrInvRepository
				.findByThrIdAndStatus(threadId, ThrInvStatus.PENDING).stream()
				.map(invitation -> new ThreadParticipant(invitation.getSubj(), ThrMbrRole.MEMBER, false, true, true));
		// 대기 초대는 참가자 아래로 모은다 — 아직 방에 없는 사람이라 명단 사이에 섞이면 읽기 어렵다.
		return Stream.concat(joined, pending)
				.sorted(Comparator.comparing(ThreadParticipant::pending)
						.thenComparing(ThreadParticipant::role)
						.thenComparing(ThreadParticipant::subject, Comparator.nullsLast(String::compareTo)))
				.toList();
	}

	/**
	* 변경 대상이 지금 접속 중이 아닐 수 있어(초대 시나리오, 이슈 #129 본문) presence처럼 연결이
	* 들고 있는 JWT claim을 재사용할 수 없다 — ParticipantView와 같은 패턴으로 KeycloakAdminClient를
	* 조회해 displayName을 붙인다. 아무도 그 방을 듣고 있지 않으면 RoomSessionRegistry가 조용히
	* 버린다.
	*
	* 호출부는 반드시 {@code Mono.defer(() -> notifyParticipantChanged(...))}로 감싼다 — 그냥
	* {@code .then(notifyParticipantChanged(...))}로 쓰면 Java가 인자를 즉시 평가해 앞선
	* fromCallable이 아직 구독도 되기 전에(즉 remove·transferOwner가 권한 검사·상태 검증을 통과
	* 하기도 전에) keycloakAdminClient를 호출해 버린다.
	*
	* Keycloak 조회 실패는 삼키고 로그만 남긴다 — 이 시점엔 참가자 변경이 이미 DB에 커밋돼 있어,
	* 통지 실패로 호출자에게 5xx를 돌려주면 실제로는 성공한 초대·제거·위임이 실패로 보인다
	* (ThreadMessageDispatcher의 "저장 실패는 채팅을 막지 않는다"와 같은 원칙).
	*/
	private Mono<Void> notifyParticipantChanged(UUID threadId, ParticipantChangeAction action, String subject) {
		return notifyParticipantChanged(threadId, action, subject, null);
	}

	/** notice가 있으면 그 입퇴장 줄을 프레임에 실어, 듣고 있는 화면이 이력을 다시 읽지 않고 줄을 넣게 한다. */
	private Mono<Void> notifyParticipantChanged(UUID threadId, ParticipantChangeAction action, String subject,
			Msg notice) {
		return rankedDisplayNames.displayName(subject)
				.map(displayName -> displayName.orElse(subject))
				.doOnNext(displayName -> roomSessionRegistry.notifyIfListening(threadId,
						new ParticipantChangedFrame(threadId, action, subject, displayName,
								notice == null ? null : notice.getId(), notice == null ? null : notice.getSeq(),
								notice == null ? null : notice.getCreatedAt())))
				.onErrorResume(error -> {
					log.error("참여자 변경 통지 실패 threadId={} action={}", threadId, action, error);
					return Mono.empty();
				})
				.then();
	}

	/** OWNER는 넘길 사람을 정하기 전에는 나갈 수 없다 — 소유자 없는 방을 만들지 않기 위해서다. */
	private void leaveSelf(ThrMbr actor) {
		if (actor.getRole() == ThrMbrRole.OWNER) {
			throw stateConflict();
		}
		actor.end(ThrMbrStatus.LEFT, SELF_LEAVE);
		thrMbrRepository.save(actor);
	}

	/**
	* 같은 사람을 동시에 두 번 초대하면 둘 다 "없다"를 보고 둘 다 저장을 시도할 수 있다. 그때 나는
	* 활성 참가자 부분 유니크 위반은 실패로 답하지 않는다 — 진 쪽이 이루려던 상태를 이긴 쪽이 이미
	* 만들어 놨다. UserIdentityService가 app_user 동시 생성을 다루는 방식과 같다.
	* @return 이 호출이 참가 행을 만들었으면 true, 경합에서 졌으면 false
	*/
	private boolean saveIgnoringDuplicate(ThrMbr member) {
		try {
			thrMbrRepository.save(member);
			return true;
		} catch (DataIntegrityViolationException raced) {
			// 이긴 쪽이 만든 활성 참가 행이 이미 있으므로 그대로 성공으로 둔다.
			return false;
		}
	}

	/** 대기 중 초대 부분 유니크 위반도 같은 이유로 성공으로 둔다(ux_thr_inv_pending). */
	private void saveIgnoringDuplicate(ThrInv invitation) {
		try {
			thrInvRepository.save(invitation);
		} catch (DataIntegrityViolationException raced) {
			// 이긴 쪽이 만든 대기 초대가 이미 있다.
		}
	}

	private ThrMbr requireActiveParticipant(UUID threadId, UUID userId) {
		return thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, userId, ThrMbrStatus.ACTIVE)
				.orElseThrow(ThreadParticipantService::notParticipant);
	}

	/** 협업방 전용 연산은 참가 확인 뒤 종류를 검사해 DIRECT의 존재·역할을 노출하지 않는다. */
	private ThrMbr requireActiveCollabParticipant(UUID threadId, UUID userId) {
		ThrMbr participant = requireActiveParticipant(threadId, userId);
		if (thrRepository.findById(threadId).map(Thr::getKind).filter(ThrKind.COLLAB::equals).isEmpty()) {
			throw notParticipant();
		}
		return participant;
	}

	private void requireOwnerRole(ThrMbr actor) {
		if (actor.getRole() != ThrMbrRole.OWNER) {
			throw new ResponseStatusException(HttpStatus.FORBIDDEN);
		}
	}

	/** LOCKED·ARCHIVED로 바뀐 방은 새 참가자를 들이지 않는다(#131). */
	private void requireWritableThread(UUID threadId) {
		if (!thrRepository.existsByIdAndStatus(threadId, ThrStatus.ACTIVE)) {
			throw stateConflict();
		}
	}

	private UUID resolveUserId(String subject) {
		return appUserRepository.findByKeycloakSubj(subject)
				.map(AppUser::getId)
				.orElseThrow(ThreadParticipantService::notParticipant);
	}

	/** 없는 방·남의 방·없는 대상을 구분하지 않고 404로 답한다(존재 비노출). */
	private static ResponseStatusException notParticipant() {
		return new ResponseStatusException(HttpStatus.NOT_FOUND);
	}

	private static ResponseStatusException stateConflict() {
		return new ResponseStatusException(HttpStatus.CONFLICT);
	}

}
