package com.weatherhood.today.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.weatherhood.today.client.WeatherProvider.Request;
import com.weatherhood.today.dto.WeatherDatum;
import com.weatherhood.today.dto.WeatherField;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.today.exception.WeatherProviderException;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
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

    @Test
    void zeroReportedItemsAreIncompleteRatherThanInvalid() {
        var body = mapper.readTree("""
                {"totalCount":0,"items":[]}
                """);

        assertThat(KmaMidRangeNormalizer.normalizeForecast(request, body, body.path("items")))
                .isEqualTo(new WeatherProvider.Result(List.of(), false));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"totalCount\":1,\"items\":[]}",
            "{\"totalCount\":2,\"items\":[{\"regId\":\"11B00000\"}]}",
            "{\"totalCount\":2,\"items\":[{\"regId\":\"11B00000\"},{\"regId\":\"11B00000\"}]}"
    })
    void rejectsInconsistentOrAmbiguousItemCounts(String payload) {
        var body = mapper.readTree(payload);

        assertThatThrownBy(() -> KmaMidRangeNormalizer.normalizeForecast(request, body, body.path("items")))
                .isInstanceOfSatisfying(WeatherProviderException.class, failure -> {
                    assertThat(failure.reason()).isEqualTo(WeatherProviderException.Reason.INVALID_RESPONSE);
                    assertThat(failure.isProviderWide()).isFalse();
                });
    }

    @ParameterizedTest
    @CsvSource({"맑음,WB01,", "구름조금,WB02,", "구름많음,WB03,", "흐림,WB04,",
            "구름많고 비,WB03,WB09", "흐리고 소나기,WB04,WB10", "구름많고 비/눈,WB03,WB11",
            "흐리고 눈,WB04,WB12", "구름많고 눈/비,WB03,WB13"})
    void preservesSkyAndPrecipitationAsIndependentHalfDayFields(String raw, String sky, String precipitation) {
        var body = mapper.readTree("""
                {"totalCount":1,"items":[{"regId":"11B00000","wf5Am":"%s","wf5Pm":"맑음",
                 "wf6Am":"맑음","wf6Pm":"맑음","wf7Am":"맑음","wf7Pm":"맑음"}]}
                """.formatted(raw));
        var target = request.release().plusDays(5).withHour(0);

        var result = KmaMidRangeNormalizer.normalizeForecast(request, body, body.path("items"));

        var firstMorning = result.values().stream().filter(value -> value.target().equals(target)).toList();
        var expectedSky = new WeatherDatum(request.source(), request.location(), WeatherField.SKY, target,
                request.release(), sky);
        assertThat(result.complete()).isTrue();
        if (precipitation == null) {
            assertThat(firstMorning).containsExactly(expectedSky);
        } else {
            assertThat(firstMorning).containsExactly(expectedSky,
                    new WeatherDatum(request.source(), request.location(), WeatherField.PRECIPITATION_TYPE, target,
                            request.release(), precipitation));
        }
    }

    @Test
    void temperatureRequiresValidDailyMinAndMaxForAllSixDays() {
        var body = mapper.readTree("""
                {"totalCount":1,"items":[{"regId":"11B10101","taMin5":-5,"taMax5":6,"taMin6":-4,"taMax6":7,
                  "taMin7":-3,"taMax7":8,"taMin8":-2,"taMax8":9,"taMin9":-1,"taMax9":10,"taMin10":0,"taMax10":11}]}
                """);
        var temperature = new Request(WeatherSource.MID_TEMP, "11B10101", request.release());

        var result = KmaMidRangeNormalizer.normalizeForecast(temperature, body, body.path("items"));

        assertThat(result.complete()).isTrue();
        assertThat(result.values()).extracting(WeatherDatum::value)
                .containsExactly(-5.0, 6.0, -4.0, 7.0, -3.0, 8.0, -2.0, 9.0, -1.0, 10.0, 0.0, 11.0);
        var last = result.values().getLast();
        assertThat(last.field()).isEqualTo(WeatherField.MAX);
        assertThat(last.target()).isEqualTo(request.release().plusDays(10).withHour(0));
    }

    @Test
    void temperatureSkipsSentinelAndNonIntegerValuesWithoutDiscardingValidReadings() {
        var body = mapper.readTree("""
                {"totalCount":1,"items":[{"regId":"11B10101","taMin5":-999,"taMax5":6,"taMin6":-4,"taMax6":7.5}]}
                """);
        var temperature = new Request(WeatherSource.MID_TEMP, "11B10101", request.release());

        var result = KmaMidRangeNormalizer.normalizeForecast(temperature, body, body.path("items"));

        assertThat(result.complete()).isFalse();
        assertThat(result.values()).extracting(WeatherDatum::value).containsExactly(6.0, -4.0);
    }
}
