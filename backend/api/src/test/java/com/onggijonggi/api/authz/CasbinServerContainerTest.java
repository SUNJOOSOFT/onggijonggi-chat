package com.onggijonggi.api.authz;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.onggijonggi.api.chat.CollabAuthorizationRevoker;
import com.onggijonggi.common.authz.OrgUnit;
import com.onggijonggi.common.authz.OrgUnitRepository;
import com.onggijonggi.common.authz.OrgUnitStatus;
import com.onggijonggi.common.authz.Rank;
import com.onggijonggi.common.authz.RankGrant;
import com.onggijonggi.common.authz.RankGrantRepository;
import com.onggijonggi.common.authz.WorkspaceGrant;
import com.onggijonggi.common.authz.WorkspaceGrantRepository;
import com.onggijonggi.common.authz.WorkspaceRole;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.FixedHostPortGenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Class Name : CasbinServerContainerTest.java
 * Description : infra/docker-compose.yml과 같은 casbin-server 이미지에 규칙과 사람 속성(p2)을 넣고 판정·조회한다.
 *               model.conf·정책 식·JSON 요청 방식이 실제 서버에서 맞물리는지, p2가 판정에 끼어들지 않는지, 서버 재시작으로
 *               규칙과 사람 속성을 잃었을 때 다시 넣고 복구하는지 확인한다. 서버가 한참 내려갔다 다시 떠도 첫 요청이 곧장 닿는지도 본다.
 *               재시작 뒤에도 같은 주소로 닿아야 해서 호스트 포트를 고정한다. 주소의 호스트는 Testcontainers가 알려 주는 값을 쓴다 —
 *               테스트가 컨테이너 안에서 돌면(도커 안 gradle) localhost는 그 컨테이너 자신이라 서버에 닿지 않는다.
 *               데드라인은 첫 gRPC 호출의 준비 시간을 넘도록 넉넉히 준다. Docker가 없으면 건너뛴다.
 */
@Testcontainers(disabledWithoutDocker = true)
class CasbinServerContainerTest {

	private static final int HOST_PORT = freePort();

	@Container
	@SuppressWarnings("deprecation")
	static final FixedHostPortGenericContainer<?> CASBIN = new FixedHostPortGenericContainer<>("casbin/casbin-server:v1.19.0")
			.withFixedExposedPort(HOST_PORT, 50051)
			.waitingFor(Wait.forListeningPort());

	private static final UUID TENANT = UUID.randomUUID();
	private static final OrgUnit HR_UNIT = new OrgUnit(TENANT, "hr", "인사팀", OrgUnitStatus.ACTIVE);
	private static final OrgUnit FIN_UNIT = new OrgUnit(TENANT, "fin", "재무팀", OrgUnitStatus.ACTIVE);
	private static final UUID HR = HR_UNIT.getId();
	private static final UUID FIN = FIN_UNIT.getId();
	private static final UUID HR_NODE = UUID.randomUUID();
	private static final UUID FIN_NODE = UUID.randomUUID();
	private static final UUID EXEC_NODE = UUID.randomUUID();
	private static final UUID HR_LEAD_NODE = UUID.randomUUID();

	private static final String ALICE = UUID.randomUUID().toString();
	private static final String BOB = UUID.randomUUID().toString();

	private CasbinClient client;
	private CasbinRuleLoader loader;
	private MemberAttributes members;

