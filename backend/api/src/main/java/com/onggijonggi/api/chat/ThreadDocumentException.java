package com.onggijonggi.api.chat;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Class Name : ThreadDocumentException.java
 * Description : 방 문서 요청이 문서 고유의 이유로 거부된 경우. 참여자 상태 충돌(409)·서버 설정 문제(503)와 원인이
 *               달라 별도 code를 붙인다 — 같은 code면 화면이 "참여자 정보가 바뀌었다"처럼 잘못 안내한다.
 *               상태 코드는 ResponseStatusException 그대로라 호출부·테스트는 상태만 보면 된다. 서류철(#536)과 기억(#541), 회의 기록(#619)도 함께 쓴다.
 */
public class ThreadDocumentException extends ResponseStatusException {

	private final String code;

	private ThreadDocumentException(HttpStatus status, String code, String reason, Throwable cause) {
		super(status, reason, cause);
		this.code = code;
	}

	/** 방이 잠겼거나, 문서가 아직 업로드 중이거나, 이미 그 상태인 등 지금 상태로는 바꿀 수 없다. 다시 조회하면 달라진다. */
	public static ThreadDocumentException conflict() {
		return new ThreadDocumentException(HttpStatus.CONFLICT, "DOCUMENT_STATE_CONFLICT", "문서 상태가 바뀌어 요청을 처리할 수 없습니다.", null);
	}

	/** 원본 저장소(문서 워커)에 저장·조회·삭제하지 못했다. 잠시 뒤 재시도로 풀릴 수 있다. */
	public static ThreadDocumentException storageUnavailable(Throwable cause) {
		return new ThreadDocumentException(HttpStatus.SERVICE_UNAVAILABLE, "DOCUMENT_STORAGE_UNAVAILABLE", "문서 저장소를 사용할 수 없습니다.", cause);
	}

	/** 첨부와 같은 형식 제한이라 첨부의 code·문구를 그대로 쓴다. */
	public static ThreadDocumentException unsupportedFile() {
		return new ThreadDocumentException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_FILE", "지원하지 않는 파일 형식입니다.", null);
	}

	public static ThreadDocumentException tooLarge() {
		return new ThreadDocumentException(HttpStatus.CONTENT_TOO_LARGE, "FILE_TOO_LARGE", "파일이 너무 큽니다.", null);
	}

	/** 같은 노드에 내용이 같은 서류철이 있다. 등록·버전 교체·이동·다시 처리가 함께 쓴다. */
	static ThreadDocumentException duplicateFile() {
		return new ThreadDocumentException(HttpStatus.CONFLICT, "KNOWLEDGE_DUPLICATE_FILE", "이 워크스페이스에 내용이 같은 파일이 이미 있습니다.", null);
	}

	/** 서류철을 처리하는 중이라 새 버전이나 다시 처리를 받지 않는다. 처리가 끝나면 풀린다. */
	static ThreadDocumentException processing() {
		return new ThreadDocumentException(HttpStatus.CONFLICT, "KNOWLEDGE_PROCESSING", "처리 중인 문서입니다.", null);
	}

	/** ROOT이거나 비활성인 노드에는 서류철을 붙일 수 없다. */
	static ThreadDocumentException nodeNotAttachable() {
		return new ThreadDocumentException(HttpStatus.CONFLICT, "KNOWLEDGE_NODE_NOT_ATTACHABLE", "문서를 붙일 수 없는 워크스페이스입니다.", null);
	}

	/** 이미 끝났거나 노드·대체 대상이 바뀐 기억(#541)이라 지금은 바꿀 수 없다. 다시 불러오면 달라진 상태가 보인다. */
	static ThreadDocumentException memoryConflict() {
		return new ThreadDocumentException(HttpStatus.CONFLICT, "MEMORY_STATE_CONFLICT", "기억의 상태가 바뀌어 요청을 처리할 수 없습니다.", null);
	}

	/** 비활성이거나 ROOT · COMMON이라 확정 기억을 둘 수 없는 노드다(#542). 다른 노드로 옮겨 승인하면 풀린다. */
	static ThreadDocumentException memoryNodeNotAttachable() {
		return new ThreadDocumentException(HttpStatus.CONFLICT, "MEMORY_NODE_NOT_ATTACHABLE", "기억을 둘 수 없는 워크스페이스입니다.", null);
	}

	/** 승인하려는 기억이 대체하려던 기억이 이미 끝났거나 다른 노드에 있다(#542). 대체하지 않고 확정할지 관리자가 고른다. */
	static ThreadDocumentException memoryReplacementGone() {
		return new ThreadDocumentException(HttpStatus.CONFLICT, "MEMORY_REPLACEMENT_GONE", "대체하려던 기억이 이미 끝났습니다.", null);
	}

	/** 답변이 아직 저장되지 않아 그 아래에서 고른 것(#617)을 받을 수 없다. 끝 프레임이 저장보다 먼저 나가서 생기고, 곧 풀린다. */
	static ThreadDocumentException memoryAnswerPending() {
		return new ThreadDocumentException(HttpStatus.CONFLICT, "MEMORY_ANSWER_PENDING", "답변을 저장하는 중입니다. 잠시 뒤 다시 시도해 주세요.", null);
	}

	/** 다른 사람이나 다른 답변이 같은 함께 쓰기(#617)를 이미 요청했다. */
	static ThreadDocumentException memoryShareWaiting() {
		return new ThreadDocumentException(HttpStatus.CONFLICT, "MEMORY_SHARE_WAITING", "이미 함께 쓰기를 요청해 승인을 기다리는 기억입니다.", null);
	}

	/** 같은 사람이 같은 기억에 남긴 이의 요청이 아직 처리되지 않았다(#542). */
	static ThreadDocumentException memoryObjectionOpen() {
		return new ThreadDocumentException(HttpStatus.CONFLICT, "MEMORY_OBJECTION_OPEN", "이미 남긴 이의 요청이 있습니다.", null);
	}

	/** 기억의 문장이나 이유가 비었거나 너무 길거나 쓸 수 없는 문자가 있다(#542). */
	static ThreadDocumentException memoryTextInvalid() {
		return new ThreadDocumentException(HttpStatus.BAD_REQUEST, "MEMORY_TEXT_INVALID", "문장이나 이유를 확인해 주세요.", null);
	}

	/** 회의 기록(#619)이 그사이 남겨졌거나 바뀌었거나 지워졌다. 다시 불러오면 지금 것이 보인다. */
	static ThreadDocumentException meetingConflict() {
		return new ThreadDocumentException(HttpStatus.CONFLICT, "MEETING_STATE_CONFLICT", "회의 기록이 그사이 바뀌어 요청을 처리할 수 없습니다.", null);
	}

	static ThreadDocumentException meetingRoomClosed() {
		return new ThreadDocumentException(HttpStatus.CONFLICT, "MEETING_ROOM_CLOSED", "잠기거나 보관된 방에서는 회의 기록을 바꿀 수 없습니다.", null);
	}

	static ThreadDocumentException meetingNotMinutes() {
		return new ThreadDocumentException(HttpStatus.CONFLICT, "MEETING_NOT_MINUTES", "회의록 답변이 아니라 기록을 만들 수 없습니다.", null);
	}

	/** 답변이 화면에는 끝났지만 아직 저장되는 중이다. 잠시 뒤 다시 보내면 된다. */
	static ThreadDocumentException meetingAnswerPending() {
		return new ThreadDocumentException(HttpStatus.CONFLICT, "MEETING_ANSWER_PENDING", "답변을 저장하는 중입니다. 잠시 뒤 다시 시도해 주세요.", null);
	}

	/** 줄의 글이 비었거나 너무 길거나, 전문가를 고르지 않았거나, 초안에 없는 줄을 가리킨다. */
	static ThreadDocumentException meetingLineInvalid() {
		return new ThreadDocumentException(HttpStatus.BAD_REQUEST, "MEETING_LINE_INVALID", "회의 기록의 내용을 확인해 주세요.", null);
	}

	/** 기밀 서류철은 모든 협업방에서 쓰이는 COMMON에 둘 수 없다. 등록과 이동이 함께 쓴다. */
	static ThreadDocumentException secretInCommon() {
		return new ThreadDocumentException(HttpStatus.CONFLICT, "KNOWLEDGE_SECRET_IN_COMMON", "기밀 문서는 모든 협업방에서 쓰이는 워크스페이스에 둘 수 없습니다.", null);
	}

	public String getCode() {
		return code;
	}
}
