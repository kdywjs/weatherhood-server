package com.weatherhood.today.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.weatherhood.today.client.WeatherProvider.Request;
import com.weatherhood.today.dto.SunEvent;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** HTTP 대역으로 출몰시각 요청과 XML 응답의 시각·좌표·결측 처리를 검증한다. */
class KasiSunTimesParsingTest {
    private static final OffsetDateTime DAY = OffsetDateTime.parse("2026-11-15T00:00:00+09:00");
    private static final Request REQUEST = new Request(WeatherSource.SUN, "37.57,126.98", DAY);
    private static final String UPSTREAM_SECRET = "private-upstream-payload";
    private static final String ITEM = """
            <item><locdate>20261115</locdate><location>서울</location>
              <latitudeNum>37.56</latitudeNum><longitudeNum>126.97</longitudeNum>
              <sunrise>0711 </sunrise><sunset>172230</sunset>
            </item>
            """;
    private final StubWeatherHttp http = new StubWeatherHttp();
    private final KasiSunTimesClient client = http.constructClient(
            () -> new KasiSunTimesClient("private%2Bkey", "https://stub.invalid/sun/"));

    @Test
    void buildsDateAndCoordinateQueryAndKeepsProviderReferenceCoordinates() throws Exception {
        http.respond(200, success(ITEM), Map.of());

        var result = client.fetchSunTimes(REQUEST);

        assertThat(result.complete()).isTrue();
        assertThat(result.values()).containsExactly(
                new WeatherDatum(WeatherSource.SUN, REQUEST.location(), WeatherField.SUNRISE, DAY, DAY,
                        new SunEvent(DAY.plusHours(7).plusMinutes(11), "서울", 37.56, 126.97)),
                new WeatherDatum(WeatherSource.SUN, REQUEST.location(), WeatherField.SUNSET, DAY, DAY,
                        new SunEvent(DAY.plusHours(17).plusMinutes(22).plusSeconds(30), "서울", 37.56, 126.97)));
        var sent = http.sentRequest();
        assertThat(sent.method()).isEqualTo("GET");
        assertThat(sent.uri().getPath()).isEqualTo("/sun/getLCRiseSetInfo");
        assertThat(sent.uri().getRawQuery()).contains("locdate=20261115", "latitude=37.57", "longitude=126.98",
                "dnYn=Y", "serviceKey=private%2Bkey");
        assertThat(sent.timeout()).contains(Duration.ofSeconds(2));
    }

    @Test
    void marksNoEventsWhenOneTimeIsMissingAndTheOtherIsInvalid() throws Exception {
        String item = ITEM.replace("<sunrise>0711 </sunrise>", "").replace("172230", "2599");
        http.respond(200, success(item), Map.of());

        var result = client.fetchSunTimes(REQUEST);

        assertThat(result.complete()).isFalse();
        assertThat(result.values()).isEmpty();
    }

    @Test
    void marksAnEmptyListIncomplete() throws Exception {
        http.respond(200, success(""), Map.of());

        assertThat(client.fetchSunTimes(REQUEST)).isEqualTo(new WeatherProvider.Result(List.of(), false));
    }

    @ParameterizedTest
    @CsvSource({"sunrise,0711,SUNSET", "sunset,172230,SUNRISE"})
    void retainsValidEventIfItsCounterpartIsMissing(String tag, String rawTime, WeatherField remaining)
            throws Exception {
        String element = "<%s>%s".formatted(tag, rawTime);
        http.respond(200, success(ITEM.replace(element, "<" + tag + ">")), Map.of());

        var partial = client.fetchSunTimes(REQUEST);

        assertThat(partial.complete()).isFalse();
        assertThat(partial.values()).extracting(WeatherDatum::field).containsExactly(remaining);
    }

    @Test
    void missingCredentialsAreAProviderWideFailureAndSkipTransport() {
        var unauthenticated = http.constructClient(() -> new KasiSunTimesClient(" ", "https://stub.invalid/sun/"));

        assertThatThrownBy(() -> unauthenticated.fetchSunTimes(REQUEST))
                .isInstanceOfSatisfying(WeatherProviderException.class, exception -> {
                    assertThat(exception.reason()).isEqualTo(Reason.AUTHENTICATION);
                    assertThat(exception.isProviderWide()).isTrue();
                    assertThat(exception.retryAfterSeconds()).isZero();
                });
        http.verifyNoRequests();
    }