	@BeforeEach
	void setUp() {
		CasbinProperties properties = new CasbinProperties();
		properties.setAddress(CASBIN.getHost() + ":" + HOST_PORT);
		// 기본 2초는 JVM의 첫 gRPC 호출이 Netty를 준비하는 사이에 지나갈 수 있다(느린 환경에서는 연결 전에 끝난다).
		// 이 테스트는 응답 속도가 아니라 판정·복구를 보므로 넉넉히 준다.
		properties.setDeadline(Duration.ofSeconds(10));
		client = new CasbinClient(properties);
		WorkspaceGrantRepository workspaceGrants = mock(WorkspaceGrantRepository.class);
		when(workspaceGrants.findAll()).thenReturn(List.of(
				new WorkspaceGrant(TENANT, HR, HR_NODE, WorkspaceRole.ADMIN),
				new WorkspaceGrant(TENANT, FIN, FIN_NODE, WorkspaceRole.ADMIN)));
		RankGrantRepository rankGrants = mock(RankGrantRepository.class);
		when(rankGrants.findAll()).thenReturn(List.of(new RankGrant(TENANT, EXEC_NODE, Rank.K),
				new RankGrant(TENANT, HR_LEAD_NODE, HR, Rank.K)));
		MemberAttributeSource source = () -> new MemberAttributeSource.Load(List.of(
				new MemberAttribute(ALICE, TENANT, HR, Rank.K), new MemberAttribute(BOB, TENANT, FIN, Rank.S)), List.of(), "test");
		@SuppressWarnings("unchecked")
		ObjectProvider<CollabAuthorizationRevoker> revoker = mock(ObjectProvider.class);
		when(revoker.getObject()).thenReturn(mock(CollabAuthorizationRevoker.class));
		loader = new CasbinRuleLoader(properties, client, workspaceGrants, rankGrants, source, revoker);
		OrgUnitRepository orgUnits = mock(OrgUnitRepository.class);
		when(orgUnits.findAll()).thenReturn(List.of(HR_UNIT, FIN_UNIT));
		members = new MemberAttributes(loader, client, orgUnits);
	}

	@Test
	void memberAttributesAreLoadedAndReadBack() {
		loader.ensureLoaded();

		assertThat(members.findBySubject(ALICE)).containsExactly(new MemberAttribute(ALICE, TENANT, HR, Rank.K));
		assertThat(members.findBySubject("nobody")).isEmpty();
		assertThat(members.findByOrgUnit(FIN)).containsExactly(new MemberAttribute(BOB, TENANT, FIN, Rank.S));
		assertThat(members.findAll()).hasSize(2);
		// p2가 있어도 판정은 p 규칙만 본다.
		assertThat(sees(HR, Rank.K)).containsExactly(HR_NODE, EXEC_NODE);
	}

	@Test
	void memberAttributesLostByAServerRestartAreReloadedOnRead() throws Exception {
		loader.ensureLoaded();
		assertThat(members.findBySubject(ALICE)).hasSize(1);

		DockerClientFactory.instance().client().restartContainerCmd(CASBIN.getContainerId()).exec();
		waitUntilListening();

		// 첫 조회가 "enforcer not found"를 받아 적재 상태를 비우고, 한 번 다시 넣은 뒤 다시 읽는다.
		List<MemberAttribute> afterRestart = List.of();
		for (int attempt = 0; attempt < 50 && afterRestart.isEmpty(); attempt++) {
			try {
				afterRestart = members.findBySubject(ALICE);
			} catch (MemberAttributesUnavailableException notYet) {
				Thread.sleep(200);
			}
		}
		assertThat(afterRestart).containsExactly(new MemberAttribute(ALICE, TENANT, HR, Rank.K));
	}

	@Test
	void teamAndRankRulesDecideWhoSeesWhat() {
		loader.ensureLoaded();

		// 과장 이상 → exec. 팀 규칙은 자기 팀 노드만 연다.
		assertThat(sees(HR, Rank.TL)).containsExactly(HR_NODE, EXEC_NODE);
		assertThat(sees(HR, Rank.K)).containsExactly(HR_NODE, EXEC_NODE);
		assertThat(sees(HR, Rank.D)).containsExactly(HR_NODE);
		assertThat(sees(HR, Rank.S)).containsExactly(HR_NODE);
		assertThat(sees(FIN, Rank.B)).containsExactly(FIN_NODE, EXEC_NODE);
	}

