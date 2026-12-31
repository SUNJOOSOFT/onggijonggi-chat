package com.onggijonggi.api.chat;

import com.onggijonggi.common.chat.domain.AthKind;
import com.onggijonggi.common.chat.domain.Msg;
import com.onggijonggi.common.chat.domain.MsgStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.ObjectMapper;

/**
 * Class Name : MsgItem.java
 * Description : GET /api/collab/threads/{threadId}/messages 응답 항목.
 * @param id 메시지 id
 * @param seq 스레드 내 순서(정본, created_at 아님)
 * @param athKind HUMAN/AGENT/SYSTEM
 * @param status PENDING/COMPLETE/DENIED/FAILED/CANCELLED
 * @param content 메시지 본문(PENDING이면 빈 문자열)
 * @param authorSubject HUMAN 메시지 작성자의 Keycloak subject. WS 프레임의 from과 같은 값이라,
 *        이력과 실시간이 같은 사람을 같은 값으로 가리킨다(이슈 #190). AGENT·SYSTEM은 null이다.
 * @param authorDisplayName HUMAN 메시지 작성자의 표시 이름. DB에 스냅샷을 남기지 않고 요청마다
 *        Keycloak을 다시 조회하므로, 이름이 바뀌면 과거 메시지도 최신 이름을 따라간다(이슈 #147).
 *        AGENT·SYSTEM은 작성자가 없어 null이다.
 * @param createdAt 메시지 생성 시각
 * @param completedAt 완료 시각(PENDING이면 null)
 * @param attachments HUMAN 메시지에 실린 첨부. 없으면 빈 배열이다. WS chat.message의 같은 필드와 짝이다
 * @param citations 방 문서 검색으로 찾은 근거(이슈 #347). 근거 없이 답했거나 HUMAN·SYSTEM 메시지면
 *        빈 배열이다 — 실시간 스트리밍 DONE 프레임과 같은 값을 이력 조회에서도 복원한다. 기억의 changed만
 *        이력을 읽을 때의 값이고 프레임에는 없다(이슈 #625)
 * @param agent `@SOL`·`@FIN`·`@LAW`로 멘션해 역할별 페르소나로 답했을 때만 채워진다(이슈 #357).
 *        `@AI`로 답했거나 HUMAN·SYSTEM 메시지면 null이다 — WS chat.answer의 같은 필드와 짝이다
 * @param membership SYSTEM 메시지가 입퇴장 줄이면 그 내용. 그 밖의 메시지는 null이다. 표시 이름은 authorDisplayName처럼
 *        요청마다 다시 조회한다 — WS participant.changed의 msgId·seq와 짝이다
 * @param approval SYSTEM 메시지가 승인 요청·처리 줄이면 그 내용. 그 밖의 메시지는 null이다 — WS approval.changed의
 *        msgId·seq와 짝이다
 * @param askable 협업방에서 내가 AI 멘션 없이 올린 사람 메시지이고 아직 AI에 묻지 않았으면 true(이슈 #486). 작성자 여부는 화면이
 *        authorSubject로 가린다. 실제 질의 때 서버가 다시 확인한다
 * @param askedMsgId AI 답변이 응한 사람 메시지의 id(이슈 #486). 화면이 그 메시지에 "AI 질의됨" 표식을 단다. 멘션을 붙여 보낸 메시지와
 *        나중에 그대로 물은 메시지가 같다. 사람 메시지·옛 답변(응한 메시지가 저장되기 전)은 null이다
 * @param clientMsgId 보낸 화면이 실은 임시 메시지 id(이슈 #564). WS chat.message의 같은 필드와 짝이다 — 에코를 놓친 화면이 이 값으로
 *        자기 메시지가 닿았는지 안다. AGENT·SYSTEM, 싣지 않은 메시지, 저장하기 전의 옛 메시지는 null이다
 * @param handoff 사람 메시지가 이어받은 앞 전문가 답변(이슈 #547). 없으면 null이다 — WS chat.message의 같은 필드와 짝이다
 * @param memories AI 답변이 저장한 기억과 지금 상태(이슈 #541). 없으면 빈 배열이다 — WS chat.answer의 같은 필드와 짝이다
 * @param nothingSaved 기억을 저장해 달라는 부탁에 답했는데 저장한 것이 없으면 true(이슈 #541) — WS chat.answer의 같은 필드와 짝이다
 * @param skillDraft AI 답변이 만든 스킬 초안(이슈 #540). 없으면 null이다 — WS chat.answer의 같은 필드와 짝이다
 * @param nothingDrafted 스킬을 만들어 달라는 부탁에 답했는데 만든 초안이 없으면 true(이슈 #540) — WS chat.answer의 같은 필드와 짝이다
 * @param webNotice 웹에서 찾아 달라는 부탁에 답했는데 찾지 못했거나 찾지 않았으면 그 안내. 없으면 null이다 — WS chat.answer의 같은 필드와 짝이다
 * @param stoppedSecret 멈춘 답변에 저장된 등급이 기밀이면 true(이슈 #544). 그 밖의 메시지는 false다 — WS chat.answer의 같은 필드와 짝이다
 * @param minutes 회의록 답변이고 그 답이 본 대화의 범위가 남아 있으면 true(이슈 #619) — WS chat.answer의 같은 필드와 짝이다
 * @param memoryChoices 비슷한 기억을 어떻게 할지 고를 것과 지금 상태(이슈 #617). 없으면 빈 배열이다 — WS chat.answer의 같은 필드와 짝이다
 * @param meeting 그 회의록 답변에서 만든 회의 기록(이슈 #619). 없거나 지웠으면 null이다. 답변이 막 끝났을 때는 있을 수 없어 이력에만 있다
 */
