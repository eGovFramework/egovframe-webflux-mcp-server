package com.example.webflux.service;

import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.example.webflux.service.impl.EgovDateTimeServiceImpl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 시간 조회 도구가 요청한 시간대의 시각을 돌려주는지, 잘못된 시간대를 예외로 끝내는지 확인한다.
 *
 * 예외로 끝나야 mcp-annotations 가 isError=true 결과로 만든다. 안내 문구를 정상 값으로 돌려주면
 * 클라이언트 코드가 성공으로 처리한다.
 */
class EgovDateTimeServiceImplTest {

    private final EgovDateTimeServiceImpl service = new EgovDateTimeServiceImpl();

    @Test
    @DisplayName("요청한 시간대의 현재 시각을 돌려준다")
    void returnsTimeInRequestedZone() {
        ZoneId zone = ZoneId.of("America/New_York");

        String result = service.getCurrentDateTimeWithZone("America/New_York").block();

        ZonedDateTime parsed = ZonedDateTime.parse(result);
        assertThat(parsed.getZone()).isEqualTo(zone);
        // 서버 시간대의 벽시계 시각에 이름만 붙였다면 실제 시각과 시간대 차이만큼 어긋난다
        assertThat(Duration.between(ZonedDateTime.now(zone), parsed).abs())
                .isLessThan(Duration.ofSeconds(5));
        assertThat(parsed.getOffset()).isEqualTo(zone.getRules().getOffset(parsed.toInstant()));
    }

    @Test
    @DisplayName("해석할 수 없는 시간대는 입력값을 담지 않은 안내로 실패한다")
    void unknownZoneFails() {
        assertThatThrownBy(() -> service.getCurrentDateTimeWithZone("Mars/Olympus").block())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Asia/Seoul")
                .hasMessageNotContaining("Mars");
    }

    @Test
    @DisplayName("비어 있는 시간대도 같은 안내로 실패한다")
    void blankZoneFails() {
        assertThatThrownBy(() -> service.getCurrentDateTimeWithZone(" ").block())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("시간대 ID를 해석할 수 없습니다");
        assertThatThrownBy(() -> service.getCurrentDateTimeWithZone(null).block())
                .isInstanceOf(IllegalArgumentException.class);
    }
}
