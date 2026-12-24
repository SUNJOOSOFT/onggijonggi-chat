package com.onggijonggi.common.knowledge;

/**
 * Class Name : KnowledgeTargetKind.java
 * Description : 지식 변경 기록(knw_adt.trg_kind)의 대상 종류 — 지침, 서류철, 스킬, 기억, 등급. DB CHECK와 같은 목록이다.
 *               GRADE는 전후 값의 of에 무엇의 등급인지 적는다.
 */
public enum KnowledgeTargetKind {
	INSTRUCTION,
	FOLDER,
	SKILL,
	MEMORY,
	GRADE
}
