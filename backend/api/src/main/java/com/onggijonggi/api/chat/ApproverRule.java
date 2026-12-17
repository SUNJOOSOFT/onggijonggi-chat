package com.onggijonggi.api.chat;

import com.onggijonggi.api.authz.MemberAttribute;
import com.onggijonggi.api.authz.MemberAttributes;
import com.onggijonggi.common.authz.Rank;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Class Name : ApproverRule.java
 * Description : 협업방에서 누구를 승인권자로 지정할 수 있는지의 직급 규칙(#418). 요청자보다 직급이 높은 사람만 되고,
 *               가장 높은 직급인 팀장은 위가 없어 다른 팀장에게도 요청할 수 있다. 직급이 없는 사람은 요청만 할 수 있다.
 *               권한 기능(casbin 프로필)이 꺼진 배포에는 직급 정보가 없으므로 아무도 막지 않는다.
 *               요청 검증과 화면의 후보 표시가 같은 답을 쓰도록 판정은 여기에만 둔다. 직급 조회가 블로킹이라 boundedElastic에서 부른다.
 */
@Component
public class ApproverRule {

	/** 지정할 수 없는 이유. 이름이 그대로 API 값이라 바꾸면 화면(lib/api/thread-approvals.ts)도 같이 바꾼다. */
	public enum Blocked {
		RANK_NOT_HIGHER, NO_RANK
	}

	private final MemberAttributes members;

	public ApproverRule(MemberAttributes members) {
		this.members = members;
	}

	/**
	 * targets 중 지정할 수 없는 사람과 그 이유. 지정할 수 있는 사람은 결과에 없다.
	 * 직급을 읽을 수 없으면 MemberAttributesUnavailableException이 그대로 나간다 — 모르는 채로 허용하지 않는다.
	 */
	public Map<String, Blocked> blocked(String requester, List<String> targets) {
		if (!members.isActive()) return Map.of();
		Optional<Rank> requesterRank = rankOf(requester);
		Map<String, Blocked> result = new HashMap<>();
		for (String target : targets) {
			Optional<Rank> targetRank = rankOf(target);
			if (targetRank.isEmpty()) {
				result.put(target, Blocked.NO_RANK);
			} else if (requesterRank.isPresent() && !canApprove(targetRank.get(), requesterRank.get())) {
				result.put(target, Blocked.RANK_NOT_HIGHER);
			}
		}
		return result;
	}

	private static boolean canApprove(Rank target, Rank requester) {
		return target.order() < requester.order() || (target == Rank.TL && requester == Rank.TL);
	}

	private Optional<Rank> rankOf(String subject) {
		return members.findBySubject(subject).stream().map(MemberAttribute::rank).min(Comparator.comparingInt(Rank::order));
	}
}
