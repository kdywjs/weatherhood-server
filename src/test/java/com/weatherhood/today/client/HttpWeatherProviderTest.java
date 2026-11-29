package com.weatherhood.today.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.weatherhood.today.client.WeatherProvider.Request;
import com.weatherhood.today.client.WeatherProvider.Result;
import com.weatherhood.today.dto.PollutantReading;
import com.weatherhood.today.dto.WeatherDatum;
import com.weatherhood.today.dto.WeatherField;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.today.exception.WeatherProviderException;
import com.weatherhood.today.exception.WeatherProviderException.Reason;
import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.json.JsonMapper;

/** HTTP 전송 대역으로 날씨 공급 요청, 공급 응답의 정규화와 오류 분류를 검증한다. */
@ExtendWith(OutputCaptureExtension.class)
class HttpWeatherProviderTest {
    private static final OffsetDateTime RELEASE = OffsetDateTime.parse("2026-11-15T12:00:00+09:00");
    private static final Request AIR = new Request(WeatherSource.AIR, "종로구", RELEASE);
    private static final String PRIVATE_BODY = "private-provider-response";
    private static final String KMA_KEY = "private-kma-key";
    private static final String AIR_KEY = "private-air%2Bkey";

    private final StubWeatherHttp http = new StubWeatherHttp();
    private final KasiSunTimesClient sun = mock(KasiSunTimesClient.class);
    private final HttpWeatherProvider provider = http.constructClient(() -> new HttpWeatherProvider(
            JsonMapper.builder().build(), KMA_KEY, AIR_KEY,
            "https://stub.invalid/kma/", "https://stub.invalid/air/", "https://stub.invalid/mid/", sun));

    @Test
    void delegatesSunRequestsWithoutCallingItsOwnTransport() {
        var request = new Request(WeatherSource.SUN, "37.57,126.98", RELEASE.withHour(0));
        var response = new Result(List.of(), false);
        when(sun.fetchSunTimes(request)).thenReturn(response);

        assertThat(provider.fetchWeatherData(request)).isSameAs(response);
        http.verifyNoRequests();
    }

    @ParameterizedTest
    @CsvSource({"401,AUTHENTICATION", "403,AUTHENTICATION", "503,UNAVAILABLE"})
    void translatesHttpFailuresAndKeepsRetryDelay(int status, Reason reason, CapturedOutput output) throws Exception {
        http.respond(status, PRIVATE_BODY, Map.of("Retry-After", List.of("720")));

        assertFailure(AIR, reason, true, 720);
        assertThat(output.getAll()).contains("httpStatus=" + status, "reason=" + reason)
                .doesNotContain(PRIVATE_BODY, KMA_KEY, "private-air");
    }

    @ParameterizedTest
    @CsvSource({"20,AUTHENTICATION,true", "31,AUTHENTICATION,true", "02,UNAVAILABLE,false",
            "03,UNAVAILABLE,false", "99,UNAVAILABLE,true", "unknown,UNAVAILABLE,true"})
    void distinguishesProviderWideErrorsFromMissingData(String code, Reason reason, boolean providerWide)
            throws Exception {
        http.respond(200, envelope(code, "{}"), Map.of());

        assertFailure(AIR, reason, providerWide, 300);
    }

    @Test
    void rejectsMalformedJsonWithoutIncludingProviderBody() throws Exception {
        http.respond(200, PRIVATE_BODY, Map.of());

        assertFailure(AIR, Reason.INVALID_RESPONSE, true, 300);
    }

    @Test
    void rejectsSuccessfulHeaderWithoutArrayItems() throws Exception {
        http.respond(200, envelope("00", """
                {"totalCount": 1, "items": {}}
                """), Map.of());

        assertFailure(AIR, Reason.INVALID_RESPONSE, false, 300);
    }

    @ParameterizedTest
    @MethodSource("transportFailures")
    void translatesTransportFailuresWithoutExposingUpstreamDetails(Exception failure, Reason reason,
                                                                   boolean providerWide) throws Exception {
        http.failWith(failure);
        try {
            assertFailure(AIR, reason, providerWide, 300);
            assertThat(Thread.currentThread().isInterrupted()).isEqualTo(reason == Reason.INTERRUPTED);
        } finally {
            Thread.interrupted();
        }
    }

