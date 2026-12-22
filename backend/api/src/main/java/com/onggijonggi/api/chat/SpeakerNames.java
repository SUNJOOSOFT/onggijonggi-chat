package com.onggijonggi.api.chat;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import reactor.core.publisher.Mono;

/**
 * Class Name : SpeakerNames.java
 * Description : 협업방 메시지의 작성자(참가 기록 id)를 화면과 같은 이름(직급 포함)으로 바꾼다. 모델에 넘기는 이름표가
 *               쓴다(이슈 #530). 이름을 찾지 못한 사람은 결과에 없다.
 */
interface SpeakerNames {

	Mono<Map<UUID, String>> namesOf(Collection<UUID> thrMbrIds);

}
