package com.weatherhood.today.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.weatherhood.today.dto.WeatherSource;
import java.time.OffsetDateTime;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** 한국 시각의 발표 경계별 최신 발표와 다음 확인 시각 계산을 검증한다. */
class WeatherScheduleTest {
    @ParameterizedTest
    @CsvSource({
            "OBSERVATION, 29T00:11, 28T23:00, 29T00:12",
            "OBSERVATION, 29T00:12, 29T00:00, 29T01:12",
            "AIR,         29T00:19, 28T23:00, 29T00:20",
            "AIR,         29T00:20, 29T00:00, 29T01:20",
            "ULTRA,       29T00:46, 28T23:30, 29T00:47",
            "ULTRA,       29T00:47, 29T00:30, 29T01:47",
            "SHORT,       29T02:11, 28T23:00, 29T02:12",
            "SHORT,       29T02:12, 29T02:00, 29T05:12",
            "SUN,         29T16:42, 29T00:00, 30T00:00",
            "MID_LAND,    29T17:59, 28T18:00, 29T18:00",
            "MID_TEMP,    29T18:00, 29T18:00, 30T18:00"
    })
    void resolvesReleaseAndNextCheckAcrossPublicationBoundaries(
            WeatherSource source, String requestTime, String release, String nextCheck) {
        var now = novemberTime(requestTime);

        assertThat(WeatherSchedule.resolveLatestReleaseTime(source, now)).isEqualTo(novemberTime(release));
        assertThat(WeatherSchedule.calculateNextCheckTime(source, now)).isEqualTo(novemberTime(nextCheck));
    }

    private OffsetDateTime novemberTime(String dayAndTime) {
        return OffsetDateTime.parse("2026-11-" + dayAndTime + "+09:00");
    }
}
