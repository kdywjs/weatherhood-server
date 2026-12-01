package com.weatherhood.today.grid;

import static com.weatherhood.today.service.WeatherSchedule.KST;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** 주간 단기 자료를 갱신할 최근 발표와 실제 공급 대상 시각을 계산한다. */
final class WeeklyGridPlan {
    private WeeklyGridPlan() {
    }

    /** 게시 대기 12분이 지난 최신 08·17·23시 발표의 제공 범위를 계획한다. */
    static List<GridChart> chartsAt(OffsetDateTime now) {
        var available = now.atZoneSameInstant(KST).minusMinutes(12);
        var date = available.toLocalDate();
        int hour = available.getHour();
        int release = hour >= 23 ? 23 : hour >= 17 ? 17 : hour >= 8 ? 8 : 23;
        if (hour < 8) {
            date = date.minusDays(1);
        }
        var issued = date.atTime(release, 0).atZone(KST).toOffsetDateTime();
        var charts = new ArrayList<GridChart>();
        int lastDay = release == 8 ? 3 : 4;
        for (int day = 1; day <= lastDay; day++) {
            var target = date.plusDays(day).atStartOfDay(KST).toOffsetDateTime();
            for (int representativeHour : new int[]{9, 15}) {
                for (var element : List.of(GridChart.Element.SKY, GridChart.Element.PTY, GridChart.Element.POP)) {
                    charts.add(new GridChart(issued, target.plusHours(representativeHour), element));
                }
            }
            charts.add(new GridChart(issued, target.plusHours(6), GridChart.Element.TMN));
            charts.add(new GridChart(issued, target.plusHours(15), GridChart.Element.TMX));
        }
        if (hour >= 8 && available.toLocalDate().equals(now.atZoneSameInstant(KST).toLocalDate())) {
            var today = available.toLocalDate().atStartOfDay(KST).toOffsetDateTime();
            var previousNight = today.minusHours(1);
            var morning = today.plusHours(8);
            charts.add(new GridChart(previousNight, today.plusHours(6), GridChart.Element.TMN));
            charts.add(new GridChart(morning, today.plusHours(9), GridChart.Element.POP));
            charts.add(new GridChart(morning, today.plusHours(15), GridChart.Element.POP));
            charts.add(new GridChart(morning, today.plusHours(15), GridChart.Element.TMX));
        }
        return charts.stream().distinct().sorted(Comparator.comparing(GridChart::target)
                .thenComparing(chart -> chart.element().name())).toList();
    }
}
