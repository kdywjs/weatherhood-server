package com.weatherhood.today.grid;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.OffsetDateTime;
import java.util.HashSet;
import org.junit.jupiter.api.Test;

class WeeklyGridPlanTest {
    @Test
    void selectsPublishedReleaseAcrossMidnightAndPublicationDelay() {
        assertThat(WeeklyGridPlan.chartsAt(time("2026-12-02T00:05:00+09:00")))
                .allMatch(chart -> !chart.target().toLocalDate().isBefore(time("2026-12-02T00:00:00+09:00")
                        .toLocalDate()));
        assertThat(WeeklyGridPlan.chartsAt(time("2026-12-02T08:11:00+09:00")))
                .allMatch(chart -> chart.issued().equals(time("2026-12-01T23:00:00+09:00")));
        assertThat(WeeklyGridPlan.chartsAt(time("2026-12-02T08:12:00+09:00")))
                .anyMatch(chart -> chart.issued().equals(time("2026-12-02T08:00:00+09:00")))
                .contains(new GridChart(time("2026-12-01T23:00:00+09:00"),
                        time("2026-12-02T06:00:00+09:00"), GridChart.Element.TMN));
        assertThat(WeeklyGridPlan.chartsAt(time("2026-12-02T17:12:00+09:00")))
                .anyMatch(chart -> chart.issued().equals(time("2026-12-02T17:00:00+09:00")));
        assertThat(WeeklyGridPlan.chartsAt(time("2026-12-02T23:12:00+09:00")))
                .anyMatch(chart -> chart.issued().equals(time("2026-12-02T23:00:00+09:00")));
    }

    @Test
    void plansActualPeriodsAndDailyTemperatureSlotsForAvailableDates() {
        var charts = WeeklyGridPlan.chartsAt(time("2026-12-01T23:12:00+09:00"));
        assertThat(charts).hasSize(36).doesNotHaveDuplicates();
        assertThat(charts).contains(new GridChart(time("2026-12-01T23:00:00+09:00"),
                time("2026-12-02T06:00:00+09:00"), GridChart.Element.TMN));
        assertThat(charts).contains(new GridChart(time("2026-12-01T23:00:00+09:00"),
                time("2026-12-04T15:00:00+09:00"), GridChart.Element.POP));
        assertThat(WeeklyGridPlan.chartsAt(time("2026-12-02T08:12:00+09:00"))).hasSize(28)
                .contains(new GridChart(time("2026-12-02T08:00:00+09:00"),
                        time("2026-12-02T15:00:00+09:00"), GridChart.Element.TMX));
    }

    @Test
    void sharesFourNightChartsWithTodayAndPlansAtMost87NewChartsPerDay() {
        var completed = new HashSet<>(WeeklyGridPlan.chartsAt(time("2026-12-02T00:00:00+09:00")));
        int startingSize = completed.size();
        completed.addAll(WeeklyGridPlan.chartsAt(time("2026-12-02T08:12:00+09:00")));
        completed.addAll(WeeklyGridPlan.chartsAt(time("2026-12-02T17:12:00+09:00")));
        var night = time("2026-12-02T23:00:00+09:00");
        for (int hour : new int[]{9, 15}) {
            for (var element : new GridChart.Element[]{GridChart.Element.SKY, GridChart.Element.PTY}) {
                completed.add(new GridChart(night, time("2026-12-03T00:00:00+09:00").plusHours(hour), element));
            }
        }
        int todayChartCount = 4;
        completed.addAll(WeeklyGridPlan.chartsAt(time("2026-12-02T23:12:00+09:00")));
        assertThat(completed.size() - startingSize - todayChartCount).isEqualTo(87);
    }

    private OffsetDateTime time(String value) {
        return OffsetDateTime.parse(value);
    }
}
