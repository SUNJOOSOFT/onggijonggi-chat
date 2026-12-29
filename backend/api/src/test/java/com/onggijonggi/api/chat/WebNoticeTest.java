package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import com.onggijonggi.api.web.WebSources;
import com.onggijonggi.api.web.WebSourcesFixture;
import com.onggijonggi.api.web.WebTools;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Class Name : WebNoticeTest.java
 * Description : 웹에서 찾아 달라는 부탁과 답변이 실제로 한 일로 안내를 고르는지 확인한다. 모델이 무엇이라고 말했는지는 보지 않는다.
 */
class WebNoticeTest {

	private static final String ASKED = "@FIN 웹에서 찾아서 알려줘";

	private static final ToolExecution SEARCHED = new ToolExecution(WebTools.SEARCH_NAME, "{}", 10, null, Duration.ZERO);

	private final WebSources web = new WebSources();

	@Test
	void asked_and_nothing_was_looked_up() {
		assertThat(WebNotice.of(ASKED, web, List.of())).isEqualTo(WebNotice.NOT_SEARCHED);
		assertThat(WebNotice.of(ASKED, web, List.of(new ToolExecution("searchThreadDocuments", "{}", 10, null, Duration.ZERO))))
				.as("문서만 찾았다").isEqualTo(WebNotice.NOT_SEARCHED);
	}

	/** 실패는 글로 돌아가 도구 실행 기록에는 성공으로 남는다. */
	@Test
	void asked_and_the_search_failed() {
		WebSourcesFixture.failed(web);
		assertThat(WebNotice.of(ASKED, web, List.of(SEARCHED))).isEqualTo(WebNotice.FAILED);
		assertThat(WebNotice.of(ASKED, web, List.of())).as("검색하는 사이에 멈췄다").isEqualTo(WebNotice.FAILED);
		WebSourcesFixture.read(web, "https://a.com/", "제목");
		assertThat(WebNotice.of(ASKED, web, List.of(SEARCHED))).as("다른 주소를 읽었어도 검색은 못 했다").isEqualTo(WebNotice.FAILED);
	}

	@Test
	void asked_and_the_search_was_blocked() {
		ToolExecution blocked = new ToolExecution(WebTools.SEARCH_NAME, null, 10, "WebLeakBlocked", Duration.ZERO);
		assertThat(WebNotice.of(ASKED, web, List.of(blocked))).isEqualTo(WebNotice.FAILED);
	}

	@Test
	void nothing_to_say_when_the_web_was_used() {
		WebSourcesFixture.failed(web);
		WebSourcesFixture.searched(web);
		assertThat(WebNotice.of(ASKED, web, List.of(SEARCHED))).as("다시 불러 됐다. 0건이어도 찾은 것이다").isNull();

		WebSources readOnly = new WebSources();
		WebSourcesFixture.read(readOnly, "https://a.com/", "제목");
		assertThat(WebNotice.of(ASKED, readOnly, List.of())).as("받은 주소를 읽었다").isNull();
	}

	/** 부탁하지 않은 답변에는 어떤 경우에도 붙지 않는다. */
	@Test
	void never_when_the_user_did_not_ask() {
		String message = "@FIN 부가세가 뭔지 두 줄로 설명해줘";
		assertThat(WebNotice.of(message, web, List.of())).isNull();
		WebSourcesFixture.failed(web);
		assertThat(WebNotice.of(message, web, List.of(SEARCHED))).isNull();
	}
}
