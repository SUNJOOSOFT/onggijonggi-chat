package com.onggijonggi.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import com.onggijonggi.api.support.TestFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Class Name : AgentInstructionStartupPostgresTest.java
 * Description : 빈 DB로 처음 뜬 서버가 회사를 만든 뒤 그 회사의 지침 파일(#534)을 들여오는지 확인한다. 들여오기가 회사를 만드는
 *               bootstrap보다 먼저 돌면 회사가 없다며 거절한다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({FakeChatModelConfig.class, FakeJwtDecoderConfig.class, FakeKeycloakAdminConfig.class})
@Testcontainers(disabledWithoutDocker = true)
class AgentInstructionStartupPostgresTest {

	@Container
	static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("agent_instruction_startup").withUsername("test").withPassword("test");

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) throws IOException {
		Path instructions = TestFiles.tempYaml("agent-instructions-");
		Files.writeString(instructions, "tnn_key: ogjg\ninstructions:\n  common: 공통\n  fin: 재무\n");
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
		registry.add("spring.flyway.enabled", () -> "true");
		registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
		registry.add("app.rbac.workspace-setup-path", () -> "../../infra/config/workspace-setup.default.yml");
		registry.add("app.thread.ai.instructions-path", instructions::toString);
	}

	@Autowired
	private JdbcTemplate jdbc;

	@Test
	void theFirstStartCreatesTheTenantAndThenImportsItsInstructions() {
		assertThat(jdbc.queryForList("""
				select i.agn_key || '|' || v.ver || '|' || v.content from tnn t join agn_ins i on i.tnn_id = t.id
				  join agn_ins_ver v on v.agn_ins_id = i.id where t.tnn_key = 'ogjg' order by i.agn_key
				""", String.class)).containsExactly("common|1|공통", "fin|1|재무");
		assertThat(jdbc.queryForObject("select count(*) from knw_adt where src_kind = 'IMPORT'", Integer.class)).isEqualTo(2);
	}
}
