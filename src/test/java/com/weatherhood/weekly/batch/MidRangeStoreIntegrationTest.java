package com.weatherhood.weekly.batch;

import static org.assertj.core.api.Assertions.assertThat;

import com.weatherhood.TestcontainersConfiguration;
import com.weatherhood.today.client.WeatherProvider.Request;
import com.weatherhood.today.client.WeatherProvider.Result;
import com.weatherhood.today.dto.WeatherDatum;
import com.weatherhood.today.dto.WeatherField;
import com.weatherhood.today.dto.WeatherSource;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@Import(TestcontainersConfiguration.class)
@Tag("integration")
@SpringBootTest
class MidRangeStoreIntegrationTest {
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-01T14:00:00+09:00");
    private static final Request REQUEST = new Request(WeatherSource.MID_TEMP, "11B20203", NOW.minusDays(1).withHour(18));

    @Autowired
    MidRangeStore store;
    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void reset() {
        jdbc.sql("truncate mid_range_job, kma_batch_quota, weather_request_quota, weather_collection, weather_value")
                .update();
        jdbc.sql("update mid_range_product set available_at='-infinity'").update();
    }

    @Test
    void sharesLeaseBetweenRequestAndBatchAndFencesExpiredWorker() throws Exception {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var one = pool.submit(() -> store.claim(REQUEST, NOW, false, 1000, 500));
            var two = pool.submit(() -> store.claim(REQUEST, NOW, true, 1000, 500));
            var claims = java.util.stream.Stream.of(one.get(), two.get()).flatMap(java.util.Optional::stream).toList();
            assertThat(claims).hasSize(1);
            var old = claims.getFirst();
            var current = store.claim(REQUEST, NOW.plusMinutes(3), true, 1000, 500).orElseThrow();
            var datum = new WeatherDatum(WeatherSource.MID_TEMP, REQUEST.location(), WeatherField.MIN,
                    NOW.plusDays(4).withHour(0), REQUEST.release(), 4.0);
            assertThat(store.finish(old, new Result(List.of(datum), true), NOW.plusMinutes(3), "", 0, false)).isFalse();
            assertThat(store.finish(current, new Result(List.of(datum), true), NOW.plusMinutes(3), "", 0, false)).isTrue();
            assertThat(store.claim(REQUEST, NOW.plusMinutes(9), false, 1000, 500)).isEmpty();
            assertThat(jdbc.sql("select count(*) from weather_value").query(Integer.class).single()).isOne();
        }
    }

    @Test
    void authenticationStopsOnlyOneProductAndPartialRetriesPreserveValues() {
        var first = store.claim(REQUEST, NOW, true, 1000, 500).orElseThrow();
        var datum = new WeatherDatum(WeatherSource.MID_TEMP, REQUEST.location(), WeatherField.MIN,
                NOW.plusDays(4).withHour(0), REQUEST.release(), 4.0);
        assertThat(store.finish(first, new Result(List.of(datum), false), NOW, "", 300, false)).isTrue();
        assertThat(store.claim(REQUEST, NOW.plusMinutes(4), false, 1000, 500)).isEmpty();
        var retry = store.claim(REQUEST, NOW.plusMinutes(5), true, 1000, 500).orElseThrow();
        assertThat(store.finish(retry, null, NOW.plusMinutes(5), "AUTHENTICATION", 300, true)).isTrue();
        assertThat(store.claim(REQUEST, NOW.plusHours(1), false, 1000, 500)).isEmpty();
        var land = new Request(WeatherSource.MID_LAND, "11B00000", REQUEST.release());
        assertThat(store.claim(land, NOW.plusMinutes(6), false, 1000, 500)).isPresent();
        assertThat(jdbc.sql("select count(*) from weather_value").query(Integer.class).single()).isOne();
    }

    @Test
    void discoversSupportedLocationsWithoutHardcodedList() {
        assertThat(store.findNext(REQUEST.release(), NOW)).isPresent();
        jdbc.sql("update mid_range_product set available_at='infinity'").update();
        assertThat(store.findNext(REQUEST.release(), NOW)).isEmpty();
    }

    @Test
    void concurrentClaimAndProviderFailureDoNotDeadlock() throws Exception {
        var claim = store.claim(REQUEST, NOW, false, 1000, 500).orElseThrow();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var finish = pool.submit(() -> store.finish(claim, null, NOW.plusSeconds(1),
                    "AUTHENTICATION", 300, true));
            var competing = pool.submit(() -> store.claim(REQUEST, NOW.plusSeconds(1), false, 1000, 500));
            assertThat(finish.get(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(competing.get(10, java.util.concurrent.TimeUnit.SECONDS)).isEmpty();
            assertThat(store.claim(REQUEST, NOW.plusMinutes(10), false, 1000, 500)).isEmpty();
        }
    }
}
