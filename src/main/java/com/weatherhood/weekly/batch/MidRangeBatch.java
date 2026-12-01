package com.weatherhood.weekly.batch;

import static com.weatherhood.today.service.WeatherSchedule.KST;

import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.today.service.WeatherCollector;
import com.weatherhood.today.service.WeatherSchedule;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Collects the latest available 18:00 mid-range products without an interactive request. */
@Component
@ConditionalOnProperty(name = "weather.mid.enabled", havingValue = "true")
class MidRangeBatch {
    private static final Logger LOG = LoggerFactory.getLogger(MidRangeBatch.class);
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final MidRangeStore store;
    private final WeatherCollector collector;
    private final Clock clock;

    MidRangeBatch(MidRangeStore store, WeatherCollector collector, Clock clock) {
        this.store = store;
        this.collector = collector;
        this.clock = clock.withZone(KST);
    }

    @PostConstruct
    void start() {
        worker.scheduleWithFixedDelay(this::poll, 5, 5, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }

    void poll() {
        try {
            var now = OffsetDateTime.now(clock);
            var release = WeatherSchedule.resolveLatestReleaseTime(WeatherSource.MID_LAND, now);
            store.findNext(release, now).ifPresent(request -> collector.collectMidRangeBatch(request, now));
        } catch (RuntimeException exception) {
            LOG.error("Mid-range batch failed type={}", exception.getClass().getSimpleName());
        }
    }
}
