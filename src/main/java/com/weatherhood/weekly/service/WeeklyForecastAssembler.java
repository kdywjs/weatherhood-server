package com.weatherhood.weekly.service;

import com.weatherhood.today.dto.WeatherDatum;
import com.weatherhood.today.dto.WeatherField;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.weekly.dto.WeeklyWeatherResponse.Day;
import com.weatherhood.weekly.dto.WeeklyWeatherResponse.Period;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** 단기와 중기의 집계 단위를 유지해 주간 응답을 구성한다. */
final class WeeklyForecastAssembler {
    static final int FORECAST_DAYS = 7;

    private WeeklyForecastAssembler() {
    }

    /**
     * 7일 안의 단기예보를 우선하고 중기예보의 일별 기온·반일 날씨로 누락을 보충한다.
     *
     * @param start 첫 한국 날짜
     * @param shortForecast 유효성을 확인한 단기예보
     * @param midForecast 검증된 날짜별 기온과 반일 예보
     * @return 실제 제공할 값이 있는 날짜의 오름차순 목록
     */
    static List<Day> composeWeeklyDays(LocalDate start, List<WeatherDatum> shortForecast,
                                       List<MidRangeDay> midForecast) {
        var days = new TreeMap<LocalDate, Day>();
        for (var mid : midForecast) {
            days.put(mid.date(), new Day(mid.date(), mid.temperatureMinC(), mid.temperatureMaxC(),
                    normalizeMidRangePeriod(mid.morning()), normalizeMidRangePeriod(mid.afternoon())));
        }
        shortForecast.stream().collect(Collectors.groupingBy(value -> value.target().toLocalDate()))
                .forEach((date, data) -> days.merge(date, summarizeDay(date, data),
                        (mid, shortDay) -> supplementDay(shortDay, mid)));
        return days.subMap(start, start.plusDays(FORECAST_DAYS)).values().stream()
                .filter(WeeklyForecastAssembler::hasForecast).toList();
    }

    static List<MidRangeDay> composeMidRangeDays(List<WeatherDatum> storedValues) {
        return storedValues.stream().collect(Collectors.groupingBy(value -> value.target().toLocalDate()))
                .entrySet().stream().map(entry -> {
                    var records = entry.getValue();
                    var temperature = records.stream()
                            .filter(value -> value.source() == WeatherSource.MID_TEMP).toList();
                    var land = records.stream().filter(value -> value.source() == WeatherSource.MID_LAND).toList();
                    return new MidRangeDay(entry.getKey(), (Double) latestValue(temperature, WeatherField.MIN),
                            (Double) latestValue(temperature, WeatherField.MAX),
                            selectMidRangePeriod(land, 0), selectMidRangePeriod(land, 12));
                }).toList();
    }

    private static MidRangePeriod selectMidRangePeriod(List<WeatherDatum> data, int startHour) {
        var period = data.stream().filter(value -> value.target().getHour() == startHour).toList();
        return new MidRangePeriod((String) latestValue(period, WeatherField.SKY),
                (String) latestValue(period, WeatherField.PRECIPITATION_TYPE));
    }

    private static Day supplementDay(Day shortDay, Day mid) {
        return new Day(shortDay.date(),
                shortDay.temperatureMinC() != null ? shortDay.temperatureMinC() : mid.temperatureMinC(),
                shortDay.temperatureMaxC() != null ? shortDay.temperatureMaxC() : mid.temperatureMaxC(),
                shortDay.morning() != null ? shortDay.morning() : mid.morning(),
                shortDay.afternoon() != null ? shortDay.afternoon() : mid.afternoon());
    }

    private static Period normalizeMidRangePeriod(MidRangePeriod period) {
        if (period == null) {
            return null;
        }
        // KMA 중기예보 DB정보의 WF_SKY_CD와 WF_PRE_CD. 구름조금은 공개 계약에 대응값이 없다.
        String sky = switch (period.skyCode()) {
            case "WB01" -> "clear";
            case "WB03" -> "partly_cloudy";
            case "WB04" -> "cloudy";
            case null, default -> null;
        };
        String precipitation = switch (period.precipitationCode()) {
            case "WB00" -> "none";
            case "WB09" -> "rain";
            case "WB10" -> "shower";
            case "WB11", "WB13" -> "rain_snow";
            case "WB12" -> "snow";
            case null, default -> null;
        };
        if (sky == null && precipitation == null) {
            return null;
        }
        return new Period(null, sky, precipitation);
    }

    private static boolean hasForecast(Day day) {
        return day.temperatureMinC() != null || day.temperatureMaxC() != null
                || day.morning() != null || day.afternoon() != null;
    }

    private static Day summarizeDay(LocalDate date, List<WeatherDatum> data) {
        return new Day(date, (Double) latestValue(data, WeatherField.MIN), (Double) latestValue(data, WeatherField.MAX),
                selectPeriod(data, 9), selectPeriod(data, 15));
    }

    private static Period selectPeriod(List<WeatherDatum> data, int referenceHour) {
        var times = data.stream().filter(d -> d.field() == WeatherField.SKY
                        || d.field() == WeatherField.PRECIPITATION_TYPE)
                .map(WeatherDatum::target).filter(time -> time.getHour() / 12 == referenceHour / 12);
        return times.min(Comparator.comparingInt((OffsetDateTime time) -> Math.abs(time.getHour() - referenceHour))
                        .thenComparing(Comparator.naturalOrder()))
                .map(time -> {
                    var slot = data.stream().filter(d -> d.target().equals(time)).toList();
                    return new Period(time, (String) latestValue(slot, WeatherField.SKY),
                            (String) latestValue(slot, WeatherField.PRECIPITATION_TYPE));
                }).orElse(null);
    }

    private static Object latestValue(List<WeatherDatum> data, WeatherField field) {
        return data.stream().filter(d -> d.field() == field)
                .max(Comparator.comparing(WeatherDatum::issued).thenComparing(WeatherDatum::target))
                .map(WeatherDatum::value).orElse(null);
    }

    /** 공급처에서 확인한 일 기온과 각 반일 자료. 날짜 전체 날씨는 별도 반일로 변환하지 않는다. */
    record MidRangeDay(LocalDate date, Double temperatureMinC, Double temperatureMaxC, MidRangePeriod morning,
                       MidRangePeriod afternoon) {
    }

    /** 실제 반일 공급 자료의 기상청 하늘·강수 코드. */
    record MidRangePeriod(String skyCode, String precipitationCode) {
    }
}
