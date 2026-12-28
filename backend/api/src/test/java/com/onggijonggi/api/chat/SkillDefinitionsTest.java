package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Class Name : SkillDefinitionsTest.java
 * Description : 내장 스킬 문서를 읽는 규칙(이슈 #539) — 제품 스킬이 읽히는지, 깨진 스킬과 금지한 폴더가 서버 시작을 막는지, 전문가마다
 *               쓸 수 있는 스킬이 다른지 본다.
 */
class SkillDefinitionsTest {

	private static final int LIMIT = 6000;

	@TempDir
	Path folder;

	/** 설정 파일의 상한으로 실제 스킬이 읽히지 않으면 배포본이 뜨지 않는다. */
	@Test
	void productSkillsAreReadWithTheConfiguredLimit() {
		new ApplicationContextRunner().withBean(SkillDefinitions.class)
				.withInitializer(new ConfigDataApplicationContextInitializer())
				.run(context -> assertThat(context.getBean(SkillDefinitions.class).usableBy(null))
						.filteredOn(skill -> skill.name().equals(SkillDefinitions.MEETING_MINUTES)).singleElement()
						.satisfies(skill -> {
							assertThat(skill.label()).isEqualTo("회의록 작성");
							assertThat(skill.common()).isTrue();
							assertThat(skill.description()).contains("회의록 써줘", "지금까지 내용 정리해줘", "오늘 회의 내용 정리");
						}));
	}

	/** 고정 지시문(#531)과 스킬이 함께 있는 동안 두 글이 어긋나지 않게 한다. 첫 줄은 언제 쓰는지라 스킬에서는 설명이 맡는다. */
	@Test
	void theMinutesSkillSaysWhatTheFixedGuideSays() {
		String guide = ThreadConversationTool.MINUTES_GUIDE;

		assertThat(new SkillDefinitions(LIMIT).usableBy(null)).filteredOn(skill -> skill.name().equals(SkillDefinitions.MEETING_MINUTES))
				.singleElement().extracting(skill -> skill.body().get()).isEqualTo(guide.substring(guide.indexOf('\n') + 1));
	}

	@Test
	void readsHeaderAndBody() throws IOException {
		write("budget-check", """
				---
				name: budget-check
				description: >
				  예산을 볼 때
				  쓰는 절차.
				license: MIT
				compatibility: 아무 곳
				allowed-tools: Bash Read
				metadata:
				  label: 예산 검토
				  experts: fin, law
				  author: 누군가
				---

				1. 표를 본다.
				---
				2. 적는다.
				""");

		SkillDefinition skill = load().usableBy(Agent.FIN).get(0);

		assertThat(skill.name()).isEqualTo("budget-check");
		assertThat(skill.label()).isEqualTo("예산 검토");
		assertThat(skill.description()).as("목록에 한 줄로 들어간다").isEqualTo("예산을 볼 때 쓰는 절차.");
		assertThat(skill.body().get()).isEqualTo("1. 표를 본다.\n---\n2. 적는다.");
		assertThat(skill.version()).isEqualTo(AgentDefinitions.sha256(skill.body().get()));
	}

	@Test
	void theVersionFollowsOnlyTheBody() throws IOException {
		write("a", skill("a", "common", "본문"));
		String before = load().usableBy(null).get(0).version();

		write("a", skill("a", "common", "본문").replace("설명", "고친 설명").replace("\n", "\r\n"));
		assertThat(load().usableBy(null).get(0).version()).isEqualTo(before);

		write("a", skill("a", "common", "고친 본문"));
		assertThat(load().usableBy(null).get(0).version()).isNotEqualTo(before);
	}

	/** 전문가는 자기 것과 공통, `@AI`는 공통만 쓴다. 이름순이다. */
	@Test
	void eachExpertGetsItsOwnAndTheCommonSkills() throws IOException {
		write("z-common", skill("z-common", "common", "본문"));
		write("m-fin", skill("m-fin", "fin", "본문"));
		write("a-both", skill("a-both", "law,fin", "본문"));
		SkillDefinitions skills = load();

		assertThat(skills.usableBy(null)).extracting(SkillDefinition::name).containsExactly("z-common");
		assertThat(skills.usableBy(Agent.SOL)).extracting(SkillDefinition::name).containsExactly("z-common");
		assertThat(skills.usableBy(Agent.FIN)).extracting(SkillDefinition::name).containsExactly("a-both", "m-fin", "z-common");
		assertThat(skills.usableBy(Agent.LAW)).extracting(SkillDefinition::name).containsExactly("a-both", "z-common");
	}

	@Test
	void havingNoSkillIsNotAnError() throws IOException {
		Files.writeString(folder.resolve("README.md"), "# 형식 설명서");

		assertThat(load().usableBy(Agent.FIN)).isEmpty();
		assertThat(new SkillDefinitions("classpath:no-such-skills/", LIMIT).usableBy(null)).isEmpty();
	}

	static Stream<Arguments> brokenDocuments() {
		String valid = skill("a", "common", "본문");
		return Stream.of(
				Arguments.of("머리말 없음", "본문만"),
				Arguments.of("닫히지 않은 머리말", "---\nname: a\n본문"),
				Arguments.of("해석할 수 없는 머리말", valid.replace("설명", "[")),
				Arguments.of("이름 없음", valid.replace("name: a\n", "")),
				Arguments.of("폴더와 다른 이름", valid.replace("name: a", "name: b")),
				Arguments.of("설명 없음", valid.replace("description: 설명\n", "")),
				Arguments.of("빈 설명", valid.replace("설명", "' '")),
				Arguments.of("너무 긴 설명", valid.replace("설명", "가".repeat(1025))),
				Arguments.of("metadata 없음", "---\nname: a\ndescription: 설명\n---\n본문"),
				Arguments.of("묶음이 아닌 metadata", "---\nname: a\ndescription: 설명\nmetadata: 글자\n---\n본문"),
				Arguments.of("label 없음", valid.replace("  label: 이름\n", "")),
				Arguments.of("experts 없음", valid.replace("  experts: common\n", "")),
				Arguments.of("모르는 전문가", valid.replace("experts: common", "experts: common, hr")),
				Arguments.of("두 번 적은 전문가", valid.replace("experts: common", "experts: fin, fin")),
				Arguments.of("빈 전문가", valid.replace("experts: common", "experts: fin,")),
				Arguments.of("목록으로 적은 전문가", valid.replace("experts: common", "experts: [fin]")),
				Arguments.of("모르는 맨 위 이름", valid.replace("metadata:", "skills: x\nmetadata:")),
				Arguments.of("빈 본문", skill("a", "common", "  ")),
				Arguments.of("너무 긴 본문", skill("a", "common", "가".repeat(LIMIT + 1))));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("brokenDocuments")
	void rejectsABrokenDocument(String reason, String text) throws IOException {
		write("a", text);

		assertThatThrownBy(this::load).isInstanceOf(IllegalStateException.class).hasMessageContaining("skills/a/SKILL.md");
	}

	@Test
	void acceptsTheLongestAllowedTexts() throws IOException {
		String name = "a".repeat(64);
		write(name, skill(name, "common", "가".repeat(LIMIT)).replace("설명", "가".repeat(1024)));

		assertThat(load().usableBy(null)).hasSize(1);
	}

	@ParameterizedTest
	@ValueSource(strings = { "Minutes", "-a", "a-", "a--b", "a_b", "회의록", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" })
	void rejectsANameOutsideTheStandard(String name) throws IOException {
		write(name, skill(name, "common", "본문"));

		assertThatThrownBy(this::load).isInstanceOf(IllegalStateException.class).hasMessageContaining("name은");
	}

	@ParameterizedTest
	@ValueSource(strings = { "scripts", "references", "assets" })
	void rejectsForbiddenFolders(String forbidden) throws IOException {
		write("a", skill("a", "common", "본문"));
		Files.createDirectories(folder.resolve("a").resolve(forbidden).resolve("deep"));
		Files.writeString(folder.resolve("a").resolve(forbidden).resolve("deep/run.txt"), "x");

		assertThatThrownBy(this::load).isInstanceOf(IllegalStateException.class).hasMessageContaining(forbidden + "/");
	}

	/** 파일 이름을 잘못 적은 스킬이 조용히 빠지지 않는다. */
	@Test
	void rejectsAFolderWithoutItsDocument() throws IOException {
		Files.createDirectories(folder.resolve("a"));
		Files.writeString(folder.resolve("a/skill.txt"), skill("a", "common", "본문"));

		assertThatThrownBy(this::load).isInstanceOf(IllegalStateException.class).hasMessageContaining("skills/a");
	}

	/** 묶음 폴더에 넣은 스킬도 조용히 빠지지 않는다. */
	@ParameterizedTest
	@ValueSource(strings = { "finance/a", "finance/budget/a" })
	void rejectsASkillPutTooDeep(String path) throws IOException {
		Files.createDirectories(folder.resolve(path));
		Files.writeString(folder.resolve(path + "/SKILL.md"), skill("a", "common", "본문"));

		assertThatThrownBy(this::load).isInstanceOf(IllegalStateException.class).hasMessageContaining("한 단계로만");
	}

	/**
	 * 배포본은 jar다. 스킬마다의 폴더 항목이 있는 jar와 없는 jar에서 모두 같은 규칙이 걸려야 한다. 맨 위 skills/ 항목은 어느 쪽에나 있다 — 없으면
	 * 클래스패스에서 폴더를 찾을 수 없고, bootJar는 폴더 항목을 늘 넣는다.
	 */
	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void theSameRulesApplyInsideAJar(boolean folderEntries) throws IOException {
		// 캐시된 jar는 열린 채 남아 Windows에서 임시 폴더를 지우지 못한다.
		boolean caches = URLConnection.getDefaultUseCaches("jar");
		URLConnection.setDefaultUseCaches("jar", false);
		try {
			checkRulesInsideAJar(folderEntries);
		} finally {
			URLConnection.setDefaultUseCaches("jar", caches);
		}
	}

	private void checkRulesInsideAJar(boolean folderEntries) throws IOException {
		String good = skill("a", "common", "본문");
		assertThat(new SkillDefinitions(jar("good" + folderEntries, folderEntries, "skills/README.md", "설명서", "skills/a/SKILL.md", good),
				LIMIT).usableBy(null)).extracting(SkillDefinition::name).containsExactly("a");

		String scripts = jar("scripts" + folderEntries, folderEntries, "skills/a/SKILL.md", good, "skills/a/scripts/run.sh", "x");
		assertThatThrownBy(() -> new SkillDefinitions(scripts, LIMIT)).isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("scripts/");

		String deep = jar("deep" + folderEntries, folderEntries, "skills/finance/a/SKILL.md", good);
		assertThatThrownBy(() -> new SkillDefinitions(deep, LIMIT)).isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("한 단계로만");

		String misnamed = jar("misnamed" + folderEntries, folderEntries, "skills/a/skill.md", good);
		assertThatThrownBy(() -> new SkillDefinitions(misnamed, LIMIT)).isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("skills/a");
	}

	/** 상한 설정이 실제로 먹고, 깨진 스킬이 있으면 서버가 뜨지 않는다. */
	@Test
	void aBrokenSkillStopsTheApplicationFromStarting() throws IOException {
		new ApplicationContextRunner().withBean(SkillDefinitions.class).withPropertyValues("app.thread.ai.skill.max-body-chars=10")
				.run(context -> assertThat(context).hasFailed());

		write("a", skill("a", "common", "본문"));
		ApplicationContextRunner runner = new ApplicationContextRunner().withBean(SkillDefinitions.class, this::load);
		runner.run(context -> assertThat(context).hasNotFailed());
		write("a", "깨진 문서");
		runner.run(context -> assertThat(context).hasFailed());
	}

	private SkillDefinitions load() {
		return new SkillDefinitions(folder.toUri().toString(), LIMIT);
	}

	private void write(String name, String text) throws IOException {
		Files.createDirectories(folder.resolve(name));
		Files.writeString(folder.resolve(name).resolve("SKILL.md"), text);
	}

	static String skill(String name, String experts, String body) {
		return "---\nname: " + name + "\ndescription: 설명\nmetadata:\n  label: 이름\n  experts: " + experts + "\n---\n\n" + body + "\n";
	}

	/** @return 그 jar 안의 skills 폴더 */
	private String jar(String name, boolean folderEntries, String... entries) throws IOException {
		Path jar = folder.resolve(name + ".jar");
		try (OutputStream file = Files.newOutputStream(jar); JarOutputStream out = new JarOutputStream(file)) {
			out.putNextEntry(new ZipEntry("skills/"));
			if (folderEntries) {
				for (String path : new String[] { "skills/a/", "skills/a/scripts/" }) {
					if (Stream.of(entries).anyMatch(entry -> entry.startsWith(path))) out.putNextEntry(new ZipEntry(path));
				}
			}
			for (int i = 0; i < entries.length; i += 2) {
				out.putNextEntry(new ZipEntry(entries[i]));
				out.write(entries[i + 1].getBytes(StandardCharsets.UTF_8));
			}
		}
		return "jar:" + jar.toUri() + "!/skills/";
	}
}
