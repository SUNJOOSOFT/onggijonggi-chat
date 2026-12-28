package com.onggijonggi.api.chat;

import java.util.UUID;

/**
 * Class Name : SkillDraftView.java
 * Description : 답변이 만든 스킬 초안(#540). 답변 아래 확인 문구를 화면이 이 값으로 그린다 — 모델이 쓴 글에 맡기지 않는다.
 *               WS chat.answer의 끝 프레임과 이력(MsgItem)이 같은 모양을 쓴다.
 *
 * @param tenantKey 초안이 붙은 회사. 관리 화면으로 가는 링크가 그 회사를 연다
 * @param label 만들 때의 이름. 승인하면서 고친 이름은 방에 보이지 않는다
 * @param waiting 아직 승인을 기다리는가. 승인했거나 반려했으면 false다
 */
public record SkillDraftView(UUID id, String tenantKey, String label, boolean waiting) {
}
