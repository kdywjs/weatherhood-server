package com.weatherhood.today.grid;

import static com.weatherhood.today.service.WeatherSchedule.KST;

import com.weatherhood.today.exception.WeatherProviderException;
import com.weatherhood.today.service.WeatherCollector;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 활성화한 환경에서만 단일 배치 작업자가 요청 처리와 독립적으로 차트를 수집한다. */
@Component
@ConditionalOnProperty(name = "weather.grid.enabled", havingValue = "true")
class NationalGridBatch {
    private static final Logger LOG = LoggerFactory.getLogger(NationalGridBatch.class);
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    @Value("${weather.grid.total-daily-limit:270}")
    private int shortLimit = 270;
    private final GridChartStore store;
    private final GridChartClient client;
    private final WeatherCollector collector;
    private final Clock clock;
    private final int batchLimit;
    private final int sharedCeiling;
    private final int totalLimit;
    @Value("${weather.grid.weekly-enabled:false}")
    private boolean weeklyEnabled;

    NationalGridBatch(GridChartStore store, GridChartClient client, WeatherCollector collector, Clock clock,
                      @Value("${weather.kma-daily-limit:1000}") int kmaLimit,
                      @Value("${weather.grid.daily-limit:0}") int batchLimit,
                      @Value("${weather.grid.request-reserve:0}") int reserve) {
        if (reserve < 1 || reserve >= kmaLimit || batchLimit < 1 || batchLimit > kmaLimit - reserve) {
            throw new IllegalArgumentException(
                    "Configure a grid limit within the batch budget and a positive KMA request reserve");
        }
        this.store = store;
        this.client = client;
        this.collector = collector;
        this.clock = clock.withZone(KST);
        this.batchLimit = batchLimit;
        this.sharedCeiling = kmaLimit - reserve;
        this.totalLimit = kmaLimit;
    }

    @PostConstruct
    void startWorker() {
        worker.scheduleWithFixedDelay(this::pollCharts, 5, 5, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stopWorker() {
        worker.shutdownNow();
    }

    void pollCharts() {
        try {
            collector.runGridBatchIfAvailable(() -> {
                var now = OffsetDateTime.now(clock);
                var claim = store.claimNextChart(now, batchLimit, sharedCeiling);
                if (claim.isEmpty() && weeklyEnabled) {
                    claim = store.claimNextWeeklyChart(now, totalLimit, sharedCeiling, shortLimit);
                }
                claim.ifPresent(this::collectChart);
            });
        } catch (RuntimeException exception) {
            LOG.error("Grid chart processing failed type={}", exception.getClass().getSimpleName());
        }
    }

    private void collectChart(GridChartStore.Claim claim) {
        var cells = store.findMappedCells();
        var started = OffsetDateTime.now(clock);
        if (!started.toLocalDate().equals(claim.reservedAt().toLocalDate())) {
            store.finishChart(claim, Map.of(), started, "DATE_CHANGED", started);
            return;
        }
        try {
            var values = client.fetchChart(claim.chart(), cells);
            var finished = OffsetDateTime.now(clock);
            store.finishChart(claim, values, finished, values.isEmpty() ? "NO_DATA" : "", finished.plusSeconds(8));
        } catch (WeatherProviderException exception) {
            var now = OffsetDateTime.now(clock);
            // PostgreSQL과 JDBC에서 표현 가능한 운영 중지 시각 안에서 공급자의 대기 시간을 보존한다.
            var last = OffsetDateTime.parse("9999-12-31T00:00:00+09:00");
            long seconds = Math.min(exception.retryAfterSeconds(), last.toEpochSecond() - now.toEpochSecond());
            String reason = exception.reason() == WeatherProviderException.Reason.UNAVAILABLE
                    && exception.isProviderWide()
                    ? "THROTTLED" : exception.reason().name();
            store.finishChart(claim, Map.of(), now, reason, now.plusSeconds(seconds));
            LOG.warn("Grid chart unavailable chart={} reason={}", claim.chart(), exception.reason());
        }
    }
}
