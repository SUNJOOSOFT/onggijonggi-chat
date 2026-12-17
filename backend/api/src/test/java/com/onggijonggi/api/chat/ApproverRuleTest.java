package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.onggijonggi.api.authz.MemberAttributesUnavailableException;
import com.onggijonggi.api.chat.ApproverRule.Blocked;
import com.onggijonggi.common.authz.Rank;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Class Name : ApproverRuleTest.java
 * Description : 승인권자 직급 규칙(#418)의 모든 직급 조합과 직급이 없는 사람, 권한 기능이 꺼진 배포, 직급 조회 장애를 검증한다.
 */
class ApproverRuleTest {

	private final FakeMemberAttributesConfig.FakeMemberAttributes members = new FakeMemberAttributesConfig.FakeMemberAttributes();
	private final ApproverRule rule = new ApproverRule(members);

	@Test
	void onlyAHigherRankCanApproveExceptBetweenTeamLeaders() {
		for (Rank requester : Rank.values()) {
			for (Rank target : Rank.values()) {
				assign("requester", requester);
				assign("target", target);
				boolean allowed = target.order() < requester.order() || (requester == Rank.TL && target == Rank.TL);
				assertThat(rule.blocked("requester", List.of("target")).get("target"))
						.as("%s → %s", requester, target)
						.isEqualTo(allowed ? null : Blocked.RANK_NOT_HIGHER);
			}
		}
	}

	@Test
	void eachTargetGetsItsOwnReasonAndAllowedOnesAreLeftOut() {
		assign("k", Rank.K);
		assign("tl", Rank.TL);
		assign("d", Rank.D);

		assertThat(rule.blocked("k", List.of("tl", "d", "none")))
				.containsOnlyKeys("d", "none")
				.containsEntry("d", Blocked.RANK_NOT_HIGHER)
				.containsEntry("none", Blocked.NO_RANK);
	}

	@Test
	void someoneWithoutARankCanRequestButNotApprove() {
		assign("s", Rank.S);

		assertThat(rule.blocked("none", List.of("s"))).isEmpty();
		assertThat(rule.blocked("none", List.of("other"))).containsEntry("other", Blocked.NO_RANK);
	}

	@Test
	void nobodyIsBlockedWhenPermissionsAreOff() {
		assign("tl", Rank.TL);
		assign("s", Rank.S);
		members.active(false);

		assertThat(rule.blocked("tl", List.of("s", "none"))).isEmpty();
	}

	@Test
	void anUnreadableRankIsAnErrorRatherThanAPass() {
		members.unavailable(true);

		assertThatThrownBy(() -> rule.blocked("k", List.of("tl"))).isInstanceOf(MemberAttributesUnavailableException.class);
	}

	private void assign(String subject, Rank rank) {
		members.assign(subject, UUID.randomUUID(), UUID.randomUUID(), rank);
	}
}
