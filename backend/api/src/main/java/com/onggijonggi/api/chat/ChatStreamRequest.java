package com.onggijonggi.api.chat;

import com.onggijonggi.api.web.WebSources;
import java.util.List;
import java.util.UUID;

/**
 * Class Name : ChatStreamRequest.java
 * Description : LlmChatStreamService.streamChat()의 입력. ThreadMessageDispatcher가 WS로 받은
 *               발화와 DB에서 조회한 문맥을 조립해 이 모양으로 넘긴다(이슈 #164로 REST 경로는
 *               제거됨 — 지금은 이 조립 하나뿐이라 마지막 role은 항상 user다).
 * @param sessionId 대상 Thread id
 * @param modelId 게이트웨이 model_list의 model_name(별칭). 화면에서 고른 값이 그대로 오고,
 *                유효성은 게이트웨이가 판정한다(LlmChatStreamService 참조)
 * @param messages 전체 대화 이력(ChatMessage 참조)
 * @param timeZone 턴을 부른 발화자의 브라우저 시간대(IANA 이름). null이거나 틀리면 현재 시각 도구가
 *                 서버 기본값을 쓴다(CurrentTimeTool 참조)
 * @param documentTool 이 턴의 방 문서 검색 도구. 검색할 고정 문서가 없는 방이면 null이고 도구를 붙이지 않는다
 * @param toolExecutions 이 턴의 도구 실행 공통 지점(이슈 #390). null이면 LlmChatStreamService가 리스너 없는 것을 만든다
 * @param webSources 이 턴의 웹 출처 모음(이슈 #401). 웹 도구가 성공한 검색·읽기를 여기 남긴다. null이면 모으지 않는다
 * @param createTool 이 턴의 새 문서 만들기 도구(이슈 #415). 고정 문서가 없는 방에도 붙는다. null이면 도구를 붙이지 않는다
 * @param conversationTool 이 턴의 대화 구간 읽기 도구(이슈 #531). 협업방에만 붙는다. null이면 도구를 붙이지 않는다
 * @param skillTool 이 턴의 스킬 불러오기 도구(이슈 #539). 협업방에만 붙는다. null이면 도구를 붙이지 않는다
 * @param knowledgeTool 이 턴의 서류철 검색 도구(이슈 #537). 협업방에 쓸 수 있는 서류철이 있을 때만 붙는다. null이면 도구를 붙이지 않는다
 * @param memoryTool 이 턴의 기억 저장 도구(이슈 #541). 협업방의 첫 전문가에게만 붙는다. null이면 도구를 붙이지 않는다
 * @param draftTool 이 턴의 스킬 초안 만들기 도구(이슈 #540). 기억 저장 도구와 같은 턴에 붙는다. null이면 도구를 붙이지 않는다
 */
public record ChatStreamRequest(UUID sessionId, String modelId, List<ChatMessage> messages, String timeZone,
		ThreadDocumentTool documentTool, TurnToolExecutions toolExecutions, WebSources webSources,
		ThreadDocumentCreateTool createTool, ThreadConversationTool conversationTool, LoadSkillTool skillTool,
		KnowledgeTool knowledgeTool, SaveMemoryTool memoryTool, DraftSkillTool draftTool) {

	/** 스킬 초안 만들기 도구는 붙이지 않는다. */
	public ChatStreamRequest(UUID sessionId, String modelId, List<ChatMessage> messages, String timeZone,
			ThreadDocumentTool documentTool, TurnToolExecutions toolExecutions, WebSources webSources,
			ThreadDocumentCreateTool createTool, ThreadConversationTool conversationTool, LoadSkillTool skillTool,
			KnowledgeTool knowledgeTool, SaveMemoryTool memoryTool) {
		this(sessionId, modelId, messages, timeZone, documentTool, toolExecutions, webSources, createTool, conversationTool, skillTool,
				knowledgeTool, memoryTool, null);
	}

	/** 서류철 검색 도구와 기억 저장 도구는 붙이지 않는다. */
	public ChatStreamRequest(UUID sessionId, String modelId, List<ChatMessage> messages, String timeZone,
			ThreadDocumentTool documentTool, TurnToolExecutions toolExecutions, WebSources webSources,
			ThreadDocumentCreateTool createTool, ThreadConversationTool conversationTool, LoadSkillTool skillTool) {
		this(sessionId, modelId, messages, timeZone, documentTool, toolExecutions, webSources, createTool, conversationTool, skillTool,
				null, null);
	}

	/** 스킬 불러오기 도구는 붙이지 않는다. */
	public ChatStreamRequest(UUID sessionId, String modelId, List<ChatMessage> messages, String timeZone,
			ThreadDocumentTool documentTool, TurnToolExecutions toolExecutions, WebSources webSources,
			ThreadDocumentCreateTool createTool, ThreadConversationTool conversationTool) {
		this(sessionId, modelId, messages, timeZone, documentTool, toolExecutions, webSources, createTool, conversationTool, null);
	}

	/** 대화 구간 읽기 도구는 붙이지 않는다. */
	public ChatStreamRequest(UUID sessionId, String modelId, List<ChatMessage> messages, String timeZone,
			ThreadDocumentTool documentTool, TurnToolExecutions toolExecutions, WebSources webSources,
			ThreadDocumentCreateTool createTool) {
		this(sessionId, modelId, messages, timeZone, documentTool, toolExecutions, webSources, createTool, null);
	}

	/** 새 문서 만들기 도구는 붙이지 않는다. */
	public ChatStreamRequest(UUID sessionId, String modelId, List<ChatMessage> messages, String timeZone,
			ThreadDocumentTool documentTool, TurnToolExecutions toolExecutions, WebSources webSources) {
		this(sessionId, modelId, messages, timeZone, documentTool, toolExecutions, webSources, null);
	}

	/** 방 문서 검색 도구 없이 만든다. */
	public ChatStreamRequest(UUID sessionId, String modelId, List<ChatMessage> messages, String timeZone) {
		this(sessionId, modelId, messages, timeZone, null, null, null);
	}

	/** 도구 실행 공통 지점은 LlmChatStreamService가 만들게 둔다. */
	public ChatStreamRequest(UUID sessionId, String modelId, List<ChatMessage> messages, String timeZone,
			ThreadDocumentTool documentTool) {
		this(sessionId, modelId, messages, timeZone, documentTool, null, null);
	}

	/** 웹 출처는 모으지 않는다. */
	public ChatStreamRequest(UUID sessionId, String modelId, List<ChatMessage> messages, String timeZone,
			ThreadDocumentTool documentTool, TurnToolExecutions toolExecutions) {
		this(sessionId, modelId, messages, timeZone, documentTool, toolExecutions, null);
	}
}
