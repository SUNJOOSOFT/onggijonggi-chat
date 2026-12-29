package com.onggijonggi.api.chat;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.onggijonggi.api.web.WebSources;
import com.onggijonggi.api.web.WebTools;
import java.util.List;

/**
 * Class Name : WebNotice.java
 * Description : 웹에서 찾아 달라고 부탁받은 답변이 실제로는 찾지 못했다는 안내. 모델이 도구를 부르지 않고도 웹에서 찾았다고 말할 때가 있어, 서버가 아는
 *               사실을 화면이 답변 아래에 알린다. 답변의 글은 고치지 않는다. 부탁하지 않은 답변에는 붙지 않는다(WebSearchRequest).
 *               GroundingNotice처럼 화면이 문구로 바꿀 값이고, 프런트 WsFrame(frontend/lib/transport/frames.ts)의 webNotice와 같아야 한다.
 */
public enum WebNotice {

	/** 검색을 불렀지만 한 번도 되지 않았다 — 검색 서버 오류이거나 사내 정보가 나갈 수 있어 막았다. */
	@JsonProperty("failed") FAILED,
	/** 검색을 부르지 않았고 웹 페이지도 읽지 않았다. */
	@JsonProperty("not_searched") NOT_SEARCHED;

	/** 부탁받은 답변이 한 일에서 알릴 것을 고른다. 알릴 것이 없으면 null이다. 검색이 됐으면 0건이어도 알리지 않는다. */
	static WebNotice of(String message, WebSources web, List<ToolExecution> executions) {
		if (web.hasSearched() || !WebSearchRequest.asks(message)) return null;
		// 막힌 호출은 도구까지 가지 않아 실행 기록에만 있고, 검색하는 사이에 멈춘 답변은 웹 모음에만 있다.
		if (web.hasTriedSearch() || executions.stream().anyMatch(execution -> WebTools.SEARCH_NAME.equals(execution.toolName()))) return FAILED;
		return web.hasRead() ? null : NOT_SEARCHED;
	}
}
