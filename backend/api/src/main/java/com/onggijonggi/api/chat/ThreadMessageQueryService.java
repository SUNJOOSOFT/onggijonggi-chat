package com.onggijonggi.api.chat;

import com.onggijonggi.common.chat.domain.AthKind;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgFile;
import com.onggijonggi.common.chat.domain.MsgStatus;
import com.onggijonggi.common.chat.domain.ThrMbr;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import com.onggijonggi.common.user.AppUser;
import com.onggijonggi.common.user.AppUserRepository;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : ThreadMessageQueryService.java
 * Description : Thread 이력 조회의 공용 부분 — `CollabThreadController`의 레거시
 *               `/api/collab/threads/{id}/messages`와 `ThreadController`의 공용
 *               `/api/threads/{id}/messages`가 인가 검사만 다르게 하고 이 뒤부터는 똑같은
 *               조회·표시 이름 해석 로직을 쓴다(이슈 #219). 인가는 호출자가 이미 끝내고
 *               `participant` boolean만 건넨다 — 이 서비스는 존재·종류를 몰라도 된다.
 */
@Service
public class ThreadMessageQueryService implements SpeakerNames {

	/**
	* 표시 이름 조회를 한 번에 이만큼만 내보낸다(이슈 #200). flatMap의 기본 상한은 256이라, 캐시가
	* 비어 있을 때 메시지가 많으면 Keycloak Admin API로 한꺼번에 몰려 나간다.
	*/
	private static final int DISPLAY_NAME_LOOKUP_CONCURRENCY = 8;

	/** 이름표에 쓸 이름을 모으는 상한(이슈 #530). 그때까지 찾은 이름만 준다 — 한 사람이 늦다고 모두의 이름을 잃지 않는다. */
	private static final Duration SPEAKER_NAMES_LIMIT = Duration.ofSeconds(2);

	/** 이력을 나눠 받을 때(이슈 #480) limit를 생략하면 이만큼, 아무리 크게 불러도 이 이상은 주지 않는다. */
	static final int DEFAULT_PAGE_LIMIT = 50;
	static final int MAX_PAGE_LIMIT = 200;

	private final MsgRepository msgRepository;
	private final ThrMbrRepository thrMbrRepository;
	private final AppUserRepository appUserRepository;
	private final RankedDisplayNames rankedDisplayNames;
	private final MsgFileService msgFileService;
	private final ThreadMemoryService memories;
	private final KnowledgeSkillService skills;
	private final MeetingService meetings;
	private final ObjectMapper objectMapper;

	public ThreadMessageQueryService(MsgRepository msgRepository, ThrMbrRepository thrMbrRepository,
			AppUserRepository appUserRepository, RankedDisplayNames rankedDisplayNames,
			MsgFileService msgFileService, ThreadMemoryService memories, KnowledgeSkillService skills, MeetingService meetings,
			ObjectMapper objectMapper) {
		this.msgRepository = msgRepository;
		this.thrMbrRepository = thrMbrRepository;
		this.appUserRepository = appUserRepository;
		this.rankedDisplayNames = rankedDisplayNames;
		this.msgFileService = msgFileService;
		this.memories = memories;
		this.skills = skills;
		this.meetings = meetings;
		this.objectMapper = objectMapper;
	}

	/**
	* 참가자가 아니거나 존재하지 않는 스레드면 404 — 존재 여부를 노출하지 않는다.
	*
	* afterSeq를 주면 그 값보다 큰 seq만 돌려준다(이슈 #190). 방 진입 때는 생략해 전부 받고,
	* 재접속 때는 마지막으로 받은 seq를 넘겨 끊긴 동안의 것만 따라잡는다 — 방송은 그 순간 붙어
	* 있는 연결에만 가고 다시 틀어주지 않으므로, 그 구멍을 메우는 경로가 이것뿐이다.
	*/
	/** requesterSubject를 모르는 호출 — askable이 모두 false다. */
	public Flux<MsgItem> listMessagesForParticipant(UUID threadId, Long afterSeq, boolean participant) {
		return listMessagesForParticipant(threadId, afterSeq, null, null, participant, null);
	}

	/** afterSeq·requesterSubject를 함께 받는 호출 — 이력을 나누지 않는다(이슈 #486). */
	public Flux<MsgItem> listMessagesForParticipant(UUID threadId, Long afterSeq, boolean participant,
			String requesterSubject) {
		return listMessagesForParticipant(threadId, afterSeq, null, null, participant, requesterSubject);
	}

	/** requesterSubject를 모르는 호출 — askable이 모두 false다. */
	public Flux<MsgItem> listMessagesForParticipant(UUID threadId, Long afterSeq, Long beforeSeq, Integer limit,
			boolean participant) {
		return listMessagesForParticipant(threadId, afterSeq, beforeSeq, limit, participant, null);
	}

	/**
	* 이력을 나눠 받는 경로(이슈 #480). beforeSeq나 limit를 주면 "가장 최근 limit건"(beforeSeq가 있으면 그 seq보다 작은 것
	* 중 가장 최근 limit건)을 시간순으로 돌려준다. 둘 다 생략하면 지금처럼 전부 돌려주므로 기존 호출은 그대로 동작한다.
	*
	* afterSeq(따라잡기)와는 함께 쓰지 않는다 — 방향이 반대라 한 요청에서 뜻이 겹치지 않는다. limit는 1~{@value #MAX_PAGE_LIMIT},
	* beforeSeq는 0 이상이고 어긋나면 400이다. beforeSeq만 주면 limit는 {@value #DEFAULT_PAGE_LIMIT}이다.
	*
	* requesterSubject가 쓴 메시지 가운데 나중에 AI에게 물을 수 있는 것에만 askable을 켠다(이슈 #486) — 작성자만 물을 수 있어
	* 화면이 "내 메시지인지"를 따로 알 필요가 없게 서버가 받는 사람 몫으로 채운다. null이면 아무것도 켜지 않는다.
	*/
	public Flux<MsgItem> listMessagesForParticipant(UUID threadId, Long afterSeq, Long beforeSeq, Integer limit,
			boolean participant, String requesterSubject) {
		if (!participant) {
			return Flux.error(new ResponseStatusException(HttpStatus.NOT_FOUND));
		}
		boolean paged = beforeSeq != null || limit != null;
		if (afterSeq != null && (afterSeq < 0 || paged)) {
			return Flux.error(new ResponseStatusException(HttpStatus.BAD_REQUEST));
		}
		if ((beforeSeq != null && beforeSeq < 0)
				|| (limit != null && (limit < 1 || limit > MAX_PAGE_LIMIT))) {
			return Flux.error(new ResponseStatusException(HttpStatus.BAD_REQUEST));
		}
		return Mono.fromCallable(() -> paged
						? latestPage(threadId, beforeSeq, limit == null ? DEFAULT_PAGE_LIMIT : limit)
						: afterSeq == null
								? msgRepository.findByThrIdOrderBySeqAsc(threadId)
								: msgRepository.findByThrIdAndSeqGreaterThanOrderBySeqAsc(threadId, afterSeq))
				.subscribeOn(Schedulers.boundedElastic())
				.flatMap(messages -> withAuthorDisplayNames(messages, requesterSubject))
				.flatMapMany(Flux::fromIterable);
	}

	/** 최근부터 거슬러 limit건을 읽고 시간순으로 뒤집는다. */
	private List<Msg> latestPage(UUID threadId, Long beforeSeq, int limit) {
		PageRequest page = PageRequest.of(0, limit);
		List<Msg> newestFirst = beforeSeq == null
				? msgRepository.findByThrIdOrderBySeqDesc(threadId, page)
				: msgRepository.findByThrIdAndSeqLessThanOrderBySeqDesc(threadId, beforeSeq, page);
		List<Msg> ascending = new ArrayList<>(newestFirst);
		Collections.reverse(ascending);
		return ascending;
	}

	/** 답변마다 저장한 기억(이슈 #541), 비슷한 기억을 두고 고를 것(이슈 #617), 만든 스킬 초안(이슈 #540), 회의 기록(이슈 #619). 근거는 모든 메시지의 것이다. */
	private record Saved(Map<UUID, List<Citation>> citations, Map<UUID, List<MemoryView>> memories,
			Map<UUID, List<MemoryChoiceView>> choices, Map<UUID, SkillDraftView> drafts, Map<UUID, MsgItem.MeetingRef> meetings) {
	}

	/** 저장된 근거. 그 뒤 쓰이지 않게 된 기억에만 표시를 얹는다(이슈 #625). 한 쪽의 기억을 한 번에 묻는다. */
	private Map<UUID, List<Citation>> citations(List<Msg> messages) {
		Map<UUID, List<Citation>> saved = new HashMap<>();
		for (Msg msg : messages) saved.put(msg.getId(), Citation.fromSrcJson(objectMapper, msg.getSrcJson()));
		Set<UUID> ended = memories.ended(saved.values().stream().flatMap(List::stream).map(Citation::memoryId).filter(Objects::nonNull)
				.collect(Collectors.toSet()));
		if (!ended.isEmpty()) {
			saved.replaceAll((id, citations) -> citations.stream().map(citation -> {
				UUID memory = citation.memoryId();
				return memory != null && ended.contains(memory) ? citation.asChanged() : citation;
			}).toList());
		}
		return saved;
	}

	private Map<UUID, List<MemoryChoiceView>> choices(List<Msg> messages, String requesterSubject) {
		Map<UUID, List<MemoryChoice>> offered = new HashMap<>();
		for (Msg msg : messages) {
			List<MemoryChoice> choices = msg.getAthKind() == AthKind.AGENT ? AnswerTrace.memoryChoices(objectMapper, msg.getPylJson()) : List.of();
			if (!choices.isEmpty()) offered.put(msg.getId(), choices);
		}
		return offered.isEmpty() ? Map.of() : memories.choices(offered, requesterSubject);
	}

	/**
	* HUMAN 메시지의 thrMbrId → userId → keycloakSubj를 한 번에 모아 조회하고, subject도 중복
	* 없이 조회한다(#128의 CollabThreadController.summariesFor와 같은 이유) — 같은 사람이 여러
	* 메시지를 썼다고 Keycloak Admin API를 그만큼 부르면 안 된다. AGENT·SYSTEM은 thrMbrId가 없어
	* 표시 이름도 null이다. 첨부도 메시지마다 묻지 않고 한 번에 읽는다.
	*/
	private Mono<List<MsgItem>> withAuthorDisplayNames(List<Msg> messages, String requesterSubject) {
		return Mono.fromCallable(() -> resolveThrMbrIdToSubject(messages.stream().map(Msg::getThrMbrId).toList()))
				.zipWith(Mono.fromCallable(() -> msgFileService.byMessageBlocking(
						messages.stream().map(Msg::getId).toList())))
				.zipWith(Mono.fromCallable(() -> askableMsgIds(messages)))
				.zipWith(Mono.fromCallable(() -> askedByAnswer(messages)))
				.zipWith(Mono.fromCallable(() -> {
					List<UUID> answers = messages.stream().filter(msg -> msg.getAthKind() == AthKind.AGENT).map(Msg::getId).toList();
					return new Saved(citations(messages), memories.byAnswer(answers, requesterSubject), choices(messages, requesterSubject),
							skills.draftsByAnswer(answers), meetings.byAnswer(answers));
				}))
				.subscribeOn(Schedulers.boundedElastic())
				.flatMap(lookups -> {
					Map<UUID, String> subjectByThrMbrId = lookups.getT1().getT1().getT1().getT1();
					Map<UUID, List<MsgFile>> filesByMsgId = lookups.getT1().getT1().getT1().getT2();
					Map<UUID, MembershipNotice> noticeByMsgId = membershipNotices(messages);
					Map<UUID, ApprovalNotice> approvalByMsgId = approvalNotices(messages);
					Set<UUID> askable = lookups.getT1().getT1().getT2();
					Map<UUID, UUID> askedByAnswer = lookups.getT1().getT2();
					Saved saved = lookups.getT2();
					Set<String> subjects = new HashSet<>(subjectByThrMbrId.values());
					noticeByMsgId.values().forEach(notice -> subjects.add(notice.subject()));
					approvalByMsgId.values().forEach(notice -> {
						subjects.add(notice.requesterSubject());
						subjects.add(notice.targetSubject());
					});
					return Flux.fromIterable(subjects)
							.flatMap(subject -> rankedDisplayNames.displayName(subject)
									.map(displayName -> Map.entry(subject, displayName.orElse(subject))),
									DISPLAY_NAME_LOOKUP_CONCURRENCY)
							.collectMap(Map.Entry::getKey, Map.Entry::getValue)
							.map(displayNameBySubject -> messages.stream()
									.map(msg -> MsgItem.from(msg, subjectOf(msg, subjectByThrMbrId),
											displayNameFor(msg, subjectByThrMbrId, displayNameBySubject),
											filesByMsgId.getOrDefault(msg.getId(), List.of()).stream()
													.map(MsgFileView::from).toList(),
											saved.citations().get(msg.getId()),
											membershipView(noticeByMsgId.get(msg.getId()), displayNameBySubject),
											approvalView(approvalByMsgId.get(msg.getId()), displayNameBySubject),
											askable.contains(msg.getId())
													&& requesterSubject != null
													&& requesterSubject.equals(subjectOf(msg, subjectByThrMbrId)),
											askedByAnswer.get(msg.getId()),
											saved.memories().getOrDefault(msg.getId(), List.of()), saved.drafts().get(msg.getId()),
											saved.choices().getOrDefault(msg.getId(), List.of()), saved.meetings().get(msg.getId()), objectMapper))
									.toList());
				});
	}

	/**
	* 나중에 AI에게 물을 수 있는 사람 메시지의 id(이슈 #486) — 멘션이 없고 응한 답변이 아직 없는 것. 멘션 없이 보낸 줄만 뒤진다.
	* 단, 이 서비스는 방 종류를 모른다 — 1:1 방의 옛 행도 true가 될 수 있어, 화면은 협업방에서만 쓰고 서버는 질의 때 종류를 다시 확인한다.
	*/
	/**
	* AI 답변 → 그 답변이 응한 사람 메시지(이슈 #486). 멘션을 붙여 보낸 메시지든 나중에 물은 메시지든 같다. 응한 메시지가 저장되기
	* 전의 옛 답변은 연결이 없어 빠진다.
	*/
	private Map<UUID, UUID> askedByAnswer(List<Msg> messages) {
		Map<UUID, UUID> askedByAnswer = new HashMap<>();
		for (Msg msg : messages) {
			if (msg.getAthKind() == AthKind.AGENT && msg.getRplMsgId() != null) {
				askedByAnswer.put(msg.getId(), msg.getRplMsgId());
			}
		}
		return askedByAnswer;
	}

	private Set<UUID> askableMsgIds(List<Msg> messages) {
		List<UUID> candidates = messages.stream()
				.filter(msg -> msg.getAthKind() == AthKind.HUMAN && msg.getStatus() == MsgStatus.COMPLETE)
				.filter(msg -> !AiMentionParser.parse(msg.getContent()).mentioned())
				.map(Msg::getId).toList();
		if (candidates.isEmpty()) {
			return Set.of();
		}
		Set<UUID> askable = new HashSet<>(candidates);
		askable.removeAll(msgRepository.findAnsweredMsgIds(candidates));
		return askable;
	}

	/** SYSTEM 메시지 중 입퇴장 줄만 골라 msgId로 묶는다. */
	private Map<UUID, MembershipNotice> membershipNotices(List<Msg> messages) {
		Map<UUID, MembershipNotice> notices = new HashMap<>();
		for (Msg msg : messages) {
			if (msg.getAthKind() != AthKind.SYSTEM) {
				continue;
			}
			MembershipNotice notice = MembershipNotice.fromPylJson(objectMapper, msg.getPylJson());
			if (notice != null) {
				notices.put(msg.getId(), notice);
			}
		}
		return notices;
	}

	/** SYSTEM 메시지 중 승인 요청·처리 줄만 골라 msgId로 묶는다. */
	private Map<UUID, ApprovalNotice> approvalNotices(List<Msg> messages) {
		Map<UUID, ApprovalNotice> notices = new HashMap<>();
		for (Msg msg : messages) {
			if (msg.getAthKind() != AthKind.SYSTEM) {
				continue;
			}
			ApprovalNotice notice = ApprovalNotice.fromPylJson(objectMapper, msg.getPylJson());
			if (notice != null) {
				notices.put(msg.getId(), notice);
			}
		}
		return notices;
	}

	private static MsgItem.Approval approvalView(ApprovalNotice notice, Map<String, String> displayNameBySubject) {
		return notice == null ? null : new MsgItem.Approval(notice.event().name(), notice.approvalId(),
				notice.requesterSubject(), displayNameBySubject.getOrDefault(notice.requesterSubject(), notice.requesterSubject()),
				notice.targetSubject(), displayNameBySubject.getOrDefault(notice.targetSubject(), notice.targetSubject()),
				notice.originMsgId(), notice.reason());
	}

	private static MsgItem.Membership membershipView(MembershipNotice notice, Map<String, String> displayNameBySubject) {
		return notice == null ? null : new MsgItem.Membership(notice.event().name(), notice.subject(),
				displayNameBySubject.getOrDefault(notice.subject(), notice.subject()));
	}

	/** thrMbrId가 없는(AGENT·SYSTEM) 메시지는 subject도 없어 여기서 null로 끝난다. */
	private String displayNameFor(Msg msg, Map<UUID, String> subjectByThrMbrId, Map<String, String> displayNameBySubject) {
		String subject = subjectOf(msg, subjectByThrMbrId);
		return subject == null ? null : displayNameBySubject.get(subject);
	}

	/**
	* 작성자의 subject. AGENT·SYSTEM은 thrMbrId가 null이라 맵을 찾지 않고 null이다 — 사람 메시지가 없으면
	* resolveThrMbrIdToSubject가 불변 맵(Map.of())을 돌려주는데, 불변 맵의 get(null)은 NPE라 재접속
	* 따라잡기가 AI·시스템 메시지만 받을 때 500이 났다(이슈 #381).
	*/
	private static String subjectOf(Msg msg, Map<UUID, String> subjectByThrMbrId) {
		return msg.getThrMbrId() == null ? null : subjectByThrMbrId.get(msg.getThrMbrId());
	}

	/**
	* 이력 화면과 같은 길로 이름을 찾는다(이슈 #530). 못 찾거나 늦는 사람은 subject로 대신하지 않고 뺀다 — 모델에 넘길 값이 아니다.
	*
	* 사람마다 cache()를 두어, 기다리기를 그만둬도(상한·턴 중지) 조회 자체는 끊지 않는다. 직급을 읽다가 Casbin 규칙을 다시
	* 싣는 중이면(MemberAttributes) 끊긴 스레드 때문에 싣기가 실패하고, 그 뒤 몇 초 동안 모든 권한 판정이 거부된다.
	*/
	@Override
	public Mono<Map<UUID, String>> namesOf(Collection<UUID> authorThrMbrIds) {
		return Mono.fromCallable(() -> resolveThrMbrIdToSubject(authorThrMbrIds))
				.subscribeOn(Schedulers.boundedElastic())
				.flatMap(subjectByThrMbrId -> Flux.fromIterable(Set.copyOf(subjectByThrMbrId.values()))
						.flatMap(subject -> rankedDisplayNames.displayName(subject)
								.flatMap(Mono::justOrEmpty)
								.map(name -> Map.entry(subject, name))
								.onErrorComplete()
								.cache(), DISPLAY_NAME_LOOKUP_CONCURRENCY)
						.take(SPEAKER_NAMES_LIMIT)
						.collectMap(Map.Entry::getKey, Map.Entry::getValue)
						.map(nameBySubject -> {
							Map<UUID, String> names = new HashMap<>();
							subjectByThrMbrId.forEach((thrMbrId, subject) -> {
								if (nameBySubject.containsKey(subject)) {
									names.put(thrMbrId, nameBySubject.get(subject));
								}
							});
							return names;
						}));
	}

	/** thrMbrId → 그 참가자의 Keycloak subject. thr_mbr을 거쳐 app_user까지 두 번 조회한다. AGENT·SYSTEM의 null은 건너뛴다. */
	private Map<UUID, String> resolveThrMbrIdToSubject(Collection<UUID> authorThrMbrIds) {
		List<UUID> thrMbrIds = authorThrMbrIds.stream().filter(Objects::nonNull).distinct().toList();
		if (thrMbrIds.isEmpty()) {
			return Map.of();
		}
		List<ThrMbr> thrMbrs = thrMbrRepository.findAllById(thrMbrIds);
		Map<UUID, UUID> userIdByThrMbrId = thrMbrs.stream()
				.collect(Collectors.toMap(ThrMbr::getId, ThrMbr::getUserId));
		List<UUID> userIds = List.copyOf(Set.copyOf(userIdByThrMbrId.values()));
		Map<UUID, String> subjectByUserId = appUserRepository.findAllById(userIds).stream()
				.collect(Collectors.toMap(AppUser::getId, AppUser::getKeycloakSubj));
		Map<UUID, String> subjectByThrMbrId = new HashMap<>();
		userIdByThrMbrId.forEach((thrMbrId, userId) -> {
			String subject = subjectByUserId.get(userId);
			if (subject != null) {
				subjectByThrMbrId.put(thrMbrId, subject);
			}
		});
		return subjectByThrMbrId;
	}

}
