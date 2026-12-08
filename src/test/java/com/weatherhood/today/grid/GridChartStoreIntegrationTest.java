package com.weatherhood.today.grid;

import static org.assertj.core.api.Assertions.assertThat;

import com.weatherhood.TestcontainersConfiguration;
import com.weatherhood.today.repository.WeatherStore;
import com.weatherhood.today.service.WeatherComposer;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

@Import(TestcontainersConfiguration.class)
@Tag("integration")
@SpringBootTest(properties = {"spring.application.name=grid-store-test", "weather.grid.total-daily-limit=500"})
class GridChartStoreIntegrationTest {
    private static final OffsetDateTime NIGHT = OffsetDateTime.parse("2026-12-01T23:12:00+09:00");

    @Autowired
    GridChartStore store;
    @Autowired
    WeatherStore weather;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    ApplicationContext context;

    @BeforeEach
    void resetCharts() {
        jdbc.sql("truncate short_grid_chart, weather_value, weather_request_quota, kma_batch_quota").update();
        jdbc.sql("update short_grid_worker set owner=null, available_at='-infinity', call_date=null, calls=0").update();
    }

    @Test
    @Transactional
    void collectsFivePublicationsWithTwentyFourTargetsEachAcrossMidnight() {
        assertThat(context.getBeansOfType(NationalGridBatch.class)).isEmpty();
        assertThat(store.findMappedCells()).hasSize(1625).doesNotHaveDuplicates();
        jdbc.sql("update weather_region set supported=false where (nx, ny) is distinct from (61, 125)").update();
        var start = NIGHT.plusMinutes(48);
        collectWindow(NIGHT);
        for (int hour : new int[]{2, 8, 14, 17, 23}) {
            collectWindow(start.plusHours(hour).plusMinutes(12));
        }
        var stored = weather.findWeatherData(Set.of("61,125"), start, start.plusDays(2));
        assertThat(stored).hasSize(144)
                .allMatch(datum -> new WeatherComposer().isUsable(datum, start.plusHours(23)));
        assertThat(jdbc.sql("select calls from short_grid_worker where id=1").query(Integer.class).single())
                .isEqualTo(360);
    }

    private void collectWindow(OffsetDateTime publicationReady) {
        var issued = publicationReady.minusMinutes(12);
        for (int index = 0; index < 72; index++) {
            var now = publicationReady.plusSeconds(index);
            var claim = store.claimNextChart(now, 410, 700).orElseThrow();
            var chart = claim.chart();
            assertThat(chart.issued()).isEqualTo(issued);
            assertThat(chart.target()).isEqualTo(issued.plusHours(1 + index / 3));
            store.finishChart(claim, Map.of("61,125", sampleValue(chart.element())), now, "", now);
        }
    }

    private Object sampleValue(GridChart.Element element) {
        return switch (element) {
            case TMP -> 0.0;
            case SKY -> "clear";
            case PTY -> "none";
            case POP, TMN, TMX -> throw new IllegalArgumentException("Unexpected today chart: " + element);
        };
    }

