package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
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
import java.sql.SQLException;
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
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Class Name : MsgPersistenceServiceTest.java
 * Description : 문맥 조회(이슈 #100)가 현재 발화 저장보다 먼저 일어나 방금 보낸 메시지가 문맥에
 *               중복으로 끼지 않는지, 최근 메시지가 시간순으로 뒤집혀 반환되는지, AI가 답하지 못하고 끝난 요청을
 *               골라내는지(이슈 #482)를 검증한다.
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
	@Mock
	private JdbcTemplate jdbc;

	private MsgPersistenceService service;

	private final UUID thrId = UUID.randomUUID();
	private final UUID userId = UUID.randomUUID();

	@BeforeEach
	void setUp() {
		service = new MsgPersistenceService(msgRepository, thrRepository, thrMbrRepository, msgFileService,
				jdbc);
	}

	@Test
	void fetchesContextBeforePersistingTheCurrentHumanMessage() {
		when(thrMbrRepository.findByThrIdAndUserIdAndStatus(thrId, userId, ThrMbrStatus.ACTIVE))
				.thenReturn(Optional.of(new ThrMbr(thrId, userId, ThrMbrRole.MEMBER, userId)));
		when(msgRepository.findByThrIdAndStatusOrderBySeqDesc(eq(thrId), eq(MsgStatus.COMPLETE), any(Pageable.class)))
				.thenReturn(List.of());
		when(msgRepository.save(any(Msg.class))).thenAnswer(invocation -> invocation.getArgument(0));

		// seq는 호출부가 블록에서 미리 꺼내 넘긴다 — 이 서비스는 더 이상 채번하지 않는다(이슈 #190).
		service.persistHumanMessageAndFetchContextBlocking(UUID.randomUUID(), 5L, thrId, userId, "hi", List.of(),
				"client-1", "{\"handoff\":{}}", 20);

		InOrder order = inOrder(msgRepository);
		order.verify(msgRepository).findByThrIdAndStatusOrderBySeqDesc(eq(thrId), eq(MsgStatus.COMPLETE),
				any(Pageable.class));
		order.verify(msgRepository).save(argThat(msg -> "client-1".equals(msg.getClientMsgId())
				&& "{\"handoff\":{}}".equals(msg.getPylJson())));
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
	void findsRequestsWhoseAnswersAllEndedUnanswered() {
		UUID failed = UUID.randomUUID();
		UUID denied = UUID.randomUUID();
		UUID cancelled = UUID.randomUUID();
		UUID answered = UUID.randomUUID();
		UUID current = UUID.randomUUID();
		UUID chat = UUID.randomUUID();
		List<UUID> humans = List.of(failed, denied, cancelled, answered, current, chat);
		when(msgRepository.findByThrIdAndRplMsgIdIn(thrId, humans)).thenReturn(List.of(reply(failed, MsgStatus.FAILED),
				reply(denied, MsgStatus.DENIED), reply(cancelled, MsgStatus.CANCELLED), reply(answered, MsgStatus.COMPLETE),
				reply(current, MsgStatus.PENDING)));

		// 답을 받은 요청, 지금 답하는 요청, 응한 답변이 없는 대화는 넣지 않는다.
		assertThat(service.unansweredRequestIdsBlocking(thrId, humans)).containsExactlyInAnyOrder(failed, denied, cancelled);
	}

	@Test
	void alsoFindsRequestsThatEndedBeforeTheAnswerStartedUnlessAskedAgainAndAnswered() {
		UUID denied = UUID.randomUUID();
		UUID askedAgainAndAnswered = UUID.randomUUID();
		UUID askedAgainAndRunning = UUID.randomUUID();
		UUID chat = UUID.randomUUID();
		List<UUID> humans = List.of(denied, askedAgainAndAnswered, askedAgainAndRunning, chat);
		when(jdbc.queryForList(startsWith("select msg_id from msg_ans_end"), eq(UUID.class), any(Object[].class)))
				.thenReturn(List.of(denied, askedAgainAndAnswered, askedAgainAndRunning));
		when(msgRepository.findByThrIdAndRplMsgIdIn(thrId, humans)).thenReturn(List.of(
				reply(askedAgainAndAnswered, MsgStatus.COMPLETE), reply(askedAgainAndRunning, MsgStatus.PENDING)));

		// 시작 전에 끝난 요청(이슈 #505)도 넣되, 다시 물어 답을 받았거나 지금 답하는 중이면 넣지 않는다.
		assertThat(service.unansweredRequestIdsBlocking(thrId, humans)).containsExactly(denied);
	}

	@Test
	void stillFiltersByAnswerRowsWhenTheEndedBeforeStartLookupFails() {
		UUID failed = UUID.randomUUID();
		UUID chat = UUID.randomUUID();
		List<UUID> humans = List.of(failed, chat);
		when(jdbc.queryForList(startsWith("select msg_id from msg_ans_end"), eq(UUID.class), any(Object[].class)))
				.thenThrow(new BadSqlGrammarException("시작 전 종료 기록", "select", new SQLException("no table")));
		when(msgRepository.findByThrIdAndRplMsgIdIn(thrId, humans)).thenReturn(List.of(reply(failed, MsgStatus.FAILED)));

		// 기록을 못 읽어도(이슈 #505) 답변 행 기준의 거르기(#482)는 그대로 한다.
		assertThat(service.unansweredRequestIdsBlocking(thrId, humans)).containsExactly(failed);
	}

	@Test
	void refusesToMarkARequestWithAStatusThatIsNotAnEnding() {
		assertThatThrownBy(() -> service.markRequestEndedBlocking(thrId, UUID.randomUUID(), MsgStatus.COMPLETE))
				.isInstanceOf(IllegalArgumentException.class);
		verifyNoInteractions(jdbc);
	}

	@Test
	void findsNoUnansweredRequestsWithoutQueryingWhenThereAreNoHumanMessages() {
		assertThat(service.unansweredRequestIdsBlocking(thrId, List.of())).isEmpty();
		verifyNoInteractions(msgRepository, jdbc);
	}

	private static MsgRepository.ReplyStatus reply(UUID request, MsgStatus status) {
		return new MsgRepository.ReplyStatus() {
			@Override
			public UUID getRplMsgId() {
				return request;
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

		Optional<Msg> saved = service.persistHumanMessageBlocking(UUID.randomUUID(), 5L, thrId, userId, "hi", List.of(),
				null, null);

		assertThat(saved).isEmpty();
	}

}
