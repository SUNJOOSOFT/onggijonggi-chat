package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.api.chat.ThreadDocumentPlan.Block;
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;

/**
 * Class Name : ThreadDocumentCreateToolTest.java
 * Description : 모델이 보는 새 문서 도구의 정의(이름·입력 스키마)와, 모델이 넘긴 JSON 인자가 문서 계획으로 풀려 이 턴의 방·요청자·
 *               턴 키와 함께 ThreadDocumentCreation으로 넘어가는지 확인한다(#415).
 */
class ThreadDocumentCreateToolTest {

	private final ThreadDocumentCreation creation = mock(ThreadDocumentCreation.class);
	private final UUID room = UUID.randomUUID();
	private final CurrentActor actor = new CurrentActor(UUID.randomUUID(), "s", "s");

	private ToolCallback callback() {
		ToolCallback[] callbacks = ToolCallbacks.from(new ThreadDocumentCreateTool(creation, room, actor, "turn-1", UnaryOperator.identity(), () -> SeenGrade.NONE));
		assertThat(callbacks).hasSize(1);
		return callbacks[0];
	}

	@Test
	void theModelSeesOneToolWithTheBlockKindsInItsSchema() {
		ToolCallback callback = callback();

		assertThat(callback.getToolDefinition().name()).isEqualTo(ThreadDocumentCreateTool.NAME);
		assertThat(callback.getToolDefinition().description()).contains("reviseThreadDocument").contains("등록했습니다");
		assertThat(callback.getToolDefinition().inputSchema()).contains("title", "format", "blocks", "bullet_list", "columns", "rows");
	}

	@Test
	void theJsonArgumentsBecomeAPlanForTheTurnsRoomAndRequester() {
		when(creation.create(eq(room), eq(actor), eq("turn-1"), any(), any(), any()))
				.thenReturn(new ThreadDocumentCreation.Result(true, "등록했습니다"));

		String result = callback().call("""
				{"title":"주간 보고","format":"MD","blocks":[
				  {"type":"heading","level":1,"text":"개요"},
				  {"type":"paragraph","text":"본문"},
				  {"type":"bullet_list","items":["가","나"]},
				  {"type":"table","columns":["항목","상태"],"rows":[["API","완료"]]},
				  {"type":"page_break"}]}""");

		assertThat(result).contains("등록했습니다");
		ArgumentCaptor<ThreadDocumentPlan> plan = ArgumentCaptor.forClass(ThreadDocumentPlan.class);
		verify(creation).create(eq(room), eq(actor), eq("turn-1"), plan.capture(), any(), any());
		assertThat(plan.getValue()).isEqualTo(new ThreadDocumentPlan("주간 보고", "MD", List.of(
				new Block("heading", 1, "개요", null, null, null),
				new Block("paragraph", null, "본문", null, null, null),
				new Block("bullet_list", null, null, List.of("가", "나"), null, null),
				new Block("table", null, null, null, List.of("항목", "상태"), List.of(List.of("API", "완료"))),
				new Block("page_break", null, null, null, null, null))));
		assertThat(plan.getValue().problem()).isNull();
	}

	/** 문서에 쓰일 글은 모두 다듬어 넘긴다 — 대화 근거 번호 표시(이슈 #531)가 파일에 남지 않게 한다. 비어 있는 값은 그대로다. */
	@Test
	void everyTextOfThePlanIsCleaned() {
		when(creation.create(any(), any(), any(), any(), any(), any())).thenReturn(new ThreadDocumentCreation.Result(true, "등록했습니다"));
		ThreadDocumentCreateTool tool = new ThreadDocumentCreateTool(creation, room, actor, "turn-1",
				text -> text == null ? null : text.replace("!", ""), () -> SeenGrade.NONE);

		tool.createThreadDocument("제목!", "MD", List.of(new Block("heading", 1, "개요!", null, null, null),
				new Block("bullet_list", null, null, List.of("가!", "나"), null, null),
				new Block("table", null, null, null, List.of("항목!"), List.of(List.of("칸!")))));
		tool.createThreadDocument(null, "MD", null);

		ArgumentCaptor<ThreadDocumentPlan> plan = ArgumentCaptor.forClass(ThreadDocumentPlan.class);
		verify(creation, org.mockito.Mockito.times(2)).create(any(), any(), any(), plan.capture(), any(), any());
		assertThat(plan.getAllValues()).containsExactly(new ThreadDocumentPlan("제목", "MD", List.of(
				new Block("heading", 1, "개요", null, null, null), new Block("bullet_list", null, null, List.of("가", "나"), null, null),
				new Block("table", null, null, null, List.of("항목"), List.of(List.of("칸"))))), new ThreadDocumentPlan(null, "MD", null));
	}

	/** 번호 표시만 적힌 칸이 비면 계획 전체가 거절된다. 처음부터 비어 있던 칸은 그대로 두어 모델이 고치게 한다. */
	@Test
	void aTextThatWasOnlyMarksDoesNotBecomeBlank() {
		ThreadDocumentPlan plan = new ThreadDocumentPlan("회의록", "MD", List.of(new Block("table", null, null, null,
				List.of("결정", "근거"), List.of(List.of("A사", "[[8]]"), List.of("B사", "")))));

		ThreadDocumentPlan cleaned = plan.withTexts(text -> text == null ? null : ConversationMarks.strip(text, 0, true));

		assertThat(cleaned.blocks().get(0).rows()).containsExactly(List.of("A사", "-"), List.of("B사", ""));
	}

	@Test
	void callsOfOneTurnShareTheSameMemoryOfWhatWasMade() {
		ThreadDocumentCreateTool tool = new ThreadDocumentCreateTool(creation, room, actor, "turn-1", UnaryOperator.identity(), () -> SeenGrade.NONE);
		when(creation.create(any(), any(), any(), any(), any(), any())).thenReturn(new ThreadDocumentCreation.Result(false, "x"));
		List<Block> blocks = List.of(new Block("paragraph", null, "a", null, null, null));

		tool.createThreadDocument("가", "DOCX", blocks);
		tool.createThreadDocument("나", "DOCX", blocks);

		var sets = ArgumentCaptor.forClass(java.util.Set.class);
		verify(creation, org.mockito.Mockito.times(2)).create(any(), any(), any(), any(), sets.capture(), any());
		assertThat(sets.getAllValues().get(0)).isSameAs(sets.getAllValues().get(1));
	}
}
