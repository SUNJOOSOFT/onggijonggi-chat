package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.persistence.MsgRepository;
import com.onggijonggi.common.document.Grade;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : ThreadMessageQueryServiceCitationsTest.java
 * Description : 이력의 근거에 그 뒤 쓰이지 않게 된 기억을 표시할 때(이슈 #625) 한 쪽을 한 번에 묻는지, 기억 id를 읽을 수 없는 근거가 섞여도 열리는지 검증한다.
 */
class ThreadMessageQueryServiceCitationsTest {

	private static final UUID ROOM = UUID.randomUUID();

	private final ObjectMapper json = new ObjectMapper();
	private final MsgRepository messages = mock(MsgRepository.class);
	private final ThreadMemoryService memories = mock(ThreadMemoryService.class);
	private final ThreadMessageQueryService history = new ThreadMessageQueryService(messages, null, null, null, mock(MsgFileService.class), memories,
			mock(KnowledgeSkillService.class), mock(MeetingService.class), json);

	@Test
	void aPageAsksOnceForAllItsMemories() {
		UUID ended = UUID.randomUUID();
		UUID used = UUID.randomUUID();
		// 방 문서의 청크 id가 기억 id와 같아도 기억으로 읽지 않는다.
		Citation document = new Citation("doc-001", "규정.pdf", "발췌", 0.9, ended.toString(), "page=3", null);
		page(List.of(memory(ended), memory(used)), List.of(document, memory(ended)), List.of(document));
		when(memories.ended(any())).thenReturn(Set.of(ended));

		assertThat(read()).containsExactly(List.of(memory(ended).asChanged(), memory(used)), List.of(document, memory(ended).asChanged()), List.of(document));

		verify(memories, times(1)).ended(any());
		verify(memories).ended(Set.of(ended, used));
	}

	/** 기억 id가 없거나 깨진 옛 근거는 표시 없이 그대로 보인다. */
	@Test
	void aPastMemoryCitationWithoutAnIdStillOpens() {
		UUID ended = UUID.randomUUID();
		Citation withoutId = json.readValue("{\"kind\":\"MEMORY\",\"title\":\"기억\",\"snippet\":\"발췌\",\"score\":0.7}", Citation.class);
		Citation broken = json.readValue("{\"kind\":\"MEMORY\",\"title\":\"기억\",\"snippet\":\"발췌\",\"score\":0.7,\"chunkId\":\"mem-1\"}", Citation.class);
		page(List.of(withoutId, broken, memory(ended)));
		when(memories.ended(any())).thenReturn(Set.of(ended));

		assertThat(read()).containsExactly(List.of(withoutId, broken, memory(ended).asChanged()));
	}

	@SafeVarargs
	private void page(List<Citation>... answers) {
		List<Msg> page = new ArrayList<>();
		for (List<Citation> citations : answers) {
			Msg msg = Msg.pendingAgent(UUID.randomUUID(), ROOM, page.size() + 1);
			msg.complete("답", json.writeValueAsString(citations));
			page.add(msg);
		}
		when(messages.findByThrIdOrderBySeqAsc(ROOM)).thenReturn(page);
	}

	private List<List<Citation>> read() {
		return history.listMessagesForParticipant(ROOM, null, true).map(MsgItem::citations).collectList().block();
	}

	private static Citation memory(UUID id) {
		return Citation.memory(new MemoryRecall.Memory(id, "품의 기준은 500만 원이다", List.of("fin"), "재무팀", LocalDate.of(2026, 7, 2), null, 0.8, Grade.NORMAL));
	}

}
