package com.onggijonggi.api.chat;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * Class Name : MarkReadRequest.java
 * Description : 방을 어디까지 읽었는지(#236). seq는 화면에 보인 마지막 사람·AI 메시지의 번호다.
 */
public record MarkReadRequest(@NotNull @PositiveOrZero Long seq) {
}
