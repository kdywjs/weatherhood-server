package com.weatherhood.today.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.weatherhood.today.client.WeatherProvider.Request;
import com.weatherhood.today.dto.WeatherSource;
import java.time.OffsetDateTime;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** 공급 자료 유형별 호출 한도 소유자, 실패 범위와 시간 제한을 검증한다. */
class WeatherProviderRequestTest {
    @ParameterizedTest
    @CsvSource({"AIR,air,air,2", "SUN,kasi,kasi,2", "OBSERVATION,kma,kma-short,2", "ULTRA,kma,kma-short,2",
            "SHORT,kma,kma-short,4", "MID_LAND,kma,MID_LAND,2", "MID_TEMP,kma,MID_TEMP,2"})
    void identifiesQuotaOwnerFailureScopeAndSourceTimeout(WeatherSource source, String provider,
                                                          String failureScope, int timeoutSeconds) {
        var release = OffsetDateTime.parse("2026-11-15T12:00:00+09:00");
        var request = new Request(source, "provider-location", release);

        assertThat(request.provider()).isEqualTo(provider);
        assertThat(request.failureScope()).isEqualTo(failureScope);
        assertThat(request.timeoutSeconds()).isEqualTo(timeoutSeconds);
        assertThat(request.key()).isEqualTo(source.name() + "|provider-location|2026-11-15T12:00+09:00");
    }
}
