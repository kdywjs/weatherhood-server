package com.weatherhood.today.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.weatherhood.today.client.WeatherProvider.Request;
import com.weatherhood.today.dto.WeatherDatum;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.today.exception.WeatherProviderException;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class KmaMidRangeNormalizerTest {
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final Request request = new Request(WeatherSource.MID_LAND, "11B00000",
            OffsetDateTime.parse("2026-11-28T18:00:00+09:00"));

    @Test
    void normalizesOnlyDocumentedHalfDayDescriptions() {
        var body = mapper.readTree("""
                {"totalCount":1,"items":[{"regId":"11B00000","wf5Am":"구름많고 비/눈",
                "wf5Pm":"맑음","rnSt5Pm":10,"rnSt6Am":0,"wf8":"흐리고 비"}]}
                """);

        var result = KmaMidRangeNormalizer.normalizeForecast(request, body, body.path("items"));

        assertThat(result.values()).extracting(WeatherDatum::value).containsExactly("WB03", "WB11", "WB01");
        assertThat(result.values()).extracting(WeatherDatum::target).containsOnly(
                OffsetDateTime.parse("2026-12-03T00:00:00+09:00"), OffsetDateTime.parse("2026-12-03T12:00:00+09:00"));
        assertThat(result.complete()).isFalse();
    }

    @Test
    void rejectsMismatchedZoneBeforeStoringAnyValues() {
        var body = mapper.readTree("""
                {"totalCount":1,"items":[{"regId":"11D10000","wf5Am":"흐림"}]}
                """);

        assertThatThrownBy(() -> KmaMidRangeNormalizer.normalizeForecast(request, body, body.path("items")))
                .isInstanceOfSatisfying(WeatherProviderException.class, exception ->
                        assertThat(exception.reason()).isEqualTo(WeatherProviderException.Reason.INVALID_RESPONSE));
    }
}
