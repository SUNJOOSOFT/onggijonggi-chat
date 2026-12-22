package com.onggijonggi.api.chat;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Map;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Class Name : CurrentTimeTool.java
 * Description : AI 턴에 붙이는 현재 시각 도구. 시간대는 발화한 사람의 브라우저가 보낸 값(IANA 이름)을
 *               toolContext로 받는다 — LocaleContextHolder 같은 ThreadLocal은 WebFlux에서 채워지지 않고,
 *               도구는 요청 스레드가 아닌 스레드에서 실행되므로 쓰지 않는다.
 *               보낸 값이 없거나 해석할 수 없으면 서버 기본값(app.thread.ai.time-zone)이다.
 */
@Component
public class CurrentTimeTool {

	/** 모델이 부르는 도구 이름. 방 진행 표시(ToolActivity, 이슈 #397)는 이 도구를 알리지 않는다. */
	static final String NAME = "currentDateTime";

	static final String TIME_ZONE = "timeZone";
	/** IANA 시간대 이름의 길이 상한. 클라이언트가 보내는 값이라 해석 전에 자른다. */
	private static final int MAX_ZONE_LENGTH = 64;

	private final Clock clock;
	private final ZoneId defaultZone;

	@Autowired
	public CurrentTimeTool(@Value("${app.thread.ai.time-zone:Asia/Seoul}") String defaultZone) {
		this(Clock.systemUTC(), ZoneId.of(defaultZone));
	}

	CurrentTimeTool(Clock clock, ZoneId defaultZone) {
		this.clock = clock;
		this.defaultZone = defaultZone;
	}

	/** toolContext에 실을 값. requested는 브라우저가 보낸 시간대이고 null일 수 있다. */
	Map<String, Object> context(String requested) {
		return Map.of(TIME_ZONE, zoneOf(requested));
	}

	/**
	 * 답변마다 system 지시로 싣는 오늘 날짜 한 줄(이슈 #444). 도구는 모델이 부를 때만 실행돼 "올해·현재·이번 주"처럼 지금을 대강
	 * 가리키는 질문에는 불리지 않고, 그러면 모델은 학습 시점의 연도를 오늘로 안다. 날짜는 요청마다 계산한다.
	 * requested는 브라우저가 보낸 시간대이고 null일 수 있다.
	 */
	String todayInstruction(String requested) {
		ZoneId zone = zoneOf(requested);
		ZonedDateTime now = ZonedDateTime.now(clock.withZone(zone));
		return "오늘은 " + now.toLocalDate() + "(" + now.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.KOREAN)
				+ ")이고 사용자 시간대는 " + zone.getId() + "이다. '올해·지금·현재·이번 주·이번 달·최근·최신' 같은 표현은 이 날짜를 기준으로 "
				+ "해석한다. 학습 시점의 연도를 올해로 가정하지 않는다. 시·분까지 필요하면 현재 시각 도구를 쓴다.";
	}

	@Tool(name = NAME, description = "사용자 시간대 기준의 현재 날짜·시각·요일을 돌려준다. 오늘, 지금, 요일, 며칠 뒤처럼 현재 시점이 필요한 질문에 쓴다.")
	public String currentDateTime(ToolContext toolContext) {
		Object zone = toolContext.getContext().get(TIME_ZONE);
		ZonedDateTime now = ZonedDateTime.now(clock.withZone(zone instanceof ZoneId id ? id : defaultZone))
				.truncatedTo(ChronoUnit.SECONDS);
		// 모델은 날짜에서 요일을 잘못 계산하기 쉬워 함께 준다.
		return now.format(DateTimeFormatter.ISO_ZONED_DATE_TIME) + " " + now.getDayOfWeek();
	}

	/** requested가 없거나 해석할 수 없으면 서버 기본값이다. */
	ZoneId zoneOf(String requested) {
		if (requested == null || requested.isBlank() || requested.length() > MAX_ZONE_LENGTH) return defaultZone;
		try {
			return ZoneId.of(requested);
		} catch (DateTimeException invalid) {
			return defaultZone;
		}
	}
}
