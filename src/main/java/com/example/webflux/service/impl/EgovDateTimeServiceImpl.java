package com.example.webflux.service.impl;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZonedDateTime;

import org.egovframe.rte.fdl.cmmn.EgovAbstractServiceImpl;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Service;

import com.example.webflux.service.EgovDateTimeService;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

@Service
@Slf4j
public class EgovDateTimeServiceImpl extends EgovAbstractServiceImpl implements EgovDateTimeService {

    /** 입력값은 메시지에 넣지 않는다. 모델이 읽고 인자를 고칠 수 있을 만큼만 안내한다. */
    static final String INVALID_ZONE_MESSAGE =
            "시간대 ID를 해석할 수 없습니다. Asia/Seoul 같은 IANA 시간대 ID를 넣으세요.";

    @Override
    @McpTool(
        name = "getCurrentDateTimeWithZone",
        description = "Get the current date and time from the specified timezone",
        annotations = @McpTool.McpAnnotations(
                readOnlyHint = true,
                destructiveHint = false,
                openWorldHint = false)
    )
    public Mono<String> getCurrentDateTimeWithZone(
        @McpToolParam(description = "Zone Id (예: Asia/Seoul, America/New_York, Europe/London)")
        String zoneId
    ) {
        // 잘못된 시간대는 예외로 끝낸다. 예외로 끝나면 mcp-annotations 가 isError=true 결과로 만든다.
        // 안내 문구를 정상 결과로 돌려주면 isError 가 false 라서 클라이언트 코드(Spring AI 의
        // AsyncMcpToolCallback, 로그와 통계)가 성공으로 처리한다.
        // 메시지는 고칠 곳을 알려 준다. 모델은 이를 보고 인자를 고쳐 다시 부를 수 있다.
        return Mono.fromCallable(() -> {
            ZoneId zone = parseZone(zoneId);
            // LocalDateTime.now().atZone(zone) 은 서버 시간대의 시각에 시간대 이름만 붙인다.
            // 요청한 시간대의 시각으로 바꾸려면 ZonedDateTime.now(zone) 을 쓴다.
            String result = ZonedDateTime.now(zone).toString();
            log.info("현재 시간 조회 - Zone: {}, Result: {}", zone, result);
            return result;
        });
    }

    private static ZoneId parseZone(String zoneId) {
        if (zoneId == null || zoneId.isBlank()) {
            throw new IllegalArgumentException(INVALID_ZONE_MESSAGE);
        }
        try {
            return ZoneId.of(zoneId.trim());
        } catch (DateTimeException e) {
            throw new IllegalArgumentException(INVALID_ZONE_MESSAGE, e);
        }
    }
}
