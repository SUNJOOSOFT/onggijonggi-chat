package com.onggijonggi.api.chat;

import java.util.UUID;

/**
 * Class Name : UnreadCount.java
 * Description : GET /api/collab/threads/unread 응답 항목(#236). 안 읽은 메시지가 있는 방만 나간다.
 */
public record UnreadCount(UUID threadId, long count) {
}
