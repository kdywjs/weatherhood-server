package com.weatherhood.today.grid;

import static org.assertj.core.api.Assertions.assertThat;

import com.weatherhood.TestcontainersConfiguration;
import com.weatherhood.today.dto.WeatherField;
import com.weatherhood.today.repository.WeatherStore;
import com.weatherhood.today.service.WeatherComposer;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@Import(TestcontainersConfiguration.class)
@Tag("integration")
@SpringBootTest(properties = "spring.application.name=grid-store-test")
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
    void mapsUniqueSupportedCellsAndRunsTheThreeForecastWindows() {
        assertThat(context.getBeansOfType(NationalGridBatch.class)).isEmpty();
        var cells = store.findMappedCells();
        assertThat(cells).hasSize(1625).doesNotHaveDuplicates();
        collectWindow(NIGHT, 72, 23, 0, cells);
        var morning = NIGHT.plusHours(9);
        assertThat(store.claimNextChart(morning.minusSeconds(1), 270, 730)).isEmpty();
        collectWindow(morning, 45, 8, 9, cells);
        collectWindow(morning.plusHours(9), 18, 17, 18, cells);
        assertThat(store.claimNextChart(morning.plusHours(10), 270, 730)).isEmpty();
        assertThat(jdbc.sql("select count(*) from weather_value").query(Integer.class).single()).isEqualTo(117000);
        assertThat(jdbc.sql("select count(*) from short_grid_chart where outcome='COMPLETE'")
                .query(Integer.class).single()).isEqualTo(135);
        assertThat(jdbc.sql("select count(*) from weather_collection").query(Integer.class).single()).isZero();
        var start = NIGHT.plusMinutes(48);
        var stored = weather.findWeatherData(Set.of("61,125"), start, start.plusDays(1));
        assertThat(stored).hasSize(72).allMatch(datum -> new WeatherComposer().isUsable(datum, start.plusHours(23)));
        assertThat(stored.stream().filter(datum -> datum.field() == WeatherField.SKY))
                .allMatch(datum -> datum.issued().getHour() == releaseHour(datum.target().getHour()));
    }

    private int releaseHour(int targetHour) {
        if (targetHour < 9) {
            return 23;
        }
        return targetHour < 18 ? 8 : 17;
    }

    private void collectWindow(OffsetDateTime start, int charts, int issuedHour, int firstTarget,
                               List<GridChartStore.Cell> cells) {
        for (int i = 0; i < charts; i++) {
            var now = start.plusSeconds(i);
            var claim = store.claimNextChart(now, 270, 730).orElseThrow();
            var chart = claim.chart();
            assertThat(chart.issued().getHour()).isEqualTo(issuedHour);
            assertThat(chart.target().getHour()).isEqualTo(firstTarget + i / 3);
            var values = cells.stream().collect(Collectors.toMap(GridChartStore.Cell::location,
                    cell -> sampleValue(chart.element())));
            store.finishChart(claim, values, now, "", now);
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
    void skipsTodayChartsThatCannotSatisfyTheTwelveHourValidityRule() {
        var start = OffsetDateTime.parse("2026-12-01T00:00:00+09:00");
        jdbc.sql("""
                insert into short_grid_chart(issued,target,field,attempts,next_attempt,outcome)
                select :start + interval '8 hours', :start + make_interval(hours => h), field, 1, :start, 'COMPLETE'
                from generate_series(9,23) h cross join (values ('TMP'),('SKY'),('PTY')) vars(field)
                union all
                select :start - interval '1 hour', :start + make_interval(hours => h), field, 1, :start, 'COMPLETE'
                from generate_series(0,11) h cross join (values ('TMP'),('SKY'),('PTY')) vars(field)
                """).param("start", start).update();
        var beforeExpiry = start.plusHours(11);
        var claim = store.claimNextChart(beforeExpiry, 270, 500).orElseThrow();
        assertThat(claim.chart().issued()).isEqualTo(start.minusHours(1));
        assertThat(claim.chart().target()).isEqualTo(start.plusHours(12));
        var values = store.findMappedCells().stream().collect(Collectors.toMap(GridChartStore.Cell::location,
                cell -> sampleValue(claim.chart().element())));
        store.finishChart(claim, values, beforeExpiry, "", beforeExpiry);

        assertThat(store.claimNextChart(beforeExpiry.plusSeconds(1), 270, 500)).isEmpty();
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
            store.finishChart(current, Map.of(), NIGHT.plusMinutes(3), "UNAVAILABLE", NIGHT.plusMinutes(8));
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
    void retriesOnlyMissingChartOnceAndPreservesExistingValuesAcrossPartialResponses() {
        var now = NIGHT.plusHours(1);
        var partial = store.claimNextChart(now, 270, 730).orElseThrow();
        store.finishChart(partial, Map.of("61,125", "rain", "98,76", "snow"), now, "", now);
        var cells = store.findMappedCells();
        for (int i = 1; i < 72; i++) {
            var next = store.claimNextChart(now, 270, 730).orElseThrow();
            var values = cells.stream().collect(Collectors.toMap(GridChartStore.Cell::location,
                    cell -> sampleValue(next.chart().element())));
            store.finishChart(next, values, now, "", now);
        }
        assertThat(store.claimNextChart(now.plusMinutes(4), 270, 730)).isEmpty();
        var retry = store.claimNextChart(now.plusMinutes(5), 270, 730).orElseThrow();
        assertThat(retry.chart()).isEqualTo(partial.chart());
        var all = cells.stream().collect(Collectors.toMap(GridChartStore.Cell::location, cell -> "snow"));
        all.remove("61,125");
        all.remove("60,127");
        assertThat(jdbc.sql("""
                update weather_value set payload='"rain_snow"', issued=issued + interval '5 minutes'
                where location='98,76' and target=:target and field='PRECIPITATION_TYPE'
                """).param("target", retry.chart().target()).update()).isOne();
        store.finishChart(retry, Map.copyOf(all), now.plusMinutes(5), "", now.plusMinutes(5));
        assertThat(jdbc.sql("""
                select payload from weather_value where target=:target and location='61,125'
                    and field='PRECIPITATION_TYPE'
                """).param("target", retry.chart().target()).query(String.class).single()).isEqualTo("\"rain\"");
        assertThat(jdbc.sql("""
                select payload from weather_value where target=:target and location='98,76'
                    and field='PRECIPITATION_TYPE'
                """).param("target", retry.chart().target()).query(String.class).single()).isEqualTo("\"rain_snow\"");
        assertThat(store.claimNextChart(now.plusMinutes(15), 270, 730)).isEmpty();
        assertThat(jdbc.sql("select covered from short_grid_chart where outcome='PARTIAL'")
                .query(Integer.class).single()).isEqualTo(1624);
    }
}
