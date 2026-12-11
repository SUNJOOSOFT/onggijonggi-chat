package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.authz.MemberAttribute;
import com.onggijonggi.api.authz.MemberAttributes;
import com.onggijonggi.api.auth.keycloak.KeycloakAdminClient;
import com.onggijonggi.api.auth.keycloak.KeycloakUserSummary;
import com.onggijonggi.common.authz.OrgUnitRepository;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.domain.ThrInv;
import com.onggijonggi.common.chat.domain.ThrInvStatus;
import com.onggijonggi.common.chat.domain.ThrMbr;
import com.onggijonggi.common.chat.domain.ThrMbrRole;
import com.onggijonggi.common.chat.domain.ThrMbrStatus;
import com.onggijonggi.common.chat.domain.ThrStatus;
import com.onggijonggi.common.chat.persistence.ThrInvRepository;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import com.onggijonggi.common.chat.persistence.ThrRepository;
import com.onggijonggi.common.user.AppUser;
import com.onggijonggi.common.user.AppUserRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * Class Name : ThreadParticipantServiceTest.java
 * Description : ThreadParticipantService의 경합·순서 판정을 Mockito로 좁혀 검증한다. 둘 다 실 DB
 *               경합 없이는 통합 테스트로 결정적으로 재현하기 어려운 자리라 PersistingChatStreamServiceTest
 *               와 같은 방식(전 의존성 목)으로 뗀다.
 */
@ExtendWith(MockitoExtension.class)
class ThreadParticipantServiceTest {

	@Mock
	private ThrMbrRepository thrMbrRepository;

	@Mock
	private ThrRepository thrRepository;

	@Mock
	private AppUserRepository appUserRepository;

	@Mock
	private RoomSessionRegistry roomSessionRegistry;

	@Mock
	private KeycloakAdminClient keycloakAdminClient;

	@Mock
	private ThrInvRepository thrInvRepository;

	@Mock
	private InvitationAcceptanceService invitationAcceptanceService;

	@Mock
	private ThreadMembershipService threadMembershipService;

	@Mock
	private MemberAttributes orgUnitMemberRepository;

	@Mock
	private OrgUnitRepository orgUnitRepository;

	@Mock
	private OwnerTransferAuditService ownerTransferAuditService;

	@Mock
	private MembershipNoticeService membershipNoticeService;

	/** 입퇴장 줄 저장의 결과로 돌려줄 행. 통지 프레임이 이 id·seq를 싣는지 본다. */
	private static final Msg NOTICE = Msg.system(UUID.randomUUID(), 7L, "", "{}");

	private ThreadParticipantService service;

	@BeforeEach
	void setUp() {
		service = new ThreadParticipantService(thrMbrRepository, thrRepository, appUserRepository,
				roomSessionRegistry, keycloakAdminClient, thrInvRepository, invitationAcceptanceService,
				threadMembershipService, new RankedDisplayNames(keycloakAdminClient, orgUnitMemberRepository),
				new PeopleSearch(keycloakAdminClient, orgUnitMemberRepository, orgUnitRepository),
				ownerTransferAuditService, membershipNoticeService);
		lenient().when(membershipNoticeService.recordBlocking(any(), any(), any())).thenReturn(NOTICE);
		// 워크스페이스 판정은 따로 검증한다(아래 워크스페이스 테스트). 나머지 테스트는 늘 볼 수 있는 것으로 둔다.
		lenient().when(threadMembershipService.canEnterWorkspace(any(), any())).thenReturn(Mono.just(true));
		when(thrRepository.findById(any())).thenAnswer(ignored ->
				Optional.of(Thr.collab(UUID.randomUUID(), "test room")));
	}

	@Test
	void directOwnerCannotUseAnyParticipantManagementOperation() {
		UUID threadId = UUID.randomUUID();
		UUID ownerId = UUID.randomUUID();
		givenDirectOwner(threadId, ownerId);

		assertNotFound(service.list(threadId, ownerId));
		assertNotFound(service.invite(threadId, ownerId, "invitee-sub"));
		assertNotFound(service.searchCandidates(threadId, ownerId, "a"));
		assertNotFound(service.revokeInvitation(threadId, ownerId, "invitee-sub"));
		assertNotFound(service.remove(threadId, ownerId, "owner-sub", "owner-sub"));
		assertNotFound(service.transferOwner(threadId, ownerId, "member-sub"));

		verify(appUserRepository, never()).findByKeycloakSubj(any());
		verify(keycloakAdminClient, never()).search(any(), anyInt());
		verify(thrInvRepository, never()).save(any());
		verify(roomSessionRegistry, never()).evict(any(), any());
	}

