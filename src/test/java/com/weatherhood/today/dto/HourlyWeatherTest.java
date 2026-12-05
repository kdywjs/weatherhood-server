package com.weatherhood.today.dto;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.OffsetDateTime;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** 시간별 날씨 객체의 데이터 유무, 수치 0과 대기질 결측 판정을 검증한다. */
class HourlyWeatherTest {
    private static final OffsetDateTime END = OffsetDateTime.parse("2026-11-15T13:00:00+09:00");
    private static final OffsetDateTime START = END.minusHours(1);

    @Test
    void treatsAnHourWithNoDataAsEmpty() {
        assertThat(new HourlyWeather(null, null, null, null, null, null, null, null, null).isEmpty()).isTrue();
    }

    @ParameterizedTest
    @MethodSource("partiallyPopulatedHours")
    void retainsAnHourWithAnyDataIncludingZeroReadings(HourlyWeather weather) {
        assertThat(weather.isEmpty()).isFalse();
    }

    @Test
    void treatsDifferentPollutantReadingsAsIndependent() {
        var pm10 = new PollutantReading(0.0, null, START, END);
        var pm25 = new PollutantReading(null, "good", START, END);

        assertThat(AirQuality.of(null, null)).isNull();
        assertThat(AirQuality.of(pm10, null)).isEqualTo(new AirQuality(pm10, null));
        assertThat(AirQuality.of(null, pm25)).isEqualTo(new AirQuality(null, pm25));
        assertThat(AirQuality.of(pm10, pm25)).isEqualTo(new AirQuality(pm10, pm25));
    }

    private static Stream<HourlyWeather> partiallyPopulatedHours() {
        var precipitation = new ExactPrecipitation(0, START, END);
        var air = AirQuality.of(null, new PollutantReading(0.0, null, START, END));

        return Stream.of(
                new HourlyWeather(null, null, null, null, null, null, null, null, false),
                new HourlyWeather(0.0, null, null, null, null, null, null, null, null),
                new HourlyWeather(null, "clear", null, null, null, null, null, null, null),
                new HourlyWeather(null, null, "none", null, null, null, null, null, null),
                new HourlyWeather(null, null, null, precipitation, null, null, null, null, null),
                new HourlyWeather(null, null, null, null, 0.0, null, null, null, null),
                new HourlyWeather(null, null, null, null, null, 0.0, null, null, null),
                new HourlyWeather(null, null, null, null, null, null, 0.0, null, null),
                new HourlyWeather(null, null, null, null, null, null, null, air, null));
    }
}