public record MsgItem(
		UUID id,
		long seq,
		String athKind,
		String status,
		String content,
		String authorSubject,
		String authorDisplayName,
		Instant createdAt,
		Instant completedAt,
		List<MsgFileView> attachments,
		List<Citation> citations,
		Agent agent,
		Membership membership,
		Approval approval,
		boolean askable,
		UUID askedMsgId,
		String clientMsgId,
		HandoffRef handoff,
		List<MemoryView> memories,
		boolean nothingSaved,
		SkillDraftView skillDraft,
		boolean nothingDrafted,
		WebNotice webNotice,
		boolean stoppedSecret,
		boolean minutes,
		List<MemoryChoiceView> memoryChoices,
		MeetingRef meeting
) {

	/** @param status DRAFTING · DRAFTED · FAILED면 아직 남기지 않은 초안이고 SAVED면 남긴 기록이다 */
	public record MeetingRef(UUID id, String status) {
	}

	/**
	* @param event JOINED/LEFT
	* @param subject 들어오거나 나간 사람의 Keycloak subject
	* @param displayName 그 사람의 표시 이름. 찾지 못하면 subject다
	*/
	public record Membership(String event, String subject, String displayName) {
	}

	/**
	* @param event REQUESTED/APPROVED/REJECTED
	* @param requesterDisplayName 요청한 사람의 표시 이름. 찾지 못하면 subject다
	* @param targetDisplayName 지정된 사람의 표시 이름. 찾지 못하면 subject다
	* @param originMsgId 승인을 요청한 원글의 id. 이 필드가 생기기 전에 저장된 줄은 null이다
	* @param reason 반려 사유. 반려가 아니거나 사유를 적지 않았으면 null이다
	*/
	public record Approval(String event, UUID approvalId, String requesterSubject, String requesterDisplayName,
			String targetSubject, String targetDisplayName, UUID originMsgId, String reason) {
	}

	/** pyl_json은 종류마다 담는 것이 달라, AGENT만 에이전트 표시로·HUMAN만 이어받은 답변으로·SYSTEM만 입퇴장 줄로 읽는다. */
	static MsgItem from(Msg msg, String authorSubject, String authorDisplayName, List<MsgFileView> attachments,
			List<Citation> citations, Membership membership, Approval approval, boolean askable, UUID askedMsgId,
			List<MemoryView> memories, SkillDraftView skillDraft, List<MemoryChoiceView> memoryChoices, MeetingRef meeting, ObjectMapper objectMapper) {
		return new MsgItem(msg.getId(), msg.getSeq(), msg.getAthKind().name(), msg.getStatus().name(),
				msg.getContent(), authorSubject, authorDisplayName, msg.getCreatedAt(), msg.getCompletedAt(),
				attachments, citations,
				msg.getAthKind() == AthKind.AGENT ? Agent.fromPylJson(objectMapper, msg.getPylJson()) : null,
				membership, approval, askable, askedMsgId, msg.getClientMsgId(),
				msg.getAthKind() == AthKind.HUMAN ? HandoffRef.fromPylJson(objectMapper, msg.getPylJson()) : null, memories,
				// 중지하는 사이에 저장이 끝났으면 적어 둔 값보다 실제로 있는 기억이 맞다.
				// 고르게 했는데 고를 것이 남지 않았으면 골라 저장한 기억이 관리자가 고쳐 여기 보이지 않는 것일 수 있다(이슈 #617).
				msg.getAthKind() == AthKind.AGENT && memories.isEmpty() && AnswerTrace.nothingSaved(objectMapper, msg.getPylJson())
						&& (!memoryChoices.isEmpty() || AnswerTrace.memoryChoices(objectMapper, msg.getPylJson()).isEmpty()),
				skillDraft,
				msg.getAthKind() == AthKind.AGENT && skillDraft == null && AnswerTrace.nothingDrafted(objectMapper, msg.getPylJson()),
				msg.getAthKind() == AthKind.AGENT ? AnswerTrace.webNotice(objectMapper, msg.getPylJson()) : null,
				msg.getStatus() == MsgStatus.CANCELLED && SeenGrade.secret(objectMapper, msg.getGrdJson()),
				msg.getAthKind() == AthKind.AGENT && AnswerTrace.minutes(objectMapper, msg.getPylJson()) != null, memoryChoices, meeting);
	}

}
