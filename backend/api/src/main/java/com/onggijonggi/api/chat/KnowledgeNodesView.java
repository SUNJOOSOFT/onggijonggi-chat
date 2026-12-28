package com.onggijonggi.api.chat;

import java.util.List;
import java.util.UUID;

/**
 * Class Name : KnowledgeNodesView.java
 * Description : 전문가 지식 관리 화면(#538)의 노드 트리 응답. 서류철과 스킬(#540)을 붙일 수 있는 노드(켜진 노드, ROOT 제외)만 있다.
 *
 * @param maxFileBytes 서류철 파일의 크기 상한. 화면이 보내기 전에 확인한다
 */
public record KnowledgeNodesView(long maxFileBytes, List<Node> nodes) {

	/**
	 * 노드 하나.
	 *
	 * @param parentId 상위 노드. 맨 위에 보일 노드면 null이다
	 * @param common 모든 협업방에서 쓰이는 노드인가
	 * @param documentCount 이 노드에 바로 붙은 서류철 수(하위 노드의 것은 세지 않는다)
	 * @param skillCount 이 노드에 바로 붙은 스킬 수. 사용하지 않는 것과 초안도 센다
	 */
	public record Node(UUID id, UUID parentId, String name, boolean common, int documentCount, int skillCount) { }
}
