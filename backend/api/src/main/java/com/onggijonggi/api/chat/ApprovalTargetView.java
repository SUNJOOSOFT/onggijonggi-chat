package com.onggijonggi.api.chat;

/**
 * Class Name : ApprovalTargetView.java
 * Description : 승인 요청 모달의 후보 한 사람에 대한 API 응답(#418). 이름은 싣지 않는다 — 화면이 참여자 명단에서 subject로 찾는다.
 * @param blocked 승인권자로 지정할 수 없는 이유. 지정할 수 있으면 null이다
 */
public record ApprovalTargetView(String subject, ApproverRule.Blocked blocked) {
}