    @ParameterizedTest
    @CsvSource({"OBSERVATION,getUltraSrtNcst,2", "ULTRA,getUltraSrtFcst,2", "SHORT,getVilageFcst,4"})
    void buildsKmaRouteWithKoreanDateAndSourceTimeout(WeatherSource source, String route, int timeout)
            throws Exception {
        String field = source == WeatherSource.SHORT ? "TMP" : "T1H";
        http.respond(200, envelope("00", """
                {"totalCount":1,"items":{"item":[{"baseDate":"20261115","baseTime":"1200","category":"%s",
                  "obsrValue":"12.3","fcstDate":"20261115","fcstTime":"1300","fcstValue":"12.3"}]}}
                """.formatted(field)), Map.of());

        var result = provider.fetchWeatherData(new Request(source, "60,127", RELEASE));

        assertThat(result.complete()).isTrue();
        assertThat(result.values()).extracting(WeatherDatum::value).containsExactly(12.3);
        var sent = http.sentRequest();
        assertThat(sent.method()).isEqualTo("GET");
        assertThat(sent.uri().getPath()).isEqualTo("/kma/" + route);
        assertThat(sent.uri().getRawQuery()).contains("authKey=" + KMA_KEY, "base_date=20261115",
                "base_time=1200", "nx=60", "ny=127", "dataType=JSON").doesNotContain("%2B0900");
        assertThat(sent.timeout()).contains(Duration.ofSeconds(timeout));
    }

    @Test
    void marksShortForecastPartialWhenAReportedTemperatureSlotIsMalformed() throws Exception {
        http.respond(200, envelope("00", """
                {"totalCount":2,"items":{"item":[
                    {"baseDate":"20261115","baseTime":"1200","category":"TMP",
                     "fcstDate":"20261115","fcstTime":"1300","fcstValue":"9"},
                    {"baseDate":"20261115","baseTime":"1200","category":"TMP",
                     "fcstDate":"20261115","fcstTime":"1400","fcstValue":"invalid"}
                ]}}
                """), Map.of());

        var result = provider.fetchWeatherData(new Request(WeatherSource.SHORT, "60,127", RELEASE));

        assertThat(result.values()).extracting(WeatherDatum::value).containsExactly(9.0);
        assertThat(result.complete()).isFalse();
    }

    @Test
    void ultraForecastAcceptsThirtyMinuteEarlierReleaseButDropsOlderData() throws Exception {
        http.respond(200, envelope("00", """
                {"totalCount":2,"items":{"item":[
                  {"baseDate":"20261115","baseTime":"1100","category":"T1H",
                   "fcstDate":"20261115","fcstTime":"1300","fcstValue":"9"},
                  {"baseDate":"20261115","baseTime":"1130","category":"T1H",
                   "fcstDate":"20261115","fcstTime":"1300","fcstValue":"12"}]}}
                """), Map.of());

        var result = provider.fetchWeatherData(new Request(WeatherSource.ULTRA, "60,127", RELEASE));

        assertThat(result.complete()).isTrue();
        assertThat(result.values()).extracting(WeatherDatum::value).containsExactly(12.0);
        assertThat(result.values()).extracting(WeatherDatum::issued).containsExactly(RELEASE.minusMinutes(30));
    }

    @ParameterizedTest
    @CsvSource({"11:00,1,false", "12:00,1,true", "13:00,1,true", "13:00,2,false"})
    void airQualityCompletenessRequiresRecentDataAndMatchingCount(String time, int count, boolean complete)
            throws Exception {
        http.respond(200, envelope("00", """
                {"totalCount":%d,"items":[{"dataTime":"2026-11-15 %s","pm10Value":"21","pm10Grade1h":"1",
                  "pm25Value":"11","pm25Grade1h":"2"}]}
                """.formatted(count, time)), Map.of());

        var result = provider.fetchWeatherData(AIR);

        var measuredAt = OffsetDateTime.parse("2026-11-15T" + time + ":00+09:00");
        assertThat(result.complete()).isEqualTo(complete);
        assertThat(result.values()).containsExactly(
                new WeatherDatum(WeatherSource.AIR, "종로구", WeatherField.PM10, measuredAt, measuredAt,
                        new PollutantReading(21.0, "good", measuredAt.minusHours(1), measuredAt)),
                new WeatherDatum(WeatherSource.AIR, "종로구", WeatherField.PM25, measuredAt, measuredAt,
                        new PollutantReading(11.0, "moderate", measuredAt.minusHours(1), measuredAt)));
        var sent = http.sentRequest();
        assertThat(sent.uri().getPath()).isEqualTo("/air/getMsrstnAcctoRltmMesureDnsty");
        assertThat(sent.uri().getRawQuery()).contains("serviceKey=private-air%2Bkey", "returnType=json",
                "stationName=%EC%A2%85%EB%A1%9C%EA%B5%AC", "dataTerm=DAILY", "ver=1.4");
    }

    @Test
    void preservesAirReadingsButMarksTheLatestIncompleteIfAFineParticleSensorIsFlagged() throws Exception {
        http.respond(200, envelope("00", """
                {"totalCount":2,"items":[
                  {"dataTime":"2026-11-15 13:00","pm10Value":"21","pm25Value":"17","pm25Flag":"점검"},
                  {"dataTime":"2026-11-15 12:00","pm10Value":"20","pm25Value":"16"}
                ]}
                """), Map.of());

        var result = provider.fetchWeatherData(AIR);

        assertThat(result.complete()).isFalse();
        assertThat(result.values()).extracting(WeatherDatum::field)
                .containsExactly(WeatherField.PM10, WeatherField.PM10, WeatherField.PM25);
    }