    @Test
    void encodesRawCredentialsWithoutChangingPlusSign() throws Exception {
        var rawKeyClient = http.constructClient(
                () -> new KasiSunTimesClient("private+key", "https://stub.invalid/sun/"));
        http.respond(200, success(ITEM), Map.of());

        assertThat(rawKeyClient.fetchSunTimes(REQUEST).complete()).isTrue();
        assertThat(http.sentRequest().uri().getRawQuery()).contains("serviceKey=private%2Bkey");
    }

    @ParameterizedTest
    @MethodSource("invalidPayloads")
    void rejectsInvalidPayloads(String xml) throws Exception {
        http.respond(200, xml, Map.of());

        assertFailure(REQUEST, Reason.INVALID_RESPONSE, false, 300);
    }

    @ParameterizedTest
    @ValueSource(strings = {"37.5", "91,126", "37,-181", "37,126,0"})
    void rejectsInvalidCoordinatesWithoutCallingTransport(String location) {
        assertFailure(new Request(WeatherSource.SUN, location, DAY), Reason.INVALID_RESPONSE, false, 300);
        http.verifyNoRequests();
    }

    @Test
    void rejectsOtherSourceWithoutCallingTransport() {
        assertFailure(new Request(WeatherSource.AIR, REQUEST.location(), DAY), Reason.INVALID_RESPONSE, false, 300);
        http.verifyNoRequests();
    }

    @ParameterizedTest
    @CsvSource({"401,AUTHENTICATION", "403,AUTHENTICATION", "503,UNAVAILABLE"})
    void translatesHttpStatusAndRetryDelay(int status, Reason expected) throws Exception {
        http.respond(status, UPSTREAM_SECRET, Map.of("Retry-After", List.of("425")));

        assertFailure(REQUEST, expected, true, 425);
    }

    @ParameterizedTest
    @CsvSource({"resultCode,20,AUTHENTICATION,true", "returnReasonCode,30,AUTHENTICATION,true",
            "resultCode,03,UNAVAILABLE,false", "returnReasonCode,02,UNAVAILABLE,false",
            "resultCode,99,UNAVAILABLE,true"})
    void acceptsBothProviderErrorEnvelopes(String element, String code, Reason expected, boolean providerWide)
            throws Exception {
        http.respond(200, "<response><%s>%s</%s></response>".formatted(element, code, element), Map.of());

        assertFailure(REQUEST, expected, providerWide, 300);
    }

    @ParameterizedTest
    @MethodSource("transportFailures")
    void distinguishesTimeoutInterruptionAndNetworkFailure(Exception failure, Reason expected, boolean providerWide)
            throws Exception {
        http.failWith(failure);
        try {
            assertFailure(REQUEST, expected, providerWide, 300);
            assertThat(Thread.currentThread().isInterrupted()).isEqualTo(expected == Reason.INTERRUPTED);
        } finally {
            Thread.interrupted();
        }
    }

    private void assertFailure(Request request, Reason reason, boolean providerWide, long retrySeconds) {
        assertThatThrownBy(() -> client.fetchSunTimes(request))
                .isInstanceOfSatisfying(WeatherProviderException.class, exception -> {
                    assertThat(exception.reason()).isEqualTo(reason);
                    assertThat(exception.isProviderWide()).isEqualTo(providerWide);
                    assertThat(exception.retryAfterSeconds()).isEqualTo(retrySeconds);
                    assertThat(exception.getMessage()).doesNotContain(UPSTREAM_SECRET, "private+key");
                    assertThat(exception.getCause()).isNull();
                });
    }

    private static Stream<String> invalidPayloads() {
        return Stream.of(success(ITEM + ITEM), success(ITEM.replace("20261115", "20261114")),
                success(ITEM.replace("0711", "1822")), success(ITEM.replace("20261115", "20260230")),
                "<response><malformed>",
                "<!DOCTYPE response [<!ENTITY greeting 'unexpected'>]><response>&greeting;</response>");
    }

    private static Stream<Arguments> transportFailures() {
        return Stream.of(
                Arguments.of(new InterruptedException(UPSTREAM_SECRET), Reason.INTERRUPTED, false),
                Arguments.of(new HttpTimeoutException(UPSTREAM_SECRET), Reason.TIMEOUT, false),
                Arguments.of(new IOException(UPSTREAM_SECRET), Reason.UNAVAILABLE, true));
    }

    private static String success(String items) {
        return "<response><header><resultCode>00</resultCode></header><body><items>"
                + items + "</items></body></response>";
    }
}
