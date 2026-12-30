package com.onggijonggi.api.chat;

import com.onggijonggi.common.document.Grade;
import com.onggijonggi.common.knowledge.KnowledgeTargetKind;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * Class Name : KnowledgeAuditView.java
 * Description : 지식 감사 화면(#546)의 응답들. 사람 이름은 못 찾으면 null이다. 노드와 등급은 키로 주고 화면이 Options로 이름을 찾는다.
 */
public final class KnowledgeAuditView {

	private KnowledgeAuditView() {
	}

	/** 먼저 봐야 할 이유. 막지 않고 앞에 모으기만 한다. */
	public enum Signal {
		/** 공통 노드나 회사 바로 아래 노드, 공통 지침의 변경. 그런 노드에서 옮겨 나간 것도 든다. */
		WIDE_SCOPE,
		/** 한 사람이 짧은 시간에 많이 바꿨다. */
		BURST,
		/** 등급을 낮췄다. */
		GRADE_LOWERED,
		/** 답변에 많이 쓰인 기억이다. 잘못됐으면 이미 여러 답변에 들어갔다. */
		WIDELY_USED,
		/** 아직 처리하지 않은 이의 요청이다. */
		OBJECTION_OPEN
	}

	/** 보고 있는 사람이 [확인함]을 누를 수 있는가. */
	public enum ReviewState {
		REVIEWABLE,
		/** 자기가 한 변경이다. */
		OWN,
		/** 이미 확인했다. */
		REVIEWED,
		/** 글을 볼 수 있는 플랫폼 관리자만 확인한다. [재확인 필요]의 기억이다. */
		MANAGER,
		/** 확인 기록이라 확인할 것이 없다. */
		NONE
	}

	/** [이 변경 되돌리기]를 할 수 있는가, 없으면 그 이유. 되돌리기는 플랫폼 관리자만 하므로 감사자의 화면은 쓰지 않는다. */
	public enum Revert {
		AVAILABLE,
		/** 지금 상태가 이 기록의 "바뀐 뒤"와 다르다. */
		CHANGED,
		/** 서류철을 처리하는 중이다. 끝나면 달라진다. */
		PROCESSING,
		/** 처리에 실패해 이 변경이 쓰이지 않았다. 올린 버전이거나, 되돌리려던 앞 버전이다. */
		UNUSED,
		/** 돌아갈 앞 버전을 처리하지 못했다. */
		PREVIOUS_FAILED,
		/** 앞 버전이 처리에 실패해 쓰인 적이 없다. */
		PREVIOUS_UNUSED,
		/** 어느 버전에서 바꾼 등급인지 기록에 없다. */
		VERSION_UNKNOWN,
		/** 처음 저장하거나 고른 것이라 앞 값이 없다. */
		FIRST,
		/** 등록하거나 만든 기록이다. */
		CREATED,
		/** 지운 기록이거나, 대상이 지워졌다. */
		DELETED,
		/** 스킬 초안을 만들거나 승인하거나 반려한 기록이다. */
		DRAFT,
		/** 방 문서의 등급이다. 방에서 바꾼다. */
		ROOM,
		/** 다른 기억과 함께 바뀐 기록이다. 대체는 옛 기억의 REPLACED에서만 되돌린다. */
		TOGETHER,
		/** 기억을 취소하거나 대체하면서 닫힌 이의 요청이다. 같은 기억의 그 기록에서 되돌린다. */
		OBJECTION_CLOSED,
		/** 이 기억을 대체했던 기억이 취소되거나 완전 삭제돼 되살아난 기록이다. */
		REVIVED,
		/** 승인되지 않고 끝난 저장 요청이다. 다시 요청하면 된다. */
		REQUEST,
		/** 기억을 저장하거나 승인했거나, 이의 요청을 받거나 받아들이지 않은 기록이다. */
		MEMORY,
		/** 이 기억을 대신하는 다른 기억이 쓰이고 있다. 되살리면 둘이 함께 쓰인다. */
		SUCCEEDED,
		/** 되돌릴 조직이 꺼져 기억을 둘 수 없다. */
		NODE_CLOSED,
		/** 모르는 동작이라 되돌리는 길이 없다. */
		UNSUPPORTED,
		/** 확인 기록이라 되돌릴 것이 없다. */
		NONE
	}

	/** 관리 화면의 [기억] 탭에서 이 기억이 있는 보기. 열린 이의 요청은 승인 대기에서 처리하므로, 그런 기억은 확정이어도 WAITING이다. */
	public enum MemoryPlace {
		WAITING, CONFIRMED, ENDED
	}

	/** manages는 고칠 수도 있는 사람(플랫폼 관리자)인가. 화면이 관리 화면으로 가는 길을 보일지 정한다. */
	public record Tenants(boolean manages, List<Tenant> tenants) { }
	public record Tenant(String key, String name) { }

	/** 거르기의 선택지와 이름표. 꺼진 노드도 지난 기록에 나오므로 함께 준다. */
	public record Options(List<Node> nodes, List<Person> people, Map<Grade, String> gradeNames) { }
	/** parentId는 맨 위에 보일 노드면 null이다. */
	public record Node(UUID id, UUID parentId, String name, boolean active) { }
	public record Person(UUID id, String name) { }

	/** next가 있으면 before로 넘겨 이어 읽는다. */
	public record Changes(List<Change> items, Long next) { }

	/**
	 * 기록 한 줄.
	 *
	 * @param title 서류철의 제목, 지침 칸의 이름(`common`, `fin`, …), 스킬의 보이는 이름. 방 문서와 기억은 방 참여자의 것이라 비우고, 모르는
	 *        종류도 null이다
	 * @param gradeOf 등급의 기록이면 무엇의 등급인지. FOLDER나 SKILL이고, 방 문서면 null이다
	 * @param source 시스템 변경의 출처. 사람이 바꿨으면 null이다
	 * @param reason 관리자가 서류철이나 스킬의 등급을 바꾸거나 스킬 초안을 반려하거나 변경을 되돌리며 쓴 이유. 그 밖의 이유는 방 참여자의
	 *        글일 수 있어 보내지 않는다
	 * @param reasonHidden 이유가 있지만 보내지 않았는가
	 * @param openable 내용을 열어 볼 수 있는가
	 * @param memoryPlace 기억이면 지금 관리 화면의 어느 보기에 있는지. 완전 삭제했으면 null이다
	 */
	public record Change(long seq, String kind, String title, KnowledgeTargetKind gradeOf, UUID nodeId, String action, String actorName,
			String source, String reason, boolean reasonHidden, JsonNode before, JsonNode after, Instant createdAt, List<Signal> signals, List<Review> reviews,
			ReviewState review, boolean openable, Revert revert, MemoryPlace memoryPlace) { }
	public record Review(String name, Instant at) { }

	/** 기록이 가리키는 내용. deleted면 원본까지 지워져 보일 것이 없다. */
	public record Content(boolean deleted, List<Version> versions) { }

	/**
	 * 내용의 한 버전. 서류철이면 file이 있고 지침이면 text가 그 글이다. 스킬의 text는 보이는 이름, 설명, 본문을 이은 것이다.
	 *
	 * @param before 이 변경 전의 버전
	 * @param after 이 변경이 만든 버전
	 * @param graded 등급을 바꿀 때 쓰던 버전. 버전을 남기지 않은 기록이면 없다
	 * @param current 지금 쓰는 버전
	 */
	public record Version(int version, boolean before, boolean after, boolean graded, boolean current, String text, File file) { }
	/** id로 원본을 받는다. */
	public record File(UUID id, String name, long size) { }

	/** 보는 사람이 확인할 수 있는 것을 먼저, 그 안에서 오래된 것부터 100건까지. 모두 몇 건인지는 total이다. */
	public record Recheck(long total, List<RecheckItem> items) { }
	/**
	 * seq는 마지막으로 사람이 바꾼 기록이다. [확인함]과 내용 보기는 이 기록으로 한다. source는 사람이 바꾼 적이 없을 때만 있다. 기억이면 title이
	 * null이고 대신 memory가 있다.
	 */
	public record RecheckItem(long seq, String kind, String title, UUID nodeId, Instant checkedAt, String changedBy, String source,
			ReviewState review, Memory memory) { }
	/** 기억의 글은 방 참여자의 것이라 보내지 않고, 어느 기억인지 짐작할 것만 준다. uses는 쓰인 답변의 수다. */
	public record Memory(List<String> agents, Instant savedAt, int uses) { }

	/** 마지막 검사 결과. 검사한 적이 없으면 checkedAt이 null이다. breaks는 앞에서부터 100곳까지다. */
	public record Verification(boolean running, Instant checkedAt, long lastSeq, long breakCount, List<Break> breaks) { }
	public record Break(long seq, String kind) { }
}
