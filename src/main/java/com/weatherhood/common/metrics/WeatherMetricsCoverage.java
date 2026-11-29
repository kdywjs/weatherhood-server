package com.weatherhood.common.metrics;

import jakarta.annotation.PreDestroy;
import java.time.OffsetDateTime;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 관측 프로세스의 생존 표본과 감지한 기록 손실을 저장한다. */
@Component
@EnableScheduling
public class WeatherMetricsCoverage {
    private static final Logger LOG = LoggerFactory.getLogger(WeatherMetricsCoverage.class);
    private final JdbcClient jdbc;
    private boolean startupRecorded;
    private final AtomicReference<LossRange> supplyLoss = new AtomicReference<>();
    private final AtomicReference<LossRange> httpLoss = new AtomicReference<>();

    /**
     * 운영 계측용 JDBC 클라이언트를 준비한다.
     * @param dataSource 날씨 DB 접속 풀
     */
    public WeatherMetricsCoverage(DataSource dataSource) {
        jdbc = boundedClient(dataSource);
    }

    static JdbcClient boundedClient(DataSource dataSource) {
        var template = new JdbcTemplate(dataSource);
        template.setQueryTimeout(1);
        return JdbcClient.create(template);
    }

    /**
     * 공급 시도의 기록 손실을 표시한다.
     * @param startedAt 저장에 실패한 시도의 시작 시각
     */
    public void markSupplyLoss(OffsetDateTime startedAt) {
        remember(supplyLoss, new LossRange(startedAt, startedAt));
    }

    void markHttpLoss(OffsetDateTime responseAt) {
        remember(httpLoss, new LossRange(responseAt, responseAt));
    }

    @Scheduled(fixedDelay = 15_000)
    synchronized void recordCoverage() {
        try {
            recordStartupGap();
            persistLoss(supplyLoss, "supply");
            persistLoss(httpLoss, "http");
            jdbc.sql("""
                    insert into weather_metrics_minute (minute_at, seen_at)
                    select date_trunc('minute', seen_at, 'UTC'), seen_at
                    from (select clock_timestamp() as seen_at) as sample
                    on conflict (minute_at) do update set seen_at = greatest(
                        weather_metrics_minute.seen_at, excluded.seen_at)
                    """).update();
        } catch (DataAccessException exception) {
            LOG.warn("Weather metrics coverage write unavailable");
        }
    }

    @PreDestroy
    void flushCoverage() {
        recordCoverage();
    }

    private void recordStartupGap() {
        if (startupRecorded) {
            return;
        }
        jdbc.sql("""
                insert into weather_metrics_loss(stream, first_at, last_at)
                select streams.stream, previous.seen_at - interval '45 seconds', clock_timestamp()
                from (select seen_at from weather_metrics_minute order by minute_at desc limit 1) previous
                cross join (values ('http'), ('supply')) as streams(stream)
                where previous.seen_at <= clock_timestamp()
                """).update();
        startupRecorded = true;
    }

    private void persistLoss(AtomicReference<LossRange> pending, String stream) {
        LossRange lost = pending.getAndSet(null);
        if (lost == null) {
            return;
        }
        try {
            jdbc.sql("insert into weather_metrics_loss (stream, first_at, last_at) values (?, ?, ?)")
                    .param(stream).param(lost.first()).param(lost.last()).update();
        } catch (DataAccessException exception) {
            remember(pending, lost);
            throw exception;
        }
    }

    private void remember(AtomicReference<LossRange> pending, LossRange lost) {
        pending.accumulateAndGet(lost, (previous, current) -> {
            if (previous == null) {
                return current;
            }
            var first = previous.first().isBefore(current.first()) ? previous.first() : current.first();
            var last = previous.last().isAfter(current.last()) ? previous.last() : current.last();
            return new LossRange(first, last);
        });
    }

    private record LossRange(OffsetDateTime first, OffsetDateTime last) {
    }
}
