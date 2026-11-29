package com.weatherhood.common.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.weatherhood.TestcontainersConfiguration;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Import(TestcontainersConfiguration.class)
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Transactional
class WeatherOperationalReportIntegrationTest {
    private static final String TODAY = "/api/v1/weather/today";
    private static final String WEEKLY = "/api/v1/weather/weekly";
    private static final String TIMELINE = "/api/v1/weather/timeline";

    @Autowired
    JdbcClient jdbc;
    @Autowired
    DataSource dataSource;
    @Autowired
    WeatherMetricsCoverage coverage;
    @LocalServerPort
    int port;

    @Test
    void countsSupplyStartsWithinWindowAndUsesOnlyCompletedAttemptsInRates() throws IOException {
        setEpoch("48 hours");
        populateHeartbeat();
        addAttempt("192 hours", "SUCCESS", null, null);
        jdbc.sql("""
                insert into weather_metrics_legacy_collection(provider, source, first_attempt)
                values ('kma', 'SHORT', now() - interval '192 hours')
                """).update();
        long firstTimeout = addAttempt("25 hours", "FAILURE", "TIMEOUT", null);
        long secondTimeout = addAttempt("26 hours", "FAILURE", "TIMEOUT", null);
        long thirdTimeout = addAttempt("27 hours", "FAILURE", "TIMEOUT", null);
        addAttempt("24 hours", "PARTIAL", null, firstTimeout);
        addAttempt("1 hour", "SUCCESS", null, secondTimeout);
        addAttempt("1 hour", null, null, thirdTimeout);
        addAttempt("1 hour", "FAILURE", "TIMEOUT", null);
        addAttempt("0 seconds", "SUCCESS", null, null);

        var rows = readReport("weather-supply");
        var shortDay = findRow(rows, "24h", "source", "SHORT");
        assertThat(shortDay).containsEntry("calls", 4L).containsEntry("completed", 3L)
                .containsEntry("partial", 1L).containsEntry("unfinished", 1L)
                .containsEntry("failures", 1L).containsEntry("timeouts", 1L)
                .containsEntry("retry_calls", 3L).containsEntry("retry_completed", 2L)
                .containsEntry("retry_successes", 1L).containsEntry("retry_success_pct", new BigDecimal("50.00"))
                .containsEntry("failure_pct", new BigDecimal("33.33"))
                .containsEntry("timeout_pct", new BigDecimal("33.33"))
                .containsEntry("retry_coverage", "FULL");

        var shortWeek = findRow(rows, "7d", "source", "SHORT");
        assertThat(shortWeek).containsEntry("calls", 7L).containsEntry("timeouts", 4L)
                .containsEntry("retry_coverage", "PARTIAL").containsEntry("collection_coverage", "PARTIAL");
        assertThat(((java.sql.Timestamp) shortWeek.get("collection_since")).toInstant())
                .isBefore(((java.sql.Timestamp) shortWeek.get("window_start")).toInstant());
        assertThat(findRow(rows, "7d", "source", "AIR")).containsEntry("calls", 0L)
                .containsEntry("collection_coverage", "PARTIAL").containsEntry("failure_pct", null)
                .containsEntry("retry_success_pct", null);
        assertThat(rows).filteredOn(row -> row.get("period").equals("24h") && row.get("source").equals("ALL"))
                .anySatisfy(row -> assertThat(row).containsEntry("provider", "kma").containsEntry("calls", 4L));
    }

