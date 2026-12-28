package com.onggijonggi.api.chat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Class Name : KnowledgeReverter.java
 * Description : 자기 기능의 변경 기록을 되돌리는 쪽(#546). 지침, 서류철, 스킬, 기억이 하나씩 둔다. 어느 기록이 어디로 가는지는
 *               KnowledgeRevertService가 정한다.
 */
interface KnowledgeReverter {

	/** 기록마다(순번) 지금 되돌릴 수 있는가. 화면에 보이려는 것이라 잠그지 않는다. */
	Map<Long, KnowledgeAuditView.Revert> revertStates(UUID tenant, List<RecordedChange> changes);

	/** 바뀌기 전 값으로 되돌리고 새 기록을 남긴다. 되돌릴 수 있는지는 대상을 잠근 뒤, 이미 끝난 요청인지 본 다음에 다시 본다. */
	void revert(KnowledgeRevert revert);
}