    @Test
    void rawAirKeyIsEncodedWithoutChangingPlusSign() throws Exception {
        var rawKeyProvider = http.constructClient(() -> new HttpWeatherProvider(
                JsonMapper.builder().build(), KMA_KEY, "private-air+key",
                "https://stub.invalid/kma/", "https://stub.invalid/air/", "https://stub.invalid/mid/", sun));
        http.respond(200, envelope("00", """
                {"totalCount":0,"items":[]}
                """), Map.of());

        assertThat(rawKeyProvider.fetchWeatherData(AIR)).isEqualTo(new Result(List.of(), false));
        assertThat(http.sentRequest().uri().getRawQuery()).contains("serviceKey=private-air%2Bkey");
    }

    @Test
    void shortForecastDoesNotAcceptEarlierReleaseEvenIfAllDataMatchesExpectedShape() throws Exception {
        http.respond(200, envelope("00", """
                {"totalCount":1,"items":{"item":[{"baseDate":"20261115","baseTime":"1130","category":"TMP",
                  "fcstDate":"20261115","fcstTime":"1300","fcstValue":"12"}]}}
                """), Map.of());

        assertThat(provider.fetchWeatherData(new Request(WeatherSource.SHORT, "60,127", RELEASE)))
                .isEqualTo(new Result(List.of(), false));
    }

    @Test
    void midRangeNonSuccessCodeStillUsesGeneralProviderErrorPolicy() throws Exception {
        http.respond(200, envelope("03", "{}"), Map.of());

        assertFailure(new Request(WeatherSource.MID_LAND, "11B00000", RELEASE), Reason.UNAVAILABLE, false, 300);
    }

    @ParameterizedTest
    @CsvSource({"MID_LAND,11B00000,getMidLandFcst,wf5Am,맑음,SKY,WB01",
            "MID_TEMP,11B10101,getMidTa,taMin5,-5,MIN,-5.0"})
    void routesMidRangeProductsAndAcceptsSingleDigitSuccessCode(WeatherSource source, String zone, String route,
                                                               String field, String raw, WeatherField forecastField,
                                                               String forecastValue) throws Exception {
        http.respond(200, envelope("0", """
                {"totalCount":1,"items":{"item":[{"regId":"%s","%s":"%s"}]}}
                """.formatted(zone, field, raw)), Map.of());
        var release = RELEASE.withHour(18);

        var result = provider.fetchWeatherData(new Request(source, zone, release));

        assertThat(result.complete()).isFalse();
        Object expected = forecastField == WeatherField.MIN ? Double.valueOf(forecastValue) : forecastValue;
        assertThat(result.values()).containsExactly(new WeatherDatum(source, zone, forecastField,
                release.plusDays(5).withHour(0), release, expected));
        var sent = http.sentRequest();
        assertThat(sent.uri().getPath()).isEqualTo("/mid/" + route);
        assertThat(sent.uri().getRawQuery()).contains("regId=" + zone, "tmFc=202611151800", "numOfRows=1");
    }

    @Test
    void zeroIsNotAValidSuccessCodeForAirQuality() throws Exception {
        http.respond(200, envelope("0", """
                {"totalCount":0,"items":[]}
                """), Map.of());

        assertFailure(AIR, Reason.UNAVAILABLE, true, 300);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "invalid", "-1", "299", "Sun, 15 Nov 2020 01:00:00 GMT"})
    void usesMinimumRetryDelayForMissingMalformedOrPastValues(String header) {
        assertThat(HttpWeatherProvider.parseRetryAfterSeconds(header)).isEqualTo(300);
    }

    private void assertFailure(Request request, Reason reason, boolean providerWide, long delay) {
        assertThatThrownBy(() -> provider.fetchWeatherData(request))
                .isInstanceOfSatisfying(WeatherProviderException.class, exception -> {
                    assertThat(exception.reason()).isEqualTo(reason);
                    assertThat(exception.isAuthenticationFailure()).isEqualTo(reason == Reason.AUTHENTICATION);
                    assertThat(exception.isProviderWide()).isEqualTo(providerWide);
                    assertThat(exception.retryAfterSeconds()).isEqualTo(delay);
                    assertThat(exception.getMessage()).doesNotContain(PRIVATE_BODY, KMA_KEY, "private-air");
                    assertThat(exception.getCause()).isNull();
                });
    }

    private String envelope(String code, String body) {
        return """
                {"response":{"header":{"resultCode":"%s"},"body":%s}}
                """.formatted(code, body);
    }

    private static Stream<Arguments> transportFailures() {
        return Stream.of(
                Arguments.of(new IOException(PRIVATE_BODY), Reason.UNAVAILABLE, true),
                Arguments.of(new HttpTimeoutException(PRIVATE_BODY), Reason.TIMEOUT, false),
                Arguments.of(new InterruptedException(PRIVATE_BODY), Reason.INTERRUPTED, false));
    }
}