	@Test
	void aTeamScopedRankRuleNeedsBothTheTeamAndTheRank() {
		loader.ensureLoaded();

		// 인사팀의 과장 이상만. 재무팀 부장은 서열은 되지만 팀이 달라 거부된다.
		assertThat(client.enforce(attributes(HR, Rank.K), HR_LEAD_NODE.toString(), "view")).isTrue();
		assertThat(client.enforce(attributes(HR, Rank.D), HR_LEAD_NODE.toString(), "view")).isFalse();
		assertThat(client.enforce(attributes(FIN, Rank.B), HR_LEAD_NODE.toString(), "view")).isFalse();
	}

	@Test
	void aStringRankIsAnErrorAndErrorsAreDenials() {
		loader.ensureLoaded();

		assertThat(client.enforce("{\"OrgUnit\":\"" + HR + "\",\"Rank\":\"1\"}", EXEC_NODE.toString(), "view")).isFalse();
		assertThat(client.isLoaded()).as("오류가 적재 상태를 비우지 않는다").isTrue();
	}

	@Test
	void rulesLostByAServerRestartAreReloaded() throws Exception {
		loader.ensureLoaded();
		assertThat(sees(HR, Rank.S)).containsExactly(HR_NODE);

		DockerClientFactory.instance().client().restartContainerCmd(CASBIN.getContainerId()).exec();
		waitUntilListening();

		// 재시작 직후에는 연결이 아직 안 붙어 첫 요청이 UNAVAILABLE일 수 있다(CI처럼 느린 환경). 그동안에도 모두 거부여야 하고,
		// 서버에 닿는 순간 "enforcer not found"를 받아 적재 상태를 비워야 한다.
		for (int attempt = 0; attempt < 50 && client.isLoaded(); attempt++) {
			assertThat(client.enforce(attributes(HR, Rank.S), HR_NODE.toString(), "view")).as("재시작한 서버에는 규칙이 없다").isFalse();
			if (client.isLoaded()) Thread.sleep(200);
		}
		assertThat(client.isLoaded()).isFalse();

		loader.ensureLoaded();
		assertThat(sees(HR, Rank.S)).containsExactly(HR_NODE);
	}

	@Test
	void theFirstRequestAfterAServerOutageDetectsTheLostRules() throws Exception {
		// CI에서 드러난 경우: 서버가 내려가 있는 동안 요청이 실패하면 gRPC 채널이 재연결 대기(backoff)에 들어간다.
		// 서버가 다시 떠도 대기 중이면 요청이 서버에 닿기 전에 UNAVAILABLE로 끝나, 규칙을 잃었다는 것을 알지 못한다.
		loader.ensureLoaded();
		DockerClientFactory.instance().client().stopContainerCmd(CASBIN.getContainerId()).exec();
		assertThat(client.enforce(attributes(HR, Rank.S), HR_NODE.toString(), "view")).as("서버가 없으면 거부").isFalse();
		assertThat(client.isLoaded()).as("연결 실패만으로는 규칙을 잃었다고 보지 않는다").isTrue();
		DockerClientFactory.instance().client().startContainerCmd(CASBIN.getContainerId()).exec();
		waitUntilListening();

		assertThat(client.enforce(attributes(HR, Rank.S), HR_NODE.toString(), "view")).isFalse();
		assertThat(client.isLoaded()).as("다시 뜬 서버에 첫 요청이 닿아 규칙을 잃은 것을 안다").isFalse();

		loader.ensureLoaded();
		assertThat(sees(HR, Rank.S)).containsExactly(HR_NODE);
	}

