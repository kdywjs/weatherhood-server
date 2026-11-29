package com.weatherhood.today.service;

import com.weatherhood.common.metrics.WeatherMetricsCoverage;
import com.weatherhood.today.client.WeatherProvider.Request;
import com.weatherhood.today.repository.WeatherStore;
import jakarta.annotation.PreDestroy;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

/** 공급 호출과 캐시 저장의 대기 예산에서 계측 SQL을 분리한다. */
@Component
public class WeatherCollectionMetrics {
    private static final Logger LOG = LoggerFactory.getLogger(WeatherCollectionMetrics.class);
    private final WeatherStore store;
    private final WeatherMetricsCoverage coverage;
    private final ExecutorService writer;

    /**
     * 한 스레드에서 시작, 종료, 후속 재시도 기록을 제출 순서대로 저장한다.
     * @param store 수집 이력 저장소
     * @param coverage 계측 손실 기록기
     */
    @Autowired
    public WeatherCollectionMetrics(WeatherStore store, WeatherMetricsCoverage coverage) {
        this(store, coverage, new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(256), Thread.ofPlatform().name("weather-supply-metrics").factory()));
    }

    WeatherCollectionMetrics(WeatherStore store, WeatherMetricsCoverage coverage, ExecutorService writer) {
        this.store = store;
        this.coverage = coverage;
        this.writer = writer;
    }

    Attempt start(Request request, boolean automaticRetry, Attempt original) {
        var attempt = new Attempt(OffsetDateTime.now(ZoneOffset.UTC));
        enqueue(attempt, () -> {
            Long originalId = original == null ? null : original.id;
            if (automaticRetry && originalId == null) {
                coverage.markSupplyLoss(attempt.startedAt);
            } else {
                attempt.id = store.startCollectionAttempt(request, originalId, attempt.startedAt);
            }
        });
        return attempt;
    }

    void finish(Attempt attempt, String outcome, String reason) {
        var finishedAt = OffsetDateTime.now(ZoneOffset.UTC);
        enqueue(attempt, () -> {
            if (attempt.id != null) {
                store.finishCollectionAttempt(attempt.id, outcome, reason, finishedAt);
            }
        });
    }

    private void enqueue(Attempt attempt, Runnable write) {
        try {
            writer.execute(new MeasurementWrite(attempt, write));
        } catch (RejectedExecutionException exception) {
            coverage.markSupplyLoss(attempt.startedAt);
            LOG.warn("Weather supply metrics queue unavailable");
        }
    }

    @PreDestroy
    void close() {
        writer.shutdown();
        try {
            if (!writer.awaitTermination(2, TimeUnit.SECONDS)) {
                markQueuedMeasurementsLost();
            }
        } catch (InterruptedException exception) {
            markQueuedMeasurementsLost();
            Thread.currentThread().interrupt();
        }
    }

    private void markQueuedMeasurementsLost() {
        for (Runnable pending : writer.shutdownNow()) {
            coverage.markSupplyLoss(((MeasurementWrite) pending).attempt.startedAt);
        }
    }

    static final class Attempt {
        private final OffsetDateTime startedAt;
        private Long id;

        private Attempt(OffsetDateTime startedAt) {
            this.startedAt = startedAt;
        }
    }

    private final class MeasurementWrite implements Runnable {
        private final Attempt attempt;
        private final Runnable write;

        private MeasurementWrite(Attempt attempt, Runnable write) {
            this.attempt = attempt;
            this.write = write;
        }

        @Override
        public void run() {
            try {
                write.run();
            } catch (DataAccessException | TransactionException exception) {
                coverage.markSupplyLoss(attempt.startedAt);
                LOG.warn("Weather supply metrics write unavailable");
            }
        }
    }
}