    @Test
    void fencesLateWorkersAndReservesBatchAndInteractiveQuotaAcrossMidnight() throws Exception {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var one = pool.submit(() -> store.claimNextChart(NIGHT, 2, 3));
            var two = pool.submit(() -> store.claimNextChart(NIGHT, 2, 3));
            var claims = Stream.of(one.get(), two.get()).flatMap(Optional::stream).toList();
            assertThat(claims).hasSize(1);
            var late = claims.getFirst();
            store.finishChart(late, Map.of(), NIGHT.plusMinutes(2), "UNAVAILABLE", NIGHT);
            assertThat(jdbc.sql("select outcome from short_grid_chart").query(String.class).single())
                    .isEqualTo("RUNNING");
            var current = store.claimNextChart(NIGHT.plusMinutes(2), 2, 3).orElseThrow();
            assertThat(jdbc.sql("select count(*) from short_grid_chart where outcome='LEASE_EXPIRED'")
                    .query(Integer.class).single()).isOne();
            store.finishChart(late, Map.of("61,125", 23), NIGHT.plusMinutes(3), "", NIGHT);
            assertThat(jdbc.sql("select count(*) from weather_value").query(Integer.class).single()).isZero();
            store.finishChart(current, Map.of(), NIGHT.plusMinutes(3), "THROTTLED", NIGHT.plusMinutes(8));
            assertThat(store.claimNextChart(NIGHT.plusMinutes(4), 3, 3)).isEmpty();
            assertThat(store.claimNextChart(NIGHT.plusMinutes(9), 2, 3)).isEmpty();
            assertThat(weather.tryReserveProviderCall("kma", NIGHT.toLocalDate(), 4)).isTrue();
            var third = store.claimNextChart(NIGHT.plusMinutes(9), 4, 3).orElseThrow();
            store.finishChart(third, Map.of(), NIGHT.plusMinutes(9), "UNAVAILABLE", NIGHT.plusMinutes(9));
            assertThat(store.claimNextChart(NIGHT.plusMinutes(10), 4, 3)).isEmpty();
            assertThat(weather.tryReserveProviderCall("kma", NIGHT.toLocalDate(), 5)).isTrue();
            assertThat(store.claimNextChart(NIGHT.plusHours(1), 2, 3)).isPresent();
        }
    }

    @Test
    void delaysOtherChartsWhenTheProviderReturnsAnInvalidFrame() {
        var claim = store.claimNextChart(NIGHT, 410, 700).orElseThrow();
        var retryAt = NIGHT.plusMinutes(5);
        store.finishChart(claim, Map.of(), NIGHT, "INVALID_RESPONSE", retryAt);
        assertThat(store.claimNextChart(retryAt.minusSeconds(1), 410, 700)).isEmpty();
        assertThat(store.claimNextChart(retryAt, 410, 700)).isPresent();
    }

    @Test
    void authenticationDenialStopsOnlyTheBatchUntilCleared() {
        var claim = store.claimNextChart(NIGHT, 10, 500).orElseThrow();
        store.finishChart(claim, Map.of(), NIGHT, "AUTHENTICATION", NIGHT.plusDays(1));
        assertThat(store.claimNextChart(NIGHT.plusDays(2), 10, 500)).isEmpty();
        assertThat(weather.tryReserveProviderCall("kma", NIGHT.toLocalDate(), 1000)).isTrue();
        assertThat(jdbc.sql("select outcome from short_grid_chart").query(String.class).single())
                .isEqualTo("AUTHENTICATION");
    }

    @Test
    void secondaryBatchProtectsRemainingTodayReservations() {
        var date = NIGHT.toLocalDate();
        assertThat(weather.tryReserveKmaBatchCall(date, 1000, 4, 2, false)).isTrue();
        assertThat(weather.tryReserveKmaBatchCall(date, 1000, 4, 2, false)).isTrue();
        assertThat(weather.tryReserveKmaBatchCall(date, 1000, 4, 2, false)).isFalse();
        var claim = store.claimNextChart(NIGHT, 2, 4).orElseThrow();
        store.finishChart(claim, Map.of(), NIGHT, "UNAVAILABLE", NIGHT);
        assertThat(weather.tryReserveKmaBatchCall(date, 1000, 4, 2, false)).isFalse();
        assertThat(store.claimNextChart(NIGHT.plusSeconds(1), 2, 4)).isPresent();
        assertThat(weather.tryReserveKmaBatchCall(date, 1000, 4, 2, false)).isFalse();
        assertThat(weather.tryReserveProviderCall("kma", date, 5)).isTrue();
    }

    @Test
    void concurrentSecondaryReservationsCannotConsumeTodayAllocation() throws Exception {
        var date = NIGHT.toLocalDate();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var jobs = Stream.generate(() -> pool.submit(() -> weather.tryReserveKmaBatchCall(date, 1000, 5, 3, false)))
                    .limit(12).toList();
            int reserved = 0;
            for (var job : jobs) {
                if (job.get()) {
                    reserved++;
                }
            }
            assertThat(reserved).isEqualTo(2);
            assertThat(jdbc.sql("select calls from weather_request_quota where provider='kma' and request_date=:day")
                    .param("day", date).query(Integer.class).single()).isEqualTo(2);
        }
    }

    @Test
    void secondaryBatchProtectsShortAllocationAgainstOverallQuota() {
        var date = NIGHT.toLocalDate();
        jdbc.sql("insert into weather_request_quota(provider,request_date,calls) values('kma',:date,800)")
                .param("date", date).update();
        assertThat(weather.tryReserveKmaBatchCall(date, 1000, 500, 270, false)).isFalse();
        assertThat(weather.tryReserveKmaBatchCall(date, 1000, 500, 270, true)).isTrue();
    }

    @Test
    void retriesPartialChartOnItsDeadlineAndPreservesExistingValues() {
        var now = NIGHT.plusHours(1);
        var partial = store.claimNextChart(now, 270, 700).orElseThrow();
        var retryAt = now.plusSeconds(8);
        store.finishChart(partial, Map.of("61,125", "rain"), now, "", retryAt);
        var other = store.claimNextChart(now.plusSeconds(7), 270, 700).orElseThrow();
        assertThat(other.chart()).isNotEqualTo(partial.chart());
        store.finishChart(other, Map.of(), now.plusSeconds(7), "TIMEOUT", now.plusSeconds(15));
        var retry = store.claimNextChart(retryAt, 270, 700).orElseThrow();
        assertThat(retry.chart()).isEqualTo(partial.chart());
        store.finishChart(retry, Map.of(), retryAt, "TIMEOUT", retryAt.plusSeconds(8));
        assertThat(jdbc.sql("""
                select payload from weather_value where target=:target and location='61,125'
                    and field='PRECIPITATION_TYPE'
                """).param("target", retry.chart().target()).query(String.class).single()).isEqualTo("\"rain\"");
    }
}
