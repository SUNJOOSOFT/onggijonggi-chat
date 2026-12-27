package com.onggijonggi.api.chat;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Class Name : AiMentionParser.java
 * Description : 협업 채팅의 서버 측 {@code @AI}·{@code @SOL}·{@code @FIN}·{@code @LAW} 멘션 계약을
 *               해석한다(이슈 #357). 전문가는 한 메시지에 여럿 부를 수 있고 쓴 순서가 답하는 차례다(이슈 #548).
 */
final class AiMentionParser {

	private static final Pattern MENTION = Pattern.compile(
			"(?iu)(?<![\\p{L}\\p{N}_])@(ai|sol|fin|law)(?![A-Za-z0-9_])");

	private AiMentionParser() {
	}

	/** 같은 멘션을 여러 번 써도 처음 나온 자리의 한 번으로 친다. 인원 상한은 호출부가 본다. */
	static MentionResult parse(String content) {
		Matcher matcher = MENTION.matcher(content);
		Set<Kind> kinds = new LinkedHashSet<>();
		while (matcher.find()) {
			kinds.add(Kind.valueOf(matcher.group(1).toUpperCase()));
		}
		if (kinds.isEmpty()) {
			return new MentionResult(false, content, List.of(), false);
		}
		List<Agent> agents = kinds.stream().map(kind -> kind.agent).filter(Objects::nonNull).toList();
		return new MentionResult(true, matcher.replaceAll("").trim(), agents, kinds.contains(Kind.AI) && !agents.isEmpty());
	}

	private enum Kind {
		AI(null), SOL(Agent.SOL), FIN(Agent.FIN), LAW(Agent.LAW);

		private final Agent agent;

		Kind(Agent agent) {
			this.agent = agent;
		}
	}

	/** agents는 부른 전문가를 쓴 순서대로 담는다. {@code @AI}는 역할 구분이 없어 담지 않으므로, 그것만 불렀으면 비어 있다.
	 * mixedWithAi는 {@code @AI}와 전문가를 함께 불렀는지다(호출부가 거절한다). prompt는 멘션을 모두 뗀 글이다. */
	record MentionResult(boolean mentioned, String prompt, List<Agent> agents, boolean mixedWithAi) {
	}

}
