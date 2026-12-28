package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.common.document.Grade;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Class Name : DraftSkillToolTest.java
 * Description : 스킬 초안 만들기 도구(#540)가 한 턴에서 지키는 것 — 하나만, 끝난 턴에는 만들지 않음, 거절된 호출은 세지 않음 — 과 모델에
 *               돌려주는 말을 확인한다.
 */
class DraftSkillToolTest {

	private final KnowledgeSkillService skills = mock(KnowledgeSkillService.class);
	private final UUID thread = UUID.randomUUID();
	private final UUID answer = UUID.randomUUID();
	private final CurrentActor actor = new CurrentActor(UUID.randomUUID(), "kc-1", "황정민");
	private final AtomicBoolean ended = new AtomicBoolean();
	private DraftSkillTool tool;

	@BeforeEach
	void setUp() {
		tool = new DraftSkillTool(skills, thread, actor, answer, Agent.FIN, () -> Grade.INTERNAL, ended::get, text -> text.replace("[[12]]", ""));
		when(skills.maxBodyChars()).thenReturn(6000);
		when(skills.draft(any())).thenAnswer(call -> new SkillDraftView(UUID.randomUUID(), "acme",
				call.<KnowledgeSkillService.DraftCommand>getArgument(0).label(), true));
	}

	@Test
	void theRequestCarriesTheAnswerTheExpertAndTheInheritedGrade() {
		assertThat(tool.draftSkill("품의 확인[[12]]", "품의를 물으면", "1. 본다")).startsWith("초안을 만들었습니다: 품의 확인").contains("승인하기 전에는", "승인 요청은 이미 전달됐습니다", "승인을 부탁하지 않습니다");

		ArgumentCaptor<KnowledgeSkillService.DraftCommand> command = ArgumentCaptor.forClass(KnowledgeSkillService.DraftCommand.class);
		verify(skills).draft(command.capture());
		assertThat(command.getValue()).satisfies(sent -> {
			assertThat(sent.thread()).isEqualTo(thread);
			assertThat(sent.actor()).isEqualTo(actor);
			assertThat(sent.answerMsg()).isEqualTo(answer);
			assertThat(sent.called()).isEqualTo(Agent.FIN);
			assertThat(sent.suggested()).isEqualTo(Grade.INTERNAL);
			assertThat(List.of(sent.label(), sent.description(), sent.body())).containsExactly("품의 확인", "품의를 물으면", "1. 본다");
		});
		assertThat(tool.made().label()).isEqualTo("품의 확인");
	}

	@Test
	void overlappingCallsMakeOneDraft() throws Exception {
		Callable<String> first = () -> tool.draftSkill("하나", "설명", "본문");
		Callable<String> second = () -> tool.draftSkill("둘", "설명", "본문");
		var threads = Executors.newFixedThreadPool(2);
		try {
			for (var result : threads.invokeAll(List.of(first, second))) assertThat(result.get()).startsWith("초안을 만들었습니다: " + tool.made().label());
		} finally {
			threads.shutdownNow();
		}
		verify(skills, times(1)).draft(any());
	}

	@Test
	void aRefusedCallCanBeCorrectedAndTriedAgain() {
		doThrow(KnowledgeSkillException.invalidBody()).doReturn(new SkillDraftView(UUID.randomUUID(), "acme", "이름", true)).when(skills).draft(any());

		assertThat(tool.draftSkill("이름", "설명", "너무 긴 글")).startsWith("초안을 만들지 못했습니다").contains("6000자");
		assertThat(tool.made()).isNull();
		assertThat(tool.draftSkill("이름", "설명", "글")).startsWith("초안을 만들었습니다");
	}

	@Test
	void nothingIsMadeAfterTheTurnEnds() {
		ended.set(true);
		assertThat(tool.draftSkill("이름", "설명", "본문")).startsWith("초안을 만들지 못했습니다").contains("답변이 이미 끝났습니다");
		verify(skills, never()).draft(any());
	}

	@Test
	void refusalsAndFailuresNeverSoundLikeSuccess() {
		doThrow(KnowledgeSkillException.tooManyDrafts()).when(skills).draft(any());
		assertThat(tool.draftSkill("이름", "설명", "본문")).startsWith("초안을 만들지 못했습니다").contains("기다리고 있습니다");
		doThrow(new IllegalStateException("비밀 본문")).when(skills).draft(any());
		assertThat(tool.draftSkill(null, null, null)).startsWith("초안을 만들지 못했습니다").doesNotContain("비밀 본문");
		assertThat(tool.made()).isNull();
	}
}