    @Test
    void legacyRetrySuccessDoesNotEnterTheCurrentSuccessRate() throws IOException {
        setEpoch("48 hours");
        populateHeartbeat();
        long parent = addAttempt("2 hours", "FAILURE", "TIMEOUT", null);
        long legacy = addAttempt("1 hour", "SUCCESS", null, parent);
        jdbc.sql("update weather_collection_attempt set outcome_policy = null where id = ?").param(legacy).update();

        var result = findRow(readReport("weather-supply"), "24h", "source", "SHORT");
        assertThat(result).containsEntry("retry_completed", 1L).containsEntry("legacy_retry_completed", 1L)
                .containsEntry("legacy_retry_successes", 1L).containsEntry("retry_rate_denominator", 0L)
                .containsEntry("retry_successes", 0L).containsEntry("retry_success_pct", null);

        long currentParent = addAttempt("45 minutes", "FAILURE", "TIMEOUT", null);
        addAttempt("30 minutes", "PARTIAL", null, currentParent);
        result = findRow(readReport("weather-supply"), "24h", "source", "SHORT");
        assertThat(result).containsEntry("retry_completed", 2L).containsEntry("legacy_retry_completed", 1L)
                .containsEntry("retry_rate_denominator", 1L).containsEntry("retry_successes", 0L)
                .containsEntry("retry_success_pct", new BigDecimal("0.00"));
    }

    @Test
    void countsOnlyRecordedFinalHttpResponsesPerPathAcrossRollingBoundaries() throws IOException {
        setEpoch("48 hours");
        populateHeartbeat();
        addResponse(TODAY, 503, "49 hours");
        addResponse(TODAY, 503, "25 hours");
        addResponse(TODAY, 503, "24 hours");
        addResponse(TODAY, 200, "2 hours");
        addResponse(TODAY, 404, "1 hour");
        addResponse(TODAY, 500, "1 hour");
        addResponse(TODAY, 503, "0 seconds");
        addResponse(WEEKLY, 503, "2 hours");
        jdbc.sql("""
                insert into weather_api_response_count(day, endpoint, status, requests, baseline_requests)
                values ((now() at time zone 'Asia/Seoul')::date, ?, 503, 100, 100)
                on conflict(day, endpoint, status) do update set requests = 100, baseline_requests = 100
                """).param(TIMELINE).update();

        var rows = readReport("weather-http");
        assertThat(findRow(rows, "24h", "endpoint", TODAY)).containsEntry("requests", 4L)
                .containsEntry("unavailable", 1L).containsEntry("unavailable_pct", new BigDecimal("25.00"))
                .containsEntry("http_coverage", "FULL");
        assertThat(findRow(rows, "7d", "endpoint", TODAY)).containsEntry("requests", 5L)
                .containsEntry("unavailable", 2L).containsEntry("unavailable_pct", new BigDecimal("40.00"))
                .containsEntry("http_coverage", "PARTIAL");
        assertThat(findRow(rows, "24h", "endpoint", WEEKLY)).containsEntry("requests", 1L)
                .containsEntry("unavailable", 1L);
        assertThat(findRow(rows, "24h", "endpoint", TIMELINE)).containsEntry("requests", 0L)
                .containsEntry("unavailable_pct", null).containsEntry("http_coverage", "FULL");

        setEpoch("0 seconds");
        assertThat(findRow(readReport("weather-http"), "24h", "endpoint", TIMELINE))
                .containsEntry("requests", 0L).containsEntry("unavailable_pct", null)
                .containsEntry("http_coverage", "UNAVAILABLE");
    }

