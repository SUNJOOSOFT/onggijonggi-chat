package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.onggijonggi.common.document.TagPrompt;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Class Name : AgentDefinitionsTest.java
 * Description : 전문가 기본판 문서를 읽는 규칙(이슈 #533) — 제품 문서가 옮기기 전 프롬프트와 같은지, 빠지거나 깨진
 *               문서가 서버 시작을 막는지, 버전이 본문만 따라가는지 본다.
 */
class AgentDefinitionsTest {

	/** 문서로 옮기기 전 Agent.java에 있던 프롬프트의 SHA-256. */
	private static final Map<Agent, String> BEFORE_MOVE = Map.of(
			Agent.SOL, "f17366f41546991a1c1739bfb87bfb1a45fdfb66653f892b70e15466c7ac1ab2",
			Agent.FIN, "b8fa90975fe250e474cdc727772cd2f364ad66ecbf851bea23634bca30cdf888",
			Agent.LAW, "c2e5feef902fa4b5edf2d1f849bdb2c81d9c7a24dff8e53b6bcb388ac5e6acd9");

	@TempDir
	Path folder;

	@BeforeEach
	void writeValidDocuments() throws IOException {
		for (Agent agent : Agent.values()) {
			write(agent.key() + ".md", document(agent.key(), "본문 " + agent.key()));
		}
	}

	/** 옮기면서 글자가 바뀌지 않았는지 본다. 기본판 문구를 처음으로 일부러 고칠 때 이 테스트를 지운다. */
	@ParameterizedTest
	@EnumSource(Agent.class)
	void productPromptIsUnchangedByTheMove(Agent agent) throws Exception {
		String prompt = new AgentDefinitions().get(agent).systemPrompt();

		assertThat(HexFormat.of().formatHex(
				MessageDigest.getInstance("SHA-256").digest(prompt.getBytes(StandardCharsets.UTF_8))))
				.isEqualTo(BEFORE_MOVE.get(agent));
	}

	/** 답변 아래 넘겨주기 버튼의 대상과 순서(이슈 #547). */
	@Test
	void productDocumentsNameWhoTakesOverTheAnswer() {
		AgentDefinitions definitions = new AgentDefinitions();

		assertThat(definitions.get(Agent.SOL).handoff()).containsExactly(Agent.FIN, Agent.LAW);
		assertThat(definitions.get(Agent.FIN).handoff()).containsExactly(Agent.LAW, Agent.SOL);
		assertThat(definitions.get(Agent.LAW).handoff()).containsExactly(Agent.FIN, Agent.SOL);
	}

	/** 대화 요약에서 먼저 볼 분야(이슈 #532). 기본 분야 목록에 있는 이름이어야 한다. */
	@Test
	void productDocumentsNameTheFieldsToReadFirst() {
		AgentDefinitions definitions = new AgentDefinitions();

		assertThat(definitions.get(Agent.SOL).categories()).isEmpty();
		assertThat(definitions.get(Agent.FIN).categories()).containsExactly("재무·회계");
		assertThat(definitions.get(Agent.LAW).categories()).containsExactly("법무·규정", "인사·총무");
		assertThat(TagPrompt.DEFAULT_CATEGORIES).contains("재무·회계", "법무·규정", "인사·총무");
	}

	/** 페르소나가 웹 규칙을 말하면 방 문서 검색 결과별 지시(이슈 #368)와 부딪힌다. */
	@ParameterizedTest
	@EnumSource(Agent.class)
	void productPromptDoesNotMentionWebRules(Agent agent) {
		assertThat(new AgentDefinitions().get(agent).systemPrompt()).doesNotContain("문서만").doesNotContain("웹");
	}

	@Test
	void readsHeaderAndBody() {
		AgentDefinition fin = load().get(Agent.FIN);

		assertThat(fin.agent()).isEqualTo(Agent.FIN);
		assertThat(fin.label()).isEqualTo("이름");
		assertThat(fin.color()).isEqualTo("blue");
		assertThat(fin.description()).isEqualTo("설명");
		assertThat(fin.handoff()).as("적지 않으면 넘겨줄 곳이 없다").isEmpty();
		assertThat(fin.systemPrompt()).isEqualTo("본문 fin");
	}

	@Test
	void bodyMayContainHorizontalRules() throws IOException {
		write("fin.md", document("fin", "앞\n\n---\n\n뒤"));

		assertThat(load().get(Agent.FIN).systemPrompt()).isEqualTo("앞\n\n---\n\n뒤");
	}

	@Test
	void versionFollowsOnlyTheBody() throws IOException {
		String before = load().get(Agent.FIN).version();

		write("fin.md", document("fin", "본문 fin").replace("blue", "red"));
		assertThat(load().get(Agent.FIN).version()).isEqualTo(before);

		write("fin.md", document("fin", "본문 fin").replace("\n", "\r\n"));
		assertThat(load().get(Agent.FIN).version()).isEqualTo(before);

		write("fin.md", document("fin", "고친 본문"));
		assertThat(load().get(Agent.FIN).version()).isNotEqualTo(before);
	}

	@Test
	void readmeIsNotAnAgentDocument() throws IOException {
		write("README.md", "# 형식 설명서");

		assertThat(load().get(Agent.SOL)).isNotNull();
	}

	@ParameterizedTest
	@EnumSource(Agent.class)
	void rejectsAMissingDocument(Agent agent) throws IOException {
		Files.delete(folder.resolve(agent.key() + ".md"));

		assertThatThrownBy(this::load).isInstanceOf(IllegalStateException.class).hasMessageContaining(agent.key() + ".md");
	}

	@ParameterizedTest
	@ValueSource(strings = {
			"머리말이 없는 본문",
			"---\nkey: fin\n본문까지 머리말이 닫히지 않는다",
			"---\nkey: fin\nlabel: [\n---\n본문",
			"---\nkey: fin\nlabel: 이름\nlabel: 또 이름\ncolor: blue\ndescription: 설명\n---\n본문",
			"---\nkey: fin\ncolor: blue\ndescription: 설명\n---\n본문",
			"---\nkey: fin\nlabel: ''\ncolor: blue\ndescription: 설명\n---\n본문",
			"---\nkey: hr\nlabel: 이름\ncolor: blue\ndescription: 설명\n---\n본문",
			"---\nkey: sol\nlabel: 이름\ncolor: blue\ndescription: 설명\n---\n본문",
			"---\nkey: fin\nlabel: 이름\ncolor: blue\ndescription: 설명\n---\n  \n" })
	void rejectsABrokenDocument(String text) throws IOException {
		write("fin.md", text);

		assertThatThrownBy(this::load).isInstanceOf(IllegalStateException.class).hasMessageContaining("fin.md");
	}

	/** 목록이 아니거나, 모르는 전문가·자기 자신·같은 전문가가 두 번 있으면 막는다(이슈 #547). */
	@ParameterizedTest
	@ValueSource(strings = { "law", "", "[hr]", "[fin]", "[law, law]", "[~]" })
	void rejectsABrokenHandoffList(String handoff) throws IOException {
		write("fin.md", document("fin", "본문").replace("label:", "handoff: " + handoff + "\nlabel:"));

		assertThatThrownBy(this::load).isInstanceOf(IllegalStateException.class).hasMessageContaining("fin.md");
	}

	/** 글자 목록이 아니면 막는다(이슈 #532). */
	@ParameterizedTest
	@ValueSource(strings = { "재무", "", "[1]", "['']", "[~]" })
	void rejectsABrokenCategoryList(String categories) throws IOException {
		write("fin.md", document("fin", "본문").replace("label:", "categories: " + categories + "\nlabel:"));

		assertThatThrownBy(this::load).isInstanceOf(IllegalStateException.class).hasMessageContaining("fin.md");
	}

	/** 예약한 이름도 그 기능이 들어오기 전에는 막는다 — 적어 두고 동작한다고 믿는 일을 막는다. */
	@ParameterizedTest
	@ValueSource(strings = { "skills", "knowledge", "labell" })
	void rejectsUnknownHeaderNames(String name) throws IOException {
		write("fin.md", document("fin", "본문").replace("label:", name + ": x\nlabel:"));

		assertThatThrownBy(this::load).isInstanceOf(IllegalStateException.class).hasMessageContaining(name);
	}

	@Test
	void rejectsADocumentForAnUnknownAgent() throws IOException {
		write("hr.md", document("hr", "본문"));

		assertThatThrownBy(this::load).isInstanceOf(IllegalStateException.class).hasMessageContaining("hr.md");
	}

	@Test
	void aBrokenDocumentStopsTheApplicationFromStarting() throws IOException {
		ApplicationContextRunner runner = new ApplicationContextRunner().withBean(AgentDefinitions.class, this::load);
		runner.run(context -> assertThat(context).hasNotFailed());

		write("fin.md", "깨진 문서");
		runner.run(context -> assertThat(context).hasFailed());
	}

	private AgentDefinitions load() {
		return new AgentDefinitions(folder.toUri() + "*.md");
	}

	private void write(String name, String text) throws IOException {
		Files.writeString(folder.resolve(name), text);
	}

	private static String document(String key, String body) {
		return "---\nkey: " + key + "\nlabel: 이름\ncolor: blue\ndescription: 설명\n---\n\n" + body + "\n";
	}

}
