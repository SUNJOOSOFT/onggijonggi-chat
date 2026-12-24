package com.onggijonggi.api.chat;

import com.onggijonggi.common.chat.domain.Thr;
import com.onggijonggi.common.chat.domain.ThrStatus;
import java.util.List;
import java.util.UUID;

/**
 * Class Name : CollabThreadSummary.java
 * Description : GET /api/collab/threads 응답 항목. 필드 구성은 01·CLIENT의
 *               CollabThreadSummary(frontend/lib/api/collab.ts)와 같아야 한다.
 *
 *               participants는 방을 제목만으로 가려내기 어려워 화면이 함께 보여주는 표시 이름이다.
 *               app_user에 이름 컬럼을 두지 않고 Keycloak을 정본으로 삼아 요청 시점에 채운다(이슈 #128).
 *
 *               workspaceId·workspaceName은 방이 놓인 워크스페이스다. 화면이 목록을 워크스페이스별로 묶는 데 쓴다.
 *               모든 방은 워크스페이스에 놓이지만, 놓인 노드를 찾지 못하면 둘 다 null일 수 있다.
 *
 *               status는 화면이 메시지를 쓸 수 없는 방(잠김·보관)에서 넘겨주기 버튼을 숨기는 데 쓴다(이슈 #547).
 */
public record CollabThreadSummary(
		UUID id,
		String title,
		List<String> participants,
		UUID workspaceId,
		String workspaceName,
		ThrStatus status
) {

	static CollabThreadSummary from(Thr thr, List<String> participants, String workspaceName) {
		return new CollabThreadSummary(thr.getId(), thr.getTitle(), participants, thr.getWorkspaceNodeId(),
				workspaceName, thr.getStatus());
	}

}
