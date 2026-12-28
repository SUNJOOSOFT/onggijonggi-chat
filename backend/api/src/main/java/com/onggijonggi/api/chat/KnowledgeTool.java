package com.onggijonggi.api.chat;

import java.util.function.UnaryOperator;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * Class Name : KnowledgeTool.java
 * Description : 협업방 AI 턴에 붙이는 서류철 검색 도구(#537). 쓸 수 있는 서류철이 있는 턴에만 새로 만든다. 방 문서 도구와 나눈 것은
 *               범위·색인·인용이 다르고, 개정본은 방 문서만 만들기 때문이다. 검색과 결과 처리는 ThreadMessageDispatcher가 search로 넘긴다.
 */
public class KnowledgeTool {

	static final String NAME = "searchKnowledgeDocuments";

	private final UnaryOperator<String> search;

	KnowledgeTool(UnaryOperator<String> search) {
		this.search = search;
	}

	@Tool(name = NAME, description = "회사 서류철(회사가 등록한 규정, 기준표 등)에서 질문과 관련된 부분을 검색해 근거로 돌려준다. "
			+ "서류철의 내용이 있어야 답할 수 있는 질문에만 쓴다. 이 방에 고정된 문서는 찾지 않는다. "
			+ "서류철은 읽기만 하는 자료다. 개정본을 만드는 대상이 아니다.")
	public String searchKnowledgeDocuments(
			@ToolParam(description = "대화를 보지 않아도 뜻이 통하는 검색 문장 한 개. \"그거\" 같은 말은 가리키는 대상으로 바꿔 쓴다.") String query) {
		return search.apply(query);
	}
}
