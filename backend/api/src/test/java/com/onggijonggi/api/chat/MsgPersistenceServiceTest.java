package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgStatus;
import com.onggijonggi.common.chat.domain.ThrMbr;
import com.onggijonggi.common.chat.domain.ThrMbrRole;
import com.onggijonggi.common.chat.domain.ThrMbrStatus;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import com.onggijonggi.common.chat.persistence.ThrMbrRepository;
import com.onggijonggi.common.chat.persistence.ThrRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;

/**
 * Class Name : MsgPersistenceServiceTest.java
 * Description : 문맥 조회(이슈 #100)가 현재 발화 저장보다 먼저 일어나 방금 보낸 메시지가 문맥에
 *               중복으로 끼지 않는지, 최근 메시지가 시간순으로 뒤집혀 반환되는지, AI가 답하지 못하고 끝난 요청이
 *               문맥에서 빠지는지(이슈 #482)를 검증한다.
 */
@ExtendWith(MockitoExtension.class)
class MsgPersistenceServiceTest {

	@Mock
	private MsgRepository msgRepository;
	@Mock
	private ThrRepository thrRepository;
	@Mock
	private ThrMbrRepository thrMbrRepository;
	@Mock
	private MsgFileService msgFileService;

	private MsgPersistenceService service;

	private final UUID thrId = UUID.randomUUID();
	private final UUID userId = UUID.randomUUID();

	@BeforeEach
	void setUp() {
		service = new MsgPersistenceService(msgRepository, thrRepository, thrMbrRepository, msgFileService);
	}

	@Test
	void fetchesContextBeforePersistingTheCurrentHumanMessage() {
		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(thrId, userId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(thrId, userId, ThrMbrRole.MEMBER, userId)));
		when(msgRepository.findByThrIdAndStatusOrderBySeqDesc(eq(thrId), eq(MsgStatus.COMPLETE), any(Pageable.class)))
				.thenReturn(List.of());
		when(msgRepository.save(any(Msg.class))).thenAnswer(invocation -> invocation.getArgument(0));

		// seq는 호출부가 블록에서 미리 꺼내 넘긴다 — 이 서비스는 더 이상 채번하지 않는다(이슈 #190).
		service.persistHumanMessageAndFetchContextBlocking(UUID.randomUUID(), 5L, thrId, userId, "hi", List.of(), 20);

		InOrder order = inOrder(msgRepository);
		order.verify(msgRepository).findByThrIdAndStatusOrderBySeqDesc(eq(thrId), eq(MsgStatus.COMPLETE),
				any(Pageable.class));
		order.verify(msgRepository).save(any(Msg.class));
	}

	@Test
	void reversesRecentMessagesIntoChronologicalOrder() {
		Msg newest = Msg.human(UUID.randomUUID(), thrId, 2, UUID.randomUUID(), "newest");
		Msg oldest = Msg.human(UUID.randomUUID(), thrId, 0, UUID.randomUUID(), "oldest");
		when(msgRepository.findByThrIdAndStatusOrderBySeqDesc(eq(thrId), eq(MsgStatus.COMPLETE), any(Pageable.class)))
				.thenReturn(List.of(newest, oldest));

		List<Msg> context = service.recentCompleteContextBlocking(thrId, 20);

		assertThat(context).extracting(Msg::getContent).containsExactly("oldest", "newest");
	}

	@Test
	void leavesOutRequestsWhoseAnswersAllEndedUnanswered() {
		UUID member = UUID.randomUUID();
		Msg failed = Msg.human(UUID.randomUUID(), thrId, 1, member, "어제 파일 확인해줘");
		Msg denied = Msg.human(UUID.randomUUID(), thrId, 3, member, "대기열이 넘친 요청");
		Msg cancelled = Msg.human(UUID.randomUUID(), thrId, 4, member, "중단한 요청");
		Msg retried = Msg.human(UUID.randomUUID(), thrId, 5, member, "실패 뒤 다시 물어 답을 받은 요청");
		Msg answered = Msg.human(UUID.randomUUID(), thrId, 7, member, "답을 받은 요청");
		Msg answer = Msg.completedAgent(UUID.randomUUID(), thrId, 8, "답");
		Msg chat = Msg.human(UUID.randomUUID(), thrId, 9, member, "AI에게 묻지 않은 대화");
		Msg current = Msg.human(UUID.randomUUID(), thrId, 10, member, "테스트 메시지");
		when(msgRepository.findByThrIdAndStatusOrderBySeqDesc(eq(thrId), eq(MsgStatus.COMPLETE), any(Pageable.class)))
				.thenReturn(List.of(current, chat, answer, answered, retried, cancelled, denied, failed));
		when(msgRepository.findByRplMsgIdIn(any())).thenReturn(List.of(
				reply(failed, MsgStatus.FAILED), reply(denied, MsgStatus.DENIED), reply(cancelled, MsgStatus.CANCELLED),
				reply(retried, MsgStatus.FAILED), reply(retried, MsgStatus.COMPLETE), reply(answered, MsgStatus.COMPLETE),
				reply(current, MsgStatus.PENDING)));

		List<Msg> context = service.recentCompleteContextBlocking(thrId, 20);

		// 답 없이 끝난 요청만 빠지고, 다시 물어 답을 받은 요청·묻지 않은 대화·지금 답하는 요청은 남는다.
		assertThat(context).containsExactly(retried, answered, answer, chat, current);
	}

	private static MsgRepository.ReplyStatus reply(Msg request, MsgStatus status) {
		return new MsgRepository.ReplyStatus() {
			@Override
			public UUID getRplMsgId() {
				return request.getId();
			}

			@Override
			public MsgStatus getStatus() {
				return status;
			}
		};
	}

	@Test
	void returnsEmptyContextWithoutQueryingWhenLimitIsZero() {
		List<Msg> context = service.recentCompleteContextBlocking(thrId, 0);

		assertThat(context).isEmpty();
		verifyNoInteractions(msgRepository);
	}

	@Test
	void skipsPersistingWhenCallerIsNotAnActiveParticipant() {
		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(thrId, userId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.empty());

		Optional<Msg> saved = service.persistHumanMessageBlocking(UUID.randomUUID(), 5L, thrId, userId, "hi", List.of());

		assertThat(saved).isEmpty();
	}

}