	@Test
	void collabOwnerGetsAnEmptyCandidateListForAShortQueryWithoutSearchingKeycloak() {
		UUID threadId = UUID.randomUUID();
		UUID ownerId = UUID.randomUUID();
		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, ownerId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, ownerId, ThrMbrRole.OWNER, ownerId)));

		StepVerifier.create(service.searchCandidates(threadId, ownerId, "a"))
				.expectNext(List.of())
				.verifyComplete();

		verify(keycloakAdminClient, never()).search(any(), anyInt());
	}

	@Test
	void collabMemberStillGetsForbiddenForAShortCandidateQuery() {
		UUID threadId = UUID.randomUUID();
		UUID memberId = UUID.randomUUID();
		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, memberId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, memberId, ThrMbrRole.MEMBER, memberId)));

		StepVerifier.create(service.searchCandidates(threadId, memberId, "a"))
				.verifyErrorSatisfies(error -> assertThat(error)
						.isInstanceOf(ResponseStatusException.class)
						.extracting(e -> ((ResponseStatusException) e).getStatusCode())
						.isEqualTo(HttpStatus.FORBIDDEN));
	}

	/**
	* transferOwnership의 UPDATE가 두 행을 못 맞추면(경합) 409여야 한다. 실제 경합은 두 요청이
	* 동시에 들어와야 생기는데, 그 순간을 통합 테스트로 결정적으로 잡을 수 없어 레포지토리 반환값을
	* 직접 통제해 이 분기만 좁혀 본다.
	*/
	@Test
	void transferOwnerFailsWithConflictWhenTheUpdateDidNotMatchTwoRows() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();
		AppUser targetAppUser = new AppUser("race-target");
		UUID targetUserId = targetAppUser.getId();

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(appUserRepository.findByKeycloakSubj("race-target")).thenReturn(Optional.of(targetAppUser));
		when(thrMbrRepository.findByThrIdAndUserIdAndRoleAndStatus(threadId, targetUserId, ThrMbrRole.MEMBER,
				ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, targetUserId, ThrMbrRole.MEMBER, actorUserId)));
		// 사전 확인 시점엔 조건이 맞았지만, 그 사이 다른 위임이 끝나 실제 UPDATE는 한 행만 맞춘다.
		doThrow(new ResponseStatusException(HttpStatus.CONFLICT)).when(ownerTransferAuditService)
				.transfer(threadId, actorUserId, targetUserId);

		StepVerifier.create(service.transferOwner(threadId, actorUserId, "race-target"))
				.verifyErrorSatisfies(error -> assertThat(error)
						.isInstanceOf(ResponseStatusException.class)
						.extracting(e -> ((ResponseStatusException) e).getStatusCode())
						.isEqualTo(HttpStatus.CONFLICT));
	}

	/**
	* OWNER가 아닌 사람이 자기 자신이 아닌 대상을 제거하려 하면, 그 대상이 실존하는 계정인지
	* 조회하기 전에 403으로 끝나야 한다. 조회가 먼저 실행되면 존재하지 않는 subject는 404가
	* 나가서, 권한 없는 참가자가 "이 subject가 가입한 적 있는지"를 상태코드 차이로 알아낼 수
	* 있다. appUserRepository가 아예 호출되지 않는 것으로 순서를 확인한다.
	*/
	@Test
	void removeRejectsANonOwnerBeforeResolvingTheTargetSubject() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.MEMBER, actorUserId)));

		StepVerifier.create(service.remove(threadId, actorUserId, "actor-sub", "someone-else-entirely"))
				.verifyErrorSatisfies(error -> assertThat(error)
						.isInstanceOf(ResponseStatusException.class)
						.extracting(e -> ((ResponseStatusException) e).getStatusCode())
						.isEqualTo(HttpStatus.FORBIDDEN));
		verify(appUserRepository, never()).findByKeycloakSubj(any());
	}

	/** LOCKED·ARCHIVED로 바뀐 방은 새 참가자를 들이지 않는다(#131) — 대상 조회보다 먼저 막는다. */
	@Test
	void inviteFailsWithConflictWhenTheThreadIsNotWritable() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(thrRepository.existsByIdAndStatus(threadId, ThrStatus.ACTIVE)).thenReturn(false);

		StepVerifier.create(service.invite(threadId, actorUserId, "invitee-sub"))
				.verifyErrorSatisfies(error -> assertThat(error)
						.isInstanceOf(ResponseStatusException.class)
						.extracting(e -> ((ResponseStatusException) e).getStatusCode())
						.isEqualTo(HttpStatus.CONFLICT));
		verify(appUserRepository, never()).findByKeycloakSubj(any());
	}

	/** 초대가 실제로 새 참가 행을 만들면 그 방 구독자 전원에게 통지해야 한다(이슈 #129). */
	@Test
	void inviteNotifiesTheRoomWhenANewParticipantIsAdded() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();
		AppUser inviteeAppUser = new AppUser("invitee-sub");
		UUID inviteeUserId = inviteeAppUser.getId();

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(thrRepository.existsByIdAndStatus(threadId, ThrStatus.ACTIVE)).thenReturn(true);
		when(appUserRepository.findByKeycloakSubj("invitee-sub")).thenReturn(Optional.of(inviteeAppUser));
		when(thrMbrRepository.existsByThrIdAndUserIdAndStatus(threadId, inviteeUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(false);
		when(keycloakAdminClient.displayName("invitee-sub")).thenReturn(Mono.just(Optional.of("Invitee")));

		StepVerifier.create(service.invite(threadId, actorUserId, "invitee-sub")).verifyComplete();

		verify(roomSessionRegistry).notifyIfListening(eq(threadId),
				eq(new ParticipantChangedFrame(threadId, ParticipantChangeAction.INVITED, "invitee-sub",
						"Invitee", NOTICE.getId(), NOTICE.getSeq(), NOTICE.getCreatedAt())));
		verify(membershipNoticeService).recordBlocking(threadId, MembershipNotice.Event.JOINED, "invitee-sub");
	}

	/** 이미 ACTIVE인 사람을 다시 초대하면 명단이 바뀌지 않았으므로 통지하지 않는다(멱등, 이슈 #129). */
	@Test
	void inviteDoesNotNotifyWhenTheInviteeIsAlreadyActive() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();
		AppUser inviteeAppUser = new AppUser("invitee-sub");
		UUID inviteeUserId = inviteeAppUser.getId();

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(thrRepository.existsByIdAndStatus(threadId, ThrStatus.ACTIVE)).thenReturn(true);
		when(appUserRepository.findByKeycloakSubj("invitee-sub")).thenReturn(Optional.of(inviteeAppUser));
		when(thrMbrRepository.existsByThrIdAndUserIdAndStatus(threadId, inviteeUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(true);

		StepVerifier.create(service.invite(threadId, actorUserId, "invitee-sub")).verifyComplete();

		verify(roomSessionRegistry, never()).notifyIfListening(any(), any());
	}

	/** OWNER가 다른 참가자를 제거하면 제거당한 본인을 포함해 그 방 전원에게 통지한다(이슈 #129). */
	@Test
	void removeByOwnerNotifiesTheRoomWithTheRemovedSubject() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();
		AppUser targetAppUser = new AppUser("target-sub");
		UUID targetUserId = targetAppUser.getId();

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(appUserRepository.findByKeycloakSubj("target-sub")).thenReturn(Optional.of(targetAppUser));
		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, targetUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, targetUserId, ThrMbrRole.MEMBER, actorUserId)));
		when(keycloakAdminClient.displayName("target-sub")).thenReturn(Mono.just(Optional.empty()));

		StepVerifier.create(service.remove(threadId, actorUserId, "actor-sub", "target-sub")).verifyComplete();

		verify(roomSessionRegistry).notifyIfListening(eq(threadId),
				eq(new ParticipantChangedFrame(threadId, ParticipantChangeAction.REMOVED, "target-sub",
						"target-sub", NOTICE.getId(), NOTICE.getSeq(), NOTICE.getCreatedAt())));
		verify(membershipNoticeService).recordBlocking(threadId, MembershipNotice.Event.LEFT, "target-sub");
	}

	/** 자진 탈퇴도 참가자 명단이 바뀌는 일이라 남은 참가자에게 통지한다(이슈 #129). */
	@Test
	void selfLeaveNotifiesTheRoomWithTheActorsOwnSubject() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.MEMBER, actorUserId)));
		when(keycloakAdminClient.displayName("actor-sub")).thenReturn(Mono.just(Optional.of("Actor")));

		StepVerifier.create(service.remove(threadId, actorUserId, "actor-sub", "actor-sub")).verifyComplete();

		verify(roomSessionRegistry).notifyIfListening(eq(threadId),
				eq(new ParticipantChangedFrame(threadId, ParticipantChangeAction.REMOVED, "actor-sub", "Actor",
						NOTICE.getId(), NOTICE.getSeq(), NOTICE.getCreatedAt())));
		verify(membershipNoticeService).recordBlocking(threadId, MembershipNotice.Event.LEFT, "actor-sub");
	}

	/**
	* OWNER가 남을 제거하면 그 사람이 다른 탭으로 이미 연결돼 있어도 끊어야 한다(이슈 #135).
	* evict를 부르는지, 그리고 targetSubject(제거당한 쪽)를 넘기는지를 본다 — actorSubject가
	* 아니다.
	*/
	@Test
	void removeByOwnerEvictsTheRemovedSubjectsOpenConnections() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();
		AppUser targetAppUser = new AppUser("target-sub");
		UUID targetUserId = targetAppUser.getId();

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(appUserRepository.findByKeycloakSubj("target-sub")).thenReturn(Optional.of(targetAppUser));
		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, targetUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, targetUserId, ThrMbrRole.MEMBER, actorUserId)));
		when(keycloakAdminClient.displayName("target-sub")).thenReturn(Mono.just(Optional.empty()));

		StepVerifier.create(service.remove(threadId, actorUserId, "actor-sub", "target-sub")).verifyComplete();

		verify(roomSessionRegistry).evict(threadId, "target-sub");
	}

	/** 자진 탈퇴도 같은 이유로 자기 자신의 다른 탭 연결을 끊어야 한다(이슈 #135). */
	@Test
	void selfLeaveEvictsTheActorsOwnOpenConnections() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.MEMBER, actorUserId)));
		when(keycloakAdminClient.displayName("actor-sub")).thenReturn(Mono.just(Optional.of("Actor")));

		StepVerifier.create(service.remove(threadId, actorUserId, "actor-sub", "actor-sub")).verifyComplete();

		verify(roomSessionRegistry).evict(threadId, "actor-sub");
	}

	/**
	* Keycloak 조회 실패로 알림은 삼켜지지만(위 inviteSucceedsEvenWhenDisplayNameLookupFails와 같은
	* 원칙), evict는 보안에 관련된 동작이라 알림 성패와 무관하게 반드시 불려야 한다(이슈 #135).
	*/
	@Test
	void removeEvictsEvenWhenDisplayNameLookupFails() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();
		AppUser targetAppUser = new AppUser("target-sub");
		UUID targetUserId = targetAppUser.getId();

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(appUserRepository.findByKeycloakSubj("target-sub")).thenReturn(Optional.of(targetAppUser));
		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, targetUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, targetUserId, ThrMbrRole.MEMBER, actorUserId)));
		when(keycloakAdminClient.displayName("target-sub"))
				.thenReturn(Mono.error(new RuntimeException("keycloak down")));

		StepVerifier.create(service.remove(threadId, actorUserId, "actor-sub", "target-sub")).verifyComplete();

		verify(roomSessionRegistry).evict(threadId, "target-sub");
	}

	/** 위임이 성공하면 새 OWNER의 subject를 실어 통지한다(이슈 #129). */
	@Test
	void transferOwnerNotifiesTheRoomWithTheNewOwnerSubject() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();
		AppUser targetAppUser = new AppUser("new-owner-sub");
		UUID targetUserId = targetAppUser.getId();

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(appUserRepository.findByKeycloakSubj("new-owner-sub")).thenReturn(Optional.of(targetAppUser));
		when(thrMbrRepository.findByThrIdAndUserIdAndRoleAndStatus(threadId, targetUserId, ThrMbrRole.MEMBER,
				ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, targetUserId, ThrMbrRole.MEMBER, actorUserId)));
		when(keycloakAdminClient.displayName("new-owner-sub")).thenReturn(Mono.just(Optional.of("New Owner")));

		StepVerifier.create(service.transferOwner(threadId, actorUserId, "new-owner-sub")).verifyComplete();

		verify(roomSessionRegistry).notifyIfListening(eq(threadId),
				eq(new ParticipantChangedFrame(threadId, ParticipantChangeAction.OWNER_TRANSFERRED,
						"new-owner-sub", "New Owner")));
	}

	/**
	* Keycloak 조회가 실패해도 참여자 변경 자체는 이미 커밋돼 있으므로 호출자에게는 성공을
	* 돌려줘야 한다(이슈 #129) — 통지 실패가 초대 응답까지 5xx로 끌고 가면 실제로는 성공한
	* 작업이 실패로 보인다.
	*/
	@Test
	void inviteSucceedsEvenWhenDisplayNameLookupFails() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();
		AppUser inviteeAppUser = new AppUser("invitee-sub");
		UUID inviteeUserId = inviteeAppUser.getId();

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(thrRepository.existsByIdAndStatus(threadId, ThrStatus.ACTIVE)).thenReturn(true);
		when(appUserRepository.findByKeycloakSubj("invitee-sub")).thenReturn(Optional.of(inviteeAppUser));
		when(thrMbrRepository.existsByThrIdAndUserIdAndStatus(threadId, inviteeUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(false);
		when(keycloakAdminClient.displayName("invitee-sub"))
				.thenReturn(Mono.error(new RuntimeException("keycloak down")));

		StepVerifier.create(service.invite(threadId, actorUserId, "invitee-sub")).verifyComplete();

		verify(roomSessionRegistry, never()).notifyIfListening(any(), any());
	}

	/**
	* 대상이 초대 처리 도중에 첫 로그인을 마친 경우다. 첫 조회는 미스라 대기 초대로 가지만, 그
	* 사이에 app_user 행이 생기면 전환을 도는 쪽(첫 로그인 경로)은 아직 커밋되지 않은 우리 초대를
	* 보지 못한다 — 초대 행을 남긴 뒤 재확인해 우리가 전환해야 한다. 재확인이 없으면 그 초대는
	* 아무 오류 없이 영구히 대기한다.
	*/
	@Test
	void inviteConvertsThePendingRowWhenTheInviteeLoggedInMeanwhile() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();
		AppUser invitee = new AppUser("late-sub");

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(thrRepository.existsByIdAndStatus(threadId, ThrStatus.ACTIVE)).thenReturn(true);
		// 첫 조회는 미스, 재확인에서는 방금 만들어진 행이 보인다.
		when(appUserRepository.findByKeycloakSubj("late-sub"))
				.thenReturn(Optional.empty(), Optional.of(invitee));
		when(keycloakAdminClient.exists("late-sub")).thenReturn(Mono.just(true));
		ThrInv pending = new ThrInv(threadId, "late-sub", actorUserId);
		when(thrInvRepository.findByThrIdAndSubjAndStatus(threadId, "late-sub", ThrInvStatus.PENDING))
				.thenReturn(Optional.empty(), Optional.of(pending));
		when(keycloakAdminClient.displayName("late-sub")).thenReturn(Mono.just(Optional.of("Late")));

		StepVerifier.create(service.invite(threadId, actorUserId, "late-sub")).verifyComplete();

		verify(thrInvRepository).save(any(ThrInv.class));
		verify(invitationAcceptanceService).acceptOneBlocking(pending.getId(), invitee.getId());
	}

	/** 대상이 아직 로그인하지 않았으면 전환을 돌리지 않는다 — 대기 초대로만 남는다. */
	@Test
	void inviteLeavesTheRowPendingWhenTheInviteeStillHasNoAccount() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(thrRepository.existsByIdAndStatus(threadId, ThrStatus.ACTIVE)).thenReturn(true);
		when(appUserRepository.findByKeycloakSubj("never-sub")).thenReturn(Optional.empty());
		when(keycloakAdminClient.exists("never-sub")).thenReturn(Mono.just(true));
		when(thrInvRepository.findByThrIdAndSubjAndStatus(threadId, "never-sub", ThrInvStatus.PENDING))
				.thenReturn(Optional.empty());
		when(keycloakAdminClient.displayName("never-sub")).thenReturn(Mono.just(Optional.of("Never")));

		StepVerifier.create(service.invite(threadId, actorUserId, "never-sub")).verifyComplete();

		verify(thrInvRepository).save(any(ThrInv.class));
		verify(invitationAcceptanceService, never()).acceptOneBlocking(any(), any());
	}

	/**
	* 고를 수 없는 항목을 보여주고 눌렀을 때 실패시키는 것보다, 아예 빼고 내려주는 편이 낫다.
	* 이미 참가 중인 사람과 이미 부른 사람 둘 다 대상이다(이슈 #172).
	*/
	@Test
	void candidateSearchDropsPeopleAlreadyInTheRoomOrAlreadyInvited() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();
		UUID memberUserId = UUID.randomUUID();
		AppUser member = new AppUser("member-sub");

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(thrMbrRepository.findByThrIdAndStatus(threadId, ThrMbrStatus.ACTIVE))
				.thenReturn(List.of(new ThrMbr(threadId, memberUserId, ThrMbrRole.MEMBER, actorUserId)));
		when(appUserRepository.findAllById(List.of(memberUserId))).thenReturn(List.of(member));
		when(thrInvRepository.findByThrIdAndStatus(threadId, ThrInvStatus.PENDING))
				.thenReturn(List.of(new ThrInv(threadId, "invited-sub", actorUserId)));
		when(keycloakAdminClient.search("kim", 20)).thenReturn(Mono.just(List.of(
				new KeycloakUserSummary("member-sub", "김멤버"),
				new KeycloakUserSummary("invited-sub", "김초대"),
				new KeycloakUserSummary("fresh-sub", "김신규"))));

		StepVerifier.create(service.searchCandidates(threadId, actorUserId, "kim"))
				.assertNext(candidates -> assertThat(candidates)
						.containsExactly(new InviteCandidate("fresh-sub", "김신규")))
				.verifyComplete();
	}

	/** 그 방의 워크스페이스를 볼 수 없는 사람은 초대하지 않는다 — 참가 행도 대기 초대도 만들지 않는다. */
	@Test
	void inviteRejectsSomeoneWhoCannotSeeTheThreadsWorkspace() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(thrRepository.existsByIdAndStatus(threadId, ThrStatus.ACTIVE)).thenReturn(true);
		when(appUserRepository.findByKeycloakSubj("outsider-sub")).thenReturn(Optional.empty());
		when(threadMembershipService.canEnterWorkspace(threadId, "outsider-sub")).thenReturn(Mono.just(false));

		StepVerifier.create(service.invite(threadId, actorUserId, "outsider-sub"))
				.verifyError(InviteeOutsideWorkspaceException.class);
		verify(thrMbrRepository, never()).save(any());
		verify(thrInvRepository, never()).save(any());
	}

	/** 워크스페이스를 볼 수 없는 사람은 초대 후보에서도 뺀다 — 골라도 초대가 거절된다. */
	@Test
	void candidateSearchLeavesOutPeopleWhoCannotSeeTheThreadsWorkspace() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(thrMbrRepository.findByThrIdAndStatus(threadId, ThrMbrStatus.ACTIVE)).thenReturn(List.of());
		when(thrInvRepository.findByThrIdAndStatus(threadId, ThrInvStatus.PENDING)).thenReturn(List.of());
		when(keycloakAdminClient.search("kim", 20)).thenReturn(Mono.just(List.of(
				new KeycloakUserSummary("colleague-sub", "김동료"),
				new KeycloakUserSummary("outsider-sub", "김외부"))));
		when(threadMembershipService.canEnterWorkspace(threadId, "outsider-sub")).thenReturn(Mono.just(false));

		StepVerifier.create(service.searchCandidates(threadId, actorUserId, "kim"))
				.assertNext(candidates -> assertThat(candidates)
						.containsExactly(new InviteCandidate("colleague-sub", "김동료")))
				.verifyComplete();
	}

	/** 검색 인가는 초대와 같은 자리다 — 초대할 수 없는 사람에게 계정 목록을 열어 주지 않는다. */
	@Test
	void candidateSearchRejectsANonOwnerBeforeCallingKeycloak() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.MEMBER, actorUserId)));

		StepVerifier.create(service.searchCandidates(threadId, actorUserId, "kim"))
				.verifyErrorSatisfies(error -> assertThat(error)
						.isInstanceOf(ResponseStatusException.class)
						.extracting(e -> ((ResponseStatusException) e).getStatusCode())
						.isEqualTo(HttpStatus.FORBIDDEN));
		verify(keycloakAdminClient, never()).search(any(), anyInt());
	}

	/** 취소는 행을 지우지 않고 REVOKED로 남긴다 — 누가 누구를 불렀었는지가 남아야 한다(#127과 같은 이유). */
	@Test
	void revokeMarksThePendingInvitationRevokedWithoutDeletingIt() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();
		ThrInv invitation = new ThrInv(threadId, "invited-sub", actorUserId);

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(thrInvRepository.findByThrIdAndSubjAndStatus(threadId, "invited-sub", ThrInvStatus.PENDING))
				.thenReturn(Optional.of(invitation));
		when(keycloakAdminClient.displayName("invited-sub")).thenReturn(Mono.just(Optional.empty()));

		StepVerifier.create(service.revokeInvitation(threadId, actorUserId, "invited-sub")).verifyComplete();

		assertThat(invitation.getStatus()).isEqualTo(ThrInvStatus.REVOKED);
		assertThat(invitation.getEndRsn()).isEqualTo("OWNER_REVOKED");
		verify(thrInvRepository).save(invitation);
		verify(thrInvRepository, never()).delete(any());
	}

	/** 대기 초대가 없으면 404다 — 이미 거둬졌거나 애초에 없던 초대를 구분하지 않는다. */
	@Test
	void revokeFailsWithNotFoundWhenThereIsNoPendingInvitation() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(thrInvRepository.findByThrIdAndSubjAndStatus(threadId, "ghost-sub", ThrInvStatus.PENDING))
				.thenReturn(Optional.empty());

		StepVerifier.create(service.revokeInvitation(threadId, actorUserId, "ghost-sub"))
				.verifyErrorSatisfies(error -> assertThat(error)
						.isInstanceOf(ResponseStatusException.class)
						.extracting(e -> ((ResponseStatusException) e).getStatusCode())
						.isEqualTo(HttpStatus.NOT_FOUND));
	}

	/**
	* 워크스페이스 권한을 잃은 참가자는 명단에 남되 권한 없음으로 표시된다 — 권한을 잃는 것은 참가 기록을
	* 바꾸지 않아 퇴장 줄이 남지 않으므로, 명단이 그 사실을 알린다.
	*/
	@Test
	void listMarksParticipantsWhoCannotSeeTheWorkspace() {
		UUID threadId = UUID.randomUUID();
		AppUser owner = new AppUser("owner-sub");
		AppUser cutOff = new AppUser("cut-off-sub");

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, owner.getId(), ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, owner.getId(), ThrMbrRole.OWNER, owner.getId())));
		when(thrMbrRepository.findByThrIdAndStatus(threadId, ThrMbrStatus.ACTIVE))
				.thenReturn(List.of(new ThrMbr(threadId, owner.getId(), ThrMbrRole.OWNER, owner.getId()),
						new ThrMbr(threadId, cutOff.getId(), ThrMbrRole.MEMBER, owner.getId())));
		when(appUserRepository.findAllById(List.of(owner.getId(), cutOff.getId()))).thenReturn(List.of(owner, cutOff));
		when(thrInvRepository.findByThrIdAndStatus(threadId, ThrInvStatus.PENDING)).thenReturn(List.of());
		when(threadMembershipService.canEnterWorkspace(threadId, "cut-off-sub")).thenReturn(Mono.just(false));

		StepVerifier.create(service.list(threadId, owner.getId()))
				.assertNext(participants -> assertThat(participants)
						.extracting(ThreadParticipant::subject, ThreadParticipant::workspaceAccess)
						.containsExactly(tuple("owner-sub", true),
								tuple("cut-off-sub", false)))
				.verifyComplete();
	}

	/** 명단은 참가자 아래에 대기 초대를 얹는다 — 초대해도 아무것도 안 보이던 것을 없앤다(#172). */
	@Test
	void listPutsPendingInvitationsAfterTheJoinedParticipants() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();
		AppUser actor = new AppUser("owner-sub");

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(thrMbrRepository.findByThrIdAndStatus(threadId, ThrMbrStatus.ACTIVE))
				.thenReturn(List.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(appUserRepository.findAllById(List.of(actorUserId))).thenReturn(List.of(actor));
		when(thrInvRepository.findByThrIdAndStatus(threadId, ThrInvStatus.PENDING))
				.thenReturn(List.of(new ThrInv(threadId, "waiting-sub", actorUserId)));

		StepVerifier.create(service.list(threadId, actorUserId))
				.assertNext(participants -> {
					assertThat(participants).hasSize(2);
					assertThat(participants.get(0).pending()).isFalse();
					assertThat(participants.get(1).pending()).isTrue();
					assertThat(participants.get(1).subject()).isEqualTo("waiting-sub");
					// 대상은 아직 app_user 행이 없어 self가 될 수 없다.
					assertThat(participants.get(1).self()).isFalse();
				})
				.verifyComplete();
	}

	/** 대기 초대도 명단을 바꾸므로 통지한다. 참가가 아니라 INVITE_PENDING이다(이슈 #172·#129). */
	@Test
	void pendingInvitationNotifiesTheRoomWithItsOwnAction() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(thrRepository.existsByIdAndStatus(threadId, ThrStatus.ACTIVE)).thenReturn(true);
		when(appUserRepository.findByKeycloakSubj("waiting-sub")).thenReturn(Optional.empty());
		when(keycloakAdminClient.exists("waiting-sub")).thenReturn(Mono.just(true));
		when(thrInvRepository.findByThrIdAndSubjAndStatus(threadId, "waiting-sub", ThrInvStatus.PENDING))
				.thenReturn(Optional.empty());
		when(keycloakAdminClient.displayName("waiting-sub"))
				.thenReturn(Mono.just(Optional.of("아직 로그인 전")));

		StepVerifier.create(service.invite(threadId, actorUserId, "waiting-sub")).verifyComplete();

		verify(roomSessionRegistry).notifyIfListening(eq(threadId),
				eq(new ParticipantChangedFrame(threadId, ParticipantChangeAction.INVITE_PENDING,
						"waiting-sub", "아직 로그인 전")));
	}

	/** 이미 같은 대기 초대가 있으면 명단이 바뀌지 않는다 — joinNow의 멱등 생략과 같은 결이다. */
	@Test
	void repeatedPendingInvitationDoesNotNotify() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(thrRepository.existsByIdAndStatus(threadId, ThrStatus.ACTIVE)).thenReturn(true);
		when(appUserRepository.findByKeycloakSubj("waiting-sub")).thenReturn(Optional.empty());
		when(keycloakAdminClient.exists("waiting-sub")).thenReturn(Mono.just(true));
		when(thrInvRepository.findByThrIdAndSubjAndStatus(threadId, "waiting-sub", ThrInvStatus.PENDING))
				.thenReturn(Optional.of(new ThrInv(threadId, "waiting-sub", actorUserId)));

		StepVerifier.create(service.invite(threadId, actorUserId, "waiting-sub")).verifyComplete();

		verify(roomSessionRegistry, never()).notifyIfListening(any(), any());
	}

	/**
	* 초대를 남기는 사이에 대상이 첫 로그인을 마쳐 전환된 경우다. 그 사람은 이제 실제 참가자이므로
	* 대기가 아니라 INVITED로 알린다.
	*/
	@Test
	void notifiesInvitedWhenThePendingRowConvertedImmediately() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();
		AppUser invitee = new AppUser("late-sub");
		ThrInv pending = new ThrInv(threadId, "late-sub", actorUserId);

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(thrRepository.existsByIdAndStatus(threadId, ThrStatus.ACTIVE)).thenReturn(true);
		when(appUserRepository.findByKeycloakSubj("late-sub"))
				.thenReturn(Optional.empty(), Optional.of(invitee));
		when(keycloakAdminClient.exists("late-sub")).thenReturn(Mono.just(true));
		when(thrInvRepository.findByThrIdAndSubjAndStatus(threadId, "late-sub", ThrInvStatus.PENDING))
				.thenReturn(Optional.empty(), Optional.of(pending));
		when(keycloakAdminClient.displayName("late-sub")).thenReturn(Mono.just(Optional.of("Late")));

		StepVerifier.create(service.invite(threadId, actorUserId, "late-sub")).verifyComplete();

		verify(invitationAcceptanceService).acceptOneBlocking(pending.getId(), invitee.getId());
		verify(roomSessionRegistry).notifyIfListening(eq(threadId),
				eq(new ParticipantChangedFrame(threadId, ParticipantChangeAction.INVITED, "late-sub",
						"Late")));
	}

	/** 초대 취소도 명단을 바꾼다. 참가한 적이 없으므로 REMOVED가 아니라 INVITE_REVOKED다. */
	@Test
	void revokeNotifiesTheRoomWithItsOwnAction() {
		UUID threadId = UUID.randomUUID();
		UUID actorUserId = UUID.randomUUID();
		ThrInv invitation = new ThrInv(threadId, "invited-sub", actorUserId);

		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, actorUserId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, actorUserId, ThrMbrRole.OWNER, actorUserId)));
		when(thrInvRepository.findByThrIdAndSubjAndStatus(threadId, "invited-sub", ThrInvStatus.PENDING))
				.thenReturn(Optional.of(invitation));
		when(keycloakAdminClient.displayName("invited-sub")).thenReturn(Mono.just(Optional.of("초대된 사람")));

		StepVerifier.create(service.revokeInvitation(threadId, actorUserId, "invited-sub")).verifyComplete();

		verify(roomSessionRegistry).notifyIfListening(eq(threadId),
				eq(new ParticipantChangedFrame(threadId, ParticipantChangeAction.INVITE_REVOKED,
						"invited-sub", "초대된 사람")));
	}

	private void givenDirectOwner(UUID threadId, UUID ownerId) {
		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(threadId, ownerId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(threadId, ownerId, ThrMbrRole.OWNER, ownerId)));
		when(thrRepository.findById(threadId)).thenReturn(Optional.of(Thr.direct(threadId, ownerId, "1:1 대화")));
	}

	private static void assertNotFound(Mono<?> operation) {
		StepVerifier.create(operation)
				.verifyErrorSatisfies(error -> assertThat(error)
						.isInstanceOf(ResponseStatusException.class)
						.extracting(e -> ((ResponseStatusException) e).getStatusCode())
						.isEqualTo(HttpStatus.NOT_FOUND));
	}

}
