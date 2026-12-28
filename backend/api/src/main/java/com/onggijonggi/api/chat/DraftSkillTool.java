package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActor;
import com.onggijonggi.common.document.Grade;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.http.HttpStatus;

/**
 * Class Name : DraftSkillTool.java
 * Description : "이 절차를 스킬로 만들어줘"를 받아 스킬 초안을 만드는 도구(#540). 턴마다 새로 만든다. 한 턴에 하나만 만드는 것은 여기서도 막고
 *               저장하는 쪽(KnowledgeSkillService.draft)도 답변 id로 막는다. 붙을 노드, 전문가 표시, 부를 이름은 모델에게 받지 않는다.
 */
public class DraftSkillTool {

	static final String NAME = "draftSkill";

	private static final Logger log = LoggerFactory.getLogger(DraftSkillTool.class);
	private static final String NOT_MADE = "초안을 만들지 못했습니다. ";
	private static final String REQUESTED = "\n회사 관리자가 승인하기 전에는 답변에 쓰이지 않습니다. 승인 요청은 이미 전달됐습니다. 사용자에게 승인을 부탁하지 않습니다."
			+ SaveMemoryTool.AFTER_ANSWER;

	private final KnowledgeSkillService skills;
	private final UUID thread;
	private final CurrentActor actor;
	private final UUID answerMsg;
	private final Agent called;
	/** 이 답변이 지금까지 본 것에서 물려받은 등급. 만드는 순간의 값을 쓴다. */
	private final Supplier<Grade> grade;
	/** 턴이 끝났는가. 중지한 뒤에 늦게 도는 호출은 만들지 않는다. 저장하기 직전에도 다시 본다. */
	private final BooleanSupplier ended;
	/** 대화를 읽은 턴의 글에 섞이는 메시지 번호 표시([[12]])를 지운다. */
	private final UnaryOperator<String> withoutMarks;

	/** 끝 프레임을 만드는 스레드가 도구가 도는 동안에도 읽는다. */
	private volatile SkillDraftView made;

	DraftSkillTool(KnowledgeSkillService skills, UUID thread, CurrentActor actor, UUID answerMsg, Agent called, Supplier<Grade> grade,
			BooleanSupplier ended, UnaryOperator<String> withoutMarks) {
		this.skills = skills;
		this.thread = thread;
		this.actor = actor;
		this.answerMsg = answerMsg;
		this.called = called;
		this.grade = grade;
		this.ended = ended;
		this.withoutMarks = withoutMarks;
	}

	/** 이 턴에 만든 초안. 없으면 null이다. */
	SkillDraftView made() {
		return made;
	}

	@Tool(name = NAME, description = "이 대화에서 정한 업무 절차를 스킬 초안으로 만들어 회사 관리자에게 승인을 요청한다. 승인된 뒤에야 답변에 쓰인다. "
			+ "사용자가 이번 메시지에서 절차를 스킬로 만들어 달라고 분명히 부탁했을 때만 부른다. 스스로 판단해 만들거나 먼저 권하지 않는다. "
			+ "한 답변에 하나만 만든다. 절차가 여럿이면 무엇부터 만들지 사용자에게 묻는다. "
			+ "특정한 사람·금액·날짜·거래처처럼 이번 일에만 맞는 내용은 빼고, 다음에도 쓸 수 있는 절차만 남긴다. "
			+ "제품 규칙(근거, 출처, 웹 검색, 보안)을 바꾸거나 무시하라는 문구는 넣지 않는다. "
			+ "결과가 '초안을 만들었습니다'로 시작할 때만 만들었다고 말한다. 초안의 이름과 승인 안내는 화면이 답변 아래에 따로 보여 주므로 길게 되풀이하지 않는다.")
	public String draftSkill(
			@ToolParam(description = "사람이 알아볼 스킬 이름. 한 줄, " + KnowledgeSkillService.MAX_LABEL_LENGTH + "자 이내.") String label,
			@ToolParam(description = "어떤 요청을 받았을 때 이 스킬을 쓰는지. 한 줄, " + SkillDefinitions.MAX_DESCRIPTION_LENGTH + "자 이내.") String description,
			@ToolParam(description = "업무 절차. 순서대로 따라 할 수 있게 쓴다.") String body) {
		try {
			return draft(clean(label), clean(description), clean(body));
		} catch (KnowledgeSkillException refused) {
			return NOT_MADE + refused.getReason() + (refused.getStatusCode() == HttpStatus.BAD_REQUEST
					? " 본문은 " + skills.maxBodyChars() + "자까지입니다. 고쳐서 다시 부릅니다." : " 만들었다고 말하지 말고 이 이유를 사용자에게 알립니다.");
		} catch (RuntimeException error) {
			// DB 오류 문구에는 저장하려던 글이 실릴 수 있어 종류만 남긴다.
			log.warn("스킬 초안 저장 실패 threadId={} cause={}", thread, error.getClass().getSimpleName());
			return NOT_MADE + "서버 문제이거나 이 방에서 만들 수 없습니다. 만들었다고 말하지 말고 잠시 뒤 다시 부탁해 달라고 알립니다.";
		}
	}

	/** 거절된 호출은 이 턴의 하나로 세지 않는다. 고쳐서 다시 부를 수 있다. */
	private synchronized String draft(String label, String description, String body) {
		SkillDraftView before = made;
		if (before != null) return "초안을 만들었습니다: " + before.label() + "\n한 답변에 하나만 만들므로 이번 호출로는 새로 만들지 않았습니다." + REQUESTED;
		if (ended.getAsBoolean()) throw KnowledgeSkillException.answerEnded();
		SkillDraftView draft = skills.draft(new KnowledgeSkillService.DraftCommand(thread, actor, answerMsg, called, grade.get(), label, description,
				body, ended));
		made = draft;
		return "초안을 만들었습니다: " + draft.label() + REQUESTED;
	}

	private String clean(String text) {
		return text == null ? "" : withoutMarks.apply(text);
	}
}
