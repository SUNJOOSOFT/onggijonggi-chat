package com.onggijonggi.api.chat;

import com.onggijonggi.common.document.Grade;
import java.util.List;
import java.util.UUID;

/**
 * Class Name : KnowledgeScope.java
 * Description : 한 방에서 한 전문가가 쓸 수 있는 서류철(#537). 가까운 노드부터, 같은 노드 안에서는 최근에 바뀐 것부터다.
 *               비어 있으면 검색하지 않는다(범위를 넓히지 않는다).
 */
public record KnowledgeScope(UUID tenant, List<Target> targets) {

	/**
	 * 서류철 하나의 현재 버전. runSeq는 그 버전의 마지막 완료 회차이고 embeddingModel·dimensions는 그 회차를 임베딩한 모델이다.
	 *
	 * @param node 문서가 붙은 노드의 이름
	 * @param category AI가 붙인 카테고리. 아직 없거나 미분류면 null이다
	 * @param grade 최종 보안 등급. 검색에 쓰이는 서류철에는 늘 있다(KnowledgeGrade)
	 */
	public record Target(UUID document, UUID version, int versionSeq, String title, String node, String category, int runSeq,
			String embeddingModel, int dimensions, Grade grade) { }
}
