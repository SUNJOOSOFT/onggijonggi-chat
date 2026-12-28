package com.onggijonggi.api.chat;

import com.onggijonggi.api.auth.CurrentActorProvider;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * Class Name : AgentRoleController.java
 * Description : 협업방의 칩·대화 상대 목록이 읽는 전문가 역할 설명(이슈 #535). 로그인한 사람 누구나 부르고, 자기 회사가 바꾼 것만 나온다.
 *               관리자만 보는 지침 글은 싣지 않는다.
 */
@RestController
public class AgentRoleController {

	private final CurrentActorProvider actors;
	private final AgentAdminService agents;

	public AgentRoleController(CurrentActorProvider actors, AgentAdminService agents) {
		this.actors = actors;
		this.agents = agents;
	}

	public record AgentRole(String key, String role) { }

	@GetMapping("/api/chat/agents")
	public Mono<List<AgentRole>> roles() {
		return actors.currentActor().flatMap(actor -> agents.rolesFor(actor.userId()))
				.map(roles -> roles.entrySet().stream().map(role -> new AgentRole(role.getKey(), role.getValue())).toList());
	}
}