    @Test
    void separatesZeroTrafficFromMissingHeartbeatLostWritesAndLegacyDailyOnlyWrites() throws IOException {
        setEpoch("8 days");
        populateHeartbeat();
        jdbc.sql("""
                insert into weather_api_response_count(day, endpoint, status, requests)
                values ((now() at time zone 'Asia/Seoul')::date, ?, 503, 20)
                """).param(WEEKLY).update();

        var rows = readReport("weather-http");
        assertThat(findRow(rows, "24h", "endpoint", TODAY)).containsEntry("http_coverage", "FULL")
                .containsEntry("requests", 0L).containsEntry("unavailable_pct", null);
        assertThat(findRow(rows, "24h", "endpoint", WEEKLY)).containsEntry("http_coverage", "GAPPED")
                .containsEntry("requests", 0L).containsEntry("untimed_requests_on_overlapping_days", 20L);
        jdbc.sql("""
                delete from weather_metrics_minute
                where minute_at = date_trunc('minute', now() - interval '2 hours', 'UTC')
                """).update();
        rows = readReport("weather-http");
        assertThat(findRow(rows, "24h", "endpoint", TODAY)).containsEntry("http_coverage", "GAPPED")
                .containsEntry("missing_intervals", 1L);

        populateHeartbeat();
        jdbc.sql("""
                insert into weather_metrics_loss(stream, first_at, last_at)
                values ('supply', now() - interval '3 hours', now() - interval '2 hours')
                """).update();
        var supply = findRow(readReport("weather-supply"), "24h", "source", "SHORT");
        assertThat(supply).containsEntry("collection_coverage", "GAPPED").containsEntry("retry_coverage", "GAPPED")
                .containsEntry("missing_intervals", 0L).containsEntry("recorded_loss", true);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void responseReturnsWhileTheMetricsCounterIsLockedAndTimeoutLeavesALossRecord() throws Exception {
        var since = jdbc.sql("select clock_timestamp()").query(OffsetDateTime.class).single();
        try (var lock = dataSource.getConnection(); var statement = lock.createStatement();
             var client = HttpClient.newHttpClient()) {
            lock.setAutoCommit(false);
            try {
                statement.executeUpdate("""
                        insert into weather_api_response_count(day, endpoint, status, requests)
                        values ((now() at time zone 'Asia/Seoul')::date, '/api/v1/weather/today', 404, 0)
                        on conflict (day, endpoint, status) do update set requests = 0
                        """);
                var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + TODAY
                        + "?regionId=unknown-metrics-test")).timeout(Duration.ofSeconds(3)).GET().build();
                assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(404);
                await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                    coverage.recordCoverage();
                    assertThat(jdbc.sql("""
                            select count(*) from weather_metrics_loss where stream='http' and last_at >= ?
                            """).param(since).query(Long.class).single()).isPositive();
                });
                assertThat(jdbc.sql("""
                        select count(*) from weather_api_response_event where endpoint=? and response_at >= ?
                        """).param(TODAY).param(since).query(Long.class).single()).isZero();
            } finally {
                lock.rollback();
            }
        }
        jdbc.sql("delete from weather_metrics_loss where stream='http' and last_at >= ?").param(since).update();
    }

    private void populateHeartbeat() {
        jdbc.sql("""
                insert into weather_metrics_minute(minute_at, seen_at)
                select minute_at, least(minute_at + interval '45 seconds', now() - interval '1 microsecond')
                from generate_series(date_trunc('minute', now() - interval '168 hours', 'UTC'),
                                     date_trunc('minute', now(), 'UTC'), interval '1 minute') as minutes(minute_at)
                on conflict (minute_at) do update set seen_at = excluded.seen_at
                """).update();
    }

    private Long addAttempt(String age, String outcome, String reason, Long retryOf) {
        return jdbc.sql("""
                insert into weather_collection_attempt
                    (provider, source, location, issued, started_at, finished_at, outcome, failure_reason,
                     retry_of_attempt_id, outcome_policy)
                select 'kma', 'SHORT', 'metrics-report', now(),
                       now() - cast(? as interval),
                       case when cast(? as text) is not null then now() - interval '1 second' end,
                       ?, ?, ?, 11
                returning id
                """).param(age).param(outcome).param(outcome).param(reason).param(retryOf).query(Long.class).single();
    }

    private void addResponse(String endpoint, int status, String age) {
        jdbc.sql("""
                insert into weather_api_response_event(response_at, endpoint, status)
                values (now() - cast(? as interval), ?, ?)
                """).param(age).param(endpoint).param(status).update();
    }

    private void setEpoch(String age) {
        jdbc.sql("""
                update weather_metrics_epoch set available_since = now() - cast(? as interval)
                where version in (9, 11)
                """).param(age).update();
    }

    private List<Map<String, Object>> readReport(String fileName) throws IOException {
        return jdbc.sql(Files.readString(Path.of("deploy", "metrics", fileName + ".sql"))).query().listOfRows();
    }

    private Map<String, Object> findRow(List<Map<String, Object>> rows, String period, String dimension, String value) {
        return rows.stream().filter(row -> row.get("period").equals(period) && row.get(dimension).equals(value))
                .findFirst().orElseThrow();
    }
}
