package com.onggijonggi.etl;

import java.time.Duration;

/**
 * Class Name : RunQueue.java
 * Description : 처리 회차를 집고 끝내는 일. 방 문서(RunStore)와 서류철(KnowledgeRunStore, #536)이 각자의 표로 구현하고, 처리
 *               단계(IngestionPipeline)와 처리 스레드(IngestionWorkers)는 어느 쪽인지 모른다.
 */
interface RunQueue {

	/** 기한이 된 회차 하나를 선점한다. 없으면 null. */
	RunStore.Job claim(Duration lease, int maxAttempts);

	/** 선점 시한을 늘린다. false면 그사이 삭제·취소됐거나 다른 워커가 다시 집었다. */
	boolean extend(RunStore.Job job, Duration lease);

	/** 적재한 회차를 확정한다. false면 확정하지 않았다 — 적재한 청크는 정리 작업이 지운다. */
	boolean complete(RunStore.Job job, int chunks, String model, int dimensions, String chunking);

	/** 최종 실패. */
	void fail(RunStore.Job job, String code);

	/** 일시 오류. 다음 시도로 미룬다. */
	void retryLater(RunStore.Job job, String code, Duration delay);

	/** 종료 중이라 끝내지 못한 회차를 놓아준다. 이번 시도는 세지 않는다. */
	void release(RunStore.Job job);

	/** 처리 도중 문서가 삭제됐다. */
	void cancel(RunStore.Job job);
}
