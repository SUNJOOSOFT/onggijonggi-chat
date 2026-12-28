package com.onggijonggi.common.document;

import java.util.List;

/**
 * Class Name : MemoryIndexContract.java
 * Description : 기억 검색 인덱스(#541)의 계약. ETL이 쓰고 BFF가 찾는다. 나머지 필드 이름은 ChunkIndexContract의 상수를 쓴다.
 *               노드·전문가 표시·상태는 넣지 않는다 — 정본은 DB(knw_mem)이고, 검색은 DB가 고른 id 목록 안에서만 찾는다.
 */
public final class MemoryIndexContract {

	/** 쓰기·검색은 항상 이 별칭으로 한다. */
	public static final String ALIAS = "knw_mem";
	/** 매핑 리소스(공용 모듈의 classpath). 분석기와 벡터 설정은 방 문서 매핑과 같아야 한다(MemoryIndexContractTest). */
	public static final String MAPPING = "es-knw-mem-index.json";

	/** 색인 문서의 _id이기도 하다. */
	public static final String MEM_ID = "mem_id";
	public static final String FACT = "fact";

	/** 매핑에 있어야 하는 필드 전체. */
	public static final List<String> FIELDS = List.of(MEM_ID, ChunkIndexContract.TNN_ID, FACT, ChunkIndexContract.EMB, ChunkIndexContract.EMB_MDL);

	private MemoryIndexContract() {
	}
}
