package com.weatherhood.common.metrics;

import jakarta.annotation.PreDestroy;
import java.time.OffsetDateTime;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** 응답 완료 후 HTTP 지표를 유한한 대기열을 통해 PostgreSQL에 기록한다. */
@Component
public class WeatherApiMetricsWriter {
    private static final Logger LOG = LoggerFactory.getLogger(WeatherApiMetricsWriter.class);
    private final ThreadPoolExecutor writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(256), Thread.ofPlatform().name("weather-http-metrics").factory());
    private final JdbcClient jdbc;
    private final WeatherMetricsCoverage coverage;

    /**
     * HTTP 계측 저장을 구성한다.
     * @param dataSource 날씨 DB 접속 풀
     * @param coverage 계측 손실 기록기
     */
    public WeatherApiMetricsWriter(DataSource dataSource, WeatherMetricsCoverage coverage) {
        jdbc = WeatherMetricsCoverage.boundedClient(dataSource);
        this.coverage = coverage;
    }

    void enqueueResponse(String endpoint, int status, OffsetDateTime responseAt) {
        try {
            writer.execute(() -> writeResponse(endpoint, status, responseAt));
        } catch (RejectedExecutionException exception) {
            coverage.markHttpLoss(responseAt);
            LOG.warn("Weather API response metrics queue unavailable endpoint={} status={}", endpoint, status);
        }
    }

    void markUnknownStatus(String endpoint, OffsetDateTime responseAt) {
        coverage.markHttpLoss(responseAt);
        LOG.warn("Weather API response status unknown endpoint={}", endpoint);
    }

    private void writeResponse(String endpoint, int status, OffsetDateTime responseAt) {
        try {
            jdbc.sql("""
                    with response_event as (
                        insert into weather_api_response_event(response_at, endpoint, status)
                        values (?, ?, ?)
                        returning response_at, endpoint, status
                    )
                    insert into weather_api_response_count(day, endpoint, status, requests)
                    select (response_at at time zone 'Asia/Seoul')::date, endpoint, status, 1 from response_event
                    on conflict(day, endpoint, status) do update
                    set requests = weather_api_response_count.requests + 1
                    """).param(responseAt).param(endpoint).param(status).update();
        } catch (DataAccessException exception) {
            coverage.markHttpLoss(responseAt);
            LOG.warn("Weather API response count unavailable endpoint={} status={}", endpoint, status);
        }
    }

    @PreDestroy
    void close() {
        writer.shutdown();
        try {
            if (!writer.awaitTermination(2, TimeUnit.SECONDS)) {
                writer.shutdownNow();
                coverage.markHttpLoss(OffsetDateTime.now());
            }
        } catch (InterruptedException exception) {
            writer.shutdownNow();
            coverage.markHttpLoss(OffsetDateTime.now());
            Thread.currentThread().interrupt();
        }
        coverage.recordCoverage();
    }
}
