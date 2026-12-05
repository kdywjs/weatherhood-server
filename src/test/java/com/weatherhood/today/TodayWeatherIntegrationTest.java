package com.weatherhood.today;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.when;

import com.weatherhood.TestcontainersConfiguration;
import com.weatherhood.common.response.ApiResponse;
import com.weatherhood.today.client.WeatherNormalizer;
import com.weatherhood.today.client.WeatherProvider;
import com.weatherhood.today.dto.ExactPrecipitation;
import com.weatherhood.today.dto.PollutantReading;
import com.weatherhood.today.dto.PrecipitationRange;
import com.weatherhood.today.dto.SunEvent;
import com.weatherhood.today.dto.WeatherDatum;
import com.weatherhood.today.dto.WeatherField;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.today.entity.WeatherRegion;
import com.weatherhood.today.exception.WeatherProviderException;
import com.weatherhood.today.repository.WeatherRegionRepository;
import com.weatherhood.today.repository.WeatherStore;
import com.weatherhood.today.service.WeatherRequestPlanner;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockReset;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.json.JsonMapper;

@Import(TestcontainersConfiguration.class)
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TodayWeatherIntegrationTest {
    @Autowired
    JdbcClient jdbc;
    @Autowired
    WeatherStore store;
    @Autowired
    WeatherRegionRepository regions;
    @Autowired
    JsonMapper json;
    // Request-triggered background calls can outlive a test method.
    @MockitoBean(reset = MockReset.NONE)
    WeatherProvider provider;
    @MockitoBean
    Clock clock;
    @LocalServerPort
    int port;
    OffsetDateTime now = OffsetDateTime.parse("2026-11-15T12:30:00+09:00");

    @BeforeEach
    void setup() {
        when(clock.instant()).thenReturn(now.toInstant());
        when(clock.getZone()).thenReturn(ZoneOffset.UTC);
        doReturn(new WeatherProvider.Result(List.of(), false)).when(provider).fetchWeatherData(any());
    }

    private void stubProvider(Answer<WeatherProvider.Result> answer) {
        doAnswer(answer).when(provider).fetchWeatherData(any());
    }

    @AfterEach
    void removeTestRegions() {
        regions.deleteAllById(
                List.of("http-partial", "http-historical", "unsupported", "unmapped", "http-sun", "http-sun-partial",
                        "weekly-test", "metrics-test", "timeline-test", "timeout-test", "cache-test", "cache-failed",
                        "forecast-fallback", "last-observation"));
    }

    HttpResponse<String> get(String query) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            return client.send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/weather/today" + query))
                            .GET().build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void servesYesterdayForecastForCurrentHourWhenTodayReleaseOmitsTemperature() throws Exception {
        regions.save(new WeatherRegion("forecast-fallback", "저장 예보", true, 19, 48, null, null));
        var target = now.withMinute(0);
        var yesterday = target.minusDays(1).withHour(23);
        var morning = target.withHour(8);
        store.saveWeatherData(List.of(
                new WeatherDatum(WeatherSource.SHORT, "19,48", WeatherField.TEMPERATURE, target, yesterday, 0.0),
                new WeatherDatum(WeatherSource.SHORT, "19,48", WeatherField.SKY, target, yesterday, "clear")),
                yesterday);
        store.saveWeatherData(List.of(
                new WeatherDatum(WeatherSource.SHORT, "19,48", WeatherField.TEMPERATURE, target, morning, null),
                new WeatherDatum(WeatherSource.SHORT, "19,48", WeatherField.SKY, target, morning, "cloudy")), morning);
        var response = get("?regionId=forecast-fallback");
        assertThat(response.statusCode()).isEqualTo(200);
        var data = json.readTree(response.body()).path("data");
        assertThat(data.at("/current/temperatureC").isNumber()).isTrue();
        assertThat(data.at("/current/temperatureC").asDouble()).isZero();
        assertThat(data.at("/hourly/12:00/temperatureC")).isEqualTo(data.at("/current/temperatureC"));
        assertThat(data.at("/hourly/12:00/sky").asString()).isEqualTo("cloudy");
        assertThat(data.at("/hourly/13:00").isNull()).isTrue();
    }

    @Test
    void returnsLastStoredMeasurementsWithOriginalAirPeriodAfterDayBoundary() throws Exception {
        regions.save(new WeatherRegion("last-observation", "마지막 관측", true, 18, 49, "pm10-old", "pm25-old"));
        var measured = now.minusDays(3).withMinute(0);
        var pm10 = new PollutantReading(0.0, "good", measured.minusHours(1), measured);
        store.saveWeatherData(List.of(
                new WeatherDatum(WeatherSource.AIR, "pm10-old", WeatherField.PM10, measured, measured, pm10),
                new WeatherDatum(WeatherSource.OBSERVATION, "18,49", WeatherField.TEMPERATURE, measured, measured, 4.5)),
                measured);

        var response = get("?regionId=last-observation");
        assertThat(response.statusCode()).isEqualTo(200);
        var data = json.readTree(response.body()).path("data");
        assertThat(data.at("/current/temperatureC").asDouble()).isEqualTo(4.5);
        var reading = data.at("/current/airQuality/pm10");
        assertThat(reading.path("concentration").isNumber()).isTrue();
        assertThat(reading.path("concentration").asDouble()).isZero();
        assertThat(OffsetDateTime.parse(reading.path("periodEnd").asString()).toInstant())
                .isEqualTo(measured.toInstant());
        assertThat(data.at("/hourly/12:00").isNull()).isTrue();
        assertThat(response.body()).doesNotContain("\"issued\"", "\"collected\"", "\"source\"");
    }

    @Test
    void weeklyForecastUsesOnlyAvailableDatesAndPreservesHalfDays() throws Exception {
        regions.save(new WeatherRegion("weekly-test", "주간 테스트", true, 19, 31, null, null));
        var target = now.plusDays(1).withHour(9).withMinute(0);
        stubProvider(invocation -> {
            WeatherProvider.Request request = invocation.getArgument(0);
            return new WeatherProvider.Result(List.of(
                    new WeatherDatum(request.source(), request.location(), WeatherField.MIN, target,
                            request.release(), 0.0),
                    new WeatherDatum(request.source(), request.location(), WeatherField.SKY, target,
                            request.release(), "clear"),
                    new WeatherDatum(request.source(), request.location(), WeatherField.PRECIPITATION_TYPE,
                            target.plusHours(6), request.release(), "rain"),
                    new WeatherDatum(request.source(), request.location(), WeatherField.SKY,
                            target.plusDays(1).withHour(12), request.release(), "clear")), true);
        });
        try (var client = HttpClient.newHttpClient()) {
            var uri = URI.create("http://localhost:" + port + "/api/v1/weather/weekly?regionId=weekly-test");
            var response = client.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            var days = json.readTree(response.body()).at("/data/daily");
            assertThat(days.size()).isEqualTo(2);
            var day = days.get(0);
            assertThat(day.path("date").asString()).isEqualTo("2026-11-16");
            assertThat(day.path("temperatureMinC").asDouble()).isZero();
            assertThat(day.path("temperatureMaxC").isNull()).isTrue();
            assertThat(day.at("/morning/sky").asString()).isEqualTo("clear");
            assertThat(day.at("/morning/precipitationType").isNull()).isTrue();
            assertThat(day.at("/afternoon/precipitationType").asString()).isEqualTo("rain");
            var afternoonOnly = days.get(1);
            assertThat(afternoonOnly.path("date").asString()).isEqualTo("2026-11-17");
            assertThat(afternoonOnly.path("morning").isNull()).isTrue();
            assertThat(afternoonOnly.at("/afternoon/forecastAt").asString()).isEqualTo("2026-11-17T12:00:00+09:00");
            assertThat(afternoonOnly.at("/afternoon/sky").asString()).isEqualTo("clear");
        }
    }

    @Test
    void collectionFailuresAndWeekly503RateHaveSeparateDenominators() throws Exception {
        regions.save(new WeatherRegion("metrics-test", "수집 테스트", true, 19, 32, null, null));
        String path = "/api/v1/weather/weekly";
        var uri = URI.create("http://localhost:" + port + path + "?regionId=metrics-test");
        var query = jdbc.sql("""
                select coalesce(sum(requests),0) from weather_api_response_count where endpoint=? and status=503
                """).param(path);
        long before = query.query(Long.class).single();
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(uri).GET().build();
            assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(503);
            assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(503);
        }
        await().untilAsserted(() -> assertThat(query.query(Long.class).single()).isEqualTo(before + 2));
        assertThat(jdbc.sql("""
                select count(*) from weather_api_response_event where endpoint=? and status=503
                """).param(path).query(Long.class).single()).isEqualTo(before + 2);
        await().untilAsserted(() -> assertThat(jdbc.sql("""
                select outcome from weather_collection_attempt
                where location='19,32' and failure_reason='NO_DATA' and finished_at >= started_at
                """).query(String.class).list()).containsExactly("FAILURE", "FAILURE"));
        store.saveWeatherData(List.of(new WeatherDatum(WeatherSource.SHORT, "19,32", WeatherField.SKY,
                now.withHour(15), now, "clear")), now);
        var totals = jdbc.sql("""
                select coalesce(sum(requests),0) from weather_api_daily where endpoint=?
                """).param(path);
        long previousTotal = totals.query(Long.class).single();
        try (var client = HttpClient.newHttpClient()) {
            assertThat(client.send(HttpRequest.newBuilder(uri).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
        }
        await().untilAsserted(() -> assertThat(totals.query(Long.class).single()).isEqualTo(previousTotal + 1));
        assertThat(query.query(Long.class).single()).isEqualTo(before + 2);
        assertThat(jdbc.sql("select count(*) from weather_collection_attempt where location='19,32'")
                .query(Long.class).single()).isEqualTo(2);
    }

    @Test
    void timelineUsesSelectedDateForHoursAndDailyInformation() throws Exception {
        regions.save(new WeatherRegion("timeline-test", "타임라인 테스트", true, 19, 33, null, null, 36.1, 126.2));
        var midnight = now.plusDays(1).withHour(0).withMinute(0);
        stubProvider(invocation -> {
            WeatherProvider.Request request = invocation.getArgument(0);
            if (request.source() == WeatherSource.SUN) {
                return new WeatherProvider.Result(sunData(request.location(), midnight), true);
            }
            if (request.source() != WeatherSource.SHORT) {
                return new WeatherProvider.Result(List.of(), false);
            }
            return new WeatherProvider.Result(List.of(
                    new WeatherDatum(request.source(), request.location(), WeatherField.TEMPERATURE, midnight,
                            request.release(), 9.0),
                    new WeatherDatum(request.source(), request.location(), WeatherField.MIN, midnight,
                            request.release(), 4.0)), true);
        });
        String base = "http://localhost:" + port + "/api/v1/weather/timeline?regionId=timeline-test&date=";
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(HttpRequest.newBuilder(URI.create(base + "2026-11-16")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            var result = json.readTree(response.body()).path("data");
            assertThat(result.path("hourly").size()).isEqualTo(24);
            assertThat(result.at("/hourly/00:00/temperatureC").asDouble()).isEqualTo(9);
            assertThat(result.at("/hourly/23:00").isNull()).isTrue();
            assertThat(result.at("/daily/temperatureMinC").asDouble()).isEqualTo(4);
            assertThat(result.at("/daily/sunriseAt").asString()).startsWith("2026-11-16T07:11");
            assertThat(result.has("current")).isFalse();
            for (String date : List.of("2026-11-14", "2026-11-18")) {
                assertThat(client.send(HttpRequest.newBuilder(URI.create(base + date)).GET().build(),
                        HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(422);
            }
            assertThat(client.send(HttpRequest.newBuilder(URI.create(base + "2026-02-30")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(400);
        }
    }

    @Test
    void cachedTimelineRespondsWhileProviderRefreshIsBlocked() throws Exception {
        regions.save(new WeatherRegion("cache-test", "캐시 테스트", true, 19, 37, null, null));
        var target = now.plusDays(1).withHour(12).withMinute(0);
        store.saveWeatherData(List.of(new WeatherDatum(WeatherSource.SHORT, "19,37", WeatherField.TEMPERATURE,
                target, now.minusHours(3), 10.0)), now);
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        stubProvider(invocation -> {
            WeatherProvider.Request request = invocation.getArgument(0);
            if (request.source() != WeatherSource.SHORT) {
                return new WeatherProvider.Result(List.of(), false);
            }
            started.countDown();
            resume.await();
            return new WeatherProvider.Result(List.of(new WeatherDatum(request.source(), request.location(),
                    WeatherField.TEMPERATURE, target, request.release(), 13.0)), true);
        });
        var uri = URI.create("http://localhost:" + port + "/api/v1/weather/timeline?regionId=cache-test&date="
                + target.toLocalDate());
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(uri).GET().build();
            var response = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            try {
                assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(json.readTree(response.get(2, TimeUnit.SECONDS).body())
                        .at("/data/hourly/12:00/temperatureC").asDouble()).isEqualTo(10);
            } finally {
                resume.countDown();
            }
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                    assertThat(store.findWeatherData(Set.of("19,37"), target, target.plusHours(1)).getFirst().value())
                            .isEqualTo(13.0));
        }
    }

    @Test
    void failedBackgroundRefreshDoesNotCountAsTimeline503() throws Exception {
        regions.save(new WeatherRegion("cache-failed", "갱신 실패 테스트", true, 19, 38, null, null));
        var target = now.plusDays(1).withHour(12).withMinute(0);
        store.saveWeatherData(List.of(new WeatherDatum(WeatherSource.SHORT, "19,38", WeatherField.TEMPERATURE,
                target, now.minusHours(3), 10.0)), now);
        var since = jdbc.sql("select clock_timestamp()").query(OffsetDateTime.class).single();
        var uri = URI.create("http://localhost:" + port + "/api/v1/weather/timeline?regionId=cache-failed&date="
                + target.toLocalDate());
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(json.readTree(response.body()).at("/data/hourly/12:00/temperatureC").asDouble()).isEqualTo(10);
        }

        await().untilAsserted(() -> assertThat(jdbc.sql("""
                select outcome from weather_collection_attempt
                where location='19,38' and source='SHORT' and failure_reason='NO_DATA'
                """).query(String.class).list()).containsExactly("FAILURE"));
        await().untilAsserted(() -> assertThat(jdbc.sql("""
                select status from weather_api_response_event
                where endpoint='/api/v1/weather/timeline' and response_at >= ?
                """).param(since).query(Integer.class).list()).containsExactly(200));
    }

    @Test
    void coldTimeoutSchedulesOneSharedRetryAndWarmsTimelineWithoutPolling() throws Exception {
        regions.save(new WeatherRegion("timeout-test", "재시도 테스트", true, 19, 36, null, null));
        var calls = new AtomicInteger();
        var target = now.plusDays(1).withHour(12).withMinute(0);
        stubProvider(invocation -> {
            WeatherProvider.Request request = invocation.getArgument(0);
            if (request.source() != WeatherSource.SHORT) {
                return new WeatherProvider.Result(List.of(), false);
            }
            if (calls.incrementAndGet() == 1) {
                throw new WeatherProviderException(
                        WeatherProviderException.Reason.TIMEOUT, false, 300);
            }
            var value = new WeatherDatum(request.source(), request.location(), WeatherField.TEMPERATURE,
                    target, request.release(), 11.0);
            return new WeatherProvider.Result(List.of(value), true);
        });
        var uri = URI.create("http://localhost:" + port + "/api/v1/weather/timeline?regionId=timeout-test&date="
                + target.toLocalDate());
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(uri).GET().build();
            var first = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(first.statusCode()).isEqualTo(503);
            long retryAfter = first.headers().firstValueAsLong("Retry-After").orElseThrow();
            assertThat(retryAfter).isBetween(1L, 12L);
            assertThat(json.readTree(first.body()).at("/error/retryAfterSeconds").asLong()).isEqualTo(retryAfter);
            assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(503);
            assertThat(calls.get()).isOne();
            await().atMost(Duration.ofSeconds(12)).untilAsserted(() ->
                    assertThat(store.findWeatherData(Set.of("19,36"), target, target.plusHours(1))).hasSize(1));
            assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
            assertThat(calls.get()).isEqualTo(2);
        }

        await().untilAsserted(() -> assertThat(jdbc.sql("""
                select original.failure_reason
                from weather_collection_attempt retry
                join weather_collection_attempt original on original.id=retry.retry_of_attempt_id
                where retry.location='19,36' and retry.source='SHORT' and retry.outcome='SUCCESS'
                    and original.provider=retry.provider and original.source=retry.source
                    and original.location=retry.location and original.issued=retry.issued
                """).query(String.class).list()).containsExactly("TIMEOUT"));
    }

    @Test
    void nationwideSeedHasOpaqueIdsAndGridMapping() {
        var rows = regions.findAll();
        assertThat(rows).hasSize(3565);
        assertThat(rows).allSatisfy(r -> {
            assertThat(r.id()).matches("[0-9a-f-]{36}");
            assertThat(r.grid()).isNotNull();
            assertThat(r.pm10Station()).isNotBlank();
        });
        assertThat(rows.stream().map(WeatherRegion::grid).distinct().count()).isLessThan(rows.size());
    }

    @Test
    void upsertIsAtomicByIssueAndMissingNeverOverwrites() {
        OffsetDateTime target = now.withHour(18).withMinute(0);
        store.saveWeatherData(
                List.of(new WeatherDatum(WeatherSource.ULTRA, "test-grid", WeatherField.TEMPERATURE, target, now,
                        15.0)), now);
        store.saveWeatherData(
                List.of(new WeatherDatum(WeatherSource.ULTRA, "test-grid", WeatherField.TEMPERATURE, target,
                        now.minusHours(1), 30.0)), now.plusSeconds(1));
        store.saveWeatherData(
                List.of(new WeatherDatum(WeatherSource.ULTRA, "test-grid", WeatherField.TEMPERATURE, target,
                        now.plusHours(1), null)), now.plusSeconds(2));
        var rows = store.findWeatherData(Set.of("test-grid"), target, target.plusHours(1));
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().value()).isEqualTo(15.0);
        store.saveWeatherData(
                List.of(new WeatherDatum(WeatherSource.OBSERVATION, "test-grid", WeatherField.TEMPERATURE, target,
                        target, 12.0)), target);
        assertThat(store.findWeatherData(Set.of("test-grid"), target, target.plusHours(1))).hasSize(2);
    }

    @Test
    void apiReturnsTwentyFourKeysNullsAndNoInternalMetadata() throws Exception {
        regions.save(new WeatherRegion("http-partial", "테스트 지역", true, 61, 128, null, null));
        OffsetDateTime t = now.withMinute(0);
        store.saveWeatherData(
                List.of(new WeatherDatum(WeatherSource.OBSERVATION, "61,128", WeatherField.TEMPERATURE, t, t, 0.0)),
                now);
        var response = get("?regionId=http-partial");
        assertThat(response.statusCode()).isEqualTo(200);
        var envelope = json.readTree(response.body());
        assertThat(envelope.size()).isEqualTo(2);
        assertThat(envelope.path("error").isNull()).isTrue();
        var root = envelope.path("data");
        assertThat(root.path("hourly").size()).isEqualTo(24);
        assertThat(root.path("hourly").path("00:00").isNull()).isTrue();
        assertThat(root.path("current").path("temperatureC").asDouble()).isZero();
        assertThat(response.body()).doesNotContain("generatedAt", "status", "issues", "hasStaleData", "authKey",
                "serviceKey");
        assertThat(root.size()).isEqualTo(6);
    }

    @Test
    void errorsDistinguishInputUnknownUnsupportedAndUnavailable() throws Exception {
        var since = jdbc.sql("select clock_timestamp()").query(OffsetDateTime.class).single();
        assertThat(get("").statusCode()).isEqualTo(400);
        assertThat(get("?regionId=").statusCode()).isEqualTo(400);
        assertThat(get("?regionId=a&regionId=b").statusCode()).isEqualTo(400);
        assertThat(get("?regionId=missing").statusCode()).isEqualTo(404);
        regions.save(new WeatherRegion("unsupported", "테스트", false, null, null, null, null));
        assertThat(get("?regionId=unsupported").statusCode()).isEqualTo(422);
        regions.save(new WeatherRegion("unmapped", "테스트", true, null, null, null, null));
        var response = get("?regionId=unmapped");
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).contains("WEATHER_UNAVAILABLE", "\"retryAfterSeconds\":null");
        await().untilAsserted(() -> assertThat(jdbc.sql("""
                select status from weather_api_response_event
                where endpoint='/api/v1/weather/today' and response_at >= ?
                """).param(since).query(Integer.class).list()).containsExactlyInAnyOrder(400, 400, 400, 404, 422, 503));
    }

    @Test
    void collectionStateAndDailyQuotaSurviveServiceInstances() {
        store.recordCollectionAttempt("test-state", now, now.plusMinutes(5), false);
        assertThat(store.findNextAttemptTime("test-state").toInstant()).isEqualTo(now.plusMinutes(5).toInstant());
        assertThat(store.tryReserveProviderCall("test", now.toLocalDate(), 2)).isTrue();
        assertThat(store.tryReserveProviderCall("test", now.toLocalDate(), 2)).isTrue();
        assertThat(store.tryReserveProviderCall("test", now.toLocalDate(), 2)).isFalse();
    }

    @Test
    void separatedPrecipitationDtosPreserveExactAndRangeContracts() {
        var exact = json.readTree(json.writeValueAsString(
                ApiResponse.success(new ExactPrecipitation(0, now.minusHours(1), now))));
        assertThat(exact.path("error").isNull()).isTrue();
        assertThat(exact.path("data").size()).isEqualTo(5);
        assertThat(exact.path("data").path("kind").asString()).isEqualTo("exact");
        assertThat(exact.path("data").path("value").asDouble()).isZero();
        assertThat(exact.path("data").path("periodEnd").asString()).isEqualTo("2026-11-15T12:30:00+09:00");

        var range = json.readTree(json.writeValueAsString(
                ApiResponse.success(new PrecipitationRange(0, 1.0, true, false, now.minusHours(1), now))));
        assertThat(range.path("data").size()).isEqualTo(8);
        assertThat(range.path("data").path("kind").asString()).isEqualTo("range");
        assertThat(range.path("data").path("lowerInclusive").asBoolean()).isTrue();
        assertThat(range.path("data").path("upperInclusive").asBoolean()).isFalse();
        assertThat(range.path("data").has("value")).isFalse();
    }

    @Test
    void afternoonColdRequestPersistsHistoricalSkyAndDailyForecastFromProviderItems() throws Exception {
        OffsetDateTime afternoon = now.withHour(18);
        when(clock.instant()).thenReturn(afternoon.toInstant());
        regions.save(new WeatherRegion("http-historical", "과거 보충 테스트", true, 62, 129, null, null));
        OffsetDateTime previousRelease = afternoon.withHour(0).withMinute(0).minusHours(1);
        var items = json.readTree("""
                [{"baseDate":"20261114","baseTime":"2300","fcstDate":"20261115","fcstTime":"0000",
                  "category":"SKY","fcstValue":"4"},
                 {"baseDate":"20261114","baseTime":"2300","fcstDate":"20261115","fcstTime":"0000",
                  "category":"POP","fcstValue":"60"},
                 {"baseDate":"20261114","baseTime":"2300","fcstDate":"20261115","fcstTime":"0600",
                  "category":"TMN","fcstValue":"5"},
                 {"baseDate":"20261114","baseTime":"2300","fcstDate":"20261115","fcstTime":"1500",
                  "category":"TMX","fcstValue":"18"}]
                """);
        stubProvider(invocation -> {
            WeatherProvider.Request request = invocation.getArgument(0);
            if (request.source() == WeatherSource.SHORT && request.location().equals("62,129")
                    && request.release().isEqual(previousRelease)) {
                return new WeatherProvider.Result(WeatherNormalizer.normalizeKmaItems(request.source(),
                        request.location(), items), true);
            }
            return new WeatherProvider.Result(List.of(), false);
        });
        for (int attempt = 0; attempt < 2; attempt++) {
            var response = get("?regionId=http-historical");
            assertThat(response.statusCode()).isEqualTo(200);
            var data = json.readTree(response.body()).path("data");
            assertThat(data.path("hourly").path("00:00").path("sky").asString()).isEqualTo("cloudy");
            assertThat(data.path("hourly").path("00:00").has("empty")).isFalse();
            assertThat(data.path("daily").path("temperatureMinC").asDouble()).isEqualTo(5);
            assertThat(data.path("daily").path("temperatureMaxC").asDouble()).isEqualTo(18);
        }
        assertThat(store.findWeatherData(Set.of("62,129"), afternoon.withHour(0).withMinute(0),
                afternoon.withHour(0).withMinute(0).plusDays(1))).hasSize(4);
    }

    @Test
    void sunTimesAreReusedAllDayAndRequestedAgainForNextDate() throws Exception {
        var region = regions.save(new WeatherRegion("http-sun", "일출 테스트", true, null, null, null, null,
                37.5841367, 126.9706519));
        var calls = new AtomicInteger();
        stubProvider(invocation -> {
            WeatherProvider.Request request = invocation.getArgument(0);
            assertThat(request.source()).isEqualTo(WeatherSource.SUN);
            calls.incrementAndGet();
            return new WeatherProvider.Result(sunData(region.sunLocation(), request.release()), true);
        });
        var first = get("?regionId=http-sun");
        assertThat(first.statusCode()).isEqualTo(200);
        var daily = json.readTree(first.body()).path("data").path("daily");
        assertThat(daily.path("sunriseAt").asString()).isEqualTo("2026-11-15T07:11:00+09:00");
        assertThat(daily.path("sunsetAt").asString()).isEqualTo("2026-11-15T17:22:00+09:00");
        assertThat(first.body()).doesNotContain("referenceLocation", "referenceLatitude", "referenceLongitude");
        when(clock.instant()).thenReturn(now.withHour(23).withMinute(59).toInstant());
        assertThat(get("?regionId=http-sun").statusCode()).isEqualTo(200);
        assertThat(calls.get()).isEqualTo(1);
        OffsetDateTime midnight = now.withHour(0).withMinute(0);
        var saved = store.findWeatherData(Set.of(region.sunLocation()), midnight, midnight.plusDays(1));
        assertThat(saved).hasSize(2);
        assertThat(((SunEvent) saved.getFirst().value()).referenceLocation()).isEqualTo("서울");
        // 저장값만으로 완료 판정하므로 프로세스가 재시작되어도 추가 호출이 필요 없다.
        assertThat(new WeatherRequestPlanner().planRequests(region, now.toLocalDate(), now, saved)).isEmpty();
        when(clock.instant()).thenReturn(midnight.plusDays(1).toInstant());
        var next = get("?regionId=http-sun");
        assertThat(json.readTree(next.body()).path("data").path("daily").path("sunriseAt").asString())
                .isEqualTo("2026-11-16T07:11:00+09:00");
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void partialSunTimesRetryAfterFiveMinutesAndThenStopForTheDay() throws Exception {
        var region = regions.save(new WeatherRegion("http-sun-partial", "일출 부분 테스트", true,
                null, null, null, null, 35.1, 129.1));
        var calls = new AtomicInteger();
        stubProvider(invocation -> {
            WeatherProvider.Request request = invocation.getArgument(0);
            var data = sunData(region.sunLocation(), request.release());
            return calls.incrementAndGet() == 1
                    ? new WeatherProvider.Result(List.of(data.getFirst()), false)
                    : new WeatherProvider.Result(List.of(data.getLast()), false);
        });
        var first = json.readTree(get("?regionId=http-sun-partial").body()).path("data").path("daily");
        assertThat(first.path("sunriseAt").isNull()).isFalse();
        assertThat(first.path("sunsetAt").isNull()).isTrue();
        when(clock.instant()).thenReturn(now.plusMinutes(4).toInstant());
        assertThat(get("?regionId=http-sun-partial").statusCode()).isEqualTo(200);
        assertThat(calls.get()).isEqualTo(1);
        when(clock.instant()).thenReturn(now.plusMinutes(5).toInstant());
        var immediate = json.readTree(get("?regionId=http-sun-partial").body()).path("data").path("daily");
        assertThat(immediate.path("sunsetAt").isNull()).isTrue();
        await().atMost(Duration.ofSeconds(4)).untilAsserted(() ->
                assertThat(json.readTree(get("?regionId=http-sun-partial").body())
                        .at("/data/daily/sunsetAt").isNull()).isFalse());
        var completed = json.readTree(get("?regionId=http-sun-partial").body()).path("data").path("daily");
        assertThat(completed.path("sunriseAt").isNull()).isFalse();
        assertThat(completed.path("sunsetAt").isNull()).isFalse();
        when(clock.instant()).thenReturn(now.plusHours(3).toInstant());
        get("?regionId=http-sun-partial");
        assertThat(calls.get()).isEqualTo(2);
    }

    private List<WeatherDatum> sunData(String location, OffsetDateTime midnight) {
        return List.of(new WeatherDatum(WeatherSource.SUN, location, WeatherField.SUNRISE, midnight, midnight,
                        new SunEvent(midnight.withHour(7).withMinute(11), "서울", 37.566666, 126.983333)),
                new WeatherDatum(WeatherSource.SUN, location, WeatherField.SUNSET, midnight, midnight,
                        new SunEvent(midnight.withHour(17).withMinute(22), "서울", 37.566666, 126.983333)));
    }

}
