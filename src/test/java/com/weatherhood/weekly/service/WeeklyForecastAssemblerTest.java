package com.weatherhood.weekly.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.weatherhood.today.dto.WeatherDatum;
import com.weatherhood.today.dto.WeatherField;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.weekly.dto.WeeklyWeatherResponse.Day;
import com.weatherhood.weekly.dto.WeeklyWeatherResponse.Period;
import com.weatherhood.weekly.service.WeeklyForecastAssembler.MidRangeDay;
import com.weatherhood.weekly.service.WeeklyForecastAssembler.MidRangePeriod;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.json.JsonMapper;

class WeeklyForecastAssemblerTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 29);
    private static final ZoneOffset KST = ZoneOffset.ofHours(9);

    @Test
    void supplementsMissingTemperatureAndHalfDayWhileKeepingShortForecastTogether() {
        var date = TODAY.plusDays(4);
        var target = date.atTime(8, 0).atOffset(KST);
        var shortForecast = List.of(
                shortValue(WeatherField.MIN, target, 0.0),
                shortValue(WeatherField.SKY, target, "clear"),
                shortValue(WeatherField.PRECIPITATION_TYPE, target.plusHours(2), "snow"));
        var midForecast = new MidRangeDay(date, -4.0, 10.0, new MidRangePeriod("WB04", "WB09"),
                new MidRangePeriod("WB03", "WB00"));

        var days = WeeklyForecastAssembler.composeWeeklyDays(TODAY, shortForecast, List.of(midForecast));

        assertThat(days).containsExactly(new Day(date, 0.0, 10.0, new Period(target, "clear", null),
                new Period(null, "partly_cloudy", "none")));
    }

    @Test
    void returnsOnlyAvailableDatesInsideSevenDaysAndLeavesMissingHalfDaysNull() {
        var midForecast = List.of(
                new MidRangeDay(TODAY.plusDays(7), 12.0, null, null, null),
                new MidRangeDay(TODAY.plusDays(6), null, null, null, new MidRangePeriod("WB04", null)),
                new MidRangeDay(TODAY.plusDays(5), null, null, new MidRangePeriod("WB02", "unknown"), null),
                new MidRangeDay(TODAY.plusDays(4), null, 8.0, null, null),
                new MidRangeDay(TODAY.minusDays(1), null, 9.0, null, null));
        var shortForecast = List.of(shortValue(WeatherField.MAX, TODAY.atTime(15, 0).atOffset(KST), 11.0));

        var days = WeeklyForecastAssembler.composeWeeklyDays(TODAY, shortForecast, midForecast);

        assertThat(days).containsExactly(
                new Day(TODAY, null, 11.0, null, null),
                new Day(TODAY.plusDays(4), null, 8.0, null, null),
                new Day(TODAY.plusDays(6), null, null, null, new Period(null, "cloudy", null)));
    }

    @ParameterizedTest
    @CsvSource({
            "WB01, WB00, clear, none",
            "WB03, WB09, partly_cloudy, rain",
            "WB04, WB10, cloudy, shower",
            "WB04, WB11, cloudy, rain_snow",
            "WB04, WB12, cloudy, snow",
            "WB04, WB13, cloudy, rain_snow",
            "WB02, WB12, , snow",
            "WB01, , clear, "
    })
    void mapsOfficialCodesAndSerializesMidRangeForecastAtAsNull(String skyCode, String precipitationCode,
                                                               String sky, String precipitation) {
        var date = TODAY.plusDays(4);
        var period = new MidRangePeriod(skyCode, precipitationCode);
        var days = WeeklyForecastAssembler.composeWeeklyDays(TODAY, List.of(),
                List.of(new MidRangeDay(date, null, null, period, period)));

        assertThat(days).containsExactly(new Day(date, null, null, new Period(null, sky, precipitation),
                new Period(null, sky, precipitation)));
        var mapper = JsonMapper.builder().build();
        var json = mapper.readTree(mapper.writeValueAsString(days));
        assertThat(json.at("/0/morning").properties()).hasSize(3);
        assertThat(json.at("/0/morning/forecastAt").isNull()).isTrue();
        assertThat(json.at("/0/afternoon/forecastAt").isNull()).isTrue();
    }

    private WeatherDatum shortValue(WeatherField field, OffsetDateTime target, Object value) {
        return new WeatherDatum(WeatherSource.SHORT, "59,123", field, target, target.minusHours(3), value);
    }
}
