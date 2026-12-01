package com.weatherhood.today.grid;

import static org.assertj.core.api.Assertions.assertThat;

import com.weatherhood.TestcontainersConfiguration;
import com.weatherhood.today.dto.WeatherField;
import com.weatherhood.today.entity.WeatherRegion;
import com.weatherhood.today.repository.WeatherStore;
import com.weatherhood.today.service.WeatherComposer;
import java.time.OffsetDateTime;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@Import(TestcontainersConfiguration.class)
@Tag("integration")
@SpringBootTest(properties = "spring.application.name=weekly-grid-store-test")
class WeeklyGridStoreIntegrationTest {
    private static final OffsetDateTime MORNING = OffsetDateTime.parse("2026-12-02T08:12:00+09:00");
    @Autowired
    GridChartStore store;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    WeatherStore weather;

    @BeforeEach
    void resetCharts() {
        jdbc.sql("truncate short_grid_chart, weather_value, weather_request_quota, kma_batch_quota").update();
        jdbc.sql("update short_grid_worker set owner=null, available_at='-infinity', call_date=null, calls=0").update();
    }

    @Test
    void collectsTodaysMissedMinimumFirstAndReusesCompletedChart() {
        var claim = store.claimNextWeeklyChart(MORNING, 1000, 500, 270).orElseThrow();
        assertThat(claim.chart()).isEqualTo(new GridChart(MORNING.minusHours(9).minusMinutes(12),
                MORNING.toLocalDate().atTime(6, 0).atOffset(MORNING.getOffset()), GridChart.Element.TMN));
        var values = store.findMappedCells().stream()
                .collect(Collectors.toMap(GridChartStore.Cell::location, cell -> (Object) 1.0));
        store.finishChart(claim, values, MORNING.plusSeconds(1), "", MORNING.plusSeconds(1));
        assertThat(weather.findWeeklyForecast("61,125", MORNING.toLocalDate().atStartOfDay()
                .atOffset(MORNING.getOffset()), MORNING.plusDays(1)))
                .anyMatch(value -> value.field() == WeatherField.MIN && value.value().equals(1.0));
        var next = store.claimNextWeeklyChart(MORNING.plusSeconds(2), 1000, 500, 270).orElseThrow();
        assertThat(next.chart()).isNotEqualTo(claim.chart());
        assertThat(next.chart().element()).isEqualTo(GridChart.Element.POP);
        var probabilities = store.findMappedCells().stream()
                .collect(Collectors.toMap(GridChartStore.Cell::location, cell -> (Object) 100.0));
        store.finishChart(next, probabilities, MORNING.plusSeconds(3), "", MORNING.plusSeconds(3));
        var start = MORNING.toLocalDate().atStartOfDay().atOffset(MORNING.getOffset());
        var stored = weather.findWeatherData(Set.of("61,125"), start, start.plusDays(1));
        var region = new WeatherRegion("test", "test", true, 61, 125, null, null);
        var composed = new WeatherComposer().composeTodayWeather(region, MORNING.toLocalDate(), MORNING, stored);
        assertThat(composed.daily().temperatureMinC()).isEqualTo(1.0);
        assertThat(composed.hourly().get("09:00").precipitationProbabilityPercent()).isEqualTo(100.0);
        assertThat(jdbc.sql("select short_calls from kma_batch_quota where request_date=:date")
                .param("date", MORNING.toLocalDate()).query(Integer.class).single()).isEqualTo(2);
    }

    @Test
    void preservesTheRemainingTodayAllocationWithinTheSharedShortLimit() {
        jdbc.sql("insert into kma_batch_quota(request_date,batch_calls,short_calls) values(:date,87,87)")
                .param("date", MORNING.toLocalDate()).update();
        assertThat(store.claimNextWeeklyChart(MORNING, 1000, 500, 270)).isEmpty();
        assertThat(jdbc.sql("select count(*) from weather_request_quota where calls>0")
                .query(Integer.class).single()).isZero();
    }

    @Test
    void reservesPendingTodayFirstAttemptsAndRecoveryBeforeWeeklyCalls() {
        var afternoon = OffsetDateTime.parse("2026-12-02T14:36:00+09:00");
        var start = afternoon.toLocalDate().atStartOfDay().atOffset(afternoon.getOffset());
        jdbc.sql("""
                insert into short_grid_chart(issued,target,field,attempts,next_attempt,outcome)
                select :start + interval '8 hours', :start + make_interval(hours => h), field, 1, :start, 'COMPLETE'
                from generate_series(9,23) h cross join (values ('TMP'),('SKY'),('PTY')) vars(field)
                union all
                select :start - interval '1 hour', :start + make_interval(hours => h), field, 1, :start, 'COMPLETE'
                from generate_series(0,23) h cross join (values ('TMP'),('SKY'),('PTY')) vars(field)
                """).param("start", start).update();
        jdbc.sql("update short_grid_worker set call_date=:date, calls=110 where id=1")
                .param("date", start.toLocalDate()).update();
        jdbc.sql("insert into kma_batch_quota(request_date,batch_calls,short_calls) values(:date,132,132)")
                .param("date", start.toLocalDate()).update();

        // 17시 18면과 23시 72면 및 복구 48회를 남기면 132번째 단기 예약 뒤 여유가 없다.
        assertThat(store.claimNextWeeklyChart(afternoon, 1000, 500, 270)).isEmpty();
        jdbc.sql("update kma_batch_quota set batch_calls=131, short_calls=131 where request_date=:date")
                .param("date", start.toLocalDate()).update();
        assertThat(store.claimNextWeeklyChart(afternoon, 1000, 500, 270)).isPresent();
    }

    @Test
    void startsANewKoreanDayWithoutReusingThePreviousDaysWeeklyQuota() {
        jdbc.sql("insert into kma_batch_quota(request_date,batch_calls,short_calls) values(:date,87,87)")
                .param("date", MORNING.toLocalDate().minusDays(1)).update();
        jdbc.sql("update short_grid_worker set call_date=:date, calls=20 where id=1")
                .param("date", MORNING.toLocalDate().minusDays(1)).update();
        assertThat(store.claimNextWeeklyChart(MORNING, 1000, 500, 270)).isPresent();
        assertThat(jdbc.sql("select short_calls from kma_batch_quota where request_date=:date")
                .param("date", MORNING.toLocalDate()).query(Integer.class).single()).isOne();
    }

    @Test
    void doesNotReclaimTheSameChartInTheFirstTwelveMinutesAfterMidnight() {
        var midnight = OffsetDateTime.parse("2026-12-02T00:05:00+09:00");
        var first = store.claimNextWeeklyChart(midnight, 1000, 500, 270).orElseThrow();
        assertThat(first.chart().target().toLocalDate()).isEqualTo(midnight.toLocalDate());
        var values = store.findMappedCells().stream()
                .collect(Collectors.toMap(GridChartStore.Cell::location, cell -> (Object) 1.0));
        store.finishChart(first, values, midnight.plusSeconds(1), "", midnight.plusSeconds(1));
        var second = store.claimNextWeeklyChart(midnight.plusSeconds(2), 1000, 500, 270).orElseThrow();
        assertThat(second.chart()).isNotEqualTo(first.chart());
        assertThat(second.chart().target().toLocalDate()).isEqualTo(midnight.toLocalDate());
    }
}
