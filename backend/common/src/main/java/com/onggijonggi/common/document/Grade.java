package com.onggijonggi.common.document;

/**
 * Class Name : Grade.java
 * Description : 문서의 보안 등급 — 일반, 대외비, 기밀. 낮은 것부터 적고 순서로 비교한다. 화면 이름은 배포 설정이다.
 *               "판정 전"은 등급이 아니라서 여기에 두지 않는다(DocumentGrade.PENDING).
 */
public enum Grade {
	NORMAL,
	INTERNAL,
	SECRET;

	public static Grade max(Grade a, Grade b) {
		return a.compareTo(b) >= 0 ? a : b;
	}
}
