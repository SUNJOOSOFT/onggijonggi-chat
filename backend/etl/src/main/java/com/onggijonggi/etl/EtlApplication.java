package com.onggijonggi.etl;

import com.onggijonggi.common.document.Chunker;
import com.onggijonggi.common.knowledge.KnowledgeAuditWriter;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Class Name : EtlApplication.java
 * Description : 방 문서 인제스천 ETL 워커(#340) 진입점. 웹 서버 없이 PostgreSQL의 처리 회차를 가져가 처리한다.
 *               EnableScheduling은 지난 회차 청크 정리(RunSweeper)에 필요하다. 처리 자체는 IngestionWorkers가 돈다.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class EtlApplication {

	/** 청킹 규칙은 공용 모듈(common)에 있다 — 검색 평가 세트도 같은 규칙으로 나눈다(#344). */
	@Bean
	Chunker chunker(EtlProperties properties) {
		return new Chunker(properties.chunk().settings());
	}

	/** 서류철의 AI 판정으로 최종 등급이 올라가면 공통 지식 변경 기록에 남긴다(#545). 공용 모듈은 컴포넌트 스캔 범위 밖이다. */
	@Bean
	KnowledgeAuditWriter knowledgeAuditWriter(JdbcTemplate jdbc, PlatformTransactionManager manager) {
		return new KnowledgeAuditWriter(jdbc, manager);
	}

	/** main: 스프링 부트 애플리케이션을 구동한다. */
	public static void main(String[] args) {
		SpringApplication.run(EtlApplication.class, args);
	}
}