	@Test
	void aLongOutageDoesNotDelayTheFirstRequestAfterTheServerComesBack() throws Exception {
		// 서버가 한참 내려가 있으면 gRPC 채널의 재연결 대기가 시도마다 늘어난다(상한 2분). 대기 중인 요청은 UNAVAILABLE이
		// 아니라 시간 초과로 끝나므로, 대기를 비우지 않으면 서버가 다시 떠도 남은 대기만큼 요청이 닿지 못하고 거부된다(#519).
		// 운영 기본 데드라인(2초)으로 본다 — 이 클래스의 넉넉한 데드라인이면 남은 대기를 기다려 버려 문제를 가린다.
		loader.ensureLoaded(); // 첫 gRPC 호출의 준비 시간은 넉넉한 데드라인 쪽에서 먼저 치른다.
		CasbinProperties production = new CasbinProperties();
		production.setAddress(CASBIN.getHost() + ":" + HOST_PORT);
		CasbinClient productionClient = new CasbinClient(production);
		boolean stopped = false;
		try {
			productionClient.load(model(), List.of(), List.of());
			DockerClientFactory.instance().client().stopContainerCmd(CASBIN.getContainerId()).exec();
			stopped = true;
			long stoppedAt = System.nanoTime();
			while (System.nanoTime() - stoppedAt < Duration.ofSeconds(30).toNanos()) {
				// 서버가 없는 동안에도 판정 요청은 들어온다. 대기를 비우지 않으면 연결 시도가 실패할 때마다 재연결 대기가 늘어난다.
				productionClient.enforce(attributes(HR, Rank.S), HR_NODE.toString(), "view");
				Thread.sleep(500);
			}
			DockerClientFactory.instance().client().startContainerCmd(CASBIN.getContainerId()).exec();
			stopped = false;
			waitUntilListening();

			// 포트가 열려도 서버가 아직 듣기 전일 수 있어(프록시가 먼저 연결을 받는다) 3초 동안 다시 묻는다.
			// 대기를 비우지 않으면 다음 연결 시도가 십수 초 뒤라 이 안에 닿지 못한다.
			long upAt = System.nanoTime();
			while (productionClient.isLoaded() && System.nanoTime() - upAt < Duration.ofSeconds(3).toNanos()) {
				productionClient.enforce(attributes(HR, Rank.S), HR_NODE.toString(), "view");
			}
			assertThat(productionClient.isLoaded()).as("다시 뜬 서버에 곧장 닿아 규칙을 잃은 것을 안다").isFalse();
		} finally {
			productionClient.shutdown();
			if (stopped) { // 도중에 끝나도 서버를 내린 채로 두지 않는다 — 뒤 테스트가 줄줄이 거절된다.
				DockerClientFactory.instance().client().startContainerCmd(CASBIN.getContainerId()).exec();
				waitUntilListening();
			}
		}
	}

	@Test
	void anUnreachableServerIsADenial() {
		CasbinProperties nowhere = new CasbinProperties();
		nowhere.setAddress("localhost:" + freePort());
		nowhere.setDeadline(Duration.ofMillis(500));
		CasbinClient unreachable = new CasbinClient(nowhere);

		assertThat(unreachable.enforce(attributes(HR, Rank.TL), HR_NODE.toString(), "view")).isFalse();
	}

	private List<UUID> sees(UUID team, Rank rank) {
		return List.of(HR_NODE, FIN_NODE, EXEC_NODE).stream()
				.filter(node -> client.enforce(attributes(team, rank), node.toString(), "view"))
				.toList();
	}

	private static String model() throws IOException {
		try (InputStream in = CasbinServerContainerTest.class.getClassLoader().getResourceAsStream(CasbinPolicy.MODEL_RESOURCE)) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private static String attributes(UUID team, Rank rank) {
		return "{\"OrgUnit\":\"" + team + "\",\"Rank\":" + rank.order() + "}";
	}

	private static void waitUntilListening() throws InterruptedException {
		for (int attempt = 0; attempt < 50; attempt++) {
			try (java.net.Socket ignored = new java.net.Socket(CASBIN.getHost(), HOST_PORT)) {
				return;
			} catch (IOException notYet) {
				Thread.sleep(200);
			}
		}
		throw new IllegalStateException("casbin-server가 재시작 뒤 열리지 않았다");
	}

	private static int freePort() {
		try (ServerSocket socket = new ServerSocket(0)) {
			return socket.getLocalPort();
		} catch (IOException error) {
			throw new IllegalStateException(error);
		}
	}
}
