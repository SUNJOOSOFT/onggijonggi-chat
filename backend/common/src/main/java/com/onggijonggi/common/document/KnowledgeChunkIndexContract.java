package com.onggijonggi.common.document;

import java.util.List;

/**
 * Class Name : KnowledgeChunkIndexContract.java
 * Description : 서류철 청크 검색 인덱스(#536)의 계약. 방 문서 인덱스(ChunkIndexContract)와 다른 것만 둔다 — 나머지 필드 이름과 청크 ID
 *               규칙은 그쪽 상수를 쓴다(청크 ID의 문서 자리에는 버전 id가 들어간다). doc_id는 서류철 문서, ver_id는 그 버전이다.
 *               노드와 전문가 표시는 넣지 않는다 — 넣으면 문서를 옮기거나 표시를 바꿀 때마다 다시 처리해야 한다. 범위는 검색이 DB에서 고른다.
 */
public final class KnowledgeChunkIndexContract {

	/** 쓰기·검색은 항상 이 별칭으로 한다. */
	public static final String ALIAS = "knw_doc_chunk";
	/** 매핑 리소스(공용 모듈의 classpath). 분석기와 벡터 설정은 방 문서 매핑과 같아야 한다(KnowledgeChunkIndexContractTest). */
	public static final String MAPPING = "es-knw-doc-chunk-index.json";

	public static final String VER_ID = "ver_id";

	/** 매핑에 있어야 하는 필드 전체. */
	public static final List<String> FIELDS = List.of(ChunkIndexContract.CHUNK_ID, ChunkIndexContract.DOC_ID, VER_ID,
			ChunkIndexContract.TNN_ID, ChunkIndexContract.RUN_SEQ, ChunkIndexContract.SEQ, ChunkIndexContract.CONTENT,
			ChunkIndexContract.LOC, ChunkIndexContract.EMB, ChunkIndexContract.EMB_MDL);

	private KnowledgeChunkIndexContract() {
	}
}
