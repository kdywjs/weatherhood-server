package com.weatherhood.common.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.OffsetDateTime;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;

/** JDBC 대역으로 지표 쓰기 실패·재시도와 응답 쓰기 분리를 검증한다. */
class WeatherMetricsPersistenceTest {
    private static final String TODAY = "/api/v1/weather/today";
    private static final OffsetDateTime AT = OffsetDateTime.parse("2026-11-29T10:00:00Z");
    private final DataSource dataSource = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);
    private final PreparedStatement statement = mock(PreparedStatement.class);
    private final WeatherMetricsCoverage coverage = new WeatherMetricsCoverage(dataSource);

    @BeforeEach
    void configureJdbc() throws Exception {
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeUpdate()).thenReturn(1);
    }

    @Test
    void writesStartupOnceAndPersistsMergedLossesBeforeHeartbeat() throws Exception {
        coverage.recordCoverage();
        coverage.markSupplyLoss(AT);
        coverage.markSupplyLoss(AT.minusSeconds(2));
        coverage.markSupplyLoss(AT.plusSeconds(3));
        coverage.markHttpLoss(AT);
        coverage.recordCoverage();

        verify(connection).prepareStatement(contains("previous.seen_at"));
        verify(connection, times(2)).prepareStatement(contains("insert into weather_metrics_loss (stream"));
        verify(connection, times(2)).prepareStatement(contains("insert into weather_metrics_minute"));
        verify(statement).setObject(2, AT.minusSeconds(2));
        verify(statement).setObject(3, AT.plusSeconds(3));
        verify(statement, times(5)).setQueryTimeout(1);
    }

    @Test
    void retainsPendingLossIfItsDatabaseWriteFails() throws Exception {
        coverage.recordCoverage();
        coverage.markHttpLoss(AT);
        when(statement.executeUpdate()).thenThrow(new DataAccessResourceFailureException("offline")).thenReturn(1);

        coverage.recordCoverage();
        coverage.recordCoverage();

        verify(connection, times(2)).prepareStatement(contains("insert into weather_metrics_loss (stream"));
        verify(connection, times(2)).prepareStatement(contains("insert into weather_metrics_minute"));
    }

    @Test
    void writesResponseAndDailyCounterWithABoundedStatement() throws Exception {
        var tracker = mock(WeatherMetricsCoverage.class);
        var writer = new WeatherApiMetricsWriter(dataSource, tracker);
        try {
            writer.enqueueResponse(TODAY, 503, AT);
            await().untilAsserted(() -> verify(statement).executeUpdate());
        } finally {
            writer.close();
        }

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertThat(sql.getValue())
                .contains("insert into weather_api_response_event", "insert into weather_api_response_count");
        verify(statement).setQueryTimeout(1);
    }

    @Test
    void tracksFailedWritesRejectedQueueAndUnknownStatusAsLost() throws Exception {
        var tracker = mock(WeatherMetricsCoverage.class);
        var writer = new WeatherApiMetricsWriter(dataSource, tracker);
        try {
            when(connection.prepareStatement(anyString())).thenThrow(new DataAccessResourceFailureException("offline"));
            writer.enqueueResponse(TODAY, 503, AT);
            await().untilAsserted(() -> verify(tracker).markHttpLoss(AT));
        } finally {
            writer.close();
        }
        writer.enqueueResponse(TODAY, 503, AT.plusSeconds(1));
        writer.markUnknownStatus(TODAY, AT.plusSeconds(2));

        verify(tracker).markHttpLoss(AT.plusSeconds(1));
        verify(tracker).markHttpLoss(AT.plusSeconds(2));
    }
}
