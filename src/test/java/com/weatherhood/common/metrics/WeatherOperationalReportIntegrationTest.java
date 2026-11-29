package com.weatherhood.common.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.weatherhood.TestcontainersConfiguration;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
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

    @Test
    void countsSupplyStartsWithinWindowAndUsesOnlyCompletedAttemptsInRates() throws IOException {
        setEpoch("48 hours");
        addAttempt("192 hours", "SUCCESS", null, null);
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
                .containsEntry("retry_coverage", "PARTIAL").containsEntry("collection_coverage", "FULL");
        assertThat(findRow(rows, "7d", "source", "AIR")).containsEntry("calls", 0L)
                .containsEntry("collection_coverage", "PARTIAL").containsEntry("failure_pct", null)
                .containsEntry("retry_success_pct", null);
        assertThat(rows).filteredOn(row -> row.get("period").equals("24h") && row.get("source").equals("ALL"))
                .anySatisfy(row -> assertThat(row).containsEntry("provider", "kma").containsEntry("calls", 4L));
    }

    @Test
    void countsOnlyRecordedFinalHttpResponsesPerPathAcrossRollingBoundaries() throws IOException {
        setEpoch("48 hours");
        addResponse(TODAY, 503, "49 hours");
        addResponse(TODAY, 503, "25 hours");
        addResponse(TODAY, 503, "24 hours");
        addResponse(TODAY, 200, "2 hours");
        addResponse(TODAY, 404, "1 hour");
        addResponse(TODAY, 500, "1 hour");
        addResponse(TODAY, 503, "0 seconds");
        addResponse(WEEKLY, 503, "2 hours");
        jdbc.sql("""
                insert into weather_api_response_count(day, endpoint, status, requests)
                values (current_date, ?, 503, 100)
                on conflict(day, endpoint, status) do update set requests = 100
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

    private Long addAttempt(String age, String outcome, String reason, Long retryOf) {
        return jdbc.sql("""
                insert into weather_collection_attempt
                    (provider, source, location, issued, started_at, finished_at, outcome, failure_reason,
                     retry_of_attempt_id)
                select 'kma', 'SHORT', 'metrics-report', now(),
                       now() - cast(? as interval),
                       case when cast(? as text) is not null then now() - interval '1 second' end,
                       ?, ?, ?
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
        jdbc.sql("update weather_metrics_epoch set available_since = now() - cast(? as interval) where version = 9")
                .param(age).update();
    }

    private List<Map<String, Object>> readReport(String fileName) throws IOException {
        return jdbc.sql(Files.readString(Path.of("deploy", "metrics", fileName + ".sql"))).query().listOfRows();
    }

    private Map<String, Object> findRow(List<Map<String, Object>> rows, String period, String dimension, String value) {
        return rows.stream().filter(row -> row.get("period").equals(period) && row.get(dimension).equals(value))
                .findFirst().orElseThrow();
    }
}
