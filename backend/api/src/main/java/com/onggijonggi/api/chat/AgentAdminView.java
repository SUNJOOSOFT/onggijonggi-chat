package com.onggijonggi.api.chat;

import java.time.Instant;
import java.util.List;

/**
 * Class Name : AgentAdminView.java
 * Description : 전문가 지침 관리 화면(이슈 #535)의 조회 응답.
 *
 * @param maxLength 지침 칸마다의 글자 수 상한
 * @param roleMaxLength 역할 설명의 글자 수 상한
 */
public record AgentAdminView(int maxLength, int roleMaxLength, List<Slot> slots) {

	/** 고를 수 있는 회사. */
	public record Tenant(String key, String name) {
	}

	/**
	 * 칸 하나.
	 *
	 * @param version 저장한 적이 없으면 0이고, 그때 savedBy·savedAt은 null이다
	 * @param savedBy 저장한 사람의 이름. 이름을 찾지 못했으면 null이다
	 * @param imported 설치 파일에서 들여온 글인가
	 * @param baseChanged 저장한 뒤에 제품 기본판이 바뀌었는가. 비운 칸과 공통 칸은 늘 false다
	 * @param role 바꾼 역할 설명. 없으면 null이고 화면에는 defaultRole이 보인다. 공통 칸은 둘 다 null이다
	 */
	public record Slot(String key, String content, int version, String savedBy, boolean imported, Instant savedAt, boolean baseChanged,
			String role, String defaultRole) {
	}

	/** 이력 한 줄. restoredFrom은 되돌리기로 만든 버전일 때 글을 가져온 버전이다. */
	public record Version(int version, String content, String savedBy, boolean imported, Instant savedAt, Integer restoredFrom) {
	}

	/** 저장·되돌리기로 생긴 버전. */
	public record Saved(int version) {
	}
}
