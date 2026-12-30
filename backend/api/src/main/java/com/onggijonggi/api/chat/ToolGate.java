package com.onggijonggi.api.chat;

/**
 * Class Name : ToolGate.java
 * Description : 도구 실행 직전에 실행할지 정하는 자리(이슈 #390의 실행 직전 자리, #435). TurnToolExecutions가 도구를
 *               부르기 전에 묻는다. 도구 실행 스레드(boundedElastic)에서 불리므로 사람의 확인을 기다리며 막혀도 된다.
 *               막을 때 돌려주는 문장은 도구 결과 자리에 그대로 들어가 모델이 읽는다 — 왜 실행하지 않았는지, 사용자에게
 *               무엇을 알려야 하는지 적는다.
 */
@FunctionalInterface
interface ToolGate {

	/** 모두 통과시킨다. */
	ToolGate PASS = (toolName, input) -> null;

	/**
	 * @return 실행하려면 null, 실행하지 않으려면 도구 결과 대신 모델에 돌려줄 문장
	 */
	String beforeCall(String toolName, String input);
}
