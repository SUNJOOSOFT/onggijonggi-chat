package com.onggijonggi.etl;

import com.onggijonggi.common.document.Chunker;
import com.onggijonggi.common.document.KnowledgeChunkIndexContract;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : KnowledgeIngestion.java
 * Description : 서류철 처리 한 벌(#536) — 큐(knw_doc_run), 전용 색인(knw_doc_chunk), 처리 스레드 하나, 지난 청크 정리. 처리 단계와 스레드는
 *               방 문서와 같은 코드(IngestionPipeline·IngestionWorkers)다. 부품을 빈으로 내놓지 않고 안에서 만든다 — 같은 타입의 빈이
 *               둘이 되면 방 문서 쪽 주입이 모호해진다. 큐와 스레드를 나눠 두어 서류철이 밀려도 방 문서 처리는 기다리지 않는다.
 */
@Component
public class KnowledgeIngestion implements SmartLifecycle {

	private static final Logger log = LoggerFactory.getLogger(KnowledgeIngestion.class);
	private static final String INDEX = "knw_doc_chunk_v1";
	/** 한 주기에 정리하는 회차 수. */
	private static final int BATCH = 100;

	private final KnowledgeRunStore runs;
	private final ChunkIndex index;
	private final IngestionWorkers workers;
	/** 대체된 회차를 지우기 전에 기다리는 시간. 방 문서와 같은 설정을 쓴다. */
	private final Duration supersededGrace;

	public KnowledgeIngestion(JdbcTemplate jdbc, PlatformTransactionManager manager, SourceReader sources, TextExtractor extractor,
			Chunker chunker, EmbeddingClient embeddings, EtlProperties properties, ObjectMapper json,
			@Value("${app.etl.superseded-grace:2m}") Duration supersededGrace) {
		EtlProperties settings = settings(properties);
		this.runs = new KnowledgeRunStore(jdbc, manager);
		this.index = new ChunkIndex(settings, json, ChunkIndex.Layout.KNOWLEDGE);
		this.workers = new IngestionWorkers(runs, new IngestionPipeline(runs, sources, extractor, chunker, embeddings, index, settings),
				embeddings, index, settings);
		this.supersededGrace = supersededGrace;
	}

	/** 방 문서와 다른 것은 색인과 동시 처리 수뿐이다. 임베딩 서버를 함께 쓰므로 하나만 돌린다. */
	private static EtlProperties settings(EtlProperties base) {
		EtlProperties.Elasticsearch es = base.elasticsearch();
		return new EtlProperties(base.worker(), new EtlProperties.Elasticsearch(es.url(), KnowledgeChunkIndexContract.ALIAS, INDEX,
				es.bulkSize(), es.tagAlias(), es.tagIndex()), base.embedding(), base.chunk(), 1, base.pollDelay(), base.lease(),
				base.retryDelays(), base.requestTimeout());
	}

	/** 더 쓰지 않는 회차의 청크를 지운다(RunSweeper.sweep과 같은 방식). 행마다 따로 처리해 하나가 계속 실패해도 뒤가 막히지 않는다. */
	@Scheduled(fixedDelayString = "${app.etl.sweep-delay:30s}")
	public void sweep() {
		if (index.migrating()) {
			log.info("서류철 색인 이전이 끝나지 않아 지난 회차 청크 정리를 미룬다");
			return;
		}
		List<RunStore.Stale> due;
		try {
			due = runs.stale(BATCH, supersededGrace);
		} catch (RuntimeException error) {
			log.warn("정리할 서류철 회차를 읽지 못했다 — 다음 주기에 다시 본다", error);
			return;
		}
		for (RunStore.Stale stale : due) {
			try {
				index.delete(stale.document(), stale.runSeq());
				runs.purged(stale);
			} catch (RuntimeException error) {
				log.warn("서류철 지난 회차 청크 정리 실패 — 다음 주기에 다시 한다: ver={} run={}", stale.document(), stale.runSeq(), error);
				try {
					runs.postpone(stale);
				} catch (RuntimeException ignored) {
					// 미루지 못해도 다음 주기에 같은 행을 다시 본다.
				}
			}
		}
	}

	@Override
	public void start() {
		workers.start();
	}

	@Override
	public void stop() {
		workers.stop();
	}

	@Override
	public boolean isRunning() {
		return workers.isRunning();
	}
}
