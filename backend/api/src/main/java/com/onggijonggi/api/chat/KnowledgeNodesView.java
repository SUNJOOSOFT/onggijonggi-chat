package com.onggijonggi.api.chat;

import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.document.KnowledgeGrade;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Class Name : KnowledgeNodesView.java
 * Description : 전문가 지식 관리 화면(#538)의 노드 트리 응답. 서류철과 스킬(#540)을 붙일 수 있는 노드(켜진 노드, ROOT 제외)만 있다.
 *
 * @param maxFileBytes 서류철 파일의 크기 상한. 화면이 보내기 전에 확인한다
 * @param gradeNames 화면에 보이는 보안 등급 이름(배포 설정)
 * @param attention 회사 전체에서 관리자가 확인할 서류철(#545). 문서마다 한 번만 있다
 */
public record KnowledgeNodesView(long maxFileBytes, Map<Grade, String> gradeNames, List<Node> nodes, List<Attention> attention) {

	/**
	 * 노드 하나.
	 *
	 * @param parentId 상위 노드. 맨 위에 보일 노드면 null이다
	 * @param common 모든 협업방에서 쓰이는 노드인가
	 * @param documentCount 이 노드에 바로 붙은 서류철 수(하위 노드의 것은 세지 않는다)
	 * @param skillCount 이 노드에 바로 붙은 스킬 수. 사용하지 않는 것도 세고, 승인을 기다리는 초안은 세지 않는다
	 */
	public record Node(UUID id, UUID parentId, String name, boolean common, int documentCount, int skillCount) { }

	/** 확인할 서류철 하나. 스킬은 따로 준다(KnowledgeSkillsView.Review). */
	public record Attention(UUID documentId, UUID nodeId, String title, Kind kind) { }

	/** 확인할 이유. 서류철과 스킬(#540)이 함께 쓴다. */
	public enum Kind {
		/** 등급을 고르지 않았다. 서류철과 COMMON의 스킬은 답변에 쓰이지 않는다. */
		NOT_PICKED,
		/** COMMON에 있는데 기밀이라 검색에서 빠졌다. */
		SECRET_IN_COMMON,
		/** AI가 관리자의 등급보다 높게 판정해 등급이 올라갔다. */
		RAISED;

		/** 확인할 것이 없으면 null이다. */
		static Kind of(KnowledgeGrade grade) {
			if (grade.blocked() == KnowledgeGrade.Block.NOT_PICKED) return NOT_PICKED;
			if (grade.blocked() == KnowledgeGrade.Block.SECRET_IN_COMMON) return SECRET_IN_COMMON;
			return grade.raised() ? RAISED : null;
		}
	}
}
